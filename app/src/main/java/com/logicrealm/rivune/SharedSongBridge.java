package com.logicrealm.rivune;

import android.app.Activity;
import android.content.ContentResolver;
import android.content.Intent;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.provider.OpenableColumns;
import android.util.Base64;
import android.view.Gravity;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.FrameLayout;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.webkit.JavascriptInterface;
import android.webkit.WebView;
import android.widget.Toast;

import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.util.Locale;

/**
 * Songs shared to RIVUNE from another app (an MP3 sent with the Android share sheet).
 *
 * The MP3 is copied into this app's private cache. Nothing is uploaded here: after the
 * listener confirms they have the right to share the song, the web page reads the cached
 * file in chunks and uploads it with its own signed-in session (upload.php), so the same
 * account checks and limits apply as the browser upload.
 */
final class SharedSongBridge {
    static final long MAX_BYTES = 15L * 1024 * 1024;
    private static final int CHUNK_BYTES = 1024 * 1024;

    private final Activity activity;
    private final File dir;
    private final Object lock = new Object();
    private File file;
    private String name = "";
    private long size;
    private WebView webView;

    private ShareSongScreen screen;   // UI thread only

    SharedSongBridge(Activity activity) {
        this.activity = activity;
        this.dir = new File(activity.getCacheDir(), "shared-song");
    }

    void attach(WebView view) {
        webView = view;
    }

    void detach() {
        webView = null;
    }

    /** True when the intent is a song share; the copy runs in the background. */
    boolean accept(Intent intent, Runnable onReady) {
        if (intent == null || !Intent.ACTION_SEND.equals(intent.getAction())) return false;
        Uri uri = streamExtra(intent);
        if (uri == null) return false;
        String type = intent.getType() == null ? "" : intent.getType().toLowerCase(Locale.ROOT);
        if (type.startsWith("audio/") && !isMp3Type(type)) {
            // Other audio formats are converted to MP3 on the phone first, on the upload screen.
            activity.runOnUiThread(() -> { if (screen != null) screen.open(uri); });
            return true;
        }
        activity.runOnUiThread(() -> { if (screen != null) screen.preparing(); });
        new Thread(() -> copyIn(uri, type, onReady), "rivune-share-copy").start();
        return true;
    }

    private static boolean isMp3Type(String type) {
        return type.equals("audio/mpeg") || type.equals("audio/mp3");
    }

    /** Re-reads the pending file's size after its tags were rewritten. */
    void refreshSize() {
        synchronized (lock) {
            if (file != null) size = file.length();
        }
    }

    /** The pending MP3 file, or null when none is waiting. */
    File currentFile() {
        synchronized (lock) {
            return file;
        }
    }

    void setScreen(ShareSongScreen screen) {
        this.screen = screen;
    }

    /** Makes a converted MP3 the pending share and tells the page, which then asks for the rights step. */
    void useFile(File converted, String convertedName, Runnable onReady) {
        synchronized (lock) {
            file = converted;
            name = convertedName;
            size = converted.length();
        }
        if (onReady != null) onReady.run();
    }

    @JavascriptInterface
    public String pending() {
        synchronized (lock) {
            if (file == null || !file.isFile()) return "";
            try {
                return new JSONObject().put("name", name).put("size", size).toString();
            } catch (org.json.JSONException error) {
                return "";
            }
        }
    }

    /** Base64 of up to 1 MB of the pending song starting at offset; "" at the end. */
    @JavascriptInterface
    public String chunk(double offset, int length) {
        File source;
        synchronized (lock) {
            source = file;
        }
        if (source == null || !source.isFile() || offset < 0) return "";
        int wanted = Math.max(0, Math.min(length, CHUNK_BYTES));
        byte[] bytes = new byte[wanted];
        try (RandomAccessFile reader = new RandomAccessFile(source, "r")) {
            long position = (long) offset;
            if (position >= reader.length()) return "";
            reader.seek(position);
            int read = reader.read(bytes, 0, wanted);
            if (read <= 0) return "";
            return Base64.encodeToString(bytes, 0, read, Base64.NO_WRAP);
        } catch (java.io.IOException error) {
            return "";
        }
    }

