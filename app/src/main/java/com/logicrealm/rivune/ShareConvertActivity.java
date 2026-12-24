package com.logicrealm.rivune;

import android.app.Activity;
import android.content.Intent;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.media.MediaMetadataRetriever;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.OpenableColumns;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.util.Arrays;

/**
 * A song shared to RIVUNE in a format other than MP3. The listener checks the title and artist,
 * the song is converted to MP3 on the phone, and the MP3 then goes through the normal share
 * path (SharedSongBridge), which asks for the rights confirmation and uploads it.
 */
public final class ShareConvertActivity extends Activity {
    /** Intent action that tells MainActivity a converted song is waiting. */
    static final String ACTION_CONVERTED = "com.logicrealm.rivune.SHARED_CONVERTED";
    static final long MAX_SECONDS = 7L * 60L;
    /** Opened from the Upload button: starts by letting the listener pick a song. */
    static final String ACTION_PICK = "com.logicrealm.rivune.PICK_SONG";
    private static final int REQUEST_PICK_SONG = 5101;

    private final Handler main = new Handler(Looper.getMainLooper());
    private Uri source;
    private String fileName = "";
    private String loadedAlbum = "";
    private byte[] cover;
    private volatile boolean busy;
    private volatile boolean cancelled;

    private ImageView coverView;
    private TextView fileView;
    private TextView statusView;
    private EditText titleField;
    private EditText artistField;
    private ProgressBar progress;
    private Button convertButton;
    private Button cancelButton;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        setContentView(R.layout.activity_share_convert);
        coverView = findViewById(R.id.share_cover);
        fileView = findViewById(R.id.share_file);
        statusView = findViewById(R.id.share_status);
        titleField = findViewById(R.id.share_title);
        artistField = findViewById(R.id.share_artist);
        progress = findViewById(R.id.share_progress);
        convertButton = findViewById(R.id.share_convert);
        cancelButton = findViewById(R.id.share_cancel);
        Button chooseButton = findViewById(R.id.share_choose);

        convertButton.setOnClickListener(view -> startConvert());
        cancelButton.setOnClickListener(view -> onCancel());
        chooseButton.setOnClickListener(view -> pickSong());
        convertButton.setEnabled(false);

