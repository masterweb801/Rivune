package com.logicrealm.rivune;

import android.graphics.Bitmap;

/**
 * What the home-screen widget shows. The playback service writes it and the widget provider
 * reads it; both live in the same process, so plain memory is enough. If the process dies the
 * state resets to "idle", which is exactly right because the player died with it.
 */
final class RivuneWidgetState {
    static final class Snapshot {
        final boolean hasMedia;
        final boolean playing;
        final String title;
        final String artist;
        final Bitmap artwork;

        Snapshot(boolean hasMedia, boolean playing, String title, String artist, Bitmap artwork) {
            this.hasMedia = hasMedia;
            this.playing = playing;
            this.title = title;
            this.artist = artist;
            this.artwork = artwork;
        }
    }

    private static boolean hasMedia;
    private static boolean playing;
    private static String title = "";
    private static String artist = "";
    private static Bitmap artwork;

    private RivuneWidgetState() {}

    static synchronized void set(boolean newHasMedia, boolean newPlaying, String newTitle,
            String newArtist) {
        hasMedia = newHasMedia;
        playing = newPlaying;
        title = newTitle == null ? "" : newTitle;
        artist = newArtist == null ? "" : newArtist;
    }

    static synchronized void setArtwork(Bitmap bitmap) {
        artwork = bitmap;
    }

    static synchronized void clear() {
        hasMedia = false;
        playing = false;
        title = "";
        artist = "";
        artwork = null;
    }

    static synchronized Snapshot snapshot() {
        return new Snapshot(hasMedia, playing, title, artist, artwork);
    }
}
