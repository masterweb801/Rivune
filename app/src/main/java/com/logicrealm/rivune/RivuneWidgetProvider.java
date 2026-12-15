package com.logicrealm.rivune;

import android.app.PendingIntent;
import android.appwidget.AppWidgetManager;
import android.appwidget.AppWidgetProvider;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.Bundle;
import android.util.SizeF;
import android.view.View;
import android.widget.RemoteViews;

import java.util.HashMap;
import java.util.Map;

/**
 * Resizable "now playing" home-screen widget. One row shows a compact bar; two or more rows
 * show larger artwork and controls. Playback itself is owned by {@link PlaybackService}.
 */
public final class RivuneWidgetProvider extends AppWidgetProvider {
    /** Below this height (dp) the compact layout is used. */
    private static final int LARGE_MIN_HEIGHT_DP = 110;

    @Override
    public void onUpdate(Context context, AppWidgetManager manager, int[] appWidgetIds) {
        for (int id : appWidgetIds) {
            manager.updateAppWidget(id, build(context, manager, id));
        }
    }

    @Override
    public void onAppWidgetOptionsChanged(Context context, AppWidgetManager manager,
            int appWidgetId, Bundle newOptions) {
        manager.updateAppWidget(appWidgetId, build(context, manager, appWidgetId));
    }

    /** Redraws every placed widget from the current {@link RivuneWidgetState}. */
    static void refresh(Context context) {
        Context app = context.getApplicationContext();
        AppWidgetManager manager = AppWidgetManager.getInstance(app);
        int[] ids = manager.getAppWidgetIds(new ComponentName(app, RivuneWidgetProvider.class));
        for (int id : ids) {
            manager.updateAppWidget(id, build(app, manager, id));
        }
    }

    private static RemoteViews build(Context context, AppWidgetManager manager, int appWidgetId) {
        RivuneWidgetState.Snapshot state = RivuneWidgetState.snapshot();
        RemoteViews compact = bind(context, R.layout.widget_rivune_compact, state);
        RemoteViews large = bind(context, R.layout.widget_rivune_large, state);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            // Android 12+: the launcher picks the layout that fits the widget's current size.
            Map<SizeF, RemoteViews> sizes = new HashMap<>();
            sizes.put(new SizeF(180f, 40f), compact);
            sizes.put(new SizeF(180f, LARGE_MIN_HEIGHT_DP), large);
            return new RemoteViews(sizes);
        }
        Bundle options = manager.getAppWidgetOptions(appWidgetId);
        int minHeight = options == null ? 0
                : options.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT, 0);
        return minHeight >= LARGE_MIN_HEIGHT_DP ? large : compact;
    }

    private static RemoteViews bind(Context context, int layout, RivuneWidgetState.Snapshot state) {
        RemoteViews views = new RemoteViews(context.getPackageName(), layout);

        views.setTextViewText(R.id.widget_title,
                state.hasMedia && !state.title.isEmpty() ? state.title : "RIVUNE");
        views.setTextViewText(R.id.widget_artist,
                state.hasMedia ? state.artist : context.getString(R.string.widget_idle_hint));
        if (state.hasMedia && state.artwork != null) {
            views.setImageViewBitmap(R.id.widget_art, state.artwork);
        } else {
            views.setImageViewResource(R.id.widget_art, R.mipmap.ic_launcher);
        }

        boolean playing = state.hasMedia && state.playing;
        views.setImageViewResource(R.id.widget_play,
                playing ? R.drawable.ic_widget_pause : R.drawable.ic_widget_play);
        views.setContentDescription(R.id.widget_play,
                context.getString(playing ? R.string.widget_cd_pause : R.string.widget_cd_play));

        // Tapping the widget body opens the app.
        views.setOnClickPendingIntent(R.id.widget_root, PendingIntent.getActivity(
                context, 10, new Intent(context, MainActivity.class)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE));

        if (state.hasMedia) {
            views.setViewVisibility(R.id.widget_prev, View.VISIBLE);
            views.setViewVisibility(R.id.widget_next, View.VISIBLE);
            views.setOnClickPendingIntent(R.id.widget_prev,
                    transport(context, RivuneWidgetActionReceiver.ACTION_PREVIOUS, 11));
            views.setOnClickPendingIntent(R.id.widget_play,
                    transport(context, RivuneWidgetActionReceiver.ACTION_PLAY_PAUSE, 12));
            views.setOnClickPendingIntent(R.id.widget_next,
                    transport(context, RivuneWidgetActionReceiver.ACTION_NEXT, 13));
        } else {
            // Nothing is queued: previous/next have no meaning, and play opens the app in shuffle.
            views.setViewVisibility(R.id.widget_prev, View.INVISIBLE);
            views.setViewVisibility(R.id.widget_next, View.INVISIBLE);
            views.setOnClickPendingIntent(R.id.widget_play, PendingIntent.getActivity(
                    context, 14, new Intent(context, MainActivity.class)
                            .setAction(MainActivity.ACTION_WIDGET_SHUFFLE)
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE));
        }
        return views;
    }

    private static PendingIntent transport(Context context, String action, int requestCode) {
        Intent intent = new Intent(context, RivuneWidgetActionReceiver.class).setAction(action);
        return PendingIntent.getBroadcast(context, requestCode, intent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }
}
