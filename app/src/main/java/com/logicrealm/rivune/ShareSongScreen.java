package com.logicrealm.rivune;

import android.content.Intent;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.media.MediaMetadataRetriever;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.provider.OpenableColumns;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.util.Arrays;
import java.util.Locale;

/**
 * The upload screen. It opens over the library and is the one place a song is checked, converted
 * and uploaded: the listener edits the title and artist, a non-MP3 song is converted to MP3 on the
 * phone, and then the rights, uploading, added and failed stages are shown here. The upload itself
 * runs in the website page (SharedSongBridge), which stays as the fallback path.
 */
final class ShareSongScreen {
    static final int STAGE_NONE = 0;
    static final int STAGE_PREPARING = 1;
    static final int STAGE_CONFIRM = 2;
    static final int STAGE_UPLOADING = 3;
    static final int STAGE_ADDED = 4;
    static final int STAGE_FAILED = 5;

    static final long MAX_SECONDS = 7L * 60L;
    private static final int COLOR_TEXT = 0xFFFFFFFF;
    private static final int COLOR_MUTED = 0xFFC8C8D4;
    private static final int COLOR_SUCCESS = 0xFF34D399;
    private static final int COLOR_ERROR = 0xFFF87171;
    private static final long MAX_BYTES = SharedSongBridge.MAX_BYTES;

    private final MainActivity host;
    private final SharedSongBridge bridge;
    private final Handler main = new Handler(Looper.getMainLooper());

    private View root;
    private ImageView cover;
    private TextView coverPlaceholder;
    private TextView fileView;
    private EditText titleField;
    private EditText artistField;
    private TextView stageTitle;
    private TextView statusView;
    private ProgressBar progress;
    private CheckBox rights;
    private Button primary;
    private Button cancelButton;

    private Uri source;
    private String fileName = "";
    private String defaultTitle = "";   // the filename, filled in until the listener or the tags change it
    private String loadedAlbum = "";
    private byte[] pictureBytes;
    private String fileTitle = "";      // the title and artist written in the MP3 right now
    private String fileArtist = "";
    private boolean tagsRead;
    private volatile boolean busy;
    private volatile boolean cancelled;
    private int stage = STAGE_NONE;     // UI thread only
    private String songName = "";       // UI thread only

    ShareSongScreen(MainActivity host, SharedSongBridge bridge) {
        this.host = host;
        this.bridge = bridge;
    }

    boolean isOpen() {
        return root != null && root.getVisibility() == View.VISIBLE;
    }

    /** A new non-MP3 song: show it for checking, then convert. UI thread. */
    void open(Uri uri) {
        ensureRoot();
        source = uri;
        fileName = displayName(uri);
        fileView.setText(fileName.isEmpty() ? "Song" : fileName);
        resetFields();
        fillDefaultTitle(fileName);
        busy = false;
        setStage(STAGE_NONE, "", "");
        root.setVisibility(View.VISIBLE);
        loadMetadata(uri);
    }

    /** An MP3 is being copied in; no conversion needed. UI thread. */
    void preparing() {
        ensureRoot();
        resetFields();
        setStage(STAGE_PREPARING, "", "");
        root.setVisibility(View.VISIBLE);
    }

    /** The copied MP3's filename becomes the default title. UI thread. */
    void suggestTitle(String name) {
        ensureRoot();
        fileName = name;
        fileView.setText(name.isEmpty() ? "Song" : name);
        fillDefaultTitle(name);
    }

    /** Called by the bridge with each upload stage. UI thread. */
    void showUpload(int next, String name, String message) {
        ensureRoot();
        if (next == STAGE_CONFIRM && !tagsRead) loadTags(bridge.currentFile());
        setStage(next, name, message);
        root.setVisibility(View.VISIBLE);
    }

    /** The cached song was cleared by the page: close the stages that were waiting on it. UI thread. */
    void onShareCleared() {
        if (stage == STAGE_CONFIRM || stage == STAGE_UPLOADING || stage == STAGE_PREPARING) hide();
    }

