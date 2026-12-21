package com.logicrealm.rivune;

import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;

import androidx.media3.common.MediaItem;
import androidx.media3.common.Player;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Service-owned, cursor-based shuffle (see docs/ANDROID_NATIVE_SHUFFLE.md in
 * the website repository).
 *
 * The website only sends a seed (start id, cursor, wrapped). From then on this
 * class fetches small JSON batches from api-shuffle.php and appends them to the
 * Media3 queue. It lives in PlaybackService, so playback keeps going when the
 * WebView is suspended, destroyed or reloaded.
 *
 * Threading: every public method and callback runs on the main thread (the
 * player's application looper). Network I/O runs on a private single thread.
 */
final class ShuffleCoordinator implements Player.Listener {
    static final String CMD_START = "com.logicrealm.rivune.shuffle.START";
    static final String CMD_STOP = "com.logicrealm.rivune.shuffle.STOP";
    static final String ARG_START_ID = "startId";
    static final String ARG_CURSOR = "cursor";
    static final String ARG_WRAPPED = "wrapped";
    /** Library order (ascending id, wrapping) instead of a random batch order. */
    static final String ARG_SEQUENTIAL = "sequential";
    /** Library order used when sequential: popular, alphabetical or newest (the website's sort). */
    static final String ARG_SORT = "sort";

    /** Immutable snapshot readable from any thread. */
    static final class Status {
        final boolean enabled;
        final long startId;
        final long cursor;
        final boolean wrapped;

        Status(boolean enabled, long startId, long cursor, boolean wrapped) {
            this.enabled = enabled;
            this.startId = startId;
            this.cursor = cursor;
            this.wrapped = wrapped;
        }
    }

    private static final Status DISABLED = new Status(false, 0L, 0L, false);
    private static volatile Status currentStatus = DISABLED;

    static Status status() {
        return currentStatus;
    }

    private static final String TAG = "RivuneShuffle";
    private static final int BATCH_SIZE = 24;
    private static final int PREFETCH_THRESHOLD = 5;
    private static final int HISTORY_KEEP = 8;
    private static final int RECENT_LIMIT = 400;
    private static final int MAX_RESPONSE_BYTES = 512 * 1024;
    private static final long MIN_REQUEST_INTERVAL_MS = 1000L;
    private static final long MAX_BACKOFF_MS = 60_000L;

    private final Player player;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService io = Executors.newSingleThreadExecutor();
    private final LinkedHashSet<String> recent = new LinkedHashSet<>();
    private final Runnable prefetchRunnable = this::maybePrefetch;

    private boolean enabled;
    private boolean released;
    private boolean inFlight;
    private boolean cycleComplete;
    private boolean wrapped;
    private boolean sequential;
    private String sortKey = "";
    private long startId;
    private long cursor;
    private long knownTotal = -1L;
    private long lastRequestAt;
    private int generation;
    private int failures;

    ShuffleCoordinator(Player player) {
        this.player = player;
    }

    // ---- Commands -------------------------------------------------------

    void start(long newStartId, long newCursor, boolean newWrapped, boolean newSequential, String newSort) {
        if (released || newStartId <= 0L) return;
        generation++;
        main.removeCallbacks(prefetchRunnable);
        inFlight = false;
        cycleComplete = false;
        failures = 0;
        knownTotal = -1L;
        lastRequestAt = 0L;
        startId = newStartId;
        // 0 means "from the start song"; a negative cursor is a sorted-order position marker (-1 = start song).
        cursor = newCursor != 0L ? newCursor : newStartId;
        wrapped = newWrapped;
        sequential = newSequential;
        sortKey = newSort == null ? "" : newSort;
        enabled = true;

        if (sequential) {
            // Continue in library order from the playing song: drop the random songs queued after it.
            int current = player.getCurrentMediaItemIndex();
            int count = player.getMediaItemCount();
            if (current >= 0 && count > current + 1) player.removeMediaItems(current + 1, count);
        }

        recent.clear();
        for (int i = 0; i < player.getMediaItemCount(); i++) {
            remember(player.getMediaItemAt(i).mediaId);
        }

        // Cursor shuffle owns ordering. Media3's own shuffle order and repeat
        // modes would fight it, so both stay off while a session is active.
        player.setShuffleModeEnabled(false);
        player.setRepeatMode(Player.REPEAT_MODE_OFF);

        publishStatus();
        maybePrefetch();
    }

    void stop() {
        if (!enabled) return;
        enabled = false;
        generation++;
        inFlight = false;
        main.removeCallbacks(prefetchRunnable);
        publishStatus();
    }

    void release() {
        released = true;
        enabled = false;
        generation++;
        main.removeCallbacksAndMessages(null);
        io.shutdownNow();
        currentStatus = DISABLED;
    }

    // ---- Player.Listener --------------------------------------------------

    @Override
    public void onEvents(Player changedPlayer, Player.Events events) {
        if (!enabled || released) return;
        if (events.contains(Player.EVENT_MEDIA_ITEM_TRANSITION)) pruneHistory();
        if (events.containsAny(
                Player.EVENT_MEDIA_ITEM_TRANSITION,
                Player.EVENT_TIMELINE_CHANGED,
                Player.EVENT_PLAYBACK_STATE_CHANGED)) {
            maybePrefetch();
        }
    }

    // ---- Prefetching ------------------------------------------------------

    private void maybePrefetch() {
        if (released || !enabled || inFlight) return;
        int count = player.getMediaItemCount();
        if (count == 0) return;

        int index = Math.max(0, player.getCurrentMediaItemIndex());
        int upcoming = count - 1 - index;
        // Tiny catalogues cannot keep five tracks ahead; do not poll for them.
        int threshold = knownTotal >= 0
                ? (int) Math.min(PREFETCH_THRESHOLD, Math.max(0L, knownTotal - 1L))
                : PREFETCH_THRESHOLD;
        if (upcoming > threshold) return;

        long wait = lastRequestAt == 0L
                ? 0L : lastRequestAt + MIN_REQUEST_INTERVAL_MS - SystemClock.elapsedRealtime();
        if (wait > 0L) {
            main.removeCallbacks(prefetchRunnable);
            main.postDelayed(prefetchRunnable, wait);
            return;
        }
        requestNext();
    }

    private void requestNext() {
        inFlight = true;
        lastRequestAt = SystemClock.elapsedRealtime();
        final int requestGeneration = generation;
        final boolean newCycle = cycleComplete;
        final String url;
        if (newCycle) {
            String avoid = lastQueuedId();
            url = TrackMedia.BASE_URL + "api-shuffle.php?mode=random"
                    + (avoid != null && avoid.matches("[0-9]{1,18}") ? "&avoid=" + avoid : "");
        } else {
            url = TrackMedia.BASE_URL + "api-shuffle.php?mode=batch&limit=" + BATCH_SIZE
                    + "&start=" + startId + "&cursor=" + cursor
                    + (sortKey.isEmpty() ? "" : "&sort=" + sortKey)
                    + "&wrapped=" + (wrapped ? "1" : "0");
        }

        try {
            io.execute(() -> {
                JSONObject json = null;
                try {
                    json = fetchJson(url);
                } catch (Exception error) {
                    Log.w(TAG, "Shuffle request failed: " + error);
                }
                final JSONObject result = json;
                main.post(() -> onResult(requestGeneration, newCycle, result));
            });
        } catch (RuntimeException rejected) {
            inFlight = false; // Executor already shut down.
        }
    }

    private void onResult(int requestGeneration, boolean newCycle, JSONObject json) {
        inFlight = false;
        if (released || !enabled || requestGeneration != generation) return;
        if (json == null) {
            scheduleRetryAfterFailure();
            return;
        }
        failures = 0;

        long total = json.optLong("total", -1L);
        if (total >= 0L) knownTotal = total;
        JSONArray tracks = json.optJSONArray("tracks");
        if (tracks == null) tracks = new JSONArray();

        if (newCycle) {
            if (tracks.length() == 0) {
                // Empty catalogue: wait a long time instead of spinning.
                failures = 4;
                scheduleRetryAfterFailure();
                return;
            }
            startId = json.optLong("start_id", startId);
            cursor = json.optLong("cursor", startId);
            wrapped = false;
            cycleComplete = false;
            recent.clear();
        } else if (tracks.length() > 0) {
            // Save the server cursor BEFORE locally shuffling the batch.
            cursor = json.optLong("cursor", cursor);
            wrapped = json.optBoolean("wrapped", wrapped);
        } else if (json.optBoolean("cycle_complete", false)) {
            if (sequential) {
                // Library order: go round again, starting just before the song the session began on.
                if (sortKey.isEmpty()) {
                    cursor = startId > 1L ? startId - 1L : startId;
                } else {
                    cursor = json.optLong("start_cursor", 0L);
                }
                wrapped = false;
            } else {
                cycleComplete = true;
            }
        } else {
            scheduleRetryAfterFailure();
            return;
        }

        Set<String> upcoming = upcomingIds();
        List<MediaItem> items = new ArrayList<>();
        for (int i = 0; i < tracks.length(); i++) {
            JSONObject track = tracks.optJSONObject(i);
            String id = TrackMedia.id(track);
            // Library order may come back around to songs played earlier, so 'recent' is not used there.
            if (id == null || (!sequential && recent.contains(id)) || upcoming.contains(id)) continue;
            MediaItem item = TrackMedia.toMediaItem(track, TrackMedia.BASE_URL);
            if (item == null) continue;
            items.add(item);
            upcoming.add(id);
        }
        // Shuffle inside the batch only; the cursor always follows the server.
        if (!sequential) Collections.shuffle(items);
        for (MediaItem item : items) remember(item.mediaId);

        append(items);
        publishStatus();
        // Either top up again (obeys the minimum request interval) or start the
        // next cycle when the server reported that this one is complete.
        maybePrefetch();
    }

    private void scheduleRetryAfterFailure() {
        failures++;
        long delay = Math.min(MAX_BACKOFF_MS, 2000L << Math.min(failures, 5));
        main.removeCallbacks(prefetchRunnable);
        main.postDelayed(prefetchRunnable, delay);
    }

    private void append(List<MediaItem> items) {
        if (items.isEmpty()) return;
        boolean wasEnded = player.getPlaybackState() == Player.STATE_ENDED;
        int oldCount = player.getMediaItemCount();
        player.addMediaItems(items);
        if (wasEnded && oldCount < player.getMediaItemCount()) {
            // Queue ran dry before the batch arrived: continue with the new item.
            player.seekToDefaultPosition(oldCount);
            player.prepare();
        }
    }

    private void pruneHistory() {
        int index = player.getCurrentMediaItemIndex();
        if (index > HISTORY_KEEP) player.removeMediaItems(0, index - HISTORY_KEEP);
    }

    // ---- Helpers ----------------------------------------------------------

    private Set<String> upcomingIds() {
        Set<String> ids = new HashSet<>();
        int from = Math.max(0, player.getCurrentMediaItemIndex());
        for (int i = from; i < player.getMediaItemCount(); i++) {
            ids.add(player.getMediaItemAt(i).mediaId);
        }
        return ids;
    }

    private String lastQueuedId() {
        int count = player.getMediaItemCount();
        int index = player.getCurrentMediaItemIndex();
        if (count == 0) return null;
        // Avoid repeating the track that is playing; the cycle restarts at the end.
        return player.getMediaItemAt(Math.max(0, Math.min(count - 1, index))).mediaId;
    }

    private void remember(String id) {
        if (id == null) return;
        recent.remove(id);
        recent.add(id);
        Iterator<String> oldest = recent.iterator();
        while (recent.size() > RECENT_LIMIT && oldest.hasNext()) {
            oldest.next();
            oldest.remove();
        }
    }

    private void publishStatus() {
        currentStatus = enabled ? new Status(true, startId, cursor, wrapped) : DISABLED;
    }

    private static JSONObject fetchJson(String address) throws Exception {
        HttpURLConnection connection = (HttpURLConnection) new URL(address).openConnection();
        try {
            connection.setConnectTimeout(10_000);
            connection.setReadTimeout(15_000);
            connection.setInstanceFollowRedirects(false);
            connection.setRequestProperty("Accept", "application/json");
            connection.setRequestProperty("Referer", TrackMedia.BASE_URL);
            String userAgent = PlaybackService.webUserAgent();
            if (userAgent != null && !userAgent.trim().isEmpty()) {
                connection.setRequestProperty("User-Agent", userAgent);
            }
            String cookie = PlaybackService.webCookie();
            if (cookie != null && !cookie.trim().isEmpty()) {
                connection.setRequestProperty("Cookie", cookie);
            }
            int code = connection.getResponseCode();
            if (code < 200 || code >= 300) {
                // 503 + {"maintenance":true} lands here too: keep playing, back off.
                throw new IllegalStateException("HTTP " + code);
            }
            try (InputStream input = connection.getInputStream()) {
                ByteArrayOutputStream buffer = new ByteArrayOutputStream();
                byte[] chunk = new byte[8192];
                int read;
                while ((read = input.read(chunk)) != -1) {
                    buffer.write(chunk, 0, read);
                    if (buffer.size() > MAX_RESPONSE_BYTES) {
                        throw new IllegalStateException("Response too large");
                    }
                }
                return new JSONObject(new String(buffer.toByteArray(), StandardCharsets.UTF_8));
            }
        } finally {
            connection.disconnect();
        }
    }
}
