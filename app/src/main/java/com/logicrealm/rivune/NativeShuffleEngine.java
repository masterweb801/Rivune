package com.logicrealm.rivune;

import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import androidx.media3.common.MediaItem;
import androidx.media3.common.MediaMetadata;
import androidx.media3.common.MimeTypes;
import androidx.media3.common.Player;
import androidx.media3.common.PlaybackException;
import androidx.media3.datasource.HttpDataSource;
import androidx.media3.exoplayer.ExoPlayer;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Service-owned cursor shuffle; all HTTP work runs away from Media3's player thread. */
final class NativeShuffleEngine implements Player.Listener {
    private static final String TAG = "RivuneShuffle";
    private static final String API = "https://rivune.page.gd/api-shuffle.php";
    private static final int BATCH_LIMIT = 24;
    private static final int PREFETCH_REMAINING = 5;
    private static final int HISTORY_LIMIT = 5;
    private static final int METADATA_LIMIT = 120;
    private static final long RETRY_BASE_MS = 5000L;
    private static final long RETRY_MAX_MS = 60000L;

    private final ExoPlayer player;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService network = Executors.newSingleThreadExecutor();
    private final LinkedHashMap<String, JSONObject> metadata = new LinkedHashMap<>();
    private final ArrayDeque<JSONObject> pendingTracks = new ArrayDeque<>();

    private boolean enabled;
    private boolean wrapped;
    private boolean cycleComplete;
    private boolean singleTrackCatalogue;
    private boolean requestInFlight;
    private boolean released;
    private String startId;
    private String cursor;
    private int retryAttempt;
    private int sessionGeneration;
    private int pendingNextCount;

    private final Runnable retryRunnable = () -> {
        if (enabled && !released && !requestInFlight) requestNextPage(true);
    };

    NativeShuffleEngine(ExoPlayer player) {
        this.player = player;
        player.addListener(this);
        player.setShuffleModeEnabled(false);
    }

    boolean isEnabled() { return enabled; }

    /** Advance now, or remember the user's Next request until a batch arrives. */
    void requestNext() {
        if (!enabled || released) return;
        if (player.hasNextMediaItem()) {
            player.seekToNextMediaItem();
            return;
        }
        pendingNextCount = Math.min(24, pendingNextCount + 1);
        drainPendingTracks();
        maybePrefetch();
    }

    JSONObject getTrackMetadata(String id) {
        JSONObject value = metadata.get(id);
        if (value == null) return null;
        try { return new JSONObject(value.toString()); }
        catch (Exception ignored) { return null; }
    }

    void configure(JSONObject selectedTrack, JSONObject session) {
        if (released) return;
        if (session == null || !session.optBoolean("enabled", false)) {
            disable();
            return;
        }
        String selectedId = trackId(selectedTrack);
        String nextStart = validApiId(session.optString("start_id", selectedId));
        String nextCursor = validApiId(session.optString("cursor", selectedId));
        if (selectedId == null || nextStart == null || nextCursor == null) {
            Log.w(TAG, "Ignoring invalid shuffle seed");
            return;
        }
        rememberMetadata(selectedTrack);

        // playTrack is followed by queueChanged with the same start ID. After
        // pagination advances, that old page cursor must never rewind the service.
        if (enabled && nextStart.equals(startId)) {
            maybePrefetch();
            return;
        }

        enabled = true;
        pendingTracks.clear();
        startId = nextStart;
        cursor = nextCursor;
        wrapped = session.optBoolean("wrapped", false);
        cycleComplete = false;
        singleTrackCatalogue = false;
        retryAttempt = 0;
        sessionGeneration++;
        requestInFlight = false;
        main.removeCallbacks(retryRunnable);
        player.setShuffleModeEnabled(false);
        maybePrefetch();
    }

