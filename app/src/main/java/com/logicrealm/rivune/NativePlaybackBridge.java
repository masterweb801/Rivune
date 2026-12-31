package com.logicrealm.rivune;

import android.app.Activity;
import android.content.ComponentName;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.widget.Toast;
import android.webkit.CookieManager;
import android.webkit.JavascriptInterface;
import android.webkit.WebView;

import androidx.media3.common.C;
import androidx.media3.common.MediaItem;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.Player;
import androidx.media3.session.MediaController;
import androidx.media3.session.SessionCommand;
import androidx.media3.session.SessionToken;

import com.google.common.util.concurrent.ListenableFuture;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executor;

/**
 * Bridge between the RIVUNE web player (WebView) and the native Media3 service.
 *
 * Contract "rivune.playback" versions 1 and 2 are both accepted, so the app
 * and the website can be released independently. Version 2 adds the handshake,
 * delta track sync, queue "reason" semantics, repeat mode and native shuffle
 * ownership. Native state is authoritative: the web UI only mirrors it.
 *
 * Everything except {@link #postMessage} runs on the main thread.
 */
final class NativePlaybackBridge {
    private static final String TAG = "RivunePlayback";
    /** The app's own download link. The app shares this itself; the page never chooses it. */
    static final String APP_DOWNLOAD_URL = "https://github.com/masterweb801/Rivune/releases/latest";
    private static final String PLAYBACK_PREFS = "rivune_playback_resume";
    private static final String PREF_LAST_TRACK = "last_track_json";
    private static final String PREF_LAST_POSITION = "last_position_ms";
    private static final String CONTRACT = "rivune.playback";
    private static final int MIN_VERSION = 1;
    private static final int MAX_VERSION = 2;

    private static final int MAX_MESSAGE_CHARS = 2 * 1024 * 1024;
    private static final int MAX_PENDING_MESSAGES = 100;
    private static final int LIBRARY_LIMIT = 6000;
    private static final int TRACK_WINDOW_BEFORE = 10;
    private static final int TRACK_WINDOW_AFTER = 120;
    private static final long PROGRESS_INTERVAL_MS = 750L;
    private static final long PUBLISH_DEBOUNCE_MS = 60L;
    /** Progress ticks save the resume point at most this often; pause/change/destroy save at once. */
    private static final long CHECKPOINT_INTERVAL_MS = 5_000L;
    private static final int MAX_AUTO_SKIPS = 3;
    private static final long BUFFERING_WATCHDOG_MS = 25_000L;

    private final Activity activity;
    private final WebView webView;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final Executor mainExecutor = command -> mainHandler.post(command);
    /** Track metadata supplied by the page; bounded, oldest entries evicted first. */
    private final Map<String, JSONObject> library = new LinkedHashMap<>();
    /** Track IDs whose metadata was already delivered to the current page. */
    private final Set<String> sentTrackIds = new HashSet<>();
    private final List<String> pendingMessages = new ArrayList<>();

    private MediaController controller;
    private ListenableFuture<MediaController> controllerFuture;

    // Written on the main thread, read by postMessage on the WebView thread.
    private volatile boolean trustedPage;
    private volatile boolean released;

    private boolean pageReady;
    private boolean nativeModeEnabled;
    private int negotiatedVersion = MIN_VERSION;
    private int nativeRepeatMode = Player.REPEAT_MODE_ALL;
    /** Null until this bridge has asked for a change; then the service status decides. */
    private Boolean shuffleIntent;
    /** Leaving Shuffle: the service keeps walking the library in order. Not reported as shuffle. */
    private boolean sequentialSession;
    private int consecutiveErrors;
    /** Track that already got one same-track retry after a load error. */
    private String retriedTrackId;
    /**
     * True while a shared song is only preloaded and the listener has not pressed Play.
     * Load errors stay quiet and never start playback in this state.
     */
    private boolean cueOnly;
    private boolean publishScheduled;
    private boolean fullStatePending;
    private String lastSeekDiagnosticTrackId;

    private final Player.Listener playerListener = new Player.Listener() {
        @Override
        public void onEvents(Player player, Player.Events events) {
            if (events.contains(Player.EVENT_PLAYBACK_STATE_CHANGED)) {
                mainHandler.removeCallbacks(bufferingWatchdog);
                if (player.getPlaybackState() == Player.STATE_BUFFERING && player.getPlayWhenReady()) {
                    mainHandler.postDelayed(bufferingWatchdog, BUFFERING_WATCHDOG_MS);
                }
            }
            boolean structural = events.containsAny(
                    Player.EVENT_TIMELINE_CHANGED,
                    Player.EVENT_MEDIA_ITEM_TRANSITION,
                    Player.EVENT_REPEAT_MODE_CHANGED,
                    Player.EVENT_SHUFFLE_MODE_ENABLED_CHANGED);
            persistPlaybackCheckpoint();
            publishState(structural);
            scheduleProgressUpdate();
            diagnoseSeekbar(player);
        }

        @Override
        public void onIsPlayingChanged(boolean isPlaying) {
            if (isPlaying) {
                consecutiveErrors = 0;
                retriedTrackId = null;
            }
        }

        @Override
        public void onPlayerError(PlaybackException error) {
            if (cueOnly) {
                // A shared song was only preloaded. Nothing has asked for playback, so do not
                // retry, skip or show an error; Play will load it again when tapped.
                Log.w(TAG, "Preload of a shared song failed: " + error.getErrorCodeName());
                return;
            }
            StringBuilder details = new StringBuilder()
                    .append(error.getErrorCodeName())
                    .append(" (")
                    .append(error.errorCode)
                    .append(")");
            if (error.getMessage() != null) {
                details.append(": ").append(error.getMessage());
            }
            Throwable cause = error.getCause();
            if (cause != null) {
                details.append(" | Cause: ").append(cause.getClass().getSimpleName());
                if (cause.getMessage() != null) {
                    details.append(": ").append(cause.getMessage());
                }
            }
            String message = details.toString();
            Log.e(TAG, message, error);
            // The site answers 503 while maintenance mode is on; say that plainly.
            final String shownMessage = message.contains("Response code: 503")
                    ? "RIVUNE is under maintenance. Please try again later."
                    : message;

            activity.runOnUiThread(() -> Toast.makeText(
                    activity, "RIVUNE playback error: " + shownMessage,
                    Toast.LENGTH_LONG
            ).show());
            handleLoadFailure(error.getErrorCodeName(), message, currentTrackId());
        }
    };

