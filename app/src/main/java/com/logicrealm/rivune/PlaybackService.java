package com.logicrealm.rivune;

import android.app.PendingIntent;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.os.Build;
import android.os.Bundle;
import android.content.Intent;

import androidx.media3.datasource.DataSourceBitmapLoader;
import androidx.media3.datasource.DataSpec;
import androidx.media3.datasource.DataSource;
import androidx.media3.datasource.TransferListener;
import android.net.Uri;
import androidx.media3.datasource.DefaultDataSource;
import androidx.media3.datasource.DefaultHttpDataSource;
import androidx.media3.datasource.ResolvingDataSource;
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory;

import android.util.Log;

import java.io.IOException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import androidx.media3.common.AudioAttributes;
import androidx.media3.common.MediaItem;
import androidx.media3.common.Player;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.session.DefaultMediaNotificationProvider;
import androidx.media3.session.MediaSession;
import androidx.media3.session.LibraryResult;
import androidx.media3.session.MediaLibraryService;
import androidx.media3.session.MediaLibraryService.MediaLibrarySession;
import androidx.media3.common.MediaMetadata;
import com.google.common.collect.ImmutableList;
import androidx.media3.session.SessionCommand;
import androidx.media3.session.SessionCommands;
import androidx.media3.session.SessionResult;

import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.ListenableFuture;

public final class PlaybackService extends MediaLibraryService {
    private static final String PLAYBACK_CHANNEL_ID = "rivune_media_playback_v3";

    private static volatile String webUserAgent;
    private static volatile String webCookie;

    /** Called by the bridge on every trusted page load so cookies never go stale. */
    static void setWebRequestContext(String userAgent, String cookie) {
        webUserAgent = userAgent;
        webCookie = cookie;
    }

    static String webUserAgent() {
        return webUserAgent;
    }

    static String webCookie() {
        return webCookie;
    }

    /** Rejects stream.php answers that are not audio, with the status and content type in the message. */
    private static final class AudioResponseCheck implements DataSource {
        private final DefaultHttpDataSource http;
        private boolean streamTarget;

        AudioResponseCheck(DefaultHttpDataSource http) {
            this.http = http;
        }

        @Override
        public void addTransferListener(TransferListener transferListener) {
            http.addTransferListener(transferListener);
        }

        @Override
        public long open(DataSpec dataSpec) throws IOException {
            String path = dataSpec.uri.getPath();
            streamTarget = path != null && path.endsWith("stream.php");
            long length = http.open(dataSpec);
            if (!streamTarget) return length;
            int status = http.getResponseCode();
            String type = null;
            Map<String, List<String>> headers = http.getResponseHeaders();
            for (Map.Entry<String, List<String>> header : headers.entrySet()) {
                if (header.getKey() != null && "content-type".equalsIgnoreCase(header.getKey())
                        && header.getValue() != null && !header.getValue().isEmpty()) {
                    type = header.getValue().get(0);
                }
            }
            String lower = type == null ? "" : type.toLowerCase(java.util.Locale.ROOT);
            if (lower.startsWith("audio/") || lower.startsWith("application/octet-stream")) return length;
            http.close();
            String message = "Stream answered HTTP " + status + " with " + (type == null ? "no content type" : type)
                    + " instead of audio (" + dataSpec.uri.getPath() + ")";
            Log.e("RivuneStream", message);
            throw new IOException(message);
        }

        @Override
        public int read(byte[] buffer, int offset, int length) throws IOException {
            return http.read(buffer, offset, length);
        }

        @Override
        public Uri getUri() {
            return http.getUri();
        }

        @Override
        public Map<String, List<String>> getResponseHeaders() {
            return http.getResponseHeaders();
        }

        @Override
        public void close() throws IOException {
            http.close();
        }
    }

    private ExoPlayer player;
    private MediaLibrarySession mediaSession;
    private ShuffleCoordinator shuffle;
    private SleepTimer sleepTimer;
    private RivuneWidgetUpdater widgetUpdater;

