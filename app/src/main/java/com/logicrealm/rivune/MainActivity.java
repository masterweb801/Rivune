package com.logicrealm.rivune;

import androidx.activity.ComponentActivity;
import androidx.activity.OnBackPressedCallback;
import androidx.core.content.FileProvider;
import android.content.ActivityNotFoundException;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.IntentFilter;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.Uri;
import android.net.NetworkCapabilities;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.media.AudioAttributes;
import android.media.MediaPlayer;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.PixelCopy;
import android.view.View;
import android.view.WindowInsets;
import android.webkit.CookieManager;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import com.google.firebase.messaging.FirebaseMessaging;

import androidx.work.Constraints;
import androidx.work.ExistingPeriodicWorkPolicy;
import androidx.work.ExistingWorkPolicy;
import androidx.work.NetworkType;
import androidx.work.OneTimeWorkRequest;
import androidx.work.PeriodicWorkRequest;
import androidx.work.WorkManager;

import java.security.SecureRandom;
import java.security.MessageDigest;
import java.io.File;
import java.io.FileOutputStream;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;

public class MainActivity extends ComponentActivity {

    private static final String START_URL = "https://rivune.page.gd/";

    /** Sent by the home-screen widget's play button when nothing is queued. */
    static final String ACTION_WIDGET_SHUFFLE = "com.logicrealm.rivune.WIDGET_SHUFFLE";

    // Login runs in the system browser and returns through rivune://auth?code=...
    private static final String AUTH_PREFS = "rivune_auth";
    private static final String PREF_AUTH_NONCE = "nonce";
    private static final String PREF_AUTH_NONCE_AT = "nonce_at";
    private static final long AUTH_NONCE_TTL_MS = 10 * 60 * 1000L;
    private static final Pattern AUTH_CODE = Pattern.compile("[0-9a-f]{64}");
    private static final Pattern AUTH_PROFILE = Pattern.compile("[A-Za-z0-9_-]{0,2000}");
    private static final int REQUEST_FILE_CHOOSER = 4101;
    private static final int REQUEST_SONG_PICK = 4102;
    private String pendingStartUrl;
    private ValueCallback<Uri[]> fileChooserCallback;
    private static final String LATEST_RELEASE_API =
            "https://api.github.com/repos/masterweb801/Rivune/releases/latest";
    private static final String LATEST_RELEASE_PAGE =
            "https://github.com/masterweb801/Rivune/releases/latest";
    private static final String UPDATE_PREFS = "rivune_update_check";
    private static final String PREF_LAST_CHECK = "last_successful_check";
    private static final String PREF_LATEST_VERSION = "latest_version";
    private static final String PREF_APK_URL = "latest_apk_url";
    private static final String PREF_UPDATE_REQUIRED = "update_required";
    private static final String PREF_REQUIRED_VERSION = "required_version";
    private static final String PREF_REMOTE_UPDATE_REQUIRED = "remote_update_required";
    private static final String PREF_REMOTE_REQUIRED_VERSION_CODE = "remote_required_version_code";
    private static final String PREF_REMOTE_REQUIRED_VERSION = "remote_required_version";
    private static final String PREF_REMOTE_APK_URL = "remote_apk_url";
    private static final String PREF_REMOTE_APK_SHA256 = "remote_apk_sha256";
    private static final String PREF_REQUIRED_APK_URL = "required_apk_url";
    private static final String PREF_REQUIRED_APK_SHA256 = "required_apk_sha256";
    private static final String PREF_INITIAL_WORK_SCHEDULED = "initial_work_scheduled";
    private static final String ACTION_UPDATE_AVAILABLE = "com.logicrealm.rivune.UPDATE_AVAILABLE";
    private static final long UPDATE_CHECK_INTERVAL_MS = 24L * 60L * 60L * 1000L;
    private static final long MAX_VERIFIED_APK_BYTES = 100L * 1024L * 1024L;