    /**
     * A track failed to start (error, or buffering never finished). Retry the
     * same track once with a fresh cookie, then move on so one broken or slow
     * track cannot stall the queue. The counter stops a network outage from
     * skipping through everything.
     */
    private void handleLoadFailure(String code, String message, String trackId) {
        if (released || controller == null) return;

        if (trackId != null && !trackId.equals(retriedTrackId)) {
            retriedTrackId = trackId;
            PlaybackService.setWebRequestContext(
                    webView.getSettings().getUserAgentString(),
                    CookieManager.getInstance().getCookie(TrackMedia.BASE_URL));
            publishError(code, message, trackId, true);
            mainHandler.postDelayed(() -> {
                if (released || controller == null) return;
                if (controller.getPlaybackState() == Player.STATE_IDLE) {
                    controller.prepare();
                    controller.play();
                }
            }, 1500L);
            return;
        }

        boolean willSkip = ++consecutiveErrors <= MAX_AUTO_SKIPS && controller.hasNextMediaItem();
        publishError(code, message, trackId, willSkip);
        if (willSkip) {
            mainHandler.postDelayed(() -> {
                if (released || controller == null) return;
                if (controller.getPlaybackState() == Player.STATE_IDLE
                        && controller.hasNextMediaItem()) {
                    controller.seekToNextMediaItem();
                    controller.prepare();
                    controller.play();
                }
            }, 1200L);
        }
    }

    /** Buffering that never completes must not leave the UI stuck on its spinner. */
    private final Runnable bufferingWatchdog = new Runnable() {
        @Override
        public void run() {
            if (released || controller == null) return;
            if (controller.getPlaybackState() != Player.STATE_BUFFERING) return;
            controller.stop(); // back to IDLE; the queue is kept
            handleLoadFailure("LOAD_TIMEOUT",
                    "The track did not start loading in time", currentTrackId());
        }
    };

    private long lastCheckpointAt;
    private Boolean lowEndDevice;

    private final Runnable progressRunnable = new Runnable() {
        @Override
        public void run() {
            if (released || controller == null || !nativeModeEnabled) return;
            publishState(false);
            if (controller.isPlaying()) {
                long now = android.os.SystemClock.elapsedRealtime();
                if (now - lastCheckpointAt >= CHECKPOINT_INTERVAL_MS) {
                    lastCheckpointAt = now;
                    persistPlaybackCheckpoint();
                }
                mainHandler.postDelayed(this, PROGRESS_INTERVAL_MS);
            }
        }
    };

    private final Runnable publishRunnable = () -> {
        publishScheduled = false;
        boolean full = fullStatePending;
        fullStatePending = false;
        dispatchState(full);
    };

    /** App-level services the bridge needs from the Activity (refresh support). */
    interface Host {
        /** The page asked for a reload that keeps the current UI on screen meanwhile. */
        void onSoftReloadRequested();

        /** The page finished its first load after a (re)load and shows its settled UI. */
        void onPageSettled();

        boolean isOnline();

        /** The page asked to log in with a provider; sign-in runs in the system browser. */
        void onExternalAuthRequested(String provider);

        /** The page asked to share a link through Android's own share sheet. kind: song, playlist or app. */
        void onShareRequested(String title, String text, String url, String kind);

        /** The page asked for the native Google account sheet. */
        void onNativeGoogleSignInRequested();

        /** The page signed out; forget the native Google account too. */
        void onNativeGoogleSignOutRequested();

        /** The search bar opened or closed: keep the WebView at full height under the keyboard. */
        void onSearchKeyboardPinned(boolean pinned);
    }

    private Host host;

    NativePlaybackBridge(Activity activity, WebView webView) {
        this.activity = activity;
        this.webView = webView;
    }

    void setHost(Host host) {
        this.host = host;
    }

    // ---- Entry point from JavaScript -----------------------------------------

    /**
     * True on weak phones (about 3 GB RAM or less, or flagged low-RAM by Android). The page uses it to switch
     * off GPU-heavy effects (backdrop blur, shadows, endless animations) before it first paints.
     */
    @JavascriptInterface
    public boolean isLowEndDevice() {
        if (lowEndDevice == null) {
            boolean low = false;
            try {
                android.app.ActivityManager am = (android.app.ActivityManager)
                        activity.getSystemService(Activity.ACTIVITY_SERVICE);
                if (am != null) {
                    android.app.ActivityManager.MemoryInfo info = new android.app.ActivityManager.MemoryInfo();
                    am.getMemoryInfo(info);
                    // totalMem reads about 10% under the box size: a 3 GB phone shows ~2.7 GB,
                    // a 4 GB phone ~3.6 GB. So 3.0 GB flags 2-3 GB phones and leaves 4 GB+ on full effects.
                    low = am.isLowRamDevice() || info.totalMem <= 3_000_000_000L;
                }
            } catch (RuntimeException ignored) {
                // Unknown: keep the full look.
            }
            lowEndDevice = low;
        }
        return lowEndDevice;
    }

    @JavascriptInterface
    public void postMessage(String message) {
        // Runs on a WebView-internal thread. Cheap checks only; the real work is
        // posted to the main thread. Messages from a non-trusted page are dropped.
        if (message == null || message.length() > MAX_MESSAGE_CHARS
                || released || !trustedPage) {
            return;
        }
        mainHandler.post(() -> receiveMessage(message));
    }

    // ---- Page lifecycle --------------------------------------------------------