    @Override
    public void onCreate() {
        super.onCreate();

        // Use a new channel ID so Android does not carry forward the old
        // silent channel settings created by Media3 on earlier app versions.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationManager notificationManager =
                    getSystemService(NotificationManager.class);
            NotificationChannel channel = new NotificationChannel(
                    PLAYBACK_CHANNEL_ID,
                    getString(R.string.rivune_playback_channel),
                    NotificationManager.IMPORTANCE_LOW
            );
            channel.setDescription("Playback controls and current track information");
            channel.setLockscreenVisibility(Notification.VISIBILITY_PUBLIC);
            channel.setShowBadge(false);
            channel.setSound(null, null);
            channel.enableVibration(false);
            notificationManager.createNotificationChannel(channel);
        }

        DefaultMediaNotificationProvider notificationProvider =
                new DefaultMediaNotificationProvider.Builder(this)
                        .setChannelId(PLAYBACK_CHANNEL_ID)
                        .setChannelName(R.string.rivune_playback_channel)
                        .build();
        // Without this Android shows Media3's generic play-circle in the status bar.
        notificationProvider.setSmallIcon(R.drawable.ic_stat_rivune);
        setMediaNotificationProvider(notificationProvider);

        Map<String, String> requestHeaders = new HashMap<>();
        requestHeaders.put("Referer", TrackMedia.BASE_URL);
        requestHeaders.put("Origin", "https://" + TrackMedia.TRUSTED_HOST);

        DefaultHttpDataSource.Factory httpFactory = new DefaultHttpDataSource.Factory()
                .setUserAgent(webUserAgent == null || webUserAgent.trim().isEmpty()
                        ? "Mozilla/5.0 (Linux; Android 11) AppleWebKit/537.36 "
                                + "(KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"
                        : webUserAgent)
                // The host can be slow to produce the first byte; the defaults (8 s)
                // turn that into a playback error and an automatic skip.
                .setConnectTimeoutMs(20_000)
                .setReadTimeoutMs(30_000)
                .setAllowCrossProtocolRedirects(false)
                .setDefaultRequestProperties(requestHeaders);
        // The cookie is attached per request (not once at service creation), so
        // a long-lived service keeps working after the WebView refreshes it.
        // Audio streams must come back as audio. A text/HTML answer (error page, challenge page,
        // maintenance page) is turned into a clear error that names the HTTP status and type,
        // instead of an unreadable "container unsupported" message.
        DataSource.Factory checkedFactory = () -> new AudioResponseCheck(httpFactory.createDataSource());
        ResolvingDataSource.Factory cookieFactory = new ResolvingDataSource.Factory(
                checkedFactory,
                (DataSpec dataSpec) -> {
                    // Read the browser's cookie for each request, so the stream gets the same
                    // session as the page. The cached copy is only a fallback.
                    String cookie = android.webkit.CookieManager.getInstance().getCookie(TrackMedia.BASE_URL);
                    if (cookie == null || cookie.trim().isEmpty()) cookie = webCookie;
                    String host = dataSpec.uri.getHost();
                    if (cookie == null || cookie.trim().isEmpty()
                            || !TrackMedia.TRUSTED_HOST.equalsIgnoreCase(host)) {
                        return dataSpec;
                    }
                    Map<String, String> headers = new HashMap<>();
                    headers.put("Cookie", cookie);
                    return dataSpec.withAdditionalHeaders(headers);
                });
        DefaultDataSource.Factory dataSourceFactory =
                new DefaultDataSource.Factory(this, cookieFactory);
        player = new ExoPlayer.Builder(this)
                .setMediaSourceFactory(new DefaultMediaSourceFactory(dataSourceFactory))
                .build();
        // Media3 manages audio focus and interruption behaviour for the player.
        player.setAudioAttributes(AudioAttributes.DEFAULT, true);

        shuffle = new ShuffleCoordinator(player);
        player.addListener(shuffle);
        // Diagnostic for voice control: records every play/pause change and why it happened.
        player.addListener(new Player.Listener() {
            @Override
            public void onPlayWhenReadyChanged(boolean playWhenReady, int reason) {
                Log.i("RivuneVoice", "playWhenReady=" + playWhenReady + " reason=" + reason);
            }
        });
        sleepTimer = new SleepTimer(player);
        player.addListener(sleepTimer);