        Intent intent = getIntent();
        Uri uri = Build.VERSION.SDK_INT >= 33
                ? intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri.class)
                : intent.getParcelableExtra(Intent.EXTRA_STREAM);
        if (uri != null) {
            setSource(uri);
        } else if (savedInstanceState == null) {
            pickSong();
        }
    }

    private void pickSong() {
        Intent pick = new Intent(Intent.ACTION_OPEN_DOCUMENT)
                .addCategory(Intent.CATEGORY_OPENABLE)
                .setType("audio/*");
        try {
            startActivityForResult(pick, REQUEST_PICK_SONG);
        } catch (android.content.ActivityNotFoundException error) {
            statusView.setText("No file picker is available on this phone.");
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != REQUEST_PICK_SONG) return;
        Uri picked = resultCode == RESULT_OK && data != null ? data.getData() : null;
        if (picked == null) {
            if (source == null) finish();   // nothing chosen: back to the library
            return;
        }
        String type = getContentResolver().getType(picked);
        String name = displayName(picked);
        boolean isMp3 = "audio/mpeg".equals(type) || "audio/mp3".equals(type) || name.toLowerCase(java.util.Locale.ROOT).endsWith(".mp3");
        if (isMp3) {
            // MP3s need no conversion: hand them to the library, which shows the upload card.
            Intent handoff = new Intent(this, MainActivity.class)
                    .setAction(Intent.ACTION_SEND)
                    .setType("audio/mpeg")
                    .putExtra(Intent.EXTRA_STREAM, picked)
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            startActivity(handoff);
            finish();
            return;
        }
        setSource(picked);
    }

    private void setSource(Uri uri) {
        source = uri;
        fileName = displayName(uri);
        fileView.setText(fileName.isEmpty() ? "Shared song" : fileName);
        titleField.setText("");
        artistField.setText("");
        coverView.setVisibility(View.GONE);
        convertButton.setEnabled(true);
        loadMetadata();
    }

    @Override
    public void onBackPressed() {
        onCancel();
    }

    private void onCancel() {
        if (busy) {
            cancelled = true;
            statusView.setText("Cancelling\u2026");
            return;
        }
        finish();
    }

    private String displayName(Uri uri) {
        try (Cursor cursor = getContentResolver().query(uri, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (cursor != null && cursor.moveToFirst() && !cursor.isNull(0)) return cursor.getString(0);
        } catch (RuntimeException ignored) {
            // Some providers do not answer queries; the name stays empty.
        }
        return "";
    }

    /** Fills in title, artist and cover from the file's own tags, so the listener can correct them. */
    private void loadMetadata() {
        new Thread(() -> {
            MediaMetadataRetriever retriever = new MediaMetadataRetriever();
            String title = "";
            String artist = "";
            String album = "";
            byte[] picture = null;
            try {
                retriever.setDataSource(this, source);
                title = nullToEmpty(retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE));
                artist = nullToEmpty(retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST));
                album = nullToEmpty(retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ALBUM));
                picture = retriever.getEmbeddedPicture();
            } catch (RuntimeException ignored) {
                // Tags are optional; the listener can type them.
            } finally {
                try {
                    retriever.release();
                } catch (Exception ignored) {
                    // Nothing to release after a failed read.
                }
            }
            Bitmap bitmap = picture == null ? null : BitmapFactory.decodeByteArray(picture, 0, picture.length);
            final String foundTitle = title;
            final String foundArtist = artist;
            final String foundAlbum = album;
            final byte[] foundPicture = picture;
            final Bitmap foundBitmap = bitmap;
            main.post(() -> {
                loadedAlbum = foundAlbum;
                cover = foundPicture;
                if (!foundTitle.isEmpty() && titleField.getText().length() == 0) titleField.setText(foundTitle);
                if (!foundArtist.isEmpty() && artistField.getText().length() == 0) artistField.setText(foundArtist);
                if (foundBitmap != null) {
                    coverView.setImageBitmap(foundBitmap);
                    coverView.setVisibility(View.VISIBLE);
                }
            });
        }, "rivune-share-tags").start();
    }

    private static String nullToEmpty(String value) {
        return value == null ? "" : value.trim();
    }

    private void startConvert() {
        if (busy) return;
        String title = titleField.getText().toString().trim();
        String artist = artistField.getText().toString().trim();
        if (!Mp3Encoder.isAvailable()) {
            statusView.setText("Conversion isn\u2019t available on this device.");
            return;
        }
        busy = true;
        cancelled = false;
        setBusy(true);
        statusView.setText("Converting\u2026");
        new Thread(() -> convert(title, artist), "rivune-share-convert").start();
    }

    private void setBusy(boolean working) {
        convertButton.setEnabled(!working && source != null);
        titleField.setEnabled(!working);
        artistField.setEnabled(!working);
        progress.setVisibility(working ? View.VISIBLE : View.GONE);
        progress.setProgress(0);
    }

    private void convert(String title, String artist) {
        File dir = new File(getCacheDir(), "shared-song");
        dir.mkdirs();
        File part = new File(dir, "song.part");
        File target = new File(dir, "song.mp3");
        ConvertSink sink = new ConvertSink(part, title, artist, loadedAlbum, cover);
        try {
            AudioDecoder.decode(this, source, sink);
            if (cancelled) throw new IOException("cancelled");
            sink.finish();
            if (!part.renameTo(target)) throw new IOException("Could not save the converted song.");
            if (target.length() > SharedSongBridge.MAX_BYTES) {
                target.delete();
                throw new IOException("That song is too big after converting. The limit is 15 MB.");
            }
            SharedSongBridge.offerConverted(target, outputName(title, artist));
            main.post(this::openMainWithConvertedSong);
        } catch (IOException | RuntimeException error) {
            sink.abort();
            part.delete();
            final boolean wasCancelled = cancelled;
            main.post(() -> {
                busy = false;
                setBusy(false);
                if (wasCancelled) {
                    finish();
                    return;
                }
                String message = error.getMessage() == null ? "Couldn\u2019t convert this song." : error.getMessage();
                statusView.setText(message);
                Toast.makeText(this, message, Toast.LENGTH_LONG).show();
            });
        }
    }

    private String outputName(String title, String artist) {
        String base = !title.isEmpty() ? (artist.isEmpty() ? title : artist + " - " + title) : fileName.replaceAll("\\.[^.]+$", "");
        if (base.isEmpty()) base = "shared-song";
        return base + ".mp3";
    }

    private void openMainWithConvertedSong() {
        Intent intent = new Intent(this, MainActivity.class);
        intent.setAction(ACTION_CONVERTED);
        intent.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        startActivity(intent);
        finish();
    }

    /** Encodes decoded PCM to the MP3 file, writing the ID3 tag first. */
    private final class ConvertSink implements AudioDecoder.Sink {
        private final File part;
        private final String title;
        private final String artist;
        private final String album;
        private final byte[] picture;
        private Mp3Encoder encoder;
        private OutputStream out;
        private long totalFrames;
        private long sampleRate;
        private long framesDone;
        private int lastPercent = -1;

        ConvertSink(File part, String title, String artist, String album, byte[] picture) {
            this.part = part;
            this.title = title;
            this.artist = artist;
            this.album = album;
            this.picture = picture;
        }

        @Override
        public void onFormat(int channels, int rate, long durationUs) throws IOException {
            sampleRate = rate;
            totalFrames = durationUs > 0 ? durationUs * rate / 1_000_000L : 0L;
            if (durationUs > MAX_SECONDS * 1_000_000L) throw tooLong();
            encoder = new Mp3Encoder(channels, rate);
            out = new FileOutputStream(part);
            byte[] tag = Id3Tags.build(title, artist, album, picture);
            out.write(tag, 0, tag.length);
        }

        @Override
        public boolean onFrames(short[] left, short[] right, int frames) throws IOException {
            if (cancelled) return false;
            framesDone += frames;
            if (framesDone > MAX_SECONDS * sampleRate) throw tooLong();
            for (int start = 0; start < frames; start += Mp3Encoder.MAX_BLOCK_FRAMES) {
                int count = Math.min(Mp3Encoder.MAX_BLOCK_FRAMES, frames - start);
                short[] l = start == 0 && count == frames ? left : Arrays.copyOfRange(left, start, start + count);
                short[] r = right == null ? null
                        : (start == 0 && count == frames ? right : Arrays.copyOfRange(right, start, start + count));
                int written = encoder.encode(l, r, count);
                out.write(encoder.output(), 0, written);
            }
            reportProgress();
            return true;
        }

        void finish() throws IOException {
            int last = encoder.flush();
            out.write(encoder.output(), 0, last);
            close();
        }

        void abort() {
            close();
        }

        private void close() {
            if (encoder != null) encoder.close();
            encoder = null;
            if (out != null) {
                try { out.close(); } catch (IOException ignored) { }
                out = null;
            }
        }

        private void reportProgress() {
            if (totalFrames <= 0) return;
            int percent = (int) Math.min(100, framesDone * 100 / totalFrames);
            if (percent == lastPercent) return;
            lastPercent = percent;
            main.post(() -> {
                progress.setProgress(percent);
                statusView.setText("Converting " + percent + "%\u2026");
            });
        }

        private IOException tooLong() {
            return new IOException("Songs longer than 7 minutes can\u2019t be converted. Trim the song and try again.");
        }
    }
}