    void onPageStarted(String url) {
        pageReady = false;
        trustedPage = TrackMedia.isTrustedPage(url);
        // A full navigation creates a fresh JavaScript context: handshake again,
        // forget what the old page knew, and drop its undelivered messages.
        nativeModeEnabled = false;
        negotiatedVersion = MIN_VERSION;
        pendingMessages.clear();
        sentTrackIds.clear();
    }

    void onPageFinished(String url) {
        if (released) return;
        trustedPage = TrackMedia.isTrustedPage(url);
        if (!trustedPage) return;
        pageReady = true;
        PlaybackService.setWebRequestContext(
                webView.getSettings().getUserAgentString(),
                CookieManager.getInstance().getCookie(TrackMedia.BASE_URL));
        connectToPlaybackService();
        activateNativeModeIfReady();
    }

    /** The WebView may have been frozen in the background; resync the page. */
    void onResume() {
        if (nativeModeEnabled) publishState(true);
    }

    void release() {
        persistPlaybackCheckpoint();
        released = true;
        trustedPage = false;
        pageReady = false;
        nativeModeEnabled = false;
        mainHandler.removeCallbacksAndMessages(null);
        if (controller != null) {
            controller.removeListener(playerListener);
            controller.release();
            controller = null;
        }
        if (controllerFuture != null) {
            MediaController.releaseFuture(controllerFuture);
            controllerFuture = null;
        }
        pendingMessages.clear();
        sentTrackIds.clear();
        library.clear();
    }

    // ---- Service connection and handshake -------------------------------------------

    private void connectToPlaybackService() {
        if (controller != null || controllerFuture != null || released) return;

        SessionToken token = new SessionToken(
                activity,
                new ComponentName(activity, PlaybackService.class)
        );
        final ListenableFuture<MediaController> future =
                new MediaController.Builder(activity, token)
                        .setListener(new MediaController.Listener() {
                            @Override
                            public void onDisconnected(MediaController disconnected) {
                                mainHandler.post(() -> handleServiceDisconnected(disconnected));
                            }
                        })
                        .buildAsync();
        controllerFuture = future;
        future.addListener(() -> {
            if (released) {
                MediaController.releaseFuture(future);
                return;
            }
            try {
                controller = future.get();
                controllerFuture = null;
                controller.addListener(playerListener);
                restorePlaybackCheckpointIfNeeded();
                activateNativeModeIfReady();
            } catch (Exception error) {
                controllerFuture = null;
                publishError("SERVICE_UNAVAILABLE",
                        "Could not connect to the native playback service", null, false);
            }
        }, mainExecutor);
    }

    /**
     * The playback service went away (crash, memory pressure, restart). Without
     * this the controller stays non-null but dead and every button is ignored.
     * Drop it, reconnect, and handshake again; the page re-describes its queue.
     */
    private void handleServiceDisconnected(MediaController disconnected) {
        if (released || controller != disconnected) return;
        Log.w(TAG, "Playback service disconnected; reconnecting");
        mainHandler.removeCallbacks(bufferingWatchdog);
        mainHandler.removeCallbacks(progressRunnable);
        try {
            controller.removeListener(playerListener);
            controller.release();
        } catch (RuntimeException ignored) {
            // Already gone.
        }
        controller = null;
        nativeModeEnabled = false;
        if (pageReady) {
            connectToPlaybackService();
        }
    }

    private void activateNativeModeIfReady() {
        if (!pageReady || controller == null || nativeModeEnabled || released) return;

        JSONObject info = new JSONObject();
        try {
            info.put("version", MAX_VERSION);
            info.put("minVersion", MIN_VERSION);
            JSONArray capabilities = new JSONArray();
            capabilities.put("trackSync");
            capabilities.put("queueDiff");
            capabilities.put("repeatMode");
            capabilities.put("nativeShuffle");
            capabilities.put("bufferedPosition");
            capabilities.put("appRefresh");
            capabilities.put("softReload");
            capabilities.put("externalAuth");
            capabilities.put("sleepTimer");
            capabilities.put("nativeShare");
            capabilities.put("cueTrack");
            if (NativeGoogleAuth.isAvailable(activity)) capabilities.put("googleSignIn");
            capabilities.put("searchKeyboard");
            capabilities.put("jumpTo");
            capabilities.put("sequentialShuffle");
            info.put("capabilities", capabilities);
        } catch (JSONException ignored) {
            // Constant keys; cannot fail.
        }

        evaluate("window.RivunePlayback && window.RivunePlayback.setNativeMode(true, "
                + safeJson(info) + ")", value -> {
            if (released) return;
            nativeModeEnabled = "true".equals(value);
            if (!nativeModeEnabled) {
                // The deployed page may not include the bridge contract yet.
                // Leave its existing HTML audio player untouched.
                pendingMessages.clear();
                return;
            }
            // The page's webReady/library messages are sent synchronously while
            // setNativeMode runs, i.e. before this callback: replay them in order.
            List<String> messages = new ArrayList<>(pendingMessages);
            pendingMessages.clear();
            for (String message : messages) receiveMessage(message);
            applyDefaultRepeatMode();
            publishState(true);
        });
    }

    /** First launch: the web UI defaults to "loop all". Keep an existing mode otherwise. */
    private void applyDefaultRepeatMode() {
        if (controller == null || isShuffleActive()) return;
        if (controller.getRepeatMode() == Player.REPEAT_MODE_OFF) {
            nativeRepeatMode = Player.REPEAT_MODE_ALL;
            controller.setRepeatMode(nativeRepeatMode);
        } else {
            nativeRepeatMode = controller.getRepeatMode();
        }
    }

    // ---- Inbound messages (web -> native) --------------------------------------------

