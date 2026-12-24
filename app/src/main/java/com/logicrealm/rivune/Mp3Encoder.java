package com.logicrealm.rivune;

import java.io.IOException;

/** MP3 encoder (LAME, native: app/src/main/cpp). One instance encodes one song. */
final class Mp3Encoder {
    /** LAME speed setting: 0 is best quality and slowest, 9 is fastest. */
    static final int QUALITY = 7;
    /** Largest block passed to the encoder in one call. */
    static final int MAX_BLOCK_FRAMES = 1152 * 32;

    private static final boolean LOADED;

    static {
        boolean ok;
        try {
            System.loadLibrary("rivunemp3");
            ok = true;
        } catch (UnsatisfiedLinkError error) {
            ok = false;
        }
        LOADED = ok;
    }

    private static native long nOpen(int channels, int sampleRate, int bitrate, int quality);
    private static native int nEncode(long handle, short[] left, short[] right, int count, byte[] out);
    private static native int nFlush(long handle, byte[] out);
    private static native void nClose(long handle);

    static boolean isAvailable() {
        return LOADED;
    }

    /** 128 kbps at 32 kHz and above; 64 kbps for lower rates, which MP3 allows less bitrate for. */
    static int bitrateFor(int sampleRate) {
        return sampleRate >= 32000 ? 128 : 64;
    }

    private final boolean stereo;
    private final byte[] output = new byte[MAX_BLOCK_FRAMES * 2 + 7200];
    private long handle;

    Mp3Encoder(int channels, int sampleRate) throws IOException {
        if (!LOADED) throw new IOException("Conversion isn\u2019t available on this device.");
        handle = nOpen(channels, sampleRate, bitrateFor(sampleRate), QUALITY);
        if (handle == 0) throw new IOException("The MP3 encoder could not start for this song.");
        stereo = channels == 2;
    }

    /** Encodes count frames (at most MAX_BLOCK_FRAMES). The MP3 bytes are output[0..returned). */
    int encode(short[] left, short[] right, int count) throws IOException {
        int written = nEncode(handle, left, stereo ? right : left, count, output);
        if (written < 0) throw new IOException("Conversion failed.");
        return written;
    }

    /** Writes the last MP3 bytes after the final encode call. */
    int flush() throws IOException {
        int written = nFlush(handle, output);
        if (written < 0) throw new IOException("Conversion failed.");
        return written;
    }

    byte[] output() {
        return output;
    }

    void close() {
        if (handle != 0) {
            nClose(handle);
            handle = 0;
        }
    }
}
