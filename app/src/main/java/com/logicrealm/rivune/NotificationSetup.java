package com.logicrealm.rivune;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.provider.Settings;

import androidx.core.app.NotificationManagerCompat;

/**
 * Keeps notifications deliverable the way production apps do: asks for the
 * Android 13+ permission with a rationale, sends users to system settings after
 * a permanent denial.
 * Every prompt is rate-limited so it never nags.
 */
final class NotificationSetup {
    static final int REQUEST_POST_NOTIFICATIONS = 7101;
    private static final String PREFS = "rivune_notifications";
    private static final String KEY_REQUESTS = "permission_requests";
    private static final String KEY_LAST_SETTINGS_PROMPT = "settings_prompt_at";
    private static final long SETTINGS_PROMPT_INTERVAL_MS = 7L * 24 * 60 * 60 * 1000;
    private static boolean checkedThisProcess;

    private NotificationSetup() { }

    /** Call once the trusted page has loaded. Safe to call repeatedly. */
    static void onAppReady(Activity activity) {
        if (checkedThisProcess || activity == null || activity.isFinishing()
                || activity.isDestroyed()) return;
        checkedThisProcess = true;
        SharedPreferences prefs = activity.getSharedPreferences(PREFS, Context.MODE_PRIVATE);

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
                && activity.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED) {
            int requests = prefs.getInt(KEY_REQUESTS, 0);
            if (requests == 0) {
                ask(activity, prefs);
            } else if (activity.shouldShowRequestPermissionRationale(
                    android.Manifest.permission.POST_NOTIFICATIONS)) {
                // Denied once: explain why, then ask again.
                if (settingsPromptDue(prefs)) {
                    markSettingsPrompt(prefs);
                    new AlertDialog.Builder(activity)
                            .setTitle("Turn on notifications?")
                            .setMessage("RIVUNE uses notifications for important updates and "
                                    + "announcements. You can change this any time.")
                            .setPositiveButton("Allow", (d, w) -> ask(activity, prefs))
                            .setNegativeButton("Not now", null).show();
                }
            } else {
                promptOpenSettings(activity, prefs);
            }
            return;
        }

        if (!NotificationManagerCompat.from(activity).areNotificationsEnabled()) {
            promptOpenSettings(activity, prefs);
        }
    }

    static void onPermissionResult(Activity activity, int requestCode, int[] results) {
        if (requestCode != REQUEST_POST_NOTIFICATIONS || activity == null) return;
        boolean granted = results != null && results.length > 0
                && results[0] == PackageManager.PERMISSION_GRANTED;
        if (granted) {
            RivuneMessagingService.createNotificationChannels(activity);
            RivuneMessagingService.subscribeToTopics(activity);
        }
    }

    private static void ask(Activity activity, SharedPreferences prefs) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return;
        prefs.edit().putInt(KEY_REQUESTS, prefs.getInt(KEY_REQUESTS, 0) + 1).apply();
        activity.requestPermissions(
                new String[]{android.Manifest.permission.POST_NOTIFICATIONS},
                REQUEST_POST_NOTIFICATIONS);
    }

    private static boolean settingsPromptDue(SharedPreferences prefs) {
        long last = prefs.getLong(KEY_LAST_SETTINGS_PROMPT, 0L);
        return System.currentTimeMillis() - last > SETTINGS_PROMPT_INTERVAL_MS;
    }

    private static void markSettingsPrompt(SharedPreferences prefs) {
        prefs.edit().putLong(KEY_LAST_SETTINGS_PROMPT, System.currentTimeMillis()).apply();
    }

    private static void promptOpenSettings(Activity activity, SharedPreferences prefs) {
        if (!settingsPromptDue(prefs)) return;
        markSettingsPrompt(prefs);
        new AlertDialog.Builder(activity)
                .setTitle("Notifications are off")
                .setMessage("Turn on notifications for RIVUNE to receive important updates "
                        + "and announcements.")
                .setPositiveButton("Open settings", (d, w) -> openNotificationSettings(activity))
                .setNegativeButton("Not now", null).show();
    }

    static void openNotificationSettings(Activity activity) {
        try {
            Intent intent = new Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                    .putExtra(Settings.EXTRA_APP_PACKAGE, activity.getPackageName());
            activity.startActivity(intent);
        } catch (Exception e) {
            openAppDetails(activity);
        }
    }

    private static void openAppDetails(Activity activity) {
        try {
            activity.startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.parse("package:" + activity.getPackageName())));
        } catch (Exception ignored) { }
    }
}
