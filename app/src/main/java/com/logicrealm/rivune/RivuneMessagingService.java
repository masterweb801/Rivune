package com.logicrealm.rivune;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.media.AudioAttributes;
import android.net.Uri;
import android.os.Build;

import androidx.annotation.NonNull;

import com.google.firebase.messaging.FirebaseMessagingService;
import com.google.firebase.messaging.RemoteMessage;

import java.util.Map;
import java.util.regex.Pattern;

public class RivuneMessagingService extends FirebaseMessagingService {
    public static final String ACTION_UPDATE_AVAILABLE = "com.logicrealm.rivune.UPDATE_AVAILABLE";
    private static final String UPDATE_PREFS = "rivune_update_check";
    private static final String PREF_UPDATE_REQUIRED = "update_required";
    private static final String PREF_REQUIRED_VERSION = "required_version";
    private static final String PREF_REQUIRED_APK_URL = "required_apk_url";
    private static final String PREF_REQUIRED_APK_SHA256 = "required_apk_sha256";
    private static final String UPDATE_TOPIC = "rivune-updates";
    private static final Pattern VERSION_PATTERN = Pattern.compile("^[vV]?\\d+(?:\\.\\d+)*$");
    private static final String APK_PREFIX =
            "https://github.com/masterweb801/rivune/releases/download/";

    // Versioned IDs are intentional: Android locks a channel's sound after creation.
    public static final String CHANNEL_UPDATES = "rivune_updates_v2";
    public static final String CHANNEL_ANNOUNCEMENTS = "rivune_announcements_v2";
    public static final String CHANNEL_MAINTENANCE = "rivune_maintenance";
    public static final String CHANNEL_GENERAL = "rivune_general";

    public static void createNotificationChannels(Context context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return;
        NotificationManager manager =
                (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
        if (manager == null) return;

        Uri signatureSound = Uri.parse("android.resource://" + context.getPackageName()
                + "/" + R.raw.rivune_notification);
        AudioAttributes soundAttributes = new AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_NOTIFICATION)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                .build();

        NotificationChannel updates = new NotificationChannel(
                CHANNEL_UPDATES, "RIVUNE Updates", NotificationManager.IMPORTANCE_HIGH);
        updates.setDescription("Important RIVUNE app update notifications.");
        updates.setSound(signatureSound, soundAttributes);
        manager.createNotificationChannel(updates);

        NotificationChannel announcements = new NotificationChannel(
                CHANNEL_ANNOUNCEMENTS, "RIVUNE Announcements",
                NotificationManager.IMPORTANCE_DEFAULT);
        announcements.setDescription("News and announcements from RIVUNE.");
        announcements.setSound(signatureSound, soundAttributes);
        manager.createNotificationChannel(announcements);
        manager.createNotificationChannel(new NotificationChannel(
                CHANNEL_MAINTENANCE, "Maintenance", NotificationManager.IMPORTANCE_HIGH));
        manager.createNotificationChannel(new NotificationChannel(
                CHANNEL_GENERAL, "General", NotificationManager.IMPORTANCE_DEFAULT));
    }

    /** Subscribe to both topics; failures are recorded and retried on the next launch. */
    public static void subscribeToTopics(Context context) {
        final SharedPreferences prefs = context.getApplicationContext()
                .getSharedPreferences("rivune_notifications", Context.MODE_PRIVATE);
        for (final String topic : new String[]{UPDATE_TOPIC, "rivune-announcements"}) {
            com.google.firebase.messaging.FirebaseMessaging.getInstance()
                    .subscribeToTopic(topic)
                    .addOnCompleteListener(task -> prefs.edit()
                            .putBoolean("subscribed_" + topic, task.isSuccessful()).apply());
        }
    }

    @Override
    public void onNewToken(@NonNull String token) {
        // Topic membership is tied to the token; re-subscribe after rotation.
        subscribeToTopics(this);
    }

    @Override
    public void onMessageReceived(@NonNull RemoteMessage remoteMessage) {
        Map<String, String> data = remoteMessage.getData();
        if (data == null) data = java.util.Collections.emptyMap();
        RemoteMessage.Notification display = remoteMessage.getNotification();
        if (data.isEmpty() && display == null) return;

        String type = data.get("type");
        String category = data.get("category");
        boolean requestedUpdate = "update_required".equals(type)
                || "updates".equals(category);

        String title = clean(data.get("title"));
        String body = clean(data.get("body"));
        if (display != null) {
            // Foreground delivery of a notification-payload message.
            if (title.isEmpty()) title = clean(display.getTitle());
            if (body.isEmpty()) body = clean(display.getBody());
        }
        boolean updateRequired = requestedUpdate && persistMandatoryUpdate(data);
        if (requestedUpdate && !updateRequired) {
            // Never display an update-required notice unless a valid, newer
            // minimum version has actually been persisted on this device.
            return;
        }
        if (updateRequired) {
            title = title.isEmpty() ? "RIVUNE update required" : title;
            body = body.isEmpty()
                    ? "A new version is required. Open RIVUNE to update and continue listening."
                    : body;
            sendUpdateSignal();
        } else {
            if (title.isEmpty()) title = "RIVUNE";
            if (body.isEmpty()) body = "You have a new RIVUNE notification.";
        }

        showNotification(title, body, updateRequired, category);
    }