    private void receiveMessage(String rawMessage) {
        if (released) return;
        if (controller != null && !controller.isConnected()) {
            handleServiceDisconnected(controller);
        }
        if (controller == null || !nativeModeEnabled) {
            if (pendingMessages.size() < MAX_PENDING_MESSAGES) pendingMessages.add(rawMessage);
            return;
        }

        try {
            JSONObject envelope = new JSONObject(rawMessage);
            int version = envelope.optInt("version", -1);
            if (!CONTRACT.equals(envelope.optString("contract"))
                    || version < MIN_VERSION || version > MAX_VERSION) {
                return;
            }

            String type = envelope.optString("type", "");
            JSONObject payload = envelope.optJSONObject("payload");
            if (payload == null) payload = new JSONObject();

            switch (type) {
                case "webReady":
                    negotiatedVersion = version;
                    readTracks(payload);
                    // After a page reload the native queue wins; only an empty
                    // native queue adopts what the page already had.
                    if (controller.getMediaItemCount() == 0) {
                        List<MediaItem> items = buildQueue(payload.optJSONArray("queueTrackIds"));
                        if (!items.isEmpty()) {
                            controller.setMediaItems(items,
                                    clampIndex(payload.optInt("currentIndex", 0), items.size()),
                                    0L);
                            controller.prepare();
                        }
                    }
                    publishState(true);
                    break;
                case "libraryChanged":
                    readTracks(payload);
                    break;
                case "queueChanged":
                    handleQueueChanged(payload);
                    break;
                case "appRefresh":
                    handleAppRefresh();
                    break;
                case "softReload":
                    if (host != null) host.onSoftReloadRequested();
                    break;
                case "openAuth": {
                    String provider = payload.optString("provider", "");
                    if (("google".equals(provider) || "facebook".equals(provider)) && host != null) {
                        host.onExternalAuthRequested(provider);
                    }
                    break;
                }
                case "googleSignIn":
                    if (host != null) host.onNativeGoogleSignInRequested();
                    break;
                case "searchKeyboard":
                    if (host != null) host.onSearchKeyboardPinned(payload.optBoolean("active", false));
                    break;
                case "googleSignOut":
                    if (host != null) host.onNativeGoogleSignOutRequested();
                    break;
                case "share": {
                    String kind = payload.optString("kind", "");
                    String url = payload.optString("url", "");
                    boolean appShare = "app".equals(kind);
                    if (appShare) url = APP_DOWNLOAD_URL;
                    if (host != null && (appShare || TrackMedia.isTrustedPage(url))) {
                        host.onShareRequested(
                                truncate(payload.optString("title", ""), 120),
                                truncate(payload.optString("text", ""), 300),
                                url,
                                kind);
                    }
                    break;
                }
                case "pageSettled":
                    if (host != null) host.onPageSettled();
                    break;
                case "playTrack":
                    playTrack(payload);
                    break;
                case "cueTrack":
                    cueTrack(payload);
                    break;
                case "jumpTo": {
                    // A song already in the native queue: move there instead of rebuilding the
                    // queue (which would restart shuffle). Falls back to playTrack otherwise.
                    String jumpId = payload.optString("trackId", "");
                    int found = -1;
                    for (int i = 0; i < controller.getMediaItemCount() && !jumpId.isEmpty(); i++) {
                        if (jumpId.equals(controller.getMediaItemAt(i).mediaId)) { found = i; break; }
                    }
                    if (found >= 0) {
                        cueOnly = false;
                        if (controller.getPlaybackState() == Player.STATE_IDLE) controller.prepare();
                        controller.seekTo(found, 0L);
                        controller.play();
                    } else {
                        JSONObject fallback = payload.optJSONObject("fallback");
                        if (fallback != null) playTrack(fallback);
                    }
                    break;
                }
                case "play":
                    cueOnly = false;
                    if (controller.getPlaybackState() == Player.STATE_IDLE
                            && controller.getMediaItemCount() > 0) {
                        controller.prepare(); // e.g. resuming after a playback error
                    }
                    controller.play();
                    break;
                case "pause":
                    controller.pause();
                    break;
                case "next":
                    controller.seekToNextMediaItem();
                    break;
                case "previous":
                    if (controller.hasPreviousMediaItem()) {
                        controller.seekToPreviousMediaItem();
                    } else {
                        controller.seekTo(0L);
                    }
                    break;
                case "seek":
                    controller.seekTo(Math.max(0L, payload.optLong("positionMs", 0L)));
                    break;
                case "setVolume":
                    controller.setVolume(clamp01((float) payload.optDouble("volume", 1.0)));
                    publishState(false);
                    break;
                case "repeatModeChanged":
                    applyRepeatMode(payload.optString("mode", "loop-all"));
                    publishState(true);
                    break;
                case "sleepTimer": {
                    Bundle args = new Bundle();
                    String mode = payload.optString("mode", "off");
                    args.putString(SleepTimer.ARG_MODE,
                            "duration".equals(mode) || "end".equals(mode) ? mode : "off");
                    args.putLong(SleepTimer.ARG_DURATION_MS,
                            Math.max(0L, payload.optLong("durationMs", 0L)));
                    controller.sendCustomCommand(
                            new SessionCommand(SleepTimer.CMD_SET, Bundle.EMPTY), args);
                    // The command runs in the service; give it a moment, then report the result.
                    mainHandler.postDelayed(() -> publishState(false), 150L);
                    break;
                }
                case "shuffleChanged":
                    // Never use Media3's built-in shuffle order: the website's
                    // cursor shuffle is the only shuffle. Leaving shuffle stops it.
                    controller.setShuffleModeEnabled(false);
                    if (!payload.optBoolean("enabled", false)) {
                        if (payload.has("continueFrom") && !payload.isNull("continueFrom")) {
                            continueInOrder(payload.optString("continueFrom", ""), payload.optString("sort", ""));
                        } else {
                            stopShuffleSession();
                        }
                    }
                    publishState(true);
                    break;
                default:
                    // Forward compatible: ignore message types this version does not know.
                    break;
            }
        } catch (JSONException | IllegalArgumentException error) {
            publishError("INVALID_MESSAGE", "RIVUNE sent an invalid playback message", null, true);
        }
    }