    JSONObject exportState() {
        JSONObject state = new JSONObject();
        JSONArray pending = new JSONArray();
        JSONArray cached = new JSONArray();
        try {
            state.put("enabled", enabled);
            state.put("start_id", startId == null ? JSONObject.NULL : startId);
            state.put("cursor", cursor == null ? JSONObject.NULL : cursor);
            state.put("wrapped", wrapped);
            state.put("cycle_complete", cycleComplete);
            state.put("single_track_catalogue", singleTrackCatalogue);
            state.put("pending_next_count", pendingNextCount);
            for (JSONObject track : pendingTracks) pending.put(new JSONObject(track.toString()));
            for (JSONObject track : metadata.values()) cached.put(new JSONObject(track.toString()));
            state.put("pending_tracks", pending);
            state.put("metadata", cached);
        } catch (Exception ignored) { }
        return state;
    }

    void restoreState(JSONObject state) {
        if (released || state == null || !state.optBoolean("enabled", false)) return;
        String restoredStart = validApiId(state.optString("start_id", ""));
        String restoredCursor = validApiId(state.optString("cursor", ""));
        if (restoredStart == null || restoredCursor == null) return;
        metadata.clear();
        pendingTracks.clear();
        JSONArray cached = state.optJSONArray("metadata");
        if (cached != null) {
            for (int i = 0; i < cached.length(); i++) {
                JSONObject track = cached.optJSONObject(i);
                if (track != null) rememberMetadata(track);
            }
        }
        JSONArray pending = state.optJSONArray("pending_tracks");
        if (pending != null) {
            for (int i = 0; i < pending.length(); i++) {
                JSONObject track = pending.optJSONObject(i);
                if (track != null && trackId(track) != null) {
                    rememberMetadata(track);
                    pendingTracks.addLast(track);
                }
            }
        }
        enabled = true;
        startId = restoredStart;
        cursor = restoredCursor;
        wrapped = state.optBoolean("wrapped", false);
        cycleComplete = state.optBoolean("cycle_complete", false);
        singleTrackCatalogue = state.optBoolean("single_track_catalogue", false);
        pendingNextCount = Math.max(0, Math.min(24, state.optInt("pending_next_count", 0)));
        requestInFlight = false;
        retryAttempt = 0;
        sessionGeneration++;
        player.setShuffleModeEnabled(false);
        maybePrefetch();
    }

    void disable() {
        if (!enabled) return;
        enabled = false;
        sessionGeneration++;
        requestInFlight = false;
        main.removeCallbacks(retryRunnable);
        pendingTracks.clear();
        pendingNextCount = 0;
        Log.i(TAG, "Native cursor shuffle disabled");
    }

    void release() {
        released = true;
        enabled = false;
        sessionGeneration++;
        main.removeCallbacks(retryRunnable);
        player.removeListener(this);
        network.shutdownNow();
        metadata.clear();
        pendingTracks.clear();
        pendingNextCount = 0;
    }

    @Override
    public void onMediaItemTransition(MediaItem item, int reason) {
        if (!enabled || released) return;
        pruneHistory();
        drainPendingTracks();
        maybePrefetch();
    }

    @Override
    public void onEvents(Player ignored, Player.Events events) {
        if (enabled && !released) maybePrefetch();
    }

    @Override
    public void onPlayerError(PlaybackException error) {
        if (!enabled || released || !isMissingTrackResponse(error)) return;
        Log.w(TAG, "Skipping a track that the server reports as deleted or unavailable");
        if (player.hasNextMediaItem()) {
            player.seekToNextMediaItem();
            player.prepare();
            player.play();
        } else {
            // The next metadata batch may arrive after this error. Keep the
            // service-owned queue alive and let drainPendingTracks resume it.
            maybePrefetch();
        }
    }

    private boolean isMissingTrackResponse(Throwable error) {
        Throwable current = error;
        while (current != null) {
            if (current instanceof HttpDataSource.InvalidResponseCodeException) {
                int code = ((HttpDataSource.InvalidResponseCodeException) current).responseCode;
                return code == 404 || code == 410;
            }
            current = current.getCause();
        }
        return false;
    }

