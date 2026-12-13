package com.logicrealm.rivune;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.os.Build;

import androidx.annotation.NonNull;
import androidx.work.Worker;
import androidx.work.WorkerParameters;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.Locale;
import java.util.regex.Pattern;

public class VersionCheckWorker extends Worker {
    private static final String API =
            "https://api.github.com/repos/masterweb801/Rivune/releases/latest";
    private static final String PREFS = "rivune_update_check";
    private static final String ACTION = "com.logicrealm.rivune.UPDATE_AVAILABLE";
    private static final String APK_PREFIX =
            "https://github.com/masterweb801/rivune/releases/download/";
    private static final Pattern SHA256 = Pattern.compile("^[a-fA-F0-9]{64}$");

    public VersionCheckWorker(@NonNull Context context, @NonNull WorkerParameters params) {
        super(context, params);
    }

    @NonNull
    @Override
    public Result doWork() {
        Context context = getApplicationContext();
        SharedPreferences prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        boolean remoteRequired = false;
        HttpURLConnection connection = null;

        try {
            PackageInfo packageInfo = context.getPackageManager()
                    .getPackageInfo(context.getPackageName(), 0);
            long installedCode = Build.VERSION.SDK_INT >= Build.VERSION_CODES.P
                    ? packageInfo.getLongVersionCode() : packageInfo.versionCode;

            // Remote Config is the policy source. If a refresh fails, retain
            // the last policy saved on this device instead of clearing its gate.
            RivuneRemoteConfig remote = RivuneRemoteConfig.getInstance(context);
            boolean remoteFetchSucceeded = true;
            try {
                remote.fetchAndActivateBlocking();
            } catch (Exception ignored) {
                remoteFetchSucceeded = false;
            }

            String remoteVersionName = "";
            String remoteApk = "";
            String remoteSha256 = "";
            long remoteThreshold = 0L;

            if (remoteFetchSucceeded) {
                boolean updatesEnabled = remote.areUpdatesEnabled();
                if (updatesEnabled) {
                    remoteThreshold = Math.max(
                            remote.getMinimumSupportedVersionCode(),
                            Math.max(remote.getRequiredVersionCode(), remote.getLatestVersionCode())
                    );
                    remoteVersionName = clean(remote.getLatestVersionName());
                    remoteApk = clean(remote.getApkUrl());
                    remoteSha256 = clean(remote.getApkSha256());

                    if (!isTrustedApkUrl(remoteApk)) remoteApk = "";
                    if (!SHA256.matcher(remoteSha256).matches()) remoteSha256 = "";
                    remoteRequired = remoteThreshold > 0L && installedCode < remoteThreshold;
                }

                SharedPreferences.Editor remoteEdit = prefs.edit()
                        .putBoolean("remote_update_required", remoteRequired)
                        .putLong("remote_required_version_code", remoteRequired ? remoteThreshold : 0L);
                if (remoteRequired) {
                    if (remoteVersionName.isEmpty()) {
                        remoteVersionName = "version code " + remoteThreshold;
                    }
                    remoteEdit.putString("remote_required_version", remoteVersionName)
                            .putString("remote_apk_url", remoteApk)
                            .putString("remote_apk_sha256", remoteSha256);
                } else {
                    remoteEdit.remove("remote_required_version")
                            .remove("remote_apk_url")
                            .remove("remote_apk_sha256");
                }
                remoteEdit.apply();
            } else {
                remoteRequired = prefs.getBoolean("remote_update_required", false);
                remoteThreshold = prefs.getLong("remote_required_version_code", 0L);
                remoteVersionName = prefs.getString("remote_required_version", "");
                remoteApk = prefs.getString("remote_apk_url", "");
                remoteSha256 = prefs.getString("remote_apk_sha256", "");
            }

            // Keep GitHub Releases as a public fallback and retain the existing
            // FCM requirement handling for devices that have received a push.
            connection = (HttpURLConnection) new URL(API).openConnection();
            connection.setRequestMethod("GET");
            connection.setConnectTimeout(10000);
            connection.setReadTimeout(10000);
            connection.setRequestProperty("Accept", "application/vnd.github+json");
            connection.setRequestProperty("User-Agent", "RIVUNE-Android-App");
            if (connection.getResponseCode() != HttpURLConnection.HTTP_OK) {
                if (remoteRequired) sendUpdateSignal(context);
                return remoteRequired ? Result.success() : Result.retry();
            }

            StringBuilder body = new StringBuilder();
            try (InputStream in = connection.getInputStream();
                 BufferedReader reader = new BufferedReader(new InputStreamReader(in))) {
                String line;
                while ((line = reader.readLine()) != null) body.append(line);
            }

            JSONObject release = new JSONObject(body.toString());
            String latest = release.optString("tag_name", "").trim();
            String apk = null;
            String checksumUrl = null;
            JSONArray assets = release.optJSONArray("assets");
            if (assets != null) {
                for (int i = 0; i < assets.length(); i++) {
                    JSONObject asset = assets.optJSONObject(i);
                    if (asset == null) continue;
                    String assetName = asset.optString("name", "").toLowerCase(Locale.ROOT);
                    if (assetName.endsWith(".apk")) {
                        apk = asset.optString("browser_download_url", null);
                    } else if (assetName.endsWith(".apk.sha256")) {
                        checksumUrl = asset.optString("browser_download_url", null);
                    }
                }
            }
            if (latest.isEmpty() || apk == null || apk.isEmpty()) {
                if (remoteRequired) sendUpdateSignal(context);
                return remoteRequired ? Result.success() : Result.retry();
            }
            if (!isTrustedApkUrl(apk)) return Result.failure();

            String latestSha256 = downloadChecksum(checksumUrl);
            String installedName = packageInfo.versionName == null ? "" : packageInfo.versionName;
            boolean savedRequirement = prefs.getBoolean("update_required", false);
            String savedRequiredVersion = prefs.getString("required_version", "");
            String savedRequiredApk = prefs.getString("required_apk_url", "");
            String savedRequiredSha256 = prefs.getString("required_apk_sha256", "");

            String requiredVersion = latest;
            String requiredApk = apk;
            String requiredSha256 = latestSha256;
            if (savedRequirement && savedRequiredVersion != null
                    && !savedRequiredVersion.trim().isEmpty()
                    && compareVersions(savedRequiredVersion, latest) > 0) {
                requiredVersion = savedRequiredVersion;
                requiredApk = savedRequiredApk;
                requiredSha256 = savedRequiredSha256;
            }

            boolean legacyRequired = compareVersions(installedName, requiredVersion) < 0;
            SharedPreferences.Editor edit = prefs.edit()
                    .putLong("last_successful_check", System.currentTimeMillis())
                    .putString("latest_version", latest)
                    .putString("latest_apk_url", apk)
                    .putBoolean("update_required", legacyRequired);
            if (legacyRequired) {
                edit.putString("required_version", requiredVersion)
                        .putString("required_apk_url", requiredApk == null ? "" : requiredApk)
                        .putString("required_apk_sha256",
                                SHA256.matcher(requiredSha256).matches() ? requiredSha256 : "");
            } else {
                edit.remove("required_version").remove("required_apk_url")
                        .remove("required_apk_sha256");
            }
            edit.apply();

            // Notify the Activity after every successful policy refresh so a
            // previously displayed gate can also be dismissed when the policy clears.
            sendUpdateSignal(context);
            return Result.success();
        } catch (Exception error) {
            if (remoteRequired) {
                sendUpdateSignal(context);
                return Result.success();
            }
            return Result.retry();
        } finally {
            if (connection != null) connection.disconnect();
        }
    }

