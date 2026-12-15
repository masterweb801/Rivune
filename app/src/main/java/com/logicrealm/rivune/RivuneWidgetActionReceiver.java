package com.logicrealm.rivune;

import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.os.Handler;
import android.os.Looper;

import androidx.media3.common.Player;
import androidx.media3.session.MediaController;
import androidx.media3.session.SessionToken;

import com.google.common.util.concurrent.ListenableFuture;

import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Handles the widget's previous / play-pause / next buttons by sending the command to the
 * playback service's media session. Not exported: only the widget's own PendingIntents reach it.
 */
public final class RivuneWidgetActionReceiver extends BroadcastReceiver {
    static final String ACTION_PREVIOUS = "com.logicrealm.rivune.widget.PREVIOUS";
    static final String ACTION_PLAY_PAUSE = "com.logicrealm.rivune.widget.PLAY_PAUSE";
    static final String ACTION_NEXT = "com.logicrealm.rivune.widget.NEXT";

    /** Give the command time to reach the service before the controller is released. */
    private static final long RELEASE_DELAY_MS = 400L;
    private static final long TIMEOUT_MS = 8_000L;

    @Override
    public void onReceive(Context context, Intent intent) {
        final String action = intent == null ? null : intent.getAction();
        if (!ACTION_PREVIOUS.equals(action) && !ACTION_PLAY_PAUSE.equals(action)
                && !ACTION_NEXT.equals(action)) {
            return;
        }
        final Context app = context.getApplicationContext();
        final PendingResult pending = goAsync();
        final Handler handler = new Handler(Looper.getMainLooper());
        final AtomicBoolean finished = new AtomicBoolean(false);

        SessionToken token = new SessionToken(app, new ComponentName(app, PlaybackService.class));
        final ListenableFuture<MediaController> future =
                new MediaController.Builder(app, token).buildAsync();
        final Runnable finish = () -> {
            if (!finished.compareAndSet(false, true)) return;
            MediaController.releaseFuture(future);
            pending.finish();
        };
        future.addListener(() -> {
            try {
                apply(future.get(), action);
            } catch (Exception ignored) {
                // The service could not be reached; there is nothing to control.
            }
            handler.postDelayed(finish, RELEASE_DELAY_MS);
        }, handler::post);
        handler.postDelayed(finish, TIMEOUT_MS);
    }

    private static void apply(MediaController controller, String action) {
        if (controller.getMediaItemCount() == 0) return;
        switch (action) {
            case ACTION_PLAY_PAUSE: {
                int state = controller.getPlaybackState();
                boolean active = controller.getPlayWhenReady()
                        && state != Player.STATE_IDLE && state != Player.STATE_ENDED;
                if (active) {
                    controller.pause();
                } else {
                    if (state == Player.STATE_IDLE) controller.prepare(); // e.g. after an error
                    controller.play();
                }
                break;
            }
            case ACTION_NEXT:
                controller.seekToNextMediaItem();
                break;
            case ACTION_PREVIOUS:
                if (controller.hasPreviousMediaItem()) {
                    controller.seekToPreviousMediaItem();
                } else {
                    controller.seekTo(0L);
                }
                break;
            default:
                break;
        }
    }
}
