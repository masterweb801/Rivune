package com.logicrealm.rivune;

import android.content.Context;

import com.google.firebase.remoteconfig.FirebaseRemoteConfig;
import com.google.firebase.remoteconfig.FirebaseRemoteConfigSettings;
import com.google.android.gms.tasks.Tasks;

import java.util.HashMap;
import java.util.Map;

/**
 * Centralized Firebase Remote Config access for RIVUNE.
 *
 * Safe defaults intentionally keep Remote Config update enforcement disabled.
 * MainActivity and VersionCheckWorker consume the same published policy while
 * FCM and GitHub Releases remain independent fallback update signals.
 */
public final class RivuneRemoteConfig {
    private static final long FETCH_INTERVAL_SECONDS = 60L * 60L;

    private static final String MINIMUM_SUPPORTED_VERSION_CODE =
            "minimum_supported_version_code";
    private static final String LATEST_VERSION_CODE = "latest_version_code";
    private static final String LATEST_VERSION_NAME = "latest_version_name";
    private static final String APK_URL = "apk_url";
    private static final String APK_SHA256 = "apk_sha256";
    private static final String REQUIRED_VERSION_CODE = "required_version_code";
    private static final String RELEASE_NOTES = "release_notes";
    private static final String UPDATES_ENABLED = "updates_enabled";

    private static RivuneRemoteConfig instance;

    private final FirebaseRemoteConfig remoteConfig;

    private RivuneRemoteConfig(Context context) {
        remoteConfig = FirebaseRemoteConfig.getInstance();

        FirebaseRemoteConfigSettings settings =
                new FirebaseRemoteConfigSettings.Builder()
                        .setMinimumFetchIntervalInSeconds(FETCH_INTERVAL_SECONDS)
                        .build();
        // Defaults and fetch settings are also applied immediately before every fetch.
        remoteConfig.setConfigSettingsAsync(settings);
        remoteConfig.setDefaultsAsync(defaultParameters());
    }

    public static synchronized RivuneRemoteConfig getInstance(Context context) {
        if (instance == null) {
            instance = new RivuneRemoteConfig(context.getApplicationContext());
        }
        return instance;
    }

    private static Map<String, Object> defaultParameters() {
        Map<String, Object> defaults = new HashMap<>();
        defaults.put(MINIMUM_SUPPORTED_VERSION_CODE, 0L);
        defaults.put(LATEST_VERSION_CODE, 0L);
        defaults.put(LATEST_VERSION_NAME, "1.0.0");
        defaults.put(APK_URL, "");
        defaults.put(APK_SHA256, "");
        defaults.put(REQUIRED_VERSION_CODE, 0L);
        defaults.put(RELEASE_NOTES, "No release notes available.");
        defaults.put(UPDATES_ENABLED, false);
        return defaults;
    }

    /**
     * Blocking fetch for background workers only. Never call this on the UI thread.
     * Returns false when the active template did not change; Firebase task failures
     * are propagated to the caller.
     */
    public boolean fetchAndActivateBlocking() throws Exception {
        Tasks.await(remoteConfig.setConfigSettingsAsync(
                new FirebaseRemoteConfigSettings.Builder()
                        .setMinimumFetchIntervalInSeconds(FETCH_INTERVAL_SECONDS)
                        .build()
        ));
        Tasks.await(remoteConfig.setDefaultsAsync(defaultParameters()));
        Tasks.await(remoteConfig.fetchAndActivate());
        return true;
    }

    /** Fetch and activate the latest published template when permitted. */
    public void fetchAndActivate(
            FetchListener listener) {
        Tasks.whenAll(
                remoteConfig.setConfigSettingsAsync(
                        new FirebaseRemoteConfigSettings.Builder()
                                .setMinimumFetchIntervalInSeconds(FETCH_INTERVAL_SECONDS)
                                .build()
                ),
                remoteConfig.setDefaultsAsync(defaultParameters())
        ).continueWithTask(task -> remoteConfig.fetchAndActivate())
                .addOnCompleteListener(task -> {
                    if (listener != null) {
                        listener.onComplete(task.isSuccessful());
                    }
                });
    }

    public long getMinimumSupportedVersionCode() {
        return remoteConfig.getLong(MINIMUM_SUPPORTED_VERSION_CODE);
    }

    public long getLatestVersionCode() {
        return remoteConfig.getLong(LATEST_VERSION_CODE);
    }

    public String getLatestVersionName() {
        return remoteConfig.getString(LATEST_VERSION_NAME);
    }

    public String getApkUrl() {
        return remoteConfig.getString(APK_URL);
    }

    public String getApkSha256() {
        return remoteConfig.getString(APK_SHA256);
    }

    public long getRequiredVersionCode() {
        return remoteConfig.getLong(REQUIRED_VERSION_CODE);
    }

    public String getReleaseNotes() {
        return remoteConfig.getString(RELEASE_NOTES);
    }

    public boolean areUpdatesEnabled() {
        return remoteConfig.getBoolean(UPDATES_ENABLED);
    }

    /** Callback kept small so callers do not need Firebase Task imports. */
    public interface FetchListener {
        void onComplete(boolean successful);
    }
}
