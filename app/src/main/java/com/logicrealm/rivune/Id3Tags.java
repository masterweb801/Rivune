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

    /** Replaces the ID3v2 tag at the start of an MP3 file with newTag and keeps the audio after it. */
    static void replaceTag(java.io.File file, byte[] newTag) throws java.io.IOException {
        java.io.File temp = new java.io.File(file.getParentFile(), file.getName() + ".tmp");
        long skip = 0;
        try (java.io.FileInputStream in = new java.io.FileInputStream(file)) {
            byte[] head = new byte[10];
            if (readFully(in, head) == 10 && head[0] == 'I' && head[1] == 'D' && head[2] == '3') {
                long size = ((head[6] & 0x7f) << 21) | ((head[7] & 0x7f) << 14) | ((head[8] & 0x7f) << 7) | (head[9] & 0x7f);
                skip = 10 + size;
                if ((head[5] & 0x10) != 0) skip += 10; // footer present
            }
        }
        try (java.io.FileInputStream in = new java.io.FileInputStream(file);
             java.io.OutputStream out = new java.io.FileOutputStream(temp)) {
            out.write(newTag, 0, newTag.length);
            long remaining = skip;
            while (remaining > 0) {
                long n = in.skip(remaining);
                if (n <= 0) break;
                remaining -= n;
            }
            byte[] buffer = new byte[64 * 1024];
            int read;
            while ((read = in.read(buffer)) != -1) out.write(buffer, 0, read);
        }
        if (!file.delete() || !temp.renameTo(file)) {
            temp.delete();
            throw new java.io.IOException("Could not save the song.");
        }
    }

    private static int readFully(java.io.InputStream in, byte[] into) throws java.io.IOException {
        int total = 0;
        int n;
        while (total < into.length && (n = in.read(into, total, into.length - total)) != -1) total += n;
        return total;
    }
}
