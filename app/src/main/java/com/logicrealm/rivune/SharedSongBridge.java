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

    // Upload card, shown over the library. Every stage is visible, not only as a toast.
    private static final int STAGE_NONE = 0;
    private static final int STAGE_CONFIRM = 1;
    private static final int STAGE_UPLOADING = 2;
    private static final int STAGE_ADDED = 3;
    private static final int STAGE_FAILED = 4;
    private int stage = STAGE_NONE;     // UI thread only
    private String cardName = "";       // UI thread only
    private View card;
    private TextView cardTitle;
    private TextView cardBody;
    private CheckBox cardRights;
    private ProgressBar cardProgress;
    private Button cardPrimary;
    private Button cardSecondary;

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
            // Other audio formats are converted to MP3 on the phone first (ShareConvertActivity).
            Intent convert = new Intent(activity, ShareConvertActivity.class)
                    .setAction(Intent.ACTION_SEND)
                    .setType(type)
                    .putExtra(Intent.EXTRA_STREAM, uri)
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            activity.startActivity(convert);
            return true;
        }
        new Thread(() -> copyIn(uri, type, onReady), "rivune-share-copy").start();
        return true;
    }

    private static boolean isMp3Type(String type) {
        return type.equals("audio/mpeg") || type.equals("audio/mp3");
    }

    private static File offeredFile;
    private static String offeredName;

    /** Called by ShareConvertActivity with the converted MP3 once it is written. */
    static synchronized void offerConverted(File file, String name) {
        offeredFile = file;
        offeredName = name;
    }

    /** Takes a converted song offered by ShareConvertActivity and makes it the pending share. */
    boolean takeConverted(Runnable onReady) {
        File converted;
        String convertedName;
        synchronized (SharedSongBridge.class) {
            converted = offeredFile;
            convertedName = offeredName;
            offeredFile = null;
            offeredName = null;
        }
        if (converted == null || !converted.isFile()) return false;
        synchronized (lock) {
            file = converted;
            name = convertedName == null ? "shared-song.mp3" : convertedName;
            size = converted.length();
        }
        if (onReady != null) onReady.run();
        return true;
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
        if (onReady != null) activity.runOnUiThread(onReady);
    }

    private void toast(String message) {
        activity.runOnUiThread(() -> Toast.makeText(activity, message, Toast.LENGTH_LONG).show());
    }

    /** Returns {"name":...,"size":...} for the pending song, or "" when none is waiting. */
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

    /** Shows the rights step on the upload card. The page uploads only after Upload is tapped. */
    @JavascriptInterface
    public void confirm() {
        final String songName;
        synchronized (lock) {
            if (file == null) return;
            songName = name;
        }
        activity.runOnUiThread(() -> showStage(STAGE_CONFIRM, songName, ""));
    }

    /** The page reports its progress: "uploading", "added" or "failed" with a message. */
    @JavascriptInterface
    public void report(String stageName, String message) {
        final String text = message == null ? "" : message;
        final String next = stageName == null ? "" : stageName;
        activity.runOnUiThread(() -> {
            if ("uploading".equals(next)) showStage(STAGE_UPLOADING, cardName, "");
            else if ("added".equals(next)) showStage(STAGE_ADDED, cardName, text);
            else if ("failed".equals(next)) showStage(STAGE_FAILED, cardName, text);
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
        // Older pages clear the song without reporting a result; hide the card then.
        activity.runOnUiThread(() -> {
            if (stage == STAGE_CONFIRM || stage == STAGE_UPLOADING) hideCard();
        });
    }

    private void showStage(int next, String songName, String message) {
        ensureCard();
        stage = next;
        cardName = songName;
        card.setVisibility(View.VISIBLE);
        boolean confirming = next == STAGE_CONFIRM;
        boolean uploading = next == STAGE_UPLOADING;
        cardRights.setVisibility(confirming ? View.VISIBLE : View.GONE);
        cardRights.setChecked(false);
        cardProgress.setVisibility(uploading ? View.VISIBLE : View.GONE);
        cardSecondary.setVisibility(confirming ? View.VISIBLE : View.GONE);
        cardPrimary.setVisibility(uploading ? View.GONE : View.VISIBLE);
        cardPrimary.setEnabled(!confirming);

        if (confirming) {
            cardTitle.setText("Upload to RIVUNE?");
            cardBody.setText("\u201C" + songName + "\u201D will join the public library. Only upload music you have the right to share.");
            cardPrimary.setText("Upload");
        } else if (uploading) {
            cardTitle.setText("Uploading\u2026");
            cardBody.setText("\u201C" + songName + "\u201D");
        } else if (next == STAGE_ADDED) {
            cardTitle.setText("Added to the library");
            cardBody.setText(message.isEmpty() ? "\u201C" + songName + "\u201D" : message);
            cardPrimary.setText("Done");
        } else {
            cardTitle.setText("Upload failed");
            cardBody.setText(message.isEmpty() ? "Couldn\u2019t upload this song." : message);
            cardPrimary.setText("Close");
        }
    }

    private void ensureCard() {
        if (card != null) return;
        ViewGroup content = activity.findViewById(android.R.id.content);
        card = LayoutInflater.from(activity).inflate(R.layout.view_shared_song_card, content, false);
        cardTitle = card.findViewById(R.id.card_title);
        cardBody = card.findViewById(R.id.card_body);
        cardRights = card.findViewById(R.id.card_rights);
        cardProgress = card.findViewById(R.id.card_progress);
        cardPrimary = card.findViewById(R.id.card_primary);
        cardSecondary = card.findViewById(R.id.card_secondary);
        cardRights.setOnCheckedChangeListener((button, checked) -> {
            if (stage == STAGE_CONFIRM) cardPrimary.setEnabled(checked);
        });
        cardPrimary.setOnClickListener(view -> onPrimary());
        cardSecondary.setOnClickListener(view -> clear());
        float density = activity.getResources().getDisplayMetrics().density;
        int margin = Math.round(12 * density);
        FrameLayout.LayoutParams params = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM);
        params.setMargins(margin, 0, margin, margin);
        content.addView(card, params);
        card.setVisibility(View.GONE);
    }

    private void onPrimary() {
        if (stage == STAGE_CONFIRM) {
            WebView view = webView;
            if (view == null) {
                showStage(STAGE_FAILED, cardName, "Open RIVUNE and share the song again.");
                return;
            }
            showStage(STAGE_UPLOADING, cardName, "");
            view.evaluateJavascript("window.RivuneUploads&&RivuneUploads.uploadShared()", null);
        } else {
            hideCard();
        }
    }

    private void hideCard() {
        stage = STAGE_NONE;
        if (card != null) card.setVisibility(View.GONE);
    }
}