    private static String truncate(String value, int max) {
        if (value == null) return "";
        return value.length() > max ? value.substring(0, max) : value;
    }

    private void handleQueueChanged(JSONObject payload) {
        readTracks(payload);
        // v1 pages send no reason; treat them as an explicit user change.
        String reason = payload.optString("reason", "user");
        JSONArray ids = payload.optJSONArray("queueTrackIds");
        JSONObject session = payload.optJSONObject("shuffleSession");
        boolean wantsShuffle = session != null && session.optBoolean("enabled", false);

        if (payload.has("volume")) {
            controller.setVolume(clamp01((float) payload.optDouble("volume", controller.getVolume())));
        }

        if ("reconnect".equals(reason)) {
            // A fresh/reloaded page describes ITS state, not ours. Never let it
            // replace a queue the service already owns.
            if (controller.getMediaItemCount() == 0 && ids != null) {
                List<MediaItem> items = buildQueue(ids);
                if (!items.isEmpty()) {
                    controller.setMediaItems(items,
                            clampIndex(payload.optInt("currentIndex", 0), items.size()), 0L);
                    controller.prepare();
                }
            }
        } else if (isShuffleActive()) {
            // The service owns the shuffle queue and cursor. Ignore web snapshots.
            Log.d(TAG, "Ignoring queueChanged(" + reason + ") while native shuffle is active");
        } else if (wantsShuffle) {
            // Entering shuffle from the current track: the queue becomes just that
            // track (uninterrupted) and the service fetches everything after it.
            MediaItem current = controller.getCurrentMediaItem();
            List<MediaItem> seed = new ArrayList<>();
            if (current != null) {
                seed.add(current);
            } else {
                List<MediaItem> items = buildQueue(ids);
                if (!items.isEmpty()) seed.add(items.get(0));
            }
            if (!seed.isEmpty()) {
                syncQueue(seed, 0);
                applyRepeatMode("shuffle");
                startShuffleSession(session, seed.get(0).mediaId);
            }
        } else {
            if ("user".equals(reason) && payload.has("repeatMode")) {
                applyRepeatMode(payload.optString("repeatMode", "loop-all"));
            }
            List<MediaItem> desired = buildQueue(ids);
            if (!desired.isEmpty()) {
                if ("library".equals(reason)) {
                    appendMissing(desired); // library growth never removes or reorders
                } else {
                    syncQueue(desired, payload.optInt("currentIndex", 0));
                }
            }
        }
        publishState(true);
    }

    /**
     * Loads a shared song without starting it: the stream is prepared so Play starts quickly,
     * and playback stays paused until the listener presses Play.
     */
    private void cueTrack(JSONObject payload) {
        JSONObject track = payload.optJSONObject("track");
        String trackId = TrackMedia.id(track);
        if (trackId == null) return;
        MediaItem item = toMediaItem(track);
        if (item == null) return;
        remember(trackId, track);
        stopShuffleSession();
        controller.setShuffleModeEnabled(false);
        cueOnly = true;
        controller.setMediaItem(item, 0L);
        controller.prepare();
        controller.pause();
        consecutiveErrors = 0;
        publishState(true);
    }

    private void playTrack(JSONObject payload) {
        JSONObject selectedTrack = payload.optJSONObject("track");
        String selectedId = TrackMedia.id(selectedTrack);
        if (selectedId == null) return;
        remember(selectedId, selectedTrack);
        cueOnly = false;
        readTracks(payload);

        MediaItem selectedItem = toMediaItem(selectedTrack);
        if (selectedItem == null) {
            publishError("INVALID_STREAM_URL",
                    "Android could not create a playable audio URL for this track",
                    selectedId, false);
            return;
        }

        JSONObject session = payload.optJSONObject("shuffleSession");
        boolean shuffle = session != null && session.optBoolean("enabled", false);

        List<MediaItem> items = buildQueue(payload.optJSONArray("queueTrackIds"));
        int index = payload.optInt("currentIndex", 0);
        if (items.isEmpty()) {
            items.add(selectedItem);
            index = 0;
        } else {
            int selectedIndex = indexOfId(items, selectedId);
            if (selectedIndex < 0) {
                items.add(selectedItem);
                selectedIndex = items.size() - 1;
            }
            if (index < 0 || index >= items.size()
                    || !selectedId.equals(items.get(index).mediaId)) {
                index = selectedIndex;
            }
        }

        if (payload.has("repeatMode") && !shuffle) {
            applyRepeatMode(payload.optString("repeatMode", "loop-all"));
        }
        controller.setShuffleModeEnabled(false);
        controller.setMediaItems(items, index, 0L);
        consecutiveErrors = 0;
        if (shuffle) {
            applyRepeatMode("shuffle");
        } else {
            stopShuffleSession();
            controller.setRepeatMode(nativeRepeatMode);
        }
        controller.prepare();
        controller.play();
        // Ordered after setMediaItems on the same controller, so the service sees
        // the new queue before it starts fetching.
        if (shuffle) startShuffleSession(session, selectedId);
        publishState(true);
    }

    // ---- Repeat and shuffle ----------------------------------------------------------

    private void applyRepeatMode(String mode) {
        if ("shuffle".equals(mode)) {
            controller.setRepeatMode(Player.REPEAT_MODE_OFF);
            return;
        }
        if (sequentialSession) {
            // The service keeps walking the library in order; only the single-song repeat changes.
            nativeRepeatMode = "loop-one".equals(mode) ? Player.REPEAT_MODE_ONE : Player.REPEAT_MODE_OFF;
            controller.setRepeatMode(nativeRepeatMode);
            return;
        }
        nativeRepeatMode = "loop-one".equals(mode)
                ? Player.REPEAT_MODE_ONE : Player.REPEAT_MODE_ALL;
        controller.setShuffleModeEnabled(false);
        stopShuffleSession();
        controller.setRepeatMode(nativeRepeatMode);
    }