    private static void sendUpdateSignal(Context context) {
        Intent intent = new Intent(ACTION);
        intent.setPackage(context.getPackageName());
        context.sendBroadcast(intent);
    }

    /** Read the small SHA-256 sidecar published with each official APK. */
    private static String downloadChecksum(String checksumUrl) {
        if (!isTrustedApkUrl(checksumUrl)) return "";
        HttpURLConnection checksumConnection = null;
        try {
            checksumConnection = (HttpURLConnection) new URL(checksumUrl).openConnection();
            checksumConnection.setInstanceFollowRedirects(true);
            checksumConnection.setConnectTimeout(10000);
            checksumConnection.setReadTimeout(10000);
            checksumConnection.setRequestProperty("User-Agent", "RIVUNE-Android-App");
            if (checksumConnection.getResponseCode() != HttpURLConnection.HTTP_OK
                    || !"https".equalsIgnoreCase(checksumConnection.getURL().getProtocol())) {
                return "";
            }
            String host = checksumConnection.getURL().getHost();
            if (!"github.com".equalsIgnoreCase(host)
                    && !"release-assets.githubusercontent.com".equalsIgnoreCase(host)
                    && !"objects.githubusercontent.com".equalsIgnoreCase(host)) {
                return "";
            }
            StringBuilder body = new StringBuilder();
            try (InputStream input = checksumConnection.getInputStream();
                 BufferedReader reader = new BufferedReader(new InputStreamReader(input))) {
                int character;
                while ((character = reader.read()) != -1 && body.length() < 256) {
                    body.append((char) character);
                }
            }
            java.util.regex.Matcher matcher =
                    Pattern.compile("(?i)([a-f0-9]{64})").matcher(body.toString());
            return matcher.find() ? matcher.group(1).toLowerCase(Locale.ROOT) : "";
        } catch (Exception ignored) {
            return "";
        } finally {
            if (checksumConnection != null) checksumConnection.disconnect();
        }
    }

    private static boolean isTrustedApkUrl(String value) {
        return value != null && value.toLowerCase(Locale.ROOT).startsWith(APK_PREFIX);
    }

    private static String clean(String value) {
        return value == null ? "" : value.trim();
    }

    private int compareVersions(String installed, String latest) {
        String[] a = (installed == null ? "" : installed.trim().replaceFirst("^[vV]", ""))
                .split("[.+-]", -1);
        String[] b = (latest == null ? "" : latest.trim().replaceFirst("^[vV]", ""))
                .split("[.+-]", -1);
        for (int i = 0; i < Math.max(a.length, b.length); i++) {
            String av = i < a.length ? a[i] : "0";
            String bv = i < b.length ? b[i] : "0";
            if (!av.matches("\\d+") || !bv.matches("\\d+"))
                throw new IllegalArgumentException("Release versions must be numeric");
            int result = Long.compare(Long.parseLong(av), Long.parseLong(bv));
            if (result != 0) return result;
        }
        return 0;
    }
}