        PendingIntent sessionActivity = PendingIntent.getActivity(
                this,
                0,
                new Intent(this, MainActivity.class),
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE
        );
        // Notification/lock-screen artwork must use the same cookie/UA
        // data source as the audio, or the host may answer with a challenge page.
        DataSourceBitmapLoader bitmapLoader = new DataSourceBitmapLoader.Builder(this)
                .setDataSourceFactory(dataSourceFactory)
                .build();
        mediaSession = new MediaLibrarySession.Builder(this, player, new BridgeSessionCallback())
                .setId("rivune-playback")
                .setSessionActivity(sessionActivity)
                .setBitmapLoader(bitmapLoader)
                .build();

        // Keeps the home-screen widget in step with what is playing.
        widgetUpdater = new RivuneWidgetUpdater(this, player, bitmapLoader);
        widgetUpdater.start();
    }

    @Override
    public MediaLibrarySession onGetSession(MediaSession.ControllerInfo controllerInfo) {
        return mediaSession;
    }

    /**
     * Lets the Activity-side bridge configure the service-owned shuffle through
     * ordinary session commands. They are delivered in order with the bridge's
     * other player commands, so "set queue, then start shuffle" cannot race.
     */
    private static final String GOOGLE_ASSISTANT_PACKAGE = "com.google.android.googlequicksearchbox";

    private final class BridgeSessionCallback implements MediaLibrarySession.Callback {
        private static final String ROOT_ID = "rivune-root";

        /** Voice assistants and media browsers start here. The library has no browse tree yet. */
        /** Logs every player command a controller sends, then applies the default handling. */
        @Override
        public int onPlayerCommandRequest(
                MediaSession session,
                MediaSession.ControllerInfo controller,
                int playerCommand) {
            Log.i("RivuneVoice", "command=" + playerCommand + " from=" + controller.getPackageName()
                    + " player=" + System.identityHashCode(player));
            return MediaLibrarySession.Callback.super.onPlayerCommandRequest(session, controller, playerCommand);
        }

        @Override
        public ListenableFuture<LibraryResult<MediaItem>> onGetLibraryRoot(
                MediaLibrarySession session,
                MediaSession.ControllerInfo browser,
                MediaLibraryService.LibraryParams params) {
            MediaItem root = new MediaItem.Builder()
                    .setMediaId(ROOT_ID)
                    .setMediaMetadata(new MediaMetadata.Builder()
                            .setTitle("RIVUNE")
                            .setIsBrowsable(true)
                            .setIsPlayable(false)
                            .build())
                    .build();
            return Futures.immediateFuture(LibraryResult.ofItem(root, params));
        }

        @Override
        public ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> onGetChildren(
                MediaLibrarySession session,
                MediaSession.ControllerInfo browser,
                String parentId,
                int page,
                int pageSize,
                MediaLibraryService.LibraryParams params) {
            return Futures.immediateFuture(LibraryResult.ofItemList(ImmutableList.of(), params));
        }

        @Override
        public MediaSession.ConnectionResult onConnect(
                MediaSession session, MediaSession.ControllerInfo controller) {
            Log.i("RivuneVoice", "connect package=" + controller.getPackageName() + " trusted=" + controller.isTrusted()
                    + " player=" + System.identityHashCode(player));
            // The service is exported for the system media UI; refuse other third-party apps.
            // The Google app runs Gemini and "Ok Google" voice commands. It is preinstalled and
            // signed by Google, so the package name is enough to recognise it here.
            boolean googleAssistant = GOOGLE_ASSISTANT_PACKAGE.equals(controller.getPackageName());
            if (!getPackageName().equals(controller.getPackageName())
                    && !controller.isTrusted()
                    && !googleAssistant
                    && !session.isMediaNotificationController(controller)) {
                return MediaSession.ConnectionResult.reject();
            }
            SessionCommands commands = MediaSession.ConnectionResult.DEFAULT_SESSION_COMMANDS
                    .buildUpon()
                    .add(new SessionCommand(ShuffleCoordinator.CMD_START, Bundle.EMPTY))
                    .add(new SessionCommand(ShuffleCoordinator.CMD_STOP, Bundle.EMPTY))
                    .add(new SessionCommand(SleepTimer.CMD_SET, Bundle.EMPTY))
                    .build();
            return new MediaSession.ConnectionResult.AcceptedResultBuilder(session)
                    .setAvailableSessionCommands(commands)
                    .build();
        }

        @Override
        public ListenableFuture<SessionResult> onCustomCommand(
                MediaSession session,
                MediaSession.ControllerInfo controller,
                SessionCommand customCommand,
                Bundle args) {
            if (sleepTimer != null && SleepTimer.CMD_SET.equals(customCommand.customAction)) {
                sleepTimer.set(
                        args.getString(SleepTimer.ARG_MODE, "off"),
                        args.getLong(SleepTimer.ARG_DURATION_MS, 0L));
                return Futures.immediateFuture(new SessionResult(SessionResult.RESULT_SUCCESS));
            }
            if (shuffle != null) {
                if (ShuffleCoordinator.CMD_START.equals(customCommand.customAction)) {
                    shuffle.start(
                            args.getLong(ShuffleCoordinator.ARG_START_ID, 0L),
                            args.getLong(ShuffleCoordinator.ARG_CURSOR, 0L),
                            args.getBoolean(ShuffleCoordinator.ARG_WRAPPED, false),
                            args.getBoolean(ShuffleCoordinator.ARG_SEQUENTIAL, false),
                            args.getString(ShuffleCoordinator.ARG_SORT, ""));
                    return Futures.immediateFuture(new SessionResult(SessionResult.RESULT_SUCCESS));
                }
                if (ShuffleCoordinator.CMD_STOP.equals(customCommand.customAction)) {
                    shuffle.stop();
                    return Futures.immediateFuture(new SessionResult(SessionResult.RESULT_SUCCESS));
                }
            }
            return Futures.immediateFuture(
                    new SessionResult(SessionResult.RESULT_ERROR_NOT_SUPPORTED));
        }

        /**
         * A system assistant's "play <song>" arrives as a search request on the session. The app
         * searches the library in its page and plays the first match; the player is not changed here.
         */
        @Override
        public ListenableFuture<MediaSession.MediaItemsWithStartPosition> onSetMediaItems(
                MediaSession session,
                MediaSession.ControllerInfo controller,
                List<MediaItem> mediaItems,
                int startIndex,
                long startPositionMs) {
            if (!getPackageName().equals(controller.getPackageName()) && !mediaItems.isEmpty()) {
                String query = mediaItems.get(0).requestMetadata.searchQuery;
                if (query != null && !query.trim().isEmpty()) {
                    Intent open = new Intent(PlaybackService.this, MainActivity.class)
                            .setAction(MainActivity.ACTION_VOICE_SEARCH)
                            .putExtra(MainActivity.EXTRA_QUERY, query.trim())
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    startActivity(open);
                    return Futures.immediateFailedFuture(
                            new UnsupportedOperationException("RIVUNE is searching for \u201C" + query.trim() + "\u201D."));
                }
            }
            return Futures.immediateFuture(
                    new MediaSession.MediaItemsWithStartPosition(mediaItems, startIndex, startPositionMs));
        }
    }

    /**
     * Android calls this when the user removes the app task from Recents.
     * A media service otherwise may outlive its Activity and finish a queued
     * network load later, unexpectedly starting audio after the UI is gone.
     */
    @Override
    public void onTaskRemoved(Intent rootIntent) {
        stopPlaybackImmediately();
        stopSelf();
        super.onTaskRemoved(rootIntent);
    }

    private void stopPlaybackImmediately() {
        if (sleepTimer != null) {
            sleepTimer.cancel();
        }
        if (shuffle != null) {
            shuffle.stop();
        }
        if (player != null) {
            player.pause();
            player.stop();
            player.clearMediaItems();
        }
        stopForeground(STOP_FOREGROUND_REMOVE);
    }

    @Override
    public void onDestroy() {
        stopPlaybackImmediately();
        if (widgetUpdater != null) {
            widgetUpdater.release();
            widgetUpdater = null;
        }
        if (sleepTimer != null) {
            if (player != null) player.removeListener(sleepTimer);
            sleepTimer.release();
            sleepTimer = null;
        }
        if (shuffle != null) {
            if (player != null) player.removeListener(shuffle);
            shuffle.release();
            shuffle = null;
        }
        if (mediaSession != null) {
            mediaSession.release();
            mediaSession = null;
        }
        if (player != null) {
            player.release();
            player = null;
        }
        super.onDestroy();
    }
}