    private boolean isShuffleActive() {
        if (shuffleIntent != null) return shuffleIntent;
        return ShuffleCoordinator.status().enabled;
    }

    private void startShuffleSession(JSONObject session, String fallbackId) {
        long fallback = 0L;
        try {
            fallback = Long.parseLong(fallbackId);
        } catch (NumberFormatException ignored) {
            // Non-numeric IDs cannot be used with the cursor API.
        }
        long startId = session == null ? fallback : session.optLong("start_id", fallback);
        if (startId <= 0L) startId = fallback;
        if (startId <= 0L) {
            publishError("SHUFFLE_UNAVAILABLE", "Shuffle needs a numeric track id", fallbackId, false);
            return;
        }
        long cursor = session == null ? startId : session.optLong("cursor", startId);
        boolean wrapped = session != null && session.optBoolean("wrapped", false);

        Bundle args = new Bundle();
        args.putLong(ShuffleCoordinator.ARG_START_ID, startId);
        args.putLong(ShuffleCoordinator.ARG_CURSOR, cursor > 0L ? cursor : startId);
        args.putBoolean(ShuffleCoordinator.ARG_WRAPPED, wrapped);
        args.putBoolean(ShuffleCoordinator.ARG_SEQUENTIAL, false);
        args.putString(ShuffleCoordinator.ARG_SORT, "");
        controller.sendCustomCommand(
                new SessionCommand(ShuffleCoordinator.CMD_START, Bundle.EMPTY), args);
        shuffleIntent = Boolean.TRUE;
        sequentialSession = false;
    }

    /** Shuffle switched off: keep playing from the current song in library order. */
    private void continueInOrder(String fromId, String sort) {
        long from = 0L;
        try {
            from = Long.parseLong(fromId);
        } catch (NumberFormatException ignored) {
            // Not a library id: nothing to continue from.
        }
        if (controller == null || from <= 0L) {
            stopShuffleSession();
            return;
        }
        Bundle args = new Bundle();
        boolean sorted = "popular".equals(sort) || "alphabetical".equals(sort) || "newest".equals(sort);
        args.putLong(ShuffleCoordinator.ARG_START_ID, from);
        // Sorted order: -1 asks the server to find the song's place in that order.
        args.putLong(ShuffleCoordinator.ARG_CURSOR, sorted ? -1L : from);
        args.putBoolean(ShuffleCoordinator.ARG_WRAPPED, false);
        args.putBoolean(ShuffleCoordinator.ARG_SEQUENTIAL, true);
        args.putString(ShuffleCoordinator.ARG_SORT, sorted ? sort : "");
        controller.sendCustomCommand(
                new SessionCommand(ShuffleCoordinator.CMD_START, Bundle.EMPTY), args);
        shuffleIntent = Boolean.TRUE;
        sequentialSession = true;
    }

    private void stopShuffleSession() {
        if (controller == null || !isShuffleActive()) return;
        controller.sendCustomCommand(
                new SessionCommand(ShuffleCoordinator.CMD_STOP, Bundle.EMPTY), Bundle.EMPTY);
        shuffleIntent = Boolean.FALSE;
        sequentialSession = false;
    }

    // ---- Queue handling ---------------------------------------------------------------

    /**
     * Makes the player's queue equal to {@code desired} without re-preparing the
     * item that is playing: items around it are removed/added instead of
     * replacing the whole playlist, so audio does not glitch.
     */
    private void syncQueue(List<MediaItem> desired, int fallbackIndex) {
        List<String> have = queueIds();
        List<String> want = new ArrayList<>();
        for (MediaItem item : desired) want.add(item.mediaId);
        if (have.equals(want)) return;

        int count = controller.getMediaItemCount();
        int currentIndex = controller.getCurrentMediaItemIndex();
        MediaItem current = controller.getCurrentMediaItem();
        int keep = current == null ? -1 : want.indexOf(current.mediaId);

        if (keep >= 0 && currentIndex >= 0 && currentIndex < count) {
            if (currentIndex + 1 < count) controller.removeMediaItems(currentIndex + 1, count);
            if (currentIndex > 0) controller.removeMediaItems(0, currentIndex);
            if (keep > 0) controller.addMediaItems(0, new ArrayList<>(desired.subList(0, keep)));
            if (keep + 1 < desired.size()) {
                controller.addMediaItems(new ArrayList<>(desired.subList(keep + 1, desired.size())));
            }
        } else {
            controller.setMediaItems(desired, clampIndex(fallbackIndex, desired.size()), C.TIME_UNSET);
            if (controller.getPlaybackState() == Player.STATE_IDLE) controller.prepare();
        }
    }

    private void appendMissing(List<MediaItem> desired) {
        Set<String> present = new HashSet<>(queueIds());
        List<MediaItem> additions = new ArrayList<>();
        for (MediaItem item : desired) {
            if (present.add(item.mediaId)) additions.add(item);
        }
        if (!additions.isEmpty()) controller.addMediaItems(additions);
    }

    private List<String> queueIds() {
        List<String> ids = new ArrayList<>();
        for (int i = 0; i < controller.getMediaItemCount(); i++) {
            ids.add(controller.getMediaItemAt(i).mediaId);
        }
        return ids;
    }

    private List<MediaItem> buildQueue(JSONArray queueIds) {
        List<MediaItem> items = new ArrayList<>();
        if (queueIds == null) return items;

        Map<String, MediaItem> inPlayer = new HashMap<>();
        for (int i = 0; i < controller.getMediaItemCount(); i++) {
            MediaItem item = controller.getMediaItemAt(i);
            inPlayer.put(item.mediaId, item);
        }
        for (int i = 0; i < queueIds.length(); i++) {
            String id = queueIds.optString(i, "");
            if (id.isEmpty()) continue;
            MediaItem item = toMediaItem(library.get(id));
            if (item == null) item = inPlayer.get(id);
            if (item != null) items.add(item);
        }
        return items;
    }

