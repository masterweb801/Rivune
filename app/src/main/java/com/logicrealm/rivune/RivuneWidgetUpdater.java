package com.logicrealm.rivune;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapShader;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Shader;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;

import androidx.media3.common.MediaItem;
import androidx.media3.common.MediaMetadata;
import androidx.media3.common.Player;
import androidx.media3.common.util.BitmapLoader;

import com.google.common.util.concurrent.FutureCallback;
import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.ListenableFuture;

import java.util.Objects;
import java.util.concurrent.Executor;

/**
 * Service-side bridge to the home-screen widget: watches the player and mirrors the current
 * song, play state and artwork into {@link RivuneWidgetState}, then redraws the widget.
 */
final class RivuneWidgetUpdater implements Player.Listener {
    private static final int ARTWORK_SIZE_PX = 160;

    private final Context context;
    private final Player player;
    private final BitmapLoader bitmapLoader;
    private final Executor mainExecutor;
    private String loadedArtworkKey;
    private ListenableFuture<Bitmap> pendingArtwork;
    private String lastShown;

    RivuneWidgetUpdater(Context context, Player player, BitmapLoader bitmapLoader) {
        this.context = context.getApplicationContext();
        this.player = player;
        this.bitmapLoader = bitmapLoader;
        Handler handler = new Handler(Looper.getMainLooper());
        this.mainExecutor = handler::post;
    }

    void start() {
        player.addListener(this);
        push();
    }

    void release() {
        player.removeListener(this);
        cancelArtwork();
        RivuneWidgetState.clear();
        RivuneWidgetProvider.refresh(context);
    }

    @Override
    public void onEvents(Player changedPlayer, Player.Events events) {
        if (events.containsAny(
                Player.EVENT_MEDIA_ITEM_TRANSITION,
                Player.EVENT_IS_PLAYING_CHANGED,
                Player.EVENT_PLAY_WHEN_READY_CHANGED,
                Player.EVENT_PLAYBACK_STATE_CHANGED,
                Player.EVENT_MEDIA_METADATA_CHANGED,
                Player.EVENT_TIMELINE_CHANGED)) {
            push();
        }
    }

    private void push() {
        MediaItem item = player.getCurrentMediaItem();
        boolean hasMedia = item != null;
        MediaMetadata metadata = hasMedia ? player.getMediaMetadata() : MediaMetadata.EMPTY;
        int state = player.getPlaybackState();
        boolean playing = hasMedia && player.getPlayWhenReady()
                && state != Player.STATE_IDLE && state != Player.STATE_ENDED;

        String title = metadata.title == null ? "" : metadata.title.toString();
        String artist = metadata.artist == null ? "" : metadata.artist.toString();
        Uri artworkUri = hasMedia ? metadata.artworkUri : null;
        String key = artworkUri == null ? null : artworkUri.toString();

        // Queue top-ups from shuffle fire many events; only redraw when something visible changed.
        String shown = hasMedia + "|" + playing + "|" + title + "|" + artist + "|" + key;
        if (shown.equals(lastShown)) return;
        lastShown = shown;

        RivuneWidgetState.set(hasMedia, playing, title, artist);
        if (!Objects.equals(key, loadedArtworkKey)) {
            loadedArtworkKey = key;
            cancelArtwork();
            RivuneWidgetState.setArtwork(null);
            if (artworkUri != null) loadArtwork(artworkUri, key);
        }
        RivuneWidgetProvider.refresh(context);
    }

    private void loadArtwork(Uri uri, final String key) {
        final ListenableFuture<Bitmap> future = bitmapLoader.loadBitmap(uri);
        pendingArtwork = future;
        Futures.addCallback(future, new FutureCallback<Bitmap>() {
            @Override
            public void onSuccess(Bitmap result) {
                if (!Objects.equals(key, loadedArtworkKey) || result == null) return;
                RivuneWidgetState.setArtwork(roundedSquare(result));
                RivuneWidgetProvider.refresh(context);
            }

            @Override
            public void onFailure(Throwable error) {
                // Keep the default logo; the widget works fine without artwork.
            }
        }, mainExecutor);
    }

    private void cancelArtwork() {
        if (pendingArtwork != null) {
            pendingArtwork.cancel(false);
            pendingArtwork = null;
        }
    }

    /** Center-crops to a square, shrinks it (RemoteViews payloads are size-limited) and rounds the corners. */
    private static Bitmap roundedSquare(Bitmap source) {
        int side = Math.min(source.getWidth(), source.getHeight());
        if (side <= 0) return source;
        Bitmap square = Bitmap.createBitmap(source,
                (source.getWidth() - side) / 2, (source.getHeight() - side) / 2, side, side);
        int target = Math.min(ARTWORK_SIZE_PX, side);
        Bitmap scaled = Bitmap.createScaledBitmap(square, target, target, true);
        Bitmap output = Bitmap.createBitmap(target, target, Bitmap.Config.ARGB_8888);
        Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
        paint.setShader(new BitmapShader(scaled, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP));
        float radius = target * 0.18f;
        new Canvas(output).drawRoundRect(new RectF(0f, 0f, target, target), radius, radius, paint);
        return output;
    }
}