    private FrameLayout root;
    private WebView webView;
    private NativePlaybackBridge playbackBridge;
    private SharedSongBridge sharedSongs;
    private ShareSongScreen shareScreen;
    static final String ACTION_VOICE_SEARCH = "com.logicrealm.rivune.action.VOICE_SEARCH";
    static final String EXTRA_QUERY = "query";
    static final String ACTION_MEDIA_PLAY_FROM_SEARCH = "android.media.action.MEDIA_PLAY_FROM_SEARCH";
    private String pendingVoiceQuery;
    private boolean pageLoaded;
    private View splashView;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private boolean updateCheckRunning;
    private boolean updateReceiverRegistered;
    private boolean startupSoundPlayed;
    private boolean startupSoundFinished = true;
    private boolean splashPageLoaded;
    private MediaPlayer startupPlayer;
    private View offlineView;
    private final BroadcastReceiver updateReceiver = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) {
            if (ACTION_UPDATE_AVAILABLE.equals(intent.getAction())) {
                refreshRemoteConfig();
                boolean stillBlocked = showSavedMandatoryUpdate();
                if (!stillBlocked && webView == null && root != null) openRivune();
            }
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        getOnBackPressedDispatcher().addCallback(this, new OnBackPressedCallback(true) {
            @Override public void handleOnBackPressed() {
                handleSystemBack();
            }
        });

        root = new FrameLayout(this);
        root.setBackgroundColor(getColorCompat(R.color.rivune_midnight));
        root.setClipToPadding(false);
        setContentView(root);
        applySafeAreaInsets();
        RivuneMessagingService.createNotificationChannels(this);
        // Updates and announcements are separate topics; this also records success
        // and is retried on every launch until FCM confirms the subscription.
        RivuneMessagingService.subscribeToTopics(this);

        scheduleVersionChecks();
        refreshRemoteConfig();
        sharedSongs = new SharedSongBridge(this);
        shareScreen = new ShareSongScreen(this, sharedSongs);
        sharedSongs.setScreen(shareScreen);
        handleAuthIntent(getIntent());
        handleVoiceSearch(getIntent());
        if (!showSavedMandatoryUpdate()) openRivune();
    }

    /** Start an immediate first check and then a network-constrained daily check. */
    private void scheduleVersionChecks() {
        Constraints constraints = new Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED).build();
        PeriodicWorkRequest daily = new PeriodicWorkRequest.Builder(
                VersionCheckWorker.class, 24, TimeUnit.HOURS)
                .setConstraints(constraints).build();
        WorkManager.getInstance(this).enqueueUniquePeriodicWork(
                "rivune-daily-version-check", ExistingPeriodicWorkPolicy.KEEP, daily);
        SharedPreferences prefs = getSharedPreferences(UPDATE_PREFS, MODE_PRIVATE);
        if (!prefs.getBoolean(PREF_INITIAL_WORK_SCHEDULED, false)) {
            OneTimeWorkRequest first = new OneTimeWorkRequest.Builder(VersionCheckWorker.class)
                    .setConstraints(constraints).build();
            WorkManager.getInstance(this).enqueueUniqueWork(
                    "rivune-first-version-check", ExistingWorkPolicy.KEEP, first);
            prefs.edit().putBoolean(PREF_INITIAL_WORK_SCHEDULED, true).apply();
        }
    }

    /**
     * Fetch the published Remote Config policy without blocking app startup.
     * The console switch remains the master enable/disable control.
     */
    private void refreshRemoteConfig() {
        RivuneRemoteConfig.getInstance(getApplicationContext()).fetchAndActivate(success -> {
            if (!success) return;
            RivuneRemoteConfig config = RivuneRemoteConfig.getInstance(getApplicationContext());
            SharedPreferences prefs = getSharedPreferences(UPDATE_PREFS, MODE_PRIVATE);
            if (!config.areUpdatesEnabled()) {
                prefs.edit().putBoolean(PREF_REMOTE_UPDATE_REQUIRED, false)
                        .putLong(PREF_REMOTE_REQUIRED_VERSION_CODE, 0L)
                        .remove(PREF_REMOTE_REQUIRED_VERSION)
                        .remove(PREF_REMOTE_APK_URL)
                        .remove(PREF_REMOTE_APK_SHA256).apply();
                showSavedMandatoryUpdate();
                return;
            }

            long requiredCode = Math.max(
                    config.getMinimumSupportedVersionCode(),
                    Math.max(config.getRequiredVersionCode(), config.getLatestVersionCode())
            );
            try {
                android.content.pm.PackageInfo packageInfo =
                        getPackageManager().getPackageInfo(getPackageName(), 0);
                long installedCode = Build.VERSION.SDK_INT >= Build.VERSION_CODES.P
                        ? packageInfo.getLongVersionCode() : packageInfo.versionCode;
                boolean required = requiredCode > 0L && installedCode < requiredCode;
                SharedPreferences.Editor edit = prefs.edit()
                        .putBoolean(PREF_REMOTE_UPDATE_REQUIRED, required)
                        .putLong(PREF_REMOTE_REQUIRED_VERSION_CODE, required ? requiredCode : 0L);
                if (required) {
                    String versionName = config.getLatestVersionName();
                    if (versionName == null || versionName.trim().isEmpty()) {
                        versionName = "version code " + requiredCode;
                    }
                    edit.putString(PREF_REMOTE_REQUIRED_VERSION, versionName)
                            .putString(PREF_REMOTE_APK_URL, config.getApkUrl())
                            .putString(PREF_REMOTE_APK_SHA256, config.getApkSha256());
                } else {
                    edit.remove(PREF_REMOTE_REQUIRED_VERSION).remove(PREF_REMOTE_APK_URL)
                            .remove(PREF_REMOTE_APK_SHA256);
                }
                edit.apply();
                showSavedMandatoryUpdate();
            } catch (Exception ignored) {
                // A failed local version read must not silently change the saved policy.
            }
        });
    }

    /** Queue an immediate retry without changing the daily periodic schedule. */
    private void enqueueImmediateVersionCheck() {
        Constraints constraints = new Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED).build();
        OneTimeWorkRequest request = new OneTimeWorkRequest.Builder(VersionCheckWorker.class)
                .setConstraints(constraints).build();
        WorkManager.getInstance(this).enqueueUniqueWork(
                "rivune-manual-version-check", ExistingWorkPolicy.REPLACE, request);
    }

    /** A detected mandatory update remains enforced across app restarts. */
    private boolean showSavedMandatoryUpdate() {
        SharedPreferences prefs = getSharedPreferences(UPDATE_PREFS, MODE_PRIVATE);
        boolean fcmOrGitHubRequired = prefs.getBoolean(PREF_UPDATE_REQUIRED, false);
        boolean remoteRequired = prefs.getBoolean(PREF_REMOTE_UPDATE_REQUIRED, false);
        if (!fcmOrGitHubRequired && !remoteRequired) return false;

        String legacyVersion = prefs.getString(PREF_REQUIRED_VERSION, "");
        String remoteVersion = prefs.getString(PREF_REMOTE_REQUIRED_VERSION, "");
        String legacyApk = prefs.getString(PREF_REQUIRED_APK_URL, "");
        String remoteApk = prefs.getString(PREF_REMOTE_APK_URL, "");
        try {
            android.content.pm.PackageInfo packageInfo =
                    getPackageManager().getPackageInfo(getPackageName(), 0);
            long installedCode = Build.VERSION.SDK_INT >= Build.VERSION_CODES.P
                    ? packageInfo.getLongVersionCode() : packageInfo.versionCode;
            long remoteRequiredCode = prefs.getLong(PREF_REMOTE_REQUIRED_VERSION_CODE, 0L);

            boolean remoteStillRequired = remoteRequired
                    && remoteRequiredCode > 0L && installedCode < remoteRequiredCode;
            boolean legacyStillRequired = fcmOrGitHubRequired
                    && legacyVersion != null && !legacyVersion.isEmpty()
                    && compareVersions(packageInfo.versionName, legacyVersion) < 0;

            if (!remoteStillRequired && !legacyStillRequired) {
                prefs.edit().putBoolean(PREF_REMOTE_UPDATE_REQUIRED, false)
                        .putLong(PREF_REMOTE_REQUIRED_VERSION_CODE, 0L)
                        .remove(PREF_REMOTE_REQUIRED_VERSION).remove(PREF_REMOTE_APK_URL)
                        .remove(PREF_REMOTE_APK_SHA256)
                        .putBoolean(PREF_UPDATE_REQUIRED, false)
                        .remove(PREF_REQUIRED_VERSION).remove(PREF_REQUIRED_APK_URL)
                        .remove(PREF_REQUIRED_APK_SHA256)
                        .apply();
                return false;
            }

            String requiredVersion = remoteStillRequired ? remoteVersion : legacyVersion;
            String apkUrl = remoteStillRequired ? remoteApk : legacyApk;
            String apkSha256 = remoteStillRequired
                    ? prefs.getString(PREF_REMOTE_APK_SHA256, "")
                    : prefs.getString(PREF_REQUIRED_APK_SHA256, "");
            if (remoteStillRequired && legacyStillRequired
                    && compareVersions(legacyVersion, remoteVersion) > 0) {
                requiredVersion = legacyVersion;
                apkUrl = legacyApk;
                apkSha256 = prefs.getString(PREF_REQUIRED_APK_SHA256, "");
            }
            if (requiredVersion == null || requiredVersion.trim().isEmpty()) {
                requiredVersion = remoteStillRequired
                        ? "version code " + remoteRequiredCode : "the latest version";
            }
            showVersionGate("A required RIVUNE update is available. Update to "
                    + requiredVersion + " to continue.", true, apkUrl, apkSha256);
            return true;
        } catch (Exception error) {
            String apkSha256 = remoteRequired
                    ? prefs.getString(PREF_REMOTE_APK_SHA256, "")
                    : prefs.getString(PREF_REQUIRED_APK_SHA256, "");
            showVersionGate("A required RIVUNE update is available. Please update to continue.",
                    true, remoteRequired ? remoteApk : legacyApk, apkSha256);
            return true;
        }
    }

    @Override protected void onStart() {
        super.onStart();
        IntentFilter filter = new IntentFilter(ACTION_UPDATE_AVAILABLE);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU)
            registerReceiver(updateReceiver, filter, Context.RECEIVER_NOT_EXPORTED);
        else registerReceiver(updateReceiver, filter);
        updateReceiverRegistered = true;
    }

    @Override protected void onStop() {
        if (updateReceiverRegistered) {
            unregisterReceiver(updateReceiver);
            updateReceiverRegistered = false;
        }
        super.onStop();
    }

    private int compareVersions(String installed, String latest) {
        String left = installed == null ? "" : installed.trim().replaceFirst("^[vV]", "");
        String right = latest == null ? "" : latest.trim().replaceFirst("^[vV]", "");
        String[] a = left.split("[.+-]", -1);
        String[] b = right.split("[.+-]", -1);
        if (a.length == 0 || b.length == 0) throw new IllegalArgumentException("Invalid app version");
        int count = Math.max(a.length, b.length);
        for (int i = 0; i < count; i++) {
            String av = i < a.length ? a[i] : "0";
            String bv = i < b.length ? b[i] : "0";
            if (!av.matches("\\d+") || !bv.matches("\\d+")) {
                throw new IllegalArgumentException("Versions must use numeric components (for example 1.0.1)");
            }
            int result = Long.compare(Long.parseLong(av), Long.parseLong(bv));
            if (result != 0) return result;
        }
        return 0;
    }

    private void showVersionGate(String message, boolean updateAvailable,
                                 String apkUrl, String apkSha256) {
        boolean offline = message != null && message.startsWith("OFFLINE:");
        if (offline) message = message.substring("OFFLINE:".length());
        root.removeAllViews();
        LinearLayout panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setGravity(Gravity.CENTER);
        panel.setPadding(dp(30), dp(30), dp(30), dp(30));

        TextView title = new TextView(this);
        title.setText(offline ? "NO INTERNET CONNECTION"
                : (updateAvailable ? "RIVUNE UPDATE REQUIRED" : "RIVUNE SECURITY CHECK"));
        title.setTextColor(Color.WHITE);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 21);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setGravity(Gravity.CENTER);
        panel.addView(title);

        TextView details = new TextView(this);
        details.setText(message);
        details.setTextColor(getColorCompat(R.color.rivune_muted));
        details.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        details.setGravity(Gravity.CENTER);
        details.setPadding(0, dp(18), 0, dp(22));
        panel.addView(details);

        boolean trustedUrl = apkUrl != null && apkUrl.toLowerCase(java.util.Locale.ROOT)
                .startsWith("https://github.com/masterweb801/rivune/releases/download/");
        boolean validHash = apkSha256 != null && apkSha256.matches("(?i)^[a-f0-9]{64}$");
        if (updateAvailable && trustedUrl && validHash) {
            Button update = new Button(this);
            update.setText("Download & verify update");
            update.setOnClickListener(view -> downloadAndVerifyApk(
                    apkUrl, apkSha256, details, update));
            panel.addView(update);
        } else if (updateAvailable) {
            details.setText(message + "\n\nA verified APK is not available yet. RIVUNE will not install an unverified update. Please retry after the release checksum is published.");
        }

        if (!updateCheckRunning) {
            Button retry = new Button(this);
            retry.setText("Retry update check");
            retry.setOnClickListener(view -> {
                retry.setEnabled(false);
                details.setText("Checking the latest update policy…");
                refreshRemoteConfig();
                enqueueImmediateVersionCheck();
            });
            panel.addView(retry);
        }

        root.addView(panel, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
        ));
    }

    /**
     * Download the APK into private app storage, verify SHA-256, validate its
     * package identity, then hand it to Android's package installer.
     */
    private void downloadAndVerifyApk(String apkUrl, String expectedSha256,
                                      TextView details, Button button) {
        if (apkUrl == null || !apkUrl.toLowerCase(java.util.Locale.ROOT).startsWith(
                "https://github.com/masterweb801/rivune/releases/download/")
                || expectedSha256 == null
                || !expectedSha256.matches("(?i)^[a-f0-9]{64}$")) {
            details.setText("The update link or checksum is invalid. No file was installed.");
            return;
        }

        button.setEnabled(false);
        button.setText("Downloading…");
        details.setText("Downloading the official RIVUNE APK securely…");

        new Thread(() -> {
            File temporaryFile = null;
            try {
                File updateDirectory = new File(getCacheDir(), "updates");
                if (!updateDirectory.exists() && !updateDirectory.mkdirs()) {
                    throw new java.io.IOException("Could not create update storage.");
                }
                temporaryFile = new File(updateDirectory, "rivune-update.apk.part");
                File verifiedFile = new File(updateDirectory, "rivune-update.apk");
                if (temporaryFile.exists()) temporaryFile.delete();

                HttpURLConnection connection = (HttpURLConnection)
                        new URL(apkUrl).openConnection();
                connection.setInstanceFollowRedirects(true);
                connection.setConnectTimeout(15000);
                connection.setReadTimeout(30000);
                connection.setRequestProperty("User-Agent", "RIVUNE-Android-App");
                connection.setRequestProperty("Accept", "application/octet-stream");

                MessageDigest digest = MessageDigest.getInstance("SHA-256");
                long total = 0L;
                try {
                    int status = connection.getResponseCode();
                    String finalHost = connection.getURL().getHost();
                    boolean trustedFinalHost = "github.com".equalsIgnoreCase(finalHost)
                            || "release-assets.githubusercontent.com".equalsIgnoreCase(finalHost)
                            || "objects.githubusercontent.com".equalsIgnoreCase(finalHost);
                    if (status != HttpURLConnection.HTTP_OK
                            || !"https".equalsIgnoreCase(connection.getURL().getProtocol())
                            || !trustedFinalHost) {
                        throw new java.io.IOException("The APK download source could not be verified.");
                    }
                    long contentLength = connection.getContentLengthLong();
                    if (contentLength > MAX_VERIFIED_APK_BYTES) {
                        throw new java.io.IOException("The APK is larger than the allowed download size.");
                    }

                    try (InputStream input = connection.getInputStream();
                         FileOutputStream output = new FileOutputStream(temporaryFile)) {
                        byte[] buffer = new byte[8192];
                        int count;
                        while ((count = input.read(buffer)) != -1) {
                            total += count;
                            if (total > MAX_VERIFIED_APK_BYTES) {
                                throw new java.io.IOException("The APK exceeded the allowed download size.");
                            }
                            digest.update(buffer, 0, count);
                            output.write(buffer, 0, count);
                        }
                        output.getFD().sync();
                    }
                } finally {
                    connection.disconnect();
                }

                    StringBuilder actualHash = new StringBuilder(64);
                    for (byte value : digest.digest()) {
                        actualHash.append(String.format(java.util.Locale.ROOT, "%02x", value & 0xff));
                    }
                    byte[] expectedBytes = expectedSha256.toLowerCase(java.util.Locale.ROOT)
                            .getBytes(java.nio.charset.StandardCharsets.US_ASCII);
                    byte[] actualBytes = actualHash.toString()
                            .getBytes(java.nio.charset.StandardCharsets.US_ASCII);
                    if (!MessageDigest.isEqual(expectedBytes, actualBytes)) {
                        throw new java.io.IOException("SHA-256 verification failed. The downloaded file was rejected.");
                    }

                    android.content.pm.PackageManager packageManager = getPackageManager();
                    android.content.pm.PackageInfo apkInfo =
                            packageManager.getPackageArchiveInfo(temporaryFile.getAbsolutePath(), 0);
                    if (apkInfo == null || !getPackageName().equals(apkInfo.packageName)) {
                        throw new java.io.IOException("The downloaded file is not a valid RIVUNE app package.");
                    }
                    long requiredCode = getSharedPreferences(UPDATE_PREFS, MODE_PRIVATE)
                            .getLong(PREF_REMOTE_REQUIRED_VERSION_CODE, 0L);
                    long downloadedCode = Build.VERSION.SDK_INT >= Build.VERSION_CODES.P
                            ? apkInfo.getLongVersionCode() : apkInfo.versionCode;
                    if (requiredCode > 0L && downloadedCode < requiredCode) {
                        throw new java.io.IOException("The verified APK is older than the required app version.");
                    }
                    if (verifiedFile.exists() && !verifiedFile.delete()) {
                        throw new java.io.IOException("Could not replace the previous update file.");
                    }
                    if (!temporaryFile.renameTo(verifiedFile)) {
                        throw new java.io.IOException("Could not prepare the verified APK for installation.");
                    }

                    runOnUiThread(() -> {
                        if (isFinishing() || isDestroyed()) return;
                        button.setText("Verified — opening installer…");
                        details.setText("Checksum verified. Android will now ask you to approve the update.");
                        try {
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                                    && !getPackageManager().canRequestPackageInstalls()) {
                                Intent settings = new Intent(
                                        android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                                        Uri.parse("package:" + getPackageName()));
                                startActivity(settings);
                                details.setText("Allow RIVUNE to install this verified update, then return to RIVUNE and retry.");
                                button.setEnabled(true);
                                button.setText("Install verified update");
                                return;
                            }
                            Uri contentUri = FileProvider.getUriForFile(
                                    MainActivity.this, getPackageName() + ".fileprovider", verifiedFile);
                            Intent install = new Intent(Intent.ACTION_VIEW);
                            install.setDataAndType(contentUri, "application/vnd.android.package-archive");
                            install.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                            startActivity(install);
                        } catch (Exception installError) {
                            details.setText("The APK passed verification, but Android could not open the installer. Please retry.");
                            button.setEnabled(true);
                            button.setText("Install verified update");
                        }
                    });
            } catch (Exception error) {
                if (temporaryFile != null && temporaryFile.exists()) temporaryFile.delete();
                String reason = error.getMessage() == null
                        ? "The update could not be verified." : error.getMessage();
                runOnUiThread(() -> {
                    if (isFinishing() || isDestroyed()) return;
                    details.setText(reason + " No installation was started.");
                    button.setEnabled(true);
                    button.setText("Retry verified download");
                });
            }
        }, "RIVUNE-Verified-APK").start();
    }

    private int getColorCompat(int colorResource) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            return getResources().getColor(colorResource, getTheme());
        }
        //noinspection deprecation
        return getResources().getColor(colorResource);
    }

    private int dp(float value) {
        return (int) TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP, value, getResources().getDisplayMetrics()
        );
    }

    private boolean keyboardPinned;
    private int pinnedRootHeight;
    private int pinnedRootWidth;
    private int lastKeyboardCssPx = -1;
    private int lastImeBottom;
    private final android.view.ViewTreeObserver.OnGlobalLayoutListener keyboardListener = this::reportKeyboard;

    /**
     * How far the keyboard covers the (pinned) WebView, in CSS pixels. Two ways the system can
     * report it, depending on the Android version: the window shrinks (older versions, adjustResize)
     * or an IME inset is delivered without resizing (Android 15 edge-to-edge). Take whichever is larger.
     */
    private void reportKeyboard() {
        if (!keyboardPinned || root == null) return;
        if (root.getWidth() != pinnedRootWidth) { // rotated or resized: stop pinning, the page re-pins next time
            setKeyboardPinned(false);
            return;
        }
        int shrink = Math.max(0, pinnedRootHeight - root.getPaddingBottom() - root.getHeight());
        int inset = Math.max(0, lastImeBottom - root.getPaddingBottom());
        float density = getResources().getDisplayMetrics().density;
        int css = Math.round(Math.max(shrink, inset) / density);
        if (css != lastKeyboardCssPx) {
            lastKeyboardCssPx = css;
            if (playbackBridge != null) playbackBridge.deliverKeyboardHeight(css);
        }
    }

    /**
     * While the search bar is open the keyboard must not resize the WebView, or the whole page
     * (mini player and navigation included) rides up. Pin the WebView at its current height; the
     * window still resizes, which is how the keyboard height is measured.
     */
    private void setKeyboardPinned(boolean pinned) {
        if (root == null || webView == null || pinned == keyboardPinned) return;
        android.view.ViewGroup.LayoutParams params = webView.getLayoutParams();
        if (pinned) {
            if (root.getHeight() <= 0) return;
            pinnedRootHeight = root.getHeight();
            pinnedRootWidth = root.getWidth();
            params.height = pinnedRootHeight - root.getPaddingTop() - root.getPaddingBottom();
            keyboardPinned = true;
            lastKeyboardCssPx = -1;
            root.getViewTreeObserver().addOnGlobalLayoutListener(keyboardListener);
        } else {
            keyboardPinned = false;
            root.getViewTreeObserver().removeOnGlobalLayoutListener(keyboardListener);
            params.height = android.view.ViewGroup.LayoutParams.MATCH_PARENT;
            if (playbackBridge != null) playbackBridge.deliverKeyboardHeight(0);
        }
        webView.setLayoutParams(params);
    }

    /** Keep all WebView content inside the status-bar, cutout and navigation safe areas. */
    private void applySafeAreaInsets() {
        root.setOnApplyWindowInsetsListener((view, windowInsets) -> {
            int left;
            int top;
            int right;
            int bottom;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                android.graphics.Insets safe = windowInsets.getInsets(
                        WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
                left = safe.left;
                top = safe.top;
                right = safe.right;
                bottom = safe.bottom;
            } else {
                left = windowInsets.getSystemWindowInsetLeft();
                top = windowInsets.getSystemWindowInsetTop();
                right = windowInsets.getSystemWindowInsetRight();
                bottom = windowInsets.getSystemWindowInsetBottom();
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    android.view.DisplayCutout cutout = windowInsets.getDisplayCutout();
                    if (cutout != null) {
                        left = Math.max(left, cutout.getSafeInsetLeft());
                        top = Math.max(top, cutout.getSafeInsetTop());
                        right = Math.max(right, cutout.getSafeInsetRight());
                        bottom = Math.max(bottom, cutout.getSafeInsetBottom());
                    }
                }
            }
            view.setPadding(left, top, right, bottom);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                lastImeBottom = windowInsets.getInsets(WindowInsets.Type.ime()).bottom;
                if (keyboardPinned) reportKeyboard();
            }
            return windowInsets;
        });
        root.requestApplyInsets();
    }

    private boolean isTrustedUrl(String url) {
        if (url == null) return false;
        android.net.Uri uri = android.net.Uri.parse(url);
        return "https".equalsIgnoreCase(uri.getScheme())
                && "rivune.page.gd".equalsIgnoreCase(uri.getHost())
                && (uri.getPort() == -1 || uri.getPort() == 443);
    }

    private View createSplashScreen() {
        FrameLayout splash = new FrameLayout(this);
        splash.setBackgroundColor(getColorCompat(R.color.rivune_midnight));
        splash.setClickable(true);
        splash.setFocusable(true);

        LinearLayout center = new LinearLayout(this);
        center.setOrientation(LinearLayout.VERTICAL);
        center.setGravity(Gravity.CENTER);
        FrameLayout.LayoutParams centerParams = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER
        );

        ImageView rivuneLogo = new ImageView(this);
        rivuneLogo.setImageResource(R.drawable.rivune_logo);
        rivuneLogo.setScaleType(ImageView.ScaleType.FIT_CENTER);
        rivuneLogo.setContentDescription("RIVUNE logo");
        center.addView(rivuneLogo, new LinearLayout.LayoutParams(dp(126), dp(126)));
        rivuneLogo.setAlpha(0f);
        rivuneLogo.setScaleX(0.72f); rivuneLogo.setScaleY(0.72f);
        rivuneLogo.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(950)
                .setInterpolator(new android.view.animation.OvershootInterpolator(0.7f)).start();

        TextView rivuneName = new TextView(this);
        rivuneName.setText("RIVUNE");
        rivuneName.setTextColor(Color.WHITE);
        rivuneName.setTextSize(TypedValue.COMPLEX_UNIT_SP, 27);
        rivuneName.setTypeface(Typeface.create("sans-serif", Typeface.BOLD));
        rivuneName.setLetterSpacing(0.16f);
        rivuneName.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams nameParams = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
        );
        nameParams.topMargin = dp(17);
        center.addView(rivuneName, nameParams);
        rivuneName.setAlpha(0f); rivuneName.setTranslationY(dp(16));
        rivuneName.animate().alpha(1f).translationY(0f).setStartDelay(320).setDuration(650)
                .setInterpolator(new android.view.animation.DecelerateInterpolator()).start();
        splash.addView(center, centerParams);

        LinearLayout footer = new LinearLayout(this);
        footer.setOrientation(LinearLayout.VERTICAL);
        footer.setGravity(Gravity.CENTER);

        TextView poweredBy = new TextView(this);
        poweredBy.setText("Powered by");
        poweredBy.setTextColor(getColorCompat(R.color.rivune_muted));
        poweredBy.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        poweredBy.setGravity(Gravity.CENTER);
        footer.addView(poweredBy);

        LinearLayout brandRow = new LinearLayout(this);
        brandRow.setOrientation(LinearLayout.HORIZONTAL);
        brandRow.setGravity(Gravity.CENTER_VERTICAL);

        ImageView logicRealmLogo = new ImageView(this);
        logicRealmLogo.setImageResource(R.drawable.logic_realm_logo);
        logicRealmLogo.setScaleType(ImageView.ScaleType.FIT_CENTER);
        logicRealmLogo.setContentDescription("Logic Realm logo");
        LinearLayout.LayoutParams brandLogoParams = new LinearLayout.LayoutParams(
                dp(31), dp(31)
        );
        brandLogoParams.rightMargin = dp(9);
        brandRow.addView(logicRealmLogo, brandLogoParams);

        TextView logicRealmName = new TextView(this);
        logicRealmName.setText("Logic Realm");
        logicRealmName.setTextColor(Color.WHITE);
        logicRealmName.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17);
        logicRealmName.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        brandRow.addView(logicRealmName);
        LinearLayout.LayoutParams brandRowParams = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
        );
        brandRowParams.topMargin = dp(5);
        footer.addView(brandRow, brandRowParams);
        footer.setAlpha(0f); footer.setTranslationY(dp(12));
        footer.animate().alpha(1f).translationY(0f).setStartDelay(620).setDuration(700)
                .setInterpolator(new android.view.animation.DecelerateInterpolator()).start();

        FrameLayout.LayoutParams footerParams = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL
        );
        footerParams.bottomMargin = dp(34);
        splash.addView(footer, footerParams);
        splashPageLoaded = false;
        startupSoundFinished = false;
        playStartupSound();
        return splash;
    }

    /** Play the splash signature and keep the splash visible until the sound finishes. */
    private void playStartupSound() {
        if (startupSoundPlayed || isFinishing()) {
            startupSoundFinished = true;
            return;
        }
        startupSoundPlayed = true;
        try {
            startupPlayer = MediaPlayer.create(this, R.raw.rivune_startup);
            if (startupPlayer == null) {
                startupSoundFinished = true;
                hideSplashScreen();
                return;
            }
            AudioAttributes attributes = new AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build();
            startupPlayer.setAudioAttributes(attributes);
            startupPlayer.setVolume(0.82f, 0.82f);
            startupPlayer.setOnCompletionListener(mp -> {
                mp.release();
                if (startupPlayer == mp) startupPlayer = null;
                startupSoundFinished = true;
                hideSplashScreen();
            });
            startupPlayer.setOnErrorListener((mp, what, extra) -> {
                mp.release();
                if (startupPlayer == mp) startupPlayer = null;
                startupSoundFinished = true;
                hideSplashScreen();
                return true;
            });
            startupPlayer.start();
        } catch (RuntimeException ignored) {
            startupSoundFinished = true;
            hideSplashScreen();
        }
    }

    private void hideSplashScreen() {
        if (!splashPageLoaded || !startupSoundFinished || splashView == null) return;
        View oldSplash = splashView;
        splashView = null;
        oldSplash.animate()
                .alpha(0f)
                .setDuration(180)
                .withEndAction(() -> {
                    if (root != null) root.removeView(oldSplash);
                })
                .start();
    }

    private void openRivune() {
        try {
            webView = new WebView(this);
            webView.setBackgroundColor(Color.BLACK);
            styleNativeScrollbar(webView);
            webView.setLayoutParams(new FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT
            ));

            WebSettings settings = webView.getSettings();
            settings.setJavaScriptEnabled(true);
            settings.setDomStorageEnabled(true);
            settings.setMediaPlaybackRequiresUserGesture(false);
            settings.setSupportZoom(false);
            settings.setBuiltInZoomControls(false);
            settings.setDisplayZoomControls(false);
            settings.setJavaScriptCanOpenWindowsAutomatically(false);
            settings.setSupportMultipleWindows(false);
            settings.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
            settings.setAllowFileAccess(false);
            settings.setAllowContentAccess(false);

            CookieManager cookieManager = CookieManager.getInstance();
            cookieManager.setAcceptCookie(true);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                cookieManager.setAcceptThirdPartyCookies(webView, false);
            }

            playbackBridge = new NativePlaybackBridge(this, webView);
            playbackBridge.setHost(new NativePlaybackBridge.Host() {
                @Override
                public void onSoftReloadRequested() {
                    softReloadKeepingUi();
                }

                @Override
                public void onPageSettled() {
                    removeReloadSnapshot(true);
                }

                @Override
                public boolean isOnline() {
                    return isNetworkAvailable();
                }

                @Override
                public void onExternalAuthRequested(String provider) {
                    startExternalAuth(provider);
                }

                @Override
                public void onShareRequested(String title, String text, String url, String kind) {
                    shareLink(title, text, url, kind);
                }

                @Override
                public void onNativeGoogleSignInRequested() {
                    NativeGoogleAuth.signIn(MainActivity.this, result -> {
                        if (playbackBridge != null) playbackBridge.deliverGoogleSignIn(result);
                    });
                }

                @Override
                public void onNativeGoogleSignOutRequested() {
                    NativeGoogleAuth.signOut(MainActivity.this);
                }

                @Override
                public void onSearchKeyboardPinned(boolean pinned) {
                    runOnUiThread(() -> setKeyboardPinned(pinned));
                }
            });
            webView.addJavascriptInterface(playbackBridge, "RivuneNative");
            if (sharedSongs != null) {
                sharedSongs.attach(webView);
                webView.addJavascriptInterface(sharedSongs, "RivuneShare");
            }

            webView.setWebChromeClient(new WebChromeClient() {
                // Lets the page's file input (uploading MP3s) open Android's file picker.
                @Override
                public boolean onShowFileChooser(WebView view, ValueCallback<Uri[]> callback,
                        FileChooserParams params) {
                    // The Choose button opens the phone's file manager for any audio format.
                    // If that cannot open, return false so the WebView runs the website's own
                    // chooser, which accepts MP3 only. The callback is answered only on success.
                    try {
                        startActivityForResult(new Intent(Intent.ACTION_OPEN_DOCUMENT)
                                .addCategory(Intent.CATEGORY_OPENABLE)
                                .setType("audio/*"), REQUEST_SONG_PICK);
                    } catch (ActivityNotFoundException | SecurityException error) {
                        return false;
                    }
                    callback.onReceiveValue(null);
                    return true;
                }
            });
            webView.setWebViewClient(new WebViewClient() {
                @Override
                public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                    return !isTrustedUrl(request.getUrl().toString());
                }

                @Override
                public boolean shouldOverrideUrlLoading(WebView view, String url) {
                    return !isTrustedUrl(url);
                }

                @Override
                public void onPageStarted(WebView view, String url, android.graphics.Bitmap favicon) {
                    if (playbackBridge != null) playbackBridge.onPageStarted(url);
                }

                @Override
                public void onPageFinished(WebView view, String url) {
                    if (playbackBridge != null) playbackBridge.onPageFinished(url);
                    pageLoaded = true;
                    runPendingVoiceSearch();
                    if (isTrustedUrl(url)) {
                        splashPageLoaded = true;
                        NotificationSetup.onAppReady(MainActivity.this);
                        hideSplashScreen();
                    }
                }

                @Override
                public void onReceivedError(WebView view, WebResourceRequest request,
                        android.webkit.WebResourceError error) {
                    super.onReceivedError(view, request, error);
                    if (request != null && request.isForMainFrame()) {
                        showOfflineScreen();
                    }
                }

                @Override
                public boolean onRenderProcessGone(WebView view,
                        android.webkit.RenderProcessGoneDetail detail) {
                    if (view != null) {
                        root.removeView(view);
                        view.destroy();
                    }
                    if (playbackBridge != null) {
                        playbackBridge.release();
                        playbackBridge = null;
                    }
                    webView = null;
                    root.post(() -> openRivune());
                    return true;
                }
            });

            root.removeAllViews();
            root.addView(webView);
            splashView = createSplashScreen();
            root.addView(splashView);
            if (!isNetworkAvailable()) {
                showOfflineScreen();
            } else {
                String first = pendingStartUrl != null ? pendingStartUrl : START_URL;
                pendingStartUrl = null;
                java.util.Map<String, String> startHeaders = new java.util.HashMap<>();
                startHeaders.put("X-Rivune-App", "1");
                webView.loadUrl(first, startHeaders);
            }
        } catch (RuntimeException error) {
            showStartupError(error);
        }
    }

    private void showStartupError(RuntimeException error) {
        splashView = null;
        TextView message = new TextView(this);
        message.setTextColor(Color.WHITE);
        message.setTextSize(16);
        message.setGravity(Gravity.CENTER);
        message.setPadding(32, 32, 32, 32);
        message.setText(
                "RIVUNE could not start its browser component.\n\n"
                        + error.getClass().getSimpleName()
                        + ": "
                        + String.valueOf(error.getMessage())
                        + "\n\nPlease update Android System WebView or Chrome, then reopen RIVUNE."
        );
        root.removeAllViews();
        root.addView(message, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
        ));
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        NotificationSetup.onPermissionResult(this, requestCode, grantResults);
    }

    private boolean isNetworkAvailable() {
        ConnectivityManager manager =
                (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
        if (manager == null) return false;
        Network active = manager.getActiveNetwork();
        if (active == null) return false;
        NetworkCapabilities capabilities = manager.getNetworkCapabilities(active);
        return capabilities != null
                && capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                && capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED);
    }

    private ImageView reloadSnapshot;
    private final Runnable reloadSnapshotTimeout = () -> removeReloadSnapshot(true);

    /**
     * Reload the page (to pick up new JavaScript/markup) without the user seeing
     * it happen: a screenshot of the current UI is laid over the WebView until
     * the reloaded page reports that it has settled. Playback is service-owned
     * and keeps running; the new page re-attaches to it through the bridge.
     */
    private void softReloadKeepingUi() {
        final WebView view = webView;
        if (view == null || reloadSnapshot != null || view.getWidth() <= 0 || view.getHeight() <= 0) {
            if (view != null && reloadSnapshot == null) view.reload();
            return;
        }
        final Bitmap bitmap;
        try {
            bitmap = Bitmap.createBitmap(view.getWidth(), view.getHeight(), Bitmap.Config.ARGB_8888);
        } catch (OutOfMemoryError error) {
            view.reload();
            return;
        }
        final Runnable cover = () -> {
            if (webView != view) return;
            ImageView overlay = new ImageView(this);
            overlay.setImageBitmap(bitmap);
            overlay.setScaleType(ImageView.ScaleType.FIT_XY);
            root.addView(overlay, new FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
            reloadSnapshot = overlay;
            mainHandler.postDelayed(reloadSnapshotTimeout, 8000L);
            view.reload();
        };
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            int[] location = new int[2];
            view.getLocationInWindow(location);
            Rect source = new Rect(location[0], location[1],
                    location[0] + view.getWidth(), location[1] + view.getHeight());
            try {
                PixelCopy.request(getWindow(), source, bitmap, result -> {
                    if (result == PixelCopy.SUCCESS) {
                        cover.run();
                    } else if (webView == view) {
                        view.reload(); // no snapshot available: plain reload
                    }
                }, mainHandler);
            } catch (IllegalArgumentException error) {
                view.reload();
            }
        } else {
            view.draw(new Canvas(bitmap));
            cover.run();
        }
    }

    private void removeReloadSnapshot(boolean animate) {
        mainHandler.removeCallbacks(reloadSnapshotTimeout);
        final ImageView overlay = reloadSnapshot;
        if (overlay == null) return;
        reloadSnapshot = null;
        if (animate) {
            overlay.animate().alpha(0f).setDuration(160L)
                    .withEndAction(() -> root.removeView(overlay)).start();
        } else {
            root.removeView(overlay);
        }
    }

    private void showOfflineScreen() {
        removeReloadSnapshot(false);
        if (root == null || isFinishing()) return;
        if (splashView != null) {
            root.removeView(splashView);
            splashView = null;
        }
        if (webView != null) webView.setVisibility(View.GONE);
        if (offlineView != null) root.removeView(offlineView);
        LinearLayout panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setGravity(Gravity.CENTER);
        panel.setPadding(dp(30), dp(30), dp(30), dp(30));
        panel.setBackgroundColor(getColorCompat(R.color.rivune_midnight));

        TextView title = new TextView(this);
        title.setText("No Internet Connection");
        title.setTextColor(Color.WHITE);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 22);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setGravity(Gravity.CENTER);
        panel.addView(title);

        Button retry = new Button(this);
        retry.setText("Retry");
        retry.setAllCaps(false);
        retry.setOnClickListener(v -> {
            if (!isNetworkAvailable()) {
                return;
            }
            root.removeView(panel);
            offlineView = null;
            if (webView != null) {
                webView.setVisibility(View.VISIBLE);
                webView.loadUrl(START_URL);
            } else {
                openRivune();
            }
        });
        LinearLayout.LayoutParams retryParams = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        retryParams.topMargin = dp(22);
        panel.addView(retry, retryParams);
        offlineView = panel;
        root.addView(panel, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
    }

    /**
     * The WebView draws its own native scrollbar and ignores page CSS, so theme
     * it here: a slim rounded thumb in the RIVUNE accent colour, no track.
     * Custom scrollbar drawables need API 29; older devices keep the default.
     */
    private void styleNativeScrollbar(WebView view) {
        view.setVerticalScrollBarEnabled(true);
        view.setHorizontalScrollBarEnabled(false);
        view.setScrollBarStyle(View.SCROLLBARS_INSIDE_OVERLAY);
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return;
        float density = getResources().getDisplayMetrics().density;
        GradientDrawable thumb = new GradientDrawable();
        thumb.setShape(GradientDrawable.RECTANGLE);
        thumb.setColor(Color.parseColor("#7955DC"));
        thumb.setCornerRadius(3f * density);
        thumb.setSize(Math.round(6f * density), Math.round(48f * density));
        view.setVerticalScrollbarThumbDrawable(thumb);
        view.setVerticalScrollbarTrackDrawable(null);
    }

    private boolean backCheckPending;

    /**
     * Back first gives the page a chance to dismiss its topmost transient UI
     * (search, expanded player, dialogs, and other page-owned layers). The
     * native app may exit only when the actual Home URL is active.
     */
    private void handleSystemBack() {
        if (shareScreen != null && shareScreen.isOpen()) {
            shareScreen.close();
            return;
        }
        // Splash, offline, startup-error, and update-gate screens are not Home.
        // Never finish the Activity from these states.
        if (webView == null || !TrackMedia.isTrustedPage(webView.getUrl())) {
            return;
        }
        if (backCheckPending) return;
        backCheckPending = true;
        final boolean[] answered = {false};
        final Runnable fallback = () -> {
            if (answered[0]) return;
            answered[0] = true;
            backCheckPending = false;
            performBackFallback();
        };
        mainHandler.postDelayed(fallback, 500L);
        try {
            webView.evaluateJavascript(
                    "(function(){"
                            + "var handled=false;"
                            + "try{handled=!!(window.RivunePlayback"
                            + "&&typeof window.RivunePlayback.handleBack==='function'"
                            + "&&window.RivunePlayback.handleBack());}catch(e){}"
                            + "if(handled)return 1;"
                            + "var p=window.location.pathname||'/';"
                            + "while(p.length>1&&p.charAt(p.length-1)==='/')p=p.slice(0,-1);"
                            + "return (p==='/'||p==='/index.php')"
                            + "&&!window.location.search&&!window.location.hash?2:0;"
                            + "})()",
                    value -> {
                        if (answered[0]) return;
                        answered[0] = true;
                        mainHandler.removeCallbacks(fallback);
                        backCheckPending = false;
                        if ("1".equals(value)) {
                            // The page consumed Back (for example, closed Search,
                            // minimized the expanded player, or returned to Home).
                            return;
                        }

                        // A single-page app can keep the same URL while adding
                        // navigable states with pushState(). Always unwind the
                        // WebView history before considering an Activity exit.
                        // Only unwind entries that belong to RIVUNE. A redirect or
                        // external page must never pull the WebView out of the trusted app.
                        if (hasTrustedBackEntry()) {
                            webView.goBack();
                            return;
                        }

                        if ("2".equals(value)
                                && isHomePageUrl(webView == null ? null : webView.getUrl())) {
                            exitFromHome();
                        } else {
                            // Unknown/non-Home states must never close the app.
                            navigateBackWithinApp();
                        }
                    });
        } catch (RuntimeException error) {
            answered[0] = true;
            mainHandler.removeCallbacks(fallback);
            backCheckPending = false;
            performBackFallback();
        }
    }

    /**
     * If the page cannot answer, do not assume that Home is visually active:
     * a search panel, expanded player, or nested view may still be open.
     * Try the WebView history and otherwise stay in the Activity.
     */
    private void performBackFallback() {
        navigateBackWithinApp();
    }

    private boolean isHomePageUrl(String rawUrl) {
        if (!TrackMedia.isTrustedPage(rawUrl)) return false;
        try {
            Uri uri = Uri.parse(rawUrl);
            String path = uri.getPath();
            boolean homePath = path == null || path.isEmpty()
                    || "/".equals(path) || "/index.php".equals(path);
            return homePath
                    && (uri.getQuery() == null || uri.getQuery().isEmpty())
                    && (uri.getFragment() == null || uri.getFragment().isEmpty());
        } catch (RuntimeException ignored) {
            return false;
        }
    }

    /** True only when the previous WebView entry is another trusted RIVUNE page. */
    private boolean hasTrustedBackEntry() {
        if (webView == null || !webView.canGoBack()) return false;
        android.webkit.WebBackForwardList history = webView.copyBackForwardList();
        int previousIndex = history.getCurrentIndex() - 1;
        if (previousIndex < 0) return false;
        return TrackMedia.isTrustedPage(history.getItemAtIndex(previousIndex).getUrl());
    }

    /** Non-Home screens always remain inside RIVUNE, even without trusted history. */
    private void navigateBackWithinApp() {
        if (webView == null) return;
        if (hasTrustedBackEntry()) {
            webView.goBack();
        }
        // No trusted destination exists; stay on the current RIVUNE screen.
    }

    /** Only Home may close the Activity; release() checkpoints even paused tracks. */
    private void exitFromHome() {
        stopPlaybackService();
        finish();
    }

    private void stopPlaybackService() {
        if (playbackBridge != null) {
            playbackBridge.release();
            playbackBridge = null;
        }
        stopService(new android.content.Intent(this, PlaybackService.class));
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleAuthIntent(intent);
        handleVoiceSearch(intent);
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        if (requestCode == REQUEST_SONG_PICK) {
            Uri picked = resultCode == RESULT_OK && data != null ? data.getData() : null;
            if (picked != null) openPickedSong(picked);
            return;
        }
        if (requestCode == REQUEST_FILE_CHOOSER) {
            if (fileChooserCallback != null) {
                fileChooserCallback.onReceiveValue(
                        WebChromeClient.FileChooserParams.parseResult(resultCode, data));
                fileChooserCallback = null;
            }
            return;
        }
        super.onActivityResult(requestCode, resultCode, data);
    }

    /** Open the browser page that signs the listener in. The app keeps a secret that only it can redeem. */
    private void startExternalAuth(String provider) {
        if (!"google".equals(provider) && !"facebook".equals(provider)) return;
        byte[] random = new byte[16];
        new SecureRandom().nextBytes(random);
        StringBuilder nonce = new StringBuilder();
        for (byte value : random) nonce.append(String.format("%02x", value));
        getSharedPreferences(AUTH_PREFS, MODE_PRIVATE).edit()
                .putString(PREF_AUTH_NONCE, nonce.toString())
                .putLong(PREF_AUTH_NONCE_AT, System.currentTimeMillis())
                .apply();
        Uri uri = Uri.parse(START_URL + "auth-app.php?provider=" + provider + "&n=" + nonce);
        Intent browser = new Intent(Intent.ACTION_VIEW, uri);
        browser.addCategory(Intent.CATEGORY_BROWSABLE);
        try {
            startActivity(browser);
        } catch (ActivityNotFoundException error) {
            Toast.makeText(this, "No browser found to log in with.", Toast.LENGTH_LONG).show();
        }
    }

    /** Opens Android's share sheet (WhatsApp, Telegram, ...) for a RIVUNE link the page asked to share. */
    private void shareLink(String title, String text, String url, String kind) {
        // App shares use the app's own fixed download link (checked by the bridge); songs and playlists need a RIVUNE link.
        boolean appShare = "app".equals(kind);
        if (!appShare && !isTrustedUrl(url)) return;
        String body = (text == null || text.isEmpty()) ? url : text + "\n" + url;
        Intent send = new Intent(Intent.ACTION_SEND);
        send.setType("text/plain");
        send.putExtra(Intent.EXTRA_TEXT, body);
        if (title != null && !title.isEmpty()) send.putExtra(Intent.EXTRA_SUBJECT, title);
        try {
            startActivity(Intent.createChooser(send, shareSheetLabel(kind)));
        } catch (ActivityNotFoundException | SecurityException error) {
            Toast.makeText(this, "No app available to share with.", Toast.LENGTH_LONG).show();
        }
    }

    /** The title shown on Android's share sheet for a share kind (song, playlist or app). */
    private static String shareSheetLabel(String kind) {
        if ("song".equals(kind)) return "Share song";
        if ("playlist".equals(kind)) return "Share playlist";
        if ("app".equals(kind)) return "Share app";
        return "Share";
    }

    /** Widget play button with nothing queued: open RIVUNE and start a random shuffle. */
    private boolean handleWidgetIntent(Intent intent) {
        if (intent == null || !ACTION_WIDGET_SHUFFLE.equals(intent.getAction())) return false;
        intent.setAction(null); // handle each tap once, even if the activity is recreated
        if (webView != null && splashPageLoaded) {
            // The page is already running: ask it to start shuffling.
            webView.evaluateJavascript("window.RivuneApp&&window.RivuneApp.playRandom"
                    + "&&window.RivuneApp.playRandom();", null);
            return true;
        }
        // Cold start (or still loading): the page starts shuffling itself once it is ready.
        String url = START_URL + "?play=shuffle";
        if (webView != null) {
            java.util.Map<String, String> headers = new java.util.HashMap<>();
            headers.put("X-Rivune-App", "1");
            webView.loadUrl(url, headers);
        } else {
            pendingStartUrl = url;
        }
        return true;
    }

    private static final java.util.regex.Pattern SHARE_TOKEN =
            java.util.regex.Pattern.compile("[0-9a-f]{32}");
    private static final java.util.regex.Pattern SHARE_TRACK_ID =
            java.util.regex.Pattern.compile("[1-9][0-9]{0,17}");

    /**
     * https://rivune.page.gd/?pl=<token>: open a shared playlist inside the app.
     * https://rivune.page.gd/?track=<id>: open a shared song in the expanded player, ready to play.
     */
    private boolean handleShareIntent(Intent intent) {
        if (intent == null) return false;
        Uri data = intent.getData();
        if (data == null || !"https".equalsIgnoreCase(data.getScheme())
                || !"rivune.page.gd".equalsIgnoreCase(data.getHost())) return false;
        String token = data.getQueryParameter("pl");
        String track = data.getQueryParameter("track");
        intent.setData(null); // handle each link once
        String url;
        if (token != null && SHARE_TOKEN.matcher(token).matches()) {
            url = START_URL + "?pl=" + token;
        } else if (track != null && SHARE_TRACK_ID.matcher(track).matches()) {
            url = START_URL + "?track=" + track;
        } else {
            return false;
        }
        if (webView != null) {
            java.util.Map<String, String> headers = new java.util.HashMap<>();
            headers.put("X-Rivune-App", "1");
            webView.loadUrl(url, headers);
        } else {
            pendingStartUrl = url;
        }
        return true;
    }

    /** A shared MP3 is cached. If the page is already open, tell it to pick the song up now. */
    void notifySharedSong() {
        if (webView != null) {
            webView.evaluateJavascript("window.dispatchEvent(new Event('rivune:shared-song'))", null);
        }
    }

    /** A song chosen with the Choose button: MP3s go straight to the upload card, others are converted first. */
    private void openPickedSong(Uri uri) {
        String type = getContentResolver().getType(uri);
        String name = "";
        try (android.database.Cursor cursor = getContentResolver().query(uri,
                new String[]{android.provider.OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (cursor != null && cursor.moveToFirst() && !cursor.isNull(0)) name = cursor.getString(0);
        } catch (RuntimeException ignored) {
            // The name is only used to recognise MP3 files.
        }
        boolean isMp3 = "audio/mpeg".equals(type) || "audio/mp3".equals(type)
                || name.toLowerCase(java.util.Locale.ROOT).endsWith(".mp3");
        Intent send = new Intent(Intent.ACTION_SEND)
                .setType(isMp3 ? "audio/mpeg" : (type == null ? "audio/*" : type))
                .putExtra(Intent.EXTRA_STREAM, uri)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        if (sharedSongs != null) sharedSongs.accept(send, this::notifySharedSong);
    }

    /** rivune://auth?code=...: trade the one-time code for a session inside this WebView. */
    /** A system assistant asked for a song: remember the query and play it once the page is ready. */
    private void handleVoiceSearch(Intent intent) {
        if (intent == null) return;
        String action = intent.getAction();
        if (!ACTION_VOICE_SEARCH.equals(action) && !ACTION_MEDIA_PLAY_FROM_SEARCH.equals(action)) return;
        String query = intent.getStringExtra(EXTRA_QUERY);
        if (query == null || query.trim().isEmpty()) query = intent.getStringExtra("android.intent.extra.title");
        if (query == null || query.trim().isEmpty()) return;
        pendingVoiceQuery = query.trim();
        runPendingVoiceSearch();
    }

    private void runPendingVoiceSearch() {
        if (pendingVoiceQuery == null || !pageLoaded || webView == null) return;
        String query = pendingVoiceQuery;
        pendingVoiceQuery = null;
        webView.evaluateJavascript("window.RivuneApp&&RivuneApp.playFromSearch&&RivuneApp.playFromSearch("
                + org.json.JSONObject.quote(query) + ")", null);
    }

    private void handleAuthIntent(Intent intent) {
        if (intent == null) return;
        if (handleWidgetIntent(intent)) return;
        if (sharedSongs != null && sharedSongs.accept(intent, this::notifySharedSong)) {
            intent.setAction(null); // take each share once, even if the activity is recreated
            return;
        }
        if (handleShareIntent(intent)) return;
        Uri data = intent.getData();
        if (data == null || !"rivune".equals(data.getScheme()) || !"auth".equals(data.getHost())) return;
        intent.setData(null); // handle each link once, even if the activity is recreated
        String code = data.getQueryParameter("code");
        String profile = data.getQueryParameter("p");
        SharedPreferences prefs = getSharedPreferences(AUTH_PREFS, MODE_PRIVATE);
        String nonce = prefs.getString(PREF_AUTH_NONCE, null);
        long issuedAt = prefs.getLong(PREF_AUTH_NONCE_AT, 0L);
        prefs.edit().remove(PREF_AUTH_NONCE).remove(PREF_AUTH_NONCE_AT).apply(); // single use
        if (code == null || !AUTH_CODE.matcher(code).matches() || nonce == null
                || System.currentTimeMillis() - issuedAt > AUTH_NONCE_TTL_MS) {
            return;
        }
        StringBuilder url = new StringBuilder(START_URL)
                .append("auth.php?action=redeem&code=").append(code).append("&n=").append(nonce);
        if (profile != null && !profile.isEmpty() && AUTH_PROFILE.matcher(profile).matches()) {
            url.append("#p=").append(profile);
        }
        if (webView != null) {
            java.util.Map<String, String> headers = new java.util.HashMap<>();
            headers.put("X-Rivune-App", "1");
            webView.loadUrl(url.toString(), headers);
        } else {
            pendingStartUrl = url.toString();
        }
    }

    @Override
    protected void onPause() {
        super.onPause();
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (webView != null) webView.onResume();
        // The page may have been frozen while backgrounded; resync it with the service.
        if (playbackBridge != null) playbackBridge.onResume();
        boolean stillBlocked = showSavedMandatoryUpdate();
        if (!stillBlocked && webView == null && root != null) openRivune();
    }

    @Override
    protected void onDestroy() {
        // Do not stop audio merely because the Activity is temporarily recreated.
        // isFinishing() identifies a real Activity exit; task-swipe cleanup is
        // independently handled by PlaybackService.onTaskRemoved().
        if (isFinishing()) {
            stopPlaybackService();
        } else if (playbackBridge != null) {
            playbackBridge.release();
            playbackBridge = null;
        }
        if (startupPlayer != null) {
            startupPlayer.setOnCompletionListener(null);
            startupPlayer.setOnErrorListener(null);
            startupPlayer.release();
            startupPlayer = null;
        }
        if (webView != null) {
            webView.stopLoading();
            webView.removeJavascriptInterface("RivuneNative");
            webView.removeJavascriptInterface("RivuneShare");
            if (sharedSongs != null) sharedSongs.detach();
            webView.setWebChromeClient(null);
            webView.setWebViewClient(null);
            if (root != null) root.removeView(webView);
            webView.destroy();
            webView = null;
        }
        super.onDestroy();
    }
}