    private MediaItem toMediaItem(JSONObject track) {
        if (track == null) return null;
        try {
            MediaItem item = TrackMedia.toMediaItem(track, webView.getUrl());
            if (item == null) {
                Log.e(TAG, "Rejected track " + TrackMedia.id(track) + " (invalid id or stream URL)");
            }
            return item;
        } catch (RuntimeException error) {
            Log.e(TAG, "Could not build Media3 media item", error);
            return null;
        }
    }

    private void readTracks(JSONObject payload) {
        JSONArray tracks = payload.optJSONArray("tracks");
        if (tracks == null) return;
        for (int i = 0; i < tracks.length(); i++) {
            JSONObject track = tracks.optJSONObject(i);
            String id = TrackMedia.id(track);
            if (id != null) remember(id, track);
        }
    }

    private void remember(String id, JSONObject track) {
        library.remove(id);
        library.put(id, track);
        Iterator<String> oldest = library.keySet().iterator();
        while (library.size() > LIBRARY_LIMIT && oldest.hasNext()) {
            oldest.next();
            oldest.remove();
        }
    }

    private int indexOfId(List<MediaItem> items, String id) {
        for (int i = 0; i < items.size(); i++) {
            if (id.equals(items.get(i).mediaId)) return i;
        }
        return -1;
    }

    private static int clampIndex(int index, int size) {
        return Math.max(0, Math.min(Math.max(0, size - 1), index));
    }

    private static float clamp01(float value) {
        if (Float.isNaN(value)) return 1f;
        return Math.max(0f, Math.min(1f, value));
    }

    /**
     * Keep a compact local checkpoint of the native player. This is Android-only:
     * it survives Activity/WebView recreation and service shutdown without involving
     * the website or its browser storage.
     */
    private void persistPlaybackCheckpoint() {
        if (controller == null) return;
        MediaItem current = controller.getCurrentMediaItem();
        if (current == null || current.mediaId == null || current.mediaId.isEmpty()) return;
        try {
            JSONObject track = TrackMedia.toJson(current);
            activity.getSharedPreferences(PLAYBACK_PREFS, Activity.MODE_PRIVATE)
                    .edit()
                    .putString(PREF_LAST_TRACK, track.toString())
                    .putLong(PREF_LAST_POSITION,
                            Math.max(0L, controller.getCurrentPosition()))
                    .apply();
        } catch (JSONException | RuntimeException error) {
            Log.w(TAG, "Could not save the last playback checkpoint", error);
        }
    }

    /**
     * Restore only when the service has no live queue. A surviving MediaSession
     * always wins, so a WebView reload cannot rewind active playback.
     * The restored item is prepared at its saved position but remains paused;
     * playback resumes only after the listener presses Play.
     */
    private void restorePlaybackCheckpointIfNeeded() {
        if (controller == null || controller.getMediaItemCount() > 0) return;
        android.content.SharedPreferences prefs =
                activity.getSharedPreferences(PLAYBACK_PREFS, Activity.MODE_PRIVATE);
        String rawTrack = prefs.getString(PREF_LAST_TRACK, null);
        if (rawTrack == null || rawTrack.trim().isEmpty()) return;
        try {
            JSONObject savedTrack = new JSONObject(rawTrack);
            MediaItem item = TrackMedia.toMediaItem(savedTrack, TrackMedia.BASE_URL);
            if (item == null) return;
            long positionMs = Math.max(0L, prefs.getLong(PREF_LAST_POSITION, 0L));
            // Restoring at launch only prepares the song. A failure (for example, the site in
            // maintenance mode) must stay quiet and must not start playback; Play loads it again.
            cueOnly = true;
            controller.setMediaItem(item, positionMs);
            controller.prepare();
            controller.pause();
            Log.i(TAG, "Restored last track " + item.mediaId
                    + " at " + positionMs + " ms");
        } catch (JSONException | RuntimeException error) {
            Log.w(TAG, "Could not restore the last playback checkpoint", error);
        }
    }

    // ---- Outbound state (native -> web) ------------------------------------------------

    private void publishState(boolean full) {
        if (released) return;
        if (full) fullStatePending = true;
        if (publishScheduled) return;
        publishScheduled = true;
        mainHandler.postDelayed(publishRunnable, PUBLISH_DEBOUNCE_MS);
    }

    private void scheduleProgressUpdate() {
        mainHandler.removeCallbacks(progressRunnable);
        if (controller != null && controller.isPlaying() && nativeModeEnabled) {
            mainHandler.postDelayed(progressRunnable, PROGRESS_INTERVAL_MS);
        }
    }