    private void rememberMetadata(JSONObject track) {
        String id = trackId(track);
        if (id == null || track == null) return;
        try {
            metadata.put(id, new JSONObject(track.toString()));
            while (metadata.size() > METADATA_LIMIT) {
                metadata.remove(metadata.keySet().iterator().next());
            }
        } catch (Exception ignored) { }
    }

    private void pruneHistory() {
        int remove = player.getCurrentMediaItemIndex() - HISTORY_LIMIT;
        if (remove > 0) player.removeMediaItems(0, remove);
    }

    private int upcomingCount() {
        if (player.getMediaItemCount() == 0) return 0;
        return Math.max(0, player.getMediaItemCount() - player.getCurrentMediaItemIndex() - 1);
    }

    private void maybePrefetch() {
        if (!enabled || released || requestInFlight || singleTrackCatalogue) return;
        drainPendingTracks();
        if (pendingTracks.isEmpty() && upcomingCount() <= PREFETCH_REMAINING) {
            requestNextPage(false);
        }
    }

    private void requestNextPage(boolean retry) {
        if (!enabled || released || requestInFlight || singleTrackCatalogue) return;
        if (cycleComplete) {
            requestRandomCycle();
            return;
        }
        if (startId == null || cursor == null) return;
        final int generation = sessionGeneration;
        final String address = API + "?mode=batch&limit=" + BATCH_LIMIT
                + "&start=" + startId + "&cursor=" + cursor
                + "&wrapped=" + (wrapped ? "1" : "0");
        requestInFlight = true;
        network.execute(() -> {
            HttpResult result = getJson(address);
            main.post(() -> {
                if (released || generation != sessionGeneration) return;
                requestInFlight = false;
                if (!result.success) { scheduleRetry(result.maintenance); return; }

                retryAttempt = 0;
                JSONObject body = result.body;
                JSONArray tracks = body.optJSONArray("tracks");
                String responseStart = validApiId(body.optString("start_id", startId));
                String responseCursor = validApiId(body.optString("cursor", cursor));
                if (responseStart != null) startId = responseStart;
                if (responseCursor != null) cursor = responseCursor;
                wrapped = body.optBoolean("wrapped", wrapped);
                cycleComplete = body.optBoolean("cycle_complete", false);

                List<JSONObject> batch = new ArrayList<>();
                if (tracks != null) {
                    for (int i = 0; i < tracks.length(); i++) {
                        JSONObject track = tracks.optJSONObject(i);
                        if (track != null && trackId(track) != null) batch.add(track);
                    }
                }
                if (!batch.isEmpty()) {
                    // Save cursor fields above before randomizing this response's order.
                    Collections.shuffle(batch);
                    appendTracks(batch);
                    maybePrefetch();
                } else if (cycleComplete) {
                    int total = body.optInt("total", -1);
                    if (total == 0) {
                        Log.i(TAG, "Shuffle catalogue is empty");
                    } else if (total == 1) {
                        singleTrackCatalogue = true;
                        Log.i(TAG, "Only one track is available; stopping shuffle prefetch");
                    } else {
                        requestRandomCycle();
                    }
                } else {
                    scheduleRetry(false);
                }
            });
        });
    }

