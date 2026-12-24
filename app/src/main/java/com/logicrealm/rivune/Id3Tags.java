package com.logicrealm.rivune;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;

/** ID3v2.3 tag for a converted MP3: title, artist, album and cover art. */
final class Id3Tags {
    static final int MAX_COVER_BYTES = 512 * 1024;

    private Id3Tags() {}

    /** Returns the tag bytes, or an empty array when there is nothing to write. */
    static byte[] build(String title, String artist, String album, byte[] cover) {
        ByteArrayOutputStream frames = new ByteArrayOutputStream();
        writeText(frames, "TIT2", title);
        writeText(frames, "TPE1", artist);
        writeText(frames, "TALB", album);
        if (cover != null && cover.length > 0 && cover.length <= MAX_COVER_BYTES) writePicture(frames, cover);
        byte[] body = frames.toByteArray();
        if (body.length == 0) return new byte[0];
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(new byte[]{'I', 'D', '3', 3, 0, 0}, 0, 6);
        int size = body.length;
        out.write((size >> 21) & 0x7f);
        out.write((size >> 14) & 0x7f);
        out.write((size >> 7) & 0x7f);
        out.write(size & 0x7f);
        out.write(body, 0, body.length);
        return out.toByteArray();
    }

    private static void writeText(ByteArrayOutputStream out, String id, String value) {
        if (value == null || value.trim().isEmpty()) return;
        byte[] text = value.trim().getBytes(StandardCharsets.UTF_16LE);
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        body.write(1);      // UTF-16 with a byte order mark
        body.write(0xFF);
        body.write(0xFE);
        body.write(text, 0, text.length);
        writeFrame(out, id, body.toByteArray());
    }

    private static void writePicture(ByteArrayOutputStream out, byte[] picture) {
        String mime = isPng(picture) ? "image/png" : "image/jpeg";
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        body.write(0);      // ISO-8859-1
        byte[] mimeBytes = mime.getBytes(StandardCharsets.ISO_8859_1);
        body.write(mimeBytes, 0, mimeBytes.length);
        body.write(0);
        body.write(3);      // front cover
        body.write(0);      // empty description
        body.write(picture, 0, picture.length);
        writeFrame(out, "APIC", body.toByteArray());
    }

    private static void writeFrame(ByteArrayOutputStream out, String id, byte[] body) {
        byte[] idBytes = id.getBytes(StandardCharsets.ISO_8859_1);
        out.write(idBytes, 0, idBytes.length);
        int size = body.length;   // frame sizes are plain big-endian in ID3v2.3
        out.write((size >> 24) & 0xff);
        out.write((size >> 16) & 0xff);
        out.write((size >> 8) & 0xff);
        out.write(size & 0xff);
        out.write(0);
        out.write(0);
        out.write(body, 0, body.length);
    }

    private static boolean isPng(byte[] data) {
        return data.length > 4 && (data[0] & 0xff) == 0x89 && data[1] == 'P' && data[2] == 'N' && data[3] == 'G';
    }
}