    /**
     * Light updates (progress ticks, play/pause) omit the queue; full updates
     * carry queue IDs plus metadata for tracks this page has not received yet,
     * so the page can always render what the service is playing.
     */
    private void dispatchState(boolean full) {
        if (controller == null || !pageReady || !nativeModeEnabled || released) return;
        try {
            int playbackState = controller.getPlaybackState();
            boolean wantsToPlay = controller.getPlayWhenReady()
                    && (playbackState == Player.STATE_READY
                    || playbackState == Player.STATE_BUFFERING);
            long duration = controller.getDuration();
            if (duration == C.TIME_UNSET || duration < 0) duration = 0;
            long buffered = controller.getBufferedPosition();
            if (buffered == C.TIME_UNSET || buffered < 0) buffered = 0;

            boolean shuffle = isShuffleActive() && !sequentialSession;
            JSONObject state = new JSONObject();
            String trackId = currentTrackId();
            state.put("trackId", trackId == null ? JSONObject.NULL : TrackMedia.jsonId(trackId));
            state.put("currentIndex", controller.getCurrentMediaItemIndex());
            state.put("isPlaying", wantsToPlay);
            state.put("playbackState", playbackStateName(playbackState));
            state.put("positionMs", Math.max(0L, controller.getCurrentPosition()));
            state.put("durationMs", duration);
            state.put("bufferedPositionMs", buffered);
            state.put("volume", controller.getVolume());
            state.put("shuffleEnabled", shuffle);
            state.put("repeatMode", shuffle ? "shuffle"
                    : (controller.getRepeatMode() == Player.REPEAT_MODE_ONE ? "loop-one" : "loop-all"));
            state.put("bridgeVersion", negotiatedVersion);

            ShuffleCoordinator.Status status = ShuffleCoordinator.status();
            if (shuffle && status.enabled) {
                JSONObject session = new JSONObject();
                session.put("enabled", true);
                session.put("start_id", status.startId);
                session.put("cursor", status.cursor);
                session.put("wrapped", status.wrapped);
                state.put("shuffleSession", session);
            }

            SleepTimer.Status sleep = SleepTimer.status();
            if (sleep.active) {
                JSONObject timer = new JSONObject();
                timer.put("endOfTrack", sleep.endOfTrack);
                timer.put("endsAt", sleep.endsAtWallClockMs);
                state.put("sleepTimer", timer);
            }

            if (full) {
                JSONArray queueIds = new JSONArray();
                int count = controller.getMediaItemCount();
                for (int i = 0; i < count; i++) {
                    queueIds.put(TrackMedia.jsonId(controller.getMediaItemAt(i).mediaId));
                }
                state.put("queueTrackIds", queueIds);

                JSONArray tracks = new JSONArray();
                int index = Math.max(0, controller.getCurrentMediaItemIndex());
                int from = Math.max(0, index - TRACK_WINDOW_BEFORE);
                int to = Math.min(count, index + TRACK_WINDOW_AFTER);
                for (int i = from; i < to; i++) {
                    MediaItem item = controller.getMediaItemAt(i);
                    if (sentTrackIds.add(item.mediaId)) tracks.put(TrackMedia.toJson(item));
                }
                if (tracks.length() > 0) state.put("tracks", tracks);
            }

            evaluate("window.RivunePlayback && window.RivunePlayback.onNativeStateChanged("
                    + safeJson(state) + ")", null);
        } catch (Exception ignored) {
            // A stale page or malformed transient state must not interrupt audio playback.
        }
    }

    /**
     * Native half of a pull-to-refresh: renew the session context used by
     * playback requests, resync the page with the real playback state, and
     * report connectivity so the page can stop early when offline.
     */
    private void handleAppRefresh() {
        PlaybackService.setWebRequestContext(
                webView.getSettings().getUserAgentString(),
                CookieManager.getInstance().getCookie(TrackMedia.BASE_URL));
        CookieManager.getInstance().flush();
        if (controller == null) connectToPlaybackService();
        boolean online = host == null || host.isOnline();
        if (online && controller != null) publishState(true);
        evaluate("window.RivunePlayback && window.RivunePlayback.onNativeRefresh("
                + "{ok:true,connected:" + online + "})", null);
    }

    private void publishError(String code, String message, String trackId, boolean recoverable) {
        if (!pageReady || released) return;
        try {
            JSONObject error = new JSONObject();
            error.put("code", code == null ? "PLAYBACK_ERROR" : code);
            error.put("message", message == null ? "Playback error" : message);
            error.put("trackId", trackId == null ? JSONObject.NULL : TrackMedia.jsonId(trackId));
            error.put("recoverable", recoverable);
            evaluate("window.RivunePlayback && window.RivunePlayback.onNativeError("
                    + safeJson(error) + ")", null);
        } catch (JSONException ignored) {
            // Nothing sensible to do if the error object cannot be serialized.
        }
    }

    /**
     * Hands the result of the native Google sign-in to the page. The token is only ever given to a
     * page on the RIVUNE host, never to whatever the WebView happens to be showing.
     */
    /** Height of the keyboard over the bottom of the page, in CSS pixels. */
    void deliverKeyboardHeight(int cssPx) {
        evaluate("window.RivuneApp && window.RivuneApp.setNativeKeyboard && window.RivuneApp.setNativeKeyboard("
                + Math.max(0, cssPx) + ")", null);
    }

    void deliverGoogleSignIn(JSONObject result) {
        if (released || !TrackMedia.isTrustedPage(webView.getUrl())) return;
        evaluate("window.RivuneAuth && window.RivuneAuth.onNativeSignIn && window.RivuneAuth.onNativeSignIn("
                + safeJson(result) + ")", null);
    }

    private void evaluate(String script, android.webkit.ValueCallback<String> callback) {
        if (released) return;
        try {
            webView.evaluateJavascript(script, callback);
        } catch (RuntimeException error) {
            Log.w(TAG, "WebView is no longer available", error);
        }
    }

    /** JSON is valid JavaScript, except that U+2028/U+2029 need escaping in old engines. */
    private static String safeJson(JSONObject object) {
        return object.toString().replace("\u2028", "\\u2028").replace("\u2029", "\\u2029");
    }

    private String currentTrackId() {
        if (controller == null) return null;
        MediaItem item = controller.getCurrentMediaItem();
        return item == null ? null : item.mediaId;
    }

    private static String playbackStateName(int state) {
        switch (state) {
            case Player.STATE_BUFFERING: return "buffering";
            case Player.STATE_READY: return "ready";
            case Player.STATE_ENDED: return "ended";
            default: return "idle";
        }
    }

    private void diagnoseSeekbar(Player player) {
        if (player.getPlaybackState() != Player.STATE_READY
                || player.getCurrentMediaItem() == null) {
            return;
        }

        String id = player.getCurrentMediaItem().mediaId;
        if (id == null || id.equals(lastSeekDiagnosticTrackId)) return;
        lastSeekDiagnosticTrackId = id;

        long duration = player.getDuration();
        boolean knownDuration = duration != C.TIME_UNSET && duration > 0;
        boolean seekable = player.isCurrentMediaItemSeekable();
        if (knownDuration && seekable) return;

        // Diagnostic only: a toast on every such track is noise for listeners.
        Log.w(TAG, "Track " + id + " has no notification seek bar: "
                + (!knownDuration ? "duration unavailable" : "stream not seekable"));
    }
}