    /** Back button or Cancel. UI thread. */
    void close() {
        if (stage == STAGE_UPLOADING) return;
        if (busy) {
            cancelled = true;
            statusView.setText("Cancelling\u2026");
            return;
        }
        if (stage == STAGE_CONFIRM || stage == STAGE_PREPARING) bridge.clear();
        hide();
    }

    private void hide() {
        stage = STAGE_NONE;
        if (root != null) root.setVisibility(View.GONE);
    }

    private void ensureRoot() {
        if (root != null) return;
        ViewGroup content = host.findViewById(android.R.id.content);
        root = LayoutInflater.from(host).inflate(R.layout.screen_share_song, content, false);
        cover = root.findViewById(R.id.share_cover);
        coverPlaceholder = root.findViewById(R.id.share_cover_placeholder);
        fileView = root.findViewById(R.id.share_file);
        titleField = root.findViewById(R.id.share_title);
        artistField = root.findViewById(R.id.share_artist);
        stageTitle = root.findViewById(R.id.share_stage_title);
        statusView = root.findViewById(R.id.share_status);
        progress = root.findViewById(R.id.share_progress);
        rights = root.findViewById(R.id.share_rights);
        primary = root.findViewById(R.id.share_primary);
        cancelButton = root.findViewById(R.id.share_cancel);

        primary.setOnClickListener(view -> onPrimaryClick());
        cancelButton.setOnClickListener(view -> close());
        rights.setOnCheckedChangeListener((button, checked) -> {
            if (stage == STAGE_CONFIRM) setPrimary("Upload", checked);
        });
        root.setClickable(true); // keeps touches away from the library underneath
        content.addView(root, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        root.setVisibility(View.GONE);
    }

    private void resetFields() {
        titleField.setText("");
        artistField.setText("");
        defaultTitle = "";
        loadedAlbum = "";
        pictureBytes = null;
        fileTitle = "";
        fileArtist = "";
        tagsRead = false;
        cover.setImageDrawable(null);
        cover.setVisibility(View.GONE);
        coverPlaceholder.setVisibility(View.VISIBLE);
    }

    /** Fills the title with the filename, without its extension, while the title is still empty. */
    private void fillDefaultTitle(String name) {
        if (name == null || titleField.getText().length() > 0) return;
        String base = name.replaceAll("\\.[^.]+$", "").trim();
        if (base.isEmpty()) return;
        defaultTitle = base;
        titleField.setText(base);
    }

    /**
     * One layout for every stage: the same cover, fields, status card and buttons are shown,
     * and only the text, the progress bar and the enabled controls change.
     */
    private void setStage(int next, String name, String message) {
        stage = next;
        if (!name.isEmpty()) songName = name;
        boolean editable = (next == STAGE_NONE && !busy) || next == STAGE_CONFIRM;
        titleField.setEnabled(editable);
        artistField.setEnabled(editable);
        rights.setVisibility(next == STAGE_CONFIRM ? View.VISIBLE : View.GONE);
        rights.setChecked(false);
        boolean working = next == STAGE_PREPARING || next == STAGE_UPLOADING;
        progress.setIndeterminate(working);
        progress.setVisibility(working ? View.VISIBLE : View.GONE);
        cancelButton.setVisibility(next == STAGE_ADDED || next == STAGE_FAILED ? View.GONE : View.VISIBLE);
        cancelButton.setEnabled(next != STAGE_UPLOADING);

        // Success is green and errors are red; every other stage uses the normal text colours.
        stageTitle.setTextColor(COLOR_TEXT);
        statusView.setTextColor(COLOR_MUTED);
        switch (next) {
            case STAGE_PREPARING:
                stageTitle.setText("Preparing\u2026");
                statusView.setText("");
                setPrimary("Preparing\u2026", false);
                break;
            case STAGE_CONFIRM:
                stageTitle.setText("Upload to RIVUNE?");
                statusView.setText("Check the title and artist. Only upload music you have the right to share.");
                setPrimary("Upload", false);
                break;
            case STAGE_UPLOADING:
                stageTitle.setText("Uploading\u2026");
                statusView.setText("\u201C" + songName + "\u201D");
                setPrimary("Uploading\u2026", false);
                break;
            case STAGE_ADDED:
                stageTitle.setText("Added to the library");
                stageTitle.setTextColor(COLOR_SUCCESS);
                statusView.setText(message.isEmpty() ? "\u201C" + songName + "\u201D" : message);
                setPrimary("Done", true);
                break;
            case STAGE_FAILED:
                stageTitle.setText("Upload failed");
                stageTitle.setTextColor(COLOR_ERROR);
                statusView.setText(message.isEmpty() ? "Couldn\u2019t upload this song." : message);
                setPrimary("Close", true);
                break;
            default:
                stageTitle.setText(busy ? "Converting\u2026" : "Ready to convert");
                statusView.setText(busy ? "Converting\u2026"
                        : "Check the title and artist, then convert. Songs are converted to MP3 on your phone.");
                progress.setProgress(0);
                setPrimary(busy ? "Converting\u2026" : "Convert and upload", !busy && source != null);
                break;
        }
    }

    private void setPrimary(String text, boolean enabled) {
        primary.setText(text);
        primary.setEnabled(enabled);
    }

    private void onPrimaryClick() {
        if (stage == STAGE_NONE) {
            startConvert();
        } else if (stage == STAGE_CONFIRM) {
            if (!rights.isChecked()) return;
            startUpload();
        } else if (stage == STAGE_ADDED || stage == STAGE_FAILED) {
            hide();
        }
    }

    /** Upload: if the listener changed the title or artist, the tags are rewritten first. */
    private void startUpload() {
        final String title = titleField.getText().toString().trim();
        final String artist = artistField.getText().toString().trim();
        final File target = bridge.currentFile();
        setStage(STAGE_UPLOADING, songName, "");
        if (target == null || (title.equals(fileTitle) && artist.equals(fileArtist))) {
            bridge.uploadNow();
            return;
        }
        final String album = loadedAlbum;
        final byte[] picture = pictureBytes;
        new Thread(() -> {
            String failure = null;
            try {
                Id3Tags.replaceTag(target, Id3Tags.build(title, artist, album, picture));
            } catch (Exception error) {
                failure = "Couldn\u2019t save the title and artist. Try again.";
            }
            final String result = failure;
            main.post(() -> {
                if (result != null) {
                    bridge.clear();
                    showUpload(STAGE_FAILED, songName, result);
                    return;
                }
                bridge.refreshSize();
                fileTitle = title;
                fileArtist = artist;
                bridge.uploadNow();
            });
        }, "rivune-share-retag").start();
    }

    private void startConvert() {
        if (busy || source == null) return;
        if (!Mp3Encoder.isAvailable()) {
            statusView.setText("Conversion isn\u2019t available on this device.");
            return;
        }
        String title = titleField.getText().toString().trim();
        String artist = artistField.getText().toString().trim();
        busy = true;
        cancelled = false;
        setStage(STAGE_NONE, "", "");
        progress.setIndeterminate(false);
        progress.setProgress(0);
        progress.setVisibility(View.VISIBLE);
        Uri input = source;
        new Thread(() -> convert(input, title, artist), "rivune-share-convert").start();
    }

    /** Background thread: decode, encode, and write the MP3 with its tags. */
    private void convert(Uri input, String title, String artist) {
        File dir = new File(host.getCacheDir(), "shared-song");
        dir.mkdirs();
        File part = new File(dir, "song.part");
        File target = new File(dir, "song.mp3");
        Converter sink = new Converter(part, title, artist, loadedAlbum, pictureBytes);
        try {
            AudioDecoder.decode(host, input, sink);
            if (cancelled) throw new IOException("cancelled");
            sink.finish();
            if (!part.renameTo(target)) throw new IOException("Could not save the converted song.");
            if (target.length() > MAX_BYTES) {
                target.delete();
                throw new IOException("That song is too big after converting. The limit is 15 MB.");
            }
            String outputName = outputName(title, artist);
            main.post(() -> finishConvert(target, outputName));
        } catch (IOException | RuntimeException error) {
            sink.abort();
            part.delete();
            boolean wasCancelled = cancelled;
            String message = error.getMessage() == null ? "Couldn\u2019t convert this song." : error.getMessage();
            main.post(() -> {
                busy = false;
                if (wasCancelled) {
                    hide();
                    return;
                }
                setStage(STAGE_NONE, "", "");
                stageTitle.setText("Couldn\u2019t convert");
                stageTitle.setTextColor(COLOR_ERROR);
                statusView.setText(message);
                Toast.makeText(host, message, Toast.LENGTH_LONG).show();
            });
        }
    }

    /** UI thread: the MP3 is ready; hand it to the page, which asks for the rights step. */
    private void finishConvert(File target, String outputName) {
        busy = false;
        setStage(STAGE_NONE, "", "");
        statusView.setText("Converted.");
        bridge.useFile(target, outputName, host::notifySharedSong);
    }

    /** Reads the title, artist, album and cover that the MP3 has right now. */
    private void loadTags(File file) {
        tagsRead = true;
        if (file == null) return;
        new Thread(() -> {
            MediaMetadataRetriever retriever = new MediaMetadataRetriever();
            String title = "";
            String artist = "";
            String album = "";
            byte[] picture = null;
            try {
                retriever.setDataSource(file.getAbsolutePath());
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
                if (file != bridge.currentFile()) return;
                fileTitle = foundTitle;
                fileArtist = foundArtist;
                loadedAlbum = foundAlbum;
                pictureBytes = foundPicture;
                if (!foundTitle.isEmpty() && (titleField.getText().length() == 0
                        || titleField.getText().toString().equals(defaultTitle))) {
                    titleField.setText(foundTitle);
                }
                if (!foundArtist.isEmpty() && artistField.getText().length() == 0) artistField.setText(foundArtist);
                if (foundBitmap != null) {
                    cover.setImageBitmap(foundBitmap);
                    cover.setVisibility(View.VISIBLE);
                    coverPlaceholder.setVisibility(View.GONE);
                }
            });
        }, "rivune-share-tags").start();
    }