    private boolean persistMandatoryUpdate(Map<String, String> data) {
        String incomingVersion = clean(data.get("version"));
        if (!VERSION_PATTERN.matcher(incomingVersion).matches()) return false;

        SharedPreferences prefs = getSharedPreferences(UPDATE_PREFS, MODE_PRIVATE);
        String savedVersion = prefs.getString(PREF_REQUIRED_VERSION, "");
        String requiredVersion = incomingVersion;
        String apkUrl = clean(data.get("apk_url"));
        if (!apkUrl.toLowerCase(java.util.Locale.ROOT).startsWith(APK_PREFIX)) apkUrl = "";
        String apkSha256 = clean(data.get("apk_sha256"));
        if (!Pattern.matches("(?i)^[a-f0-9]{64}$", apkSha256)) apkSha256 = "";

        // FCM messages can arrive late or out of order. Never let an older
        // message lower an already-persisted minimum supported version.
        if (prefs.getBoolean(PREF_UPDATE_REQUIRED, false)
                && VERSION_PATTERN.matcher(savedVersion).matches()
                && compareVersions(savedVersion, incomingVersion) > 0) {
            requiredVersion = savedVersion;
            String savedApkUrl = clean(prefs.getString(PREF_REQUIRED_APK_URL, ""));
            if (!savedApkUrl.toLowerCase(java.util.Locale.ROOT).startsWith(APK_PREFIX)) {
                savedApkUrl = "";
            }
            // Keep the URL and checksum paired with the stricter saved version.
            apkUrl = savedApkUrl;
            apkSha256 = clean(prefs.getString(PREF_REQUIRED_APK_SHA256, ""));
        }

        try {
            PackageInfo info = getPackageManager().getPackageInfo(getPackageName(), 0);
            String installedVersion = info.versionName == null ? "" : info.versionName;
            if (compareVersions(installedVersion, requiredVersion) >= 0) {
                prefs.edit().putBoolean(PREF_UPDATE_REQUIRED, false)
                        .remove(PREF_REQUIRED_VERSION).remove(PREF_REQUIRED_APK_URL)
                        .remove(PREF_REQUIRED_APK_SHA256).apply();
                return false;
            }
        } catch (Exception ignored) {
            // If the installed version cannot be read, fail closed and retain the gate.
        }

        prefs.edit()
                .putBoolean(PREF_UPDATE_REQUIRED, true)
                .putString(PREF_REQUIRED_VERSION, requiredVersion)
                .putString(PREF_REQUIRED_APK_URL, apkUrl)
                .putString(PREF_REQUIRED_APK_SHA256, apkSha256)
                .apply();
        return true;
    }

    private void sendUpdateSignal() {
        Intent signal = new Intent(ACTION_UPDATE_AVAILABLE);
        signal.setPackage(getPackageName());
        sendBroadcast(signal);
    }

    private void showNotification(String title, String body, boolean updateRequired,
                                  String category) {
        createNotificationChannels(this);
        NotificationManager manager =
                (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (manager == null) return;

        String channelId = channelFor(updateRequired, category);
        Intent openApp = new Intent(this, MainActivity.class);
        openApp.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        PendingIntent contentIntent = PendingIntent.getActivity(
                this, 7001, openApp,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        Notification.Builder builder = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                ? new Notification.Builder(this, channelId)
                : new Notification.Builder(this);
        builder.setSmallIcon(R.drawable.ic_stat_rivune)
                .setColor(getResources().getColor(R.color.rivune_accent))
                .setContentTitle(title)
                .setContentText(body)
                .setStyle(new Notification.BigTextStyle().bigText(body))
                .setContentIntent(contentIntent)
                .setAutoCancel(true)
                .setCategory(updateRequired
                        ? Notification.CATEGORY_SYSTEM : Notification.CATEGORY_MESSAGE);

        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            Uri signatureSound = Uri.parse("android.resource://" + getPackageName()
                    + "/" + R.raw.rivune_notification);
            AudioAttributes soundAttributes = new AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_NOTIFICATION)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build();
            builder.setSound(signatureSound, soundAttributes);
            builder.setPriority(updateRequired
                    ? Notification.PRIORITY_HIGH : Notification.PRIORITY_DEFAULT);
        }

        int notificationId = (int) (System.currentTimeMillis() & 0x7fffffff);
        manager.notify(notificationId, builder.build());
    }

    private String channelFor(boolean updateRequired, String category) {
        if (updateRequired) return CHANNEL_UPDATES;
        if ("maintenance".equals(category)) return CHANNEL_MAINTENANCE;
        if ("announcement".equals(category) || "announcements".equals(category))
            return CHANNEL_ANNOUNCEMENTS;
        return CHANNEL_GENERAL;
    }

    private String clean(String value) {
        if (value == null) return "";
        String cleaned = value.trim();
        return cleaned.length() > 500 ? cleaned.substring(0, 500) : cleaned;
    }

    private int compareVersions(String installed, String required) {
        String[] left = installed.trim().replaceFirst("^[vV]", "").split("[.+-]", -1);
        String[] right = required.trim().replaceFirst("^[vV]", "").split("[.+-]", -1);
        for (int i = 0; i < Math.max(left.length, right.length); i++) {
            String a = i < left.length ? left[i] : "0";
            String b = i < right.length ? right[i] : "0";
            if (!a.matches("\\d+") || !b.matches("\\d+"))
                throw new IllegalArgumentException("Invalid numeric version");
            int result = Long.compare(Long.parseLong(a), Long.parseLong(b));
            if (result != 0) return result;
        }
        return 0;
    }
}
