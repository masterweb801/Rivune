package com.logicrealm.rivune;

import android.os.Handler;
import android.os.Looper;

import androidx.media3.common.Player;
import androidx.media3.exoplayer.ExoPlayer;

/**
 * Service-owned sleep timer. It lives next to the player so it keeps working with the screen
 * off or the Activity gone. Two modes: a countdown that fades the volume out and pauses, and
 * "end of track" which pauses when the current item finishes.
 */
final class SleepTimer implements Player.Listener {
    static final String CMD_SET = "com.logicrealm.rivune.sleep.SET";
    static final String ARG_MODE = "mode";            // "off" | "duration" | "end"
    static final String ARG_DURATION_MS = "durationMs";

    private static final long MAX_DURATION_MS = 12L * 60 * 60 * 1000;
    private static final long FADE_MS = 10_000L;
    private static final long FADE_STEP_MS = 250L;

    /** Immutable snapshot readable from any thread. */
    static final class Status {
        final boolean active;
        final boolean endOfTrack;
        final long endsAtWallClockMs;

        Status(boolean active, boolean endOfTrack, long endsAtWallClockMs) {
            this.active = active;
            this.endOfTrack = endOfTrack;
            this.endsAtWallClockMs = endsAtWallClockMs;
        }
    }

    private static final Status OFF = new Status(false, false, 0L);
    private static volatile Status currentStatus = OFF;

    static Status status() {
        return currentStatus;
    }

    private final ExoPlayer player;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private long endsAtUptimeMs;
    private boolean endOfTrackMode;
    private boolean fading;
    private float volumeBeforeFade = 1f;

    SleepTimer(ExoPlayer player) {
        this.player = player;
    }

    void set(String mode, long durationMs) {
        cancel();
        if ("end".equals(mode)) {
            endOfTrackMode = true;
            player.setPauseAtEndOfMediaItems(true);
            currentStatus = new Status(true, true, 0L);
        } else if ("duration".equals(mode) && durationMs > 0) {
            long clamped = Math.min(durationMs, MAX_DURATION_MS);
            endsAtUptimeMs = android.os.SystemClock.uptimeMillis() + clamped;
            currentStatus = new Status(true, false, System.currentTimeMillis() + clamped);
            handler.postDelayed(fadeStart, Math.max(0L, clamped - FADE_MS));
        }
    }

    void cancel() {
        handler.removeCallbacks(fadeStart);
        handler.removeCallbacks(fadeStep);
        if (fading) {
            player.setVolume(volumeBeforeFade);
            fading = false;
        }
        if (endOfTrackMode) {
            player.setPauseAtEndOfMediaItems(false);
            endOfTrackMode = false;
        }
        currentStatus = OFF;
    }

    void release() {
        cancel();
    }

    private final Runnable fadeStart = new Runnable() {
        @Override
        public void run() {
            if (!player.isPlaying()) {
                // Nothing audible to fade: just finish when the time is up.
                handler.postDelayed(fadeStep, Math.max(0L,
                        endsAtUptimeMs - android.os.SystemClock.uptimeMillis()));
                return;
            }
            volumeBeforeFade = player.getVolume();
            fading = true;
            fadeStep.run();
        }
    };

    private final Runnable fadeStep = new Runnable() {
        @Override
        public void run() {
            long remaining = endsAtUptimeMs - android.os.SystemClock.uptimeMillis();
            if (remaining <= 0L) {
                finish();
                return;
            }
            if (fading) {
                float fraction = Math.min(1f, Math.max(0f, remaining / (float) FADE_MS));
                player.setVolume(volumeBeforeFade * fraction);
            }
            handler.postDelayed(this, Math.min(FADE_STEP_MS, remaining));
        }
    };

    private void finish() {
        handler.removeCallbacks(fadeStart);
        handler.removeCallbacks(fadeStep);
        player.pause();
        if (fading) {
            player.setVolume(volumeBeforeFade);
            fading = false;
        }
        currentStatus = OFF;
    }

    @Override
    public void onPlayWhenReadyChanged(boolean playWhenReady, int reason) {
        if (endOfTrackMode && !playWhenReady
                && reason == Player.PLAY_WHEN_READY_CHANGE_REASON_END_OF_MEDIA_ITEM) {
            player.setPauseAtEndOfMediaItems(false);
            endOfTrackMode = false;
            currentStatus = OFF;
        }
    }
}
