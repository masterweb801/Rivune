package com.logicrealm.rivune;

import android.app.PendingIntent;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.webkit.CookieManager;

import androidx.media3.common.AudioAttributes;
import androidx.media3.common.MediaItem;
import androidx.media3.common.MediaMetadata;
import androidx.media3.common.MimeTypes;
import androidx.media3.common.Player;
import androidx.media3.datasource.DefaultDataSource;
import androidx.media3.datasource.DefaultHttpDataSource;
import androidx.media3.datasource.DataSpec;
import androidx.media3.datasource.ResolvingDataSource;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory;
import androidx.media3.session.CommandButton;
import androidx.media3.session.DefaultMediaNotificationProvider;
import androidx.media3.session.MediaSession;
import androidx.media3.session.MediaSessionService;
import androidx.media3.session.SessionCommand;
import androidx.media3.session.SessionResult;
import androidx.media3.session.SessionCommands;

import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.ListenableFuture;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class PlaybackService extends MediaSessionService {
    private static final String TAG = "RivunePlaybackService";
    private static final SessionCommand SHUFFLE_NEXT_COMMAND =
            new SessionCommand("com.logicrealm.rivune.NATIVE_SHUFFLE_NEXT", Bundle.EMPTY);
    private static final String PLAYBACK_CHANNEL_ID = "rivune_media_playback_v3";
    private static final String CHECKPOINT_PREFS = "rivune_playback_checkpoint";
    private static final String CHECKPOINT_KEY = "state";
    private static final int CHECKPOINT_QUEUE_LIMIT = 30;
    private static final int METADATA_LIMIT = 120;
    private static final long CHECKPOINT_INTERVAL_MS = 5000L;
    private static final long ANALYTICS_INTERVAL_MS = 1000L;
    private static final long ANALYTICS_QUALIFY_MS = 30000L;

    private static volatile String webUserAgent;
    private static volatile String webCookie;

    static void setWebRequestContext(String userAgent, String cookie) {
        if (userAgent != null && !userAgent.trim().isEmpty()) webUserAgent = userAgent;
        // A null/empty cookie is meaningful: never retain an expired WebView cookie.
        webCookie = cookie == null || cookie.trim().isEmpty() ? null : cookie;
    }

    private ExoPlayer player;
    private MediaSession mediaSession;
    private NativeShuffleEngine shuffleEngine;
    private static volatile PlaybackService instance;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final LinkedHashMap<String, JSONObject> trackMetadata = new LinkedHashMap<>();
    private final ExecutorService analyticsNetwork = Executors.newSingleThreadExecutor();

    private String analyticsTrackId;
    private String analyticsPlayId;
    private long analyticsAccumulatedMs;
    private long analyticsLastPosition = -1L;
    private long analyticsLastElapsed = -1L;
    private boolean analyticsRequestInFlight;
    private boolean analyticsSubmitted;
    private long analyticsRetryAtElapsed;
    private boolean destroying;
    private boolean checkpointExplicitlyCleared;
    private volatile boolean webAnalyticsActive;

    private final Runnable checkpointRunnable = new Runnable() {
        @Override public void run() {
            if (player == null) return;
            saveCheckpoint();
            if (player.isPlaying()) main.postDelayed(this, CHECKPOINT_INTERVAL_MS);
        }
    };

    private final Runnable analyticsRunnable = new Runnable() {
        @Override public void run() {
            if (player == null) return;
            sampleNativeAnalytics();
            if (player.isPlaying()) main.postDelayed(this, ANALYTICS_INTERVAL_MS);
        }
    };

    private final Player.Listener serviceListener = new Player.Listener() {
        @Override public void onEvents(Player ignored, Player.Events events) {
            if (destroying) return;
            // MediaSession play commands set playWhenReady. A restored queue is
            // intentionally left unprepared until the user explicitly presses Play.
            if (player != null && player.getPlayWhenReady()
                    && player.getPlaybackState() == Player.STATE_IDLE
                    && player.getMediaItemCount() > 0) {
                player.prepare();
            }
            saveCheckpoint();
            scheduleCheckpoint();
            scheduleAnalytics();
        }
        @Override public void onMediaItemTransition(MediaItem item, int reason) {
            if (destroying) return;
            resetAnalyticsSample();
            saveCheckpoint();
            scheduleAnalytics();
        }
        @Override public void onIsPlayingChanged(boolean isPlaying) {
            if (destroying) return;
            if (!isPlaying) resetAnalyticsBaseline();
            scheduleCheckpoint();
            scheduleAnalytics();
            saveCheckpoint();
        }
    };

    static void clearCheckpoint(android.content.Context context) {
        PlaybackService service = instance;
        if (service != null) service.checkpointExplicitlyCleared = true;
        context.getSharedPreferences(CHECKPOINT_PREFS, MODE_PRIVATE).edit()
                .remove(CHECKPOINT_KEY).apply();
    }

    static void rememberTrackMetadata(JSONObject track) {
        PlaybackService service = instance;
        if (service != null) service.rememberMetadata(track);
    }

    static void configureNativeShuffle(JSONObject track, JSONObject session) {
        PlaybackService service = instance;
        if (service != null && service.shuffleEngine != null) {
            service.rememberMetadata(track);
            service.shuffleEngine.configure(track, session);
            service.saveCheckpoint();
        }
    }

    static void setWebAnalyticsActive(boolean active) {
        PlaybackService service = instance;
        if (service != null) {
            service.webAnalyticsActive = active;
            service.main.post(service::resetAnalyticsSample);
        }
    }

    static boolean requestNativeNext() {
        PlaybackService service = instance;
        if (service == null || service.shuffleEngine == null
                || !service.shuffleEngine.isEnabled()) return false;
        service.shuffleEngine.requestNext();
        service.saveCheckpoint();
        return true;
    }

    static void disableNativeShuffle() {
        PlaybackService service = instance;
        if (service != null && service.shuffleEngine != null) {
            service.shuffleEngine.disable();
            service.saveCheckpoint();
        }
    }

    static boolean isNativeShuffleActive() {
        PlaybackService service = instance;
        return service != null && service.shuffleEngine != null
                && service.shuffleEngine.isEnabled();
    }

    static JSONObject getNativeTrackMetadata(String id) {
        PlaybackService service = instance;
        if (service == null) return null;
        JSONObject value = service.trackMetadata.get(id);
        if (value == null && service.shuffleEngine != null) {
            value = service.shuffleEngine.getTrackMetadata(id);
        }
        if (value == null) return null;
        try { return new JSONObject(value.toString()); }
        catch (Exception ignored) { return null; }
    }

    private void rememberMetadata(JSONObject track) {
        if (track == null) return;
        String id = trackId(track);
        if (id == null) return;
        try {
            trackMetadata.put(id, new JSONObject(track.toString()));
            while (trackMetadata.size() > METADATA_LIMIT) {
                trackMetadata.remove(trackMetadata.keySet().iterator().next());
            }
        } catch (Exception ignored) { }
    }

    @Override
    public void onCreate() {
        super.onCreate();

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

        setMediaNotificationProvider(
                new DefaultMediaNotificationProvider.Builder(this)
                        .setChannelId(PLAYBACK_CHANNEL_ID)
                        .setChannelName(R.string.rivune_playback_channel)
                        .build()
        );

        DefaultHttpDataSource.Factory httpFactory = new DefaultHttpDataSource.Factory()
                .setUserAgent("RIVUNE-Android/1.0");
        DefaultDataSource.Factory upstreamFactory =
                new DefaultDataSource.Factory(this, httpFactory);
        // Resolve headers for every audio request, not just when the service is created.
        // WebView cookies can arrive or rotate after the MediaSession has connected.
        ResolvingDataSource.Factory audioFactory = new ResolvingDataSource.Factory(
                upstreamFactory,
                dataSpec -> {
                    Map<String, String> headers = new LinkedHashMap<>();
                    headers.put("Referer", "https://rivune.page.gd/");
                    headers.put("Origin", "https://rivune.page.gd");
                    String userAgent = webUserAgent;
                    if (userAgent != null && !userAgent.trim().isEmpty()) {
                        headers.put("User-Agent", userAgent);
                    }
                    String cookie = webCookie;
                    try {
                        String currentCookie = CookieManager.getInstance()
                                .getCookie("https://rivune.page.gd/");
                        if (currentCookie != null && !currentCookie.trim().isEmpty()) {
                            cookie = currentCookie;
                            webCookie = currentCookie;
                        }
                    } catch (RuntimeException ignored) { }
                    if (cookie != null && !cookie.trim().isEmpty()) {
                        headers.put("Cookie", cookie);
                    }
                    return dataSpec.buildUpon().setHttpRequestHeaders(headers).build();
                });
        player = new ExoPlayer.Builder(this)
                .setMediaSourceFactory(new DefaultMediaSourceFactory(audioFactory))                .setHandleAudioBecomingNoisy(true)
                .build();
        player.setAudioAttributes(AudioAttributes.DEFAULT, true);
        shuffleEngine = new NativeShuffleEngine(player);
        player.addListener(serviceListener);
        instance = this;

        PendingIntent sessionActivity = PendingIntent.getActivity(
                this, 0, new Intent(this, MainActivity.class),
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE
        );
        CommandButton nextButton = new CommandButton.Builder(CommandButton.ICON_NEXT)
                .setDisplayName("Next")
                .setSessionCommand(SHUFFLE_NEXT_COMMAND)
                .setSlots(new int[]{CommandButton.SLOT_FORWARD})
                .build();

        mediaSession = new MediaSession.Builder(this, player)
                .setId("rivune-playback")
                .setSessionActivity(sessionActivity)
                // Keep Next available even when a shuffle batch is still loading.
                .setMediaButtonPreferences(Collections.singletonList(nextButton))
                .setCallback(new MediaSession.Callback() {
                    @Override
                    public MediaSession.ConnectionResult onConnect(
                            MediaSession session, MediaSession.ControllerInfo controller) {
                        SessionCommands commands =
                                MediaSession.ConnectionResult.DEFAULT_SESSION_COMMANDS
                                        .buildUpon()
                                        .add(SHUFFLE_NEXT_COMMAND)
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
                        if (SHUFFLE_NEXT_COMMAND.customAction.equals(customCommand.customAction)) {
                            if (shuffleEngine != null && shuffleEngine.isEnabled()) {
                                shuffleEngine.requestNext();
                            } else if (player != null && player.hasNextMediaItem()) {
                                player.seekToNextMediaItem();
                            }
                            saveCheckpoint();
                            return Futures.immediateFuture(
                                    new SessionResult(SessionResult.RESULT_SUCCESS));
                        }
                        return Futures.immediateFuture(
                                new SessionResult(SessionResult.RESULT_ERROR_NOT_SUPPORTED));
                    }
                })
                .build();

        restoreCheckpoint();
    }

    @Override
    public MediaSession onGetSession(MediaSession.ControllerInfo controllerInfo) {
        return mediaSession;
    }

    /** Keep playback alive when the user dismisses only the Activity task. */
    @Override
    public void onTaskRemoved(Intent rootIntent) {
        // MediaSessionService owns its normal foreground/background lifecycle.
        // Explicit Back/Exit still stops the service from MainActivity.
        super.onTaskRemoved(rootIntent);
    }

    private void restoreCheckpoint() {
        SharedPreferences prefs = getSharedPreferences(CHECKPOINT_PREFS, MODE_PRIVATE);
        String raw = prefs.getString(CHECKPOINT_KEY, null);
        if (raw == null || raw.isEmpty()) return;
        try {
            JSONObject state = new JSONObject(raw);
            JSONArray metadata = state.optJSONArray("tracks");
            if (metadata != null) {
                for (int i = 0; i < metadata.length(); i++) {
                    JSONObject track = metadata.optJSONObject(i);
                    rememberMetadata(track);
                }
            }
            JSONArray queue = state.optJSONArray("queue");
            if (queue == null || queue.length() == 0) return;
            java.util.ArrayList<MediaItem> items = new java.util.ArrayList<>();
            int currentIndex = Math.max(0, Math.min(
                    queue.length() - 1, state.optInt("current_index", 0)));
            for (int i = 0; i < queue.length(); i++) {
                JSONObject track = queue.optJSONObject(i);
                if (track == null) continue;
                rememberMetadata(track);
                MediaItem item = buildMediaItem(track);
                if (item != null) items.add(item);
            }
            if (items.isEmpty()) return;
            String restoredTrackId = state.optString("track_id", "");
            for (int i = 0; i < items.size(); i++) {
                if (restoredTrackId.equals(items.get(i).mediaId)) {
                    currentIndex = i;
                    break;
                }
            }
            currentIndex = Math.max(0, Math.min(items.size() - 1, currentIndex));
            analyticsTrackId = restoredTrackId.isEmpty() ? null : restoredTrackId;
            analyticsPlayId = state.optString("analytics_play_id", null);
            analyticsAccumulatedMs = Math.max(0L, state.optLong("analytics_accumulated_ms", 0L));
            analyticsSubmitted = state.optBoolean("analytics_submitted", false);
            if (analyticsPlayId == null || analyticsPlayId.isEmpty()) {
                analyticsPlayId = UUID.randomUUID().toString();
                analyticsAccumulatedMs = 0L;
                analyticsSubmitted = false;
            }
            player.setMediaItems(items, currentIndex,
                    Math.max(0L, state.optLong("position_ms", 0L)));
            player.setVolume((float) Math.max(0d, Math.min(1d,
                    state.optDouble("volume", 1d))));
            JSONObject shuffle = state.optJSONObject("shuffle");
            if (shuffle != null) shuffleEngine.restoreState(shuffle);
            // Restore state silently. Network playback starts only after an explicit
            // Play command from the user or the connected WebView.
            player.pause();
            Log.i(TAG, "Restored checkpoint for track "
                    + (player.getCurrentMediaItem() == null ? "unknown"
                    : player.getCurrentMediaItem().mediaId));
        } catch (Exception error) {
            Log.w(TAG, "Playback checkpoint could not be restored", error);
            prefs.edit().remove(CHECKPOINT_KEY).apply();
        }
    }

    private void saveCheckpoint() {
        if (player == null) return;
        MediaItem current = player.getCurrentMediaItem();
        if (current == null) return;
        try {
            int currentIndex = player.getCurrentMediaItemIndex();
            int start = Math.max(0, currentIndex - 5);
            int end = Math.min(player.getMediaItemCount(), start + CHECKPOINT_QUEUE_LIMIT);
            start = Math.max(0, end - CHECKPOINT_QUEUE_LIMIT);
            JSONArray queue = new JSONArray();
            JSONArray metadata = new JSONArray();
            for (int i = start; i < end; i++) {
                MediaItem item = player.getMediaItemAt(i);
                JSONObject track = trackMetadata.get(item.mediaId);
                if (track == null && shuffleEngine != null) {
                    track = shuffleEngine.getTrackMetadata(item.mediaId);
                }
                if (track == null) track = metadataFromMediaItem(item);
                if (track != null) {
                    queue.put(new JSONObject(track.toString()));
                    metadata.put(new JSONObject(track.toString()));
                }
            }
            if (queue.length() == 0) return;
            JSONObject state = new JSONObject();
            state.put("version", 1);
            state.put("queue", queue);
            state.put("tracks", metadata);
            state.put("current_index", Math.max(0, currentIndex - start));
            state.put("track_id", current.mediaId);
            state.put("position_ms", Math.max(0L, player.getCurrentPosition()));
            state.put("was_playing", player.getPlayWhenReady());
            state.put("analytics_play_id", analyticsPlayId == null ? JSONObject.NULL : analyticsPlayId);
            state.put("analytics_accumulated_ms", analyticsAccumulatedMs);
            state.put("analytics_submitted", analyticsSubmitted);
            state.put("volume", player.getVolume());
            state.put("saved_at", System.currentTimeMillis());
            if (shuffleEngine != null) state.put("shuffle", shuffleEngine.exportState());
            getSharedPreferences(CHECKPOINT_PREFS, MODE_PRIVATE).edit()
                    .putString(CHECKPOINT_KEY, state.toString()).apply();
        } catch (Exception error) {
            Log.w(TAG, "Could not save playback checkpoint", error);
        }
    }

    private JSONObject metadataFromMediaItem(MediaItem item) {
        try {
            JSONObject track = new JSONObject();
            track.put("id", item.mediaId);
            track.put("title", String.valueOf(item.mediaMetadata.title == null
                    ? "RIVUNE track" : item.mediaMetadata.title));
            track.put("artist", String.valueOf(item.mediaMetadata.artist == null
                    ? "" : item.mediaMetadata.artist));
            track.put("album", String.valueOf(item.mediaMetadata.albumTitle == null
                    ? "" : item.mediaMetadata.albumTitle));
            track.put("stream_url", item.localConfiguration == null ? ""
                    : item.localConfiguration.uri.toString());
            if (item.mediaMetadata.artworkUri != null) {
                track.put("artwork_url", item.mediaMetadata.artworkUri.toString());
            }
            return track;
        } catch (Exception ignored) { return null; }
    }

    private MediaItem buildMediaItem(JSONObject track) {
        try {
            String id = trackId(track);
            String stream = trustedUrl(track.optString("stream_url",
                    track.optString("streamUrl", "")));
            if (id == null || stream == null) return null;
            MediaMetadata.Builder metadata = new MediaMetadata.Builder()
                    .setTitle(track.optString("title", "RIVUNE track"))
                    .setArtist(track.optString("artist", ""))
                    .setAlbumTitle(track.optString("album", ""));
            String artwork = trustedUrl(track.optString("artwork_url", ""));
            if (artwork != null) metadata.setArtworkUri(Uri.parse(artwork));
            return new MediaItem.Builder().setMediaId(id).setUri(Uri.parse(stream))
                    .setMimeType(MimeTypes.AUDIO_MPEG)
                    .setMediaMetadata(metadata.build()).build();
        } catch (Exception error) {
            Log.w(TAG, "Invalid track in playback checkpoint", error);
            return null;
        }
    }

    private String trustedUrl(String raw) {
        if (raw == null || raw.trim().isEmpty()) return null;
        try {
            java.net.URI uri = new java.net.URI("https://rivune.page.gd/").resolve(
                    new java.net.URI(raw.trim())).normalize();
            if (!"https".equalsIgnoreCase(uri.getScheme())
                    || !"rivune.page.gd".equalsIgnoreCase(uri.getHost())
                    || uri.getUserInfo() != null
                    || (uri.getPort() != -1 && uri.getPort() != 443)
                    || uri.getPath() == null || !uri.getPath().startsWith("/")) return null;
            return uri.toASCIIString();
        } catch (Exception error) { return null; }
    }

    private String trackId(JSONObject track) {
        if (track == null) return null;
        Object value = track.opt("id");
        if (value == null || value == JSONObject.NULL) return null;
        String id = String.valueOf(value);
        return id.matches("[A-Za-z0-9_-]{1,128}") ? id : null;
    }

    private void scheduleCheckpoint() {
        main.removeCallbacks(checkpointRunnable);
        if (player != null && player.isPlaying()) {
            main.postDelayed(checkpointRunnable, CHECKPOINT_INTERVAL_MS);
        }
    }

    private void scheduleAnalytics() {
        main.removeCallbacks(analyticsRunnable);
        if (player != null && player.isPlaying()) {
            main.postDelayed(analyticsRunnable, ANALYTICS_INTERVAL_MS);
        }
    }

    private void resetAnalyticsBaseline() {
        analyticsLastPosition = -1L;
        analyticsLastElapsed = -1L;
    }

    private void resetAnalyticsSample() {
        analyticsTrackId = null;
        analyticsPlayId = null;
        analyticsAccumulatedMs = 0L;
        analyticsRetryAtElapsed = 0L;
        resetAnalyticsBaseline();
        analyticsSubmitted = false;
    }

    private void sampleNativeAnalytics() {
        // While the WebView is alive, its existing listener owns qualification
        // and event submission. Native reporting takes over only when detached.
        if (webAnalyticsActive) return;
        if (player == null || !player.isPlaying() || player.getCurrentMediaItem() == null) {
            resetAnalyticsBaseline();
            return;
        }
        String id = player.getCurrentMediaItem().mediaId;
        if (id == null || !id.matches("[0-9]{1,18}")) {
            resetAnalyticsSample();
            return;
        }
        long position = player.getCurrentPosition();
        long elapsed = SystemClock.elapsedRealtime();
        if (!id.equals(analyticsTrackId)) {
            resetAnalyticsSample();
            analyticsTrackId = id;
            analyticsPlayId = UUID.randomUUID().toString();
            analyticsLastPosition = position;
            analyticsLastElapsed = elapsed;
            return;
        }
        if (analyticsSubmitted || analyticsRequestInFlight) {
            analyticsLastPosition = position;
            analyticsLastElapsed = elapsed;
            return;
        }
        long positionDelta = position - analyticsLastPosition;
        long elapsedDelta = elapsed - analyticsLastElapsed;
        analyticsLastPosition = position;
        analyticsLastElapsed = elapsed;
        // Count only plausible forward playback. Seeks, buffering gaps and stalls
        // reset the baseline and cannot manufacture qualifying listening time.
        if (positionDelta >= 500L && positionDelta <= 2000L
                && elapsedDelta >= 500L && elapsedDelta <= 2500L
                && positionDelta <= elapsedDelta + 500L) {
            analyticsAccumulatedMs += positionDelta;
        }
        if (analyticsAccumulatedMs >= ANALYTICS_QUALIFY_MS
                && elapsed >= analyticsRetryAtElapsed) {
            submitPlayEvent(id, (int) (analyticsAccumulatedMs / 1000L), analyticsPlayId);
        }
    }

    private void submitPlayEvent(String trackId, int seconds, String playId) {
        if (analyticsRequestInFlight || analyticsSubmitted || playId == null || playId.isEmpty()) return;
        analyticsRequestInFlight = true;
        final String cookie = webCookie;
        analyticsNetwork.execute(() -> {
            boolean success = false;
            HttpURLConnection connection = null;
            try {
                connection = (HttpURLConnection) new java.net.URL(
                        "https://rivune.page.gd/play-event.php").openConnection();
                connection.setRequestMethod("POST");
                connection.setConnectTimeout(8000);
                connection.setReadTimeout(12000);
                connection.setDoOutput(true);
                connection.setRequestProperty("Content-Type",
                        "application/x-www-form-urlencoded; charset=UTF-8");
                connection.setRequestProperty("Accept", "application/json");
                if (cookie != null && !cookie.trim().isEmpty()) {
                    connection.setRequestProperty("Cookie", cookie);
                }
                String body = "track_id=" + URLEncoder.encode(trackId, "UTF-8")
                        + "&played_seconds=" + seconds
                        + "&play_id=" + URLEncoder.encode(playId, "UTF-8");
                byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
                connection.setFixedLengthStreamingMode(bytes.length);
                try (OutputStream output = connection.getOutputStream()) {
                    output.write(bytes);
                }
                int code = connection.getResponseCode();
                success = code >= 200 && code < 300;
                if (!success) Log.w(TAG, "Native analytics endpoint returned HTTP " + code);
            } catch (Exception error) {
                Log.w(TAG, "Native analytics submission failed", error);
            } finally {
                if (connection != null) connection.disconnect();
            }
            final boolean submitted = success;
            main.post(() -> {
                analyticsRequestInFlight = false;
                if (submitted && trackId.equals(analyticsTrackId)
                        && playId.equals(analyticsPlayId)) {
                    analyticsSubmitted = true;
                    analyticsRetryAtElapsed = 0L;
                    saveCheckpoint();
                    Log.i(TAG, "Qualified native play recorded for track " + trackId);
                } else if (!submitted && trackId.equals(analyticsTrackId)
                        && playId.equals(analyticsPlayId)) {
                    analyticsRetryAtElapsed = SystemClock.elapsedRealtime() + 30000L;
                }
            });
        });
    }

    private void stopPlaybackImmediately() {
        main.removeCallbacks(checkpointRunnable);
        main.removeCallbacks(analyticsRunnable);
        if (player != null) {
            if (!checkpointExplicitlyCleared) saveCheckpoint();
            destroying = true;
            player.pause();
            player.stop();
            player.clearMediaItems();
        }
        stopForeground(STOP_FOREGROUND_REMOVE);
    }

    @Override
    public void onDestroy() {
        main.removeCallbacks(checkpointRunnable);
        main.removeCallbacks(analyticsRunnable);
        // Save while the shuffle engine still owns its cursor and pending metadata.
        stopPlaybackImmediately();
        if (shuffleEngine != null) {
            shuffleEngine.release();
            shuffleEngine = null;
        }
        if (instance == this) instance = null;
        if (mediaSession != null) {
            mediaSession.release();
            mediaSession = null;
        }
        if (player != null) {
            player.removeListener(serviceListener);
            player.release();
            player = null;
        }
        analyticsNetwork.shutdown();
        super.onDestroy();
    }
}