    private void requestRandomCycle() {
        if (!enabled || released || requestInFlight) return;
        final int generation = sessionGeneration;
        int queueCount = player.getMediaItemCount();
        String avoid = queueCount > 0
                ? player.getMediaItemAt(queueCount - 1).mediaId
                : (player.getCurrentMediaItem() == null ? "" : player.getCurrentMediaItem().mediaId);
        final String address = API + "?mode=random"
                + (validApiId(avoid) == null ? "" : "&avoid=" + avoid);
        requestInFlight = true;
        network.execute(() -> {
            HttpResult result = getJson(address);
            main.post(() -> {
                if (released || generation != sessionGeneration) return;
                requestInFlight = false;
                if (!result.success) { scheduleRetry(result.maintenance); return; }
                JSONArray tracks = result.body.optJSONArray("tracks");
                JSONObject first = tracks == null || tracks.length() == 0
                        ? null : tracks.optJSONObject(0);
                if (first == null || trackId(first) == null) {
                    Log.i(TAG, "Random endpoint returned no available tracks");
                    cycleComplete = true;
                    return;
                }
                String id = trackId(first);
                singleTrackCatalogue = result.body.optInt("total", -1) == 1;
                boolean alreadyQueued = isQueuedOrPending(id);
                rememberMetadata(first);
                startId = validApiId(result.body.optString("start_id", id));
                cursor = validApiId(result.body.optString("cursor", id));
                if (startId == null) startId = id;
                if (cursor == null) cursor = id;
                wrapped = false;
                cycleComplete = false;
                retryAttempt = 0;
                appendTracks(Collections.singletonList(first));
                // If the random result is already current, upcoming, or pending,
                // wait for a player transition instead of hammering the API.
                if (!alreadyQueued) maybePrefetch();
            });
        });
    }

    private void appendTracks(List<JSONObject> tracks) {
        Set<String> batchIds = new HashSet<>();
        for (JSONObject track : tracks) {
            String id = trackId(track);
            if (id == null || !batchIds.add(id) || isQueuedOrPending(id)) continue;
            rememberMetadata(track);
            pendingTracks.addLast(track);
        }
        drainPendingTracks();
    }

    private boolean isQueuedOrPending(String id) {
        int currentIndex = Math.max(0, player.getCurrentMediaItemIndex());
        for (int i = currentIndex; i < player.getMediaItemCount(); i++) {
            if (id.equals(player.getMediaItemAt(i).mediaId)) return true;
        }
        for (JSONObject pending : pendingTracks) {
            if (id.equals(trackId(pending))) return true;
        }
        return false;
    }

    /** Keep at most 24 upcoming Media3 items; overflow remains as JSON metadata. */
    private void drainPendingTracks() {
        if (!enabled || released || pendingTracks.isEmpty()) return;
        int capacity = Math.max(0, 24 - upcomingCount());
        if (capacity == 0) return;
        List<MediaItem> items = new ArrayList<>();
        while (capacity > 0 && !pendingTracks.isEmpty()) {
            JSONObject track = pendingTracks.removeFirst();
            MediaItem item = buildMediaItem(track);
            if (item != null) {
                items.add(item);
                capacity--;
            }
        }
        if (items.isEmpty()) return;
        boolean resumeAfterEnd = (player.getPlaybackState() == Player.STATE_ENDED
                || player.getPlaybackState() == Player.STATE_IDLE)
                && player.getPlayWhenReady();
        player.addMediaItems(items);
        boolean advancedForPendingNext = false;
        while (pendingNextCount > 0 && player.hasNextMediaItem()) {
            pendingNextCount--;
            player.seekToNextMediaItem();
            advancedForPendingNext = true;
        }
        if (resumeAfterEnd) {
            // A queued Next request already selected the next item. Do not
            // advance a second time just because playback had reached the end.
            if (!advancedForPendingNext && player.hasNextMediaItem()) {
                player.seekToNextMediaItem();
            }
            player.prepare();
            player.play();
        }
        Log.i(TAG, "Appended " + items.size() + " shuffle tracks; pending=" + pendingTracks.size()
                + ", pendingNext=" + pendingNextCount);
    }