    private void loadMetadata(Uri uri) {
        new Thread(() -> {
            MediaMetadataRetriever retriever = new MediaMetadataRetriever();
            String title = "";
            String artist = "";
            String album = "";
            byte[] picture = null;
            try {
                retriever.setDataSource(host, uri);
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
                if (!uri.equals(source)) return; // the listener picked another song meanwhile
                loadedAlbum = foundAlbum;
                pictureBytes = foundPicture;
                if (!foundTitle.isEmpty() && (titleField.getText().length() == 0
                        || titleField.getText().toString().equals(defaultTitle))) {
                    titleField.setText(foundTitle);
                }
                if (!foundArtist.isEmpty() && artistField.getText().length() == 0) artistField.setText(foundArtist);
                if (foundBitmap != null) {
                    cover.setImageBitmap(foundBitmap);
                    cover.setVisibility(View.VISIBLE);
                    coverPlaceholder.setVisibility(View.GONE);
                }
            });
        }, "rivune-share-meta").start();
    }

    private String displayName(Uri uri) {
        try (Cursor cursor = host.getContentResolver().query(uri, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (cursor != null && cursor.moveToFirst() && !cursor.isNull(0)) return cursor.getString(0);
        } catch (RuntimeException ignored) {
            // Some providers do not answer queries; the name stays empty.
        }
        return "";
    }

    private static String nullToEmpty(String value) {
        return value == null ? "" : value.trim();
    }

    private String outputName(String title, String artist) {
        String base = !title.isEmpty()
                ? (artist.isEmpty() ? title : artist + " - " + title)
                : fileName.replaceAll("\\.[^.]+$", "");
        if (base.isEmpty()) base = "shared-song";
        return base + ".mp3";
    }

    /** Encodes decoded PCM to the MP3 file, writing the ID3 tag first. Background thread. */
    private final class Converter implements AudioDecoder.Sink {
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

        Converter(File part, String title, String artist, String album, byte[] picture) {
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