    private static Uri streamExtra(Intent intent) {
        if (Build.VERSION.SDK_INT >= 33) return intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri.class);
        return intent.getParcelableExtra(Intent.EXTRA_STREAM);
    }

    private void copyIn(Uri uri, String type, Runnable onReady) {
        ContentResolver resolver = activity.getContentResolver();
        String displayName = "";
        long knownSize = -1;
        try (Cursor cursor = resolver.query(uri, new String[]{OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE}, null, null, null)) {
            if (cursor != null && cursor.moveToFirst()) {
                displayName = cursor.isNull(0) ? "" : cursor.getString(0);
                knownSize = cursor.isNull(1) ? -1 : cursor.getLong(1);
            }
        } catch (RuntimeException ignored) {
            // Some providers do not answer queries; the copy below still runs.
        }
        boolean isMp3 = type.equals("audio/mpeg") || type.equals("audio/mp3")
                || displayName.toLowerCase(Locale.ROOT).endsWith(".mp3");
        if (!isMp3) {
            toast("Only MP3 songs can be shared to RIVUNE.");
            return;
        }
        if (knownSize > MAX_BYTES) {
            toast("That song is too big. The limit is 15 MB.");
            return;
        }
        if (displayName.isEmpty()) displayName = "shared-song.mp3";
        dir.mkdirs();
        File target = new File(dir, "song.mp3");
        long copied = 0;
        try (InputStream in = resolver.openInputStream(uri);
             OutputStream out = new FileOutputStream(target)) {
            if (in == null) throw new java.io.IOException("no stream");
            byte[] buffer = new byte[64 * 1024];
            int read;
            while ((read = in.read(buffer)) != -1) {
                copied += read;
                if (copied > MAX_BYTES) {
                    out.close();
                    target.delete();
                    toast("That song is too big. The limit is 15 MB.");
                    return;
                }
                out.write(buffer, 0, read);
            }
        } catch (java.io.IOException | SecurityException error) {
            target.delete();
            toast("Could not read the shared song. Try sharing it again.");
            return;
        }
        synchronized (lock) {
            file = target;
            name = displayName;
            size = copied;
        }
        final String shownName = displayName.isEmpty() ? "" : displayName;
        activity.runOnUiThread(() -> { if (screen != null) screen.suggestTitle(shownName); });
        if (onReady != null) activity.runOnUiThread(onReady);
    }

    /** Shows a short message and closes the upload screen, which was still preparing the song. */
    private void toast(String message) {
        activity.runOnUiThread(() -> {
            Toast.makeText(activity, message, Toast.LENGTH_LONG).show();
            if (screen != null) screen.onShareCleared();
        });
    }

    /** The page asks for the rights step: the upload screen shows it. */
    @JavascriptInterface
    public void confirm() {
        final String songName;
        synchronized (lock) {
            if (file == null) return;
            songName = name;
        }
        activity.runOnUiThread(() -> { if (screen != null) screen.showUpload(ShareSongScreen.STAGE_CONFIRM, songName, ""); });
    }

    /** The page reports its progress: "uploading", "added" or "failed" with a message. */
    @JavascriptInterface
    public void report(String stageName, String message) {
        final String text = message == null ? "" : message;
        final String next = stageName == null ? "" : stageName;
        activity.runOnUiThread(() -> {
            if (screen == null) return;
            String songName;
            synchronized (lock) {
                songName = name;
            }
            if ("uploading".equals(next)) screen.showUpload(ShareSongScreen.STAGE_UPLOADING, songName, "");
            else if ("added".equals(next)) screen.showUpload(ShareSongScreen.STAGE_ADDED, songName, text);
            else if ("failed".equals(next)) screen.showUpload(ShareSongScreen.STAGE_FAILED, songName, text);
        });
    }

    /** Removes the cached copy once it is uploaded, cancelled or no longer needed. */
    @JavascriptInterface
    public void clear() {
        synchronized (lock) {
            if (file != null) file.delete();
            file = null;
            name = "";
            size = 0;
        }
        activity.runOnUiThread(() -> { if (screen != null) screen.onShareCleared(); });
    }

    /** The upload screen's Upload button: the page uploads the pending song with its own session. */
    void uploadNow() {
        WebView view = webView;
        if (view == null) {
            if (screen != null) screen.showUpload(ShareSongScreen.STAGE_FAILED, "", "Open RIVUNE and share the song again.");
            return;
        }
        view.evaluateJavascript("window.RivuneUploads&&RivuneUploads.uploadShared()", null);
    }
}