    private MediaItem buildMediaItem(JSONObject track) {
        try {
            String id = trackId(track);
            String stream = resolveTrustedUrl(track.optString("stream_url", ""));
            if (id == null || stream == null) return null;
            MediaMetadata.Builder builder = new MediaMetadata.Builder()
                    .setTitle(track.optString("title", "RIVUNE track"))
                    .setArtist(track.optString("artist", ""))
                    .setAlbumTitle(track.optString("album", ""));
            String artwork = resolveTrustedUrl(track.optString("artwork_url", ""));
            if (artwork != null) builder.setArtworkUri(Uri.parse(artwork));
            return new MediaItem.Builder().setMediaId(id).setUri(Uri.parse(stream))
                    // The native stream response is authoritative; do not force MP3 sniffing.
                    .setMediaMetadata(builder.build()).build();
        } catch (Exception error) {
            Log.w(TAG, "Skipping invalid shuffle track", error);
            return null;
        }
    }

    private String resolveTrustedUrl(String raw) {
        if (raw == null || raw.trim().isEmpty()) return null;
        try {
            URI resolved = new URI("https://rivune.page.gd/").resolve(new URI(raw.trim())).normalize();
            if (!"https".equalsIgnoreCase(resolved.getScheme())
                    || !"rivune.page.gd".equalsIgnoreCase(resolved.getHost())
                    || resolved.getUserInfo() != null
                    || (resolved.getPort() != -1 && resolved.getPort() != 443)
                    || resolved.getPath() == null || !resolved.getPath().startsWith("/")) return null;
            return resolved.toASCIIString();
        } catch (Exception error) { return null; }
    }

    private void scheduleRetry(boolean maintenance) {
        if (!enabled || released) return;
        retryAttempt = Math.min(retryAttempt + 1, 8);
        long delay = maintenance ? RETRY_MAX_MS
                : Math.min(RETRY_MAX_MS, RETRY_BASE_MS << Math.min(retryAttempt - 1, 4));
        main.removeCallbacks(retryRunnable);
        main.postDelayed(retryRunnable, delay);
        Log.w(TAG, "Shuffle request failed; retry in " + delay + "ms");
    }

    private HttpResult getJson(String address) {
        HttpURLConnection connection = null;
        try {
            connection = (HttpURLConnection) new URL(address).openConnection();
            connection.setRequestMethod("GET");
            connection.setConnectTimeout(8000);
            connection.setReadTimeout(12000);
            connection.setRequestProperty("Accept", "application/json");
            connection.setRequestProperty("User-Agent", "RIVUNE-Android/1.0");
            int code = connection.getResponseCode();
            InputStream stream = code >= 200 && code < 300
                    ? connection.getInputStream() : connection.getErrorStream();
            StringBuilder body = new StringBuilder();
            if (stream != null) {
                try (BufferedReader reader = new BufferedReader(
                        new InputStreamReader(stream, StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = reader.readLine()) != null) body.append(line);
                }
            }
            JSONObject json = body.length() == 0 ? new JSONObject()
                    : new JSONObject(body.toString());
            if (code < 200 || code >= 300) {
                return new HttpResult(false, code == 503
                        && json.optBoolean("maintenance", false), json);
            }
            return new HttpResult(true, false, json);
        } catch (Exception error) {
            Log.w(TAG, "Shuffle API request failed", error);
            return new HttpResult(false, false, new JSONObject());
        } finally {
            if (connection != null) connection.disconnect();
        }
    }

    private String trackId(JSONObject track) {
        if (track == null) return null;
        Object value = track.opt("id");
        if (value == null || value == JSONObject.NULL) return null;
        String id = String.valueOf(value);
        return id.matches("[A-Za-z0-9_-]{1,128}") ? id : null;
    }

    private String validApiId(String value) {
        if (value == null) return null;
        String id = value.trim();
        return id.matches("[0-9]{1,18}") ? id : null;
    }

    private static final class HttpResult {
        final boolean success;
        final boolean maintenance;
        final JSONObject body;
        HttpResult(boolean success, boolean maintenance, JSONObject body) {
            this.success = success;
            this.maintenance = maintenance;
            this.body = body;
        }
    }
}
