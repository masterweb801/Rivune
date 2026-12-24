package com.logicrealm.rivune;

import android.content.Context;
import android.media.AudioFormat;
import android.media.MediaCodec;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.net.Uri;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.nio.ShortBuffer;

/** Decodes the first audio track of a song to 16-bit PCM with the device's MediaCodec decoder. */
final class AudioDecoder {
    /** Receives the decoded song. */
    interface Sink {
        /** Called once, before any frames, with the stream format. */
        void onFormat(int channels, int sampleRate, long durationUs) throws IOException;

        /** Returns false to stop decoding early. */
        boolean onFrames(short[] left, short[] right, int frames) throws IOException;
    }

    private static final long TIMEOUT_US = 10_000;
    /** Sample rates LAME can write for MP3. */
    private static final int[] MP3_RATES = {8000, 11025, 12000, 16000, 22050, 24000, 32000, 44100, 48000};

    private AudioDecoder() {}

    static void decode(Context context, Uri uri, Sink sink) throws IOException {
        MediaExtractor extractor = new MediaExtractor();
        MediaCodec codec = null;
        try {
            extractor.setDataSource(context, uri, null);
            int track = -1;
            MediaFormat format = null;
            for (int i = 0; i < extractor.getTrackCount(); i++) {
                MediaFormat candidate = extractor.getTrackFormat(i);
                String mime = candidate.containsKey(MediaFormat.KEY_MIME) ? candidate.getString(MediaFormat.KEY_MIME) : "";
                if (mime.startsWith("audio/")) {
                    track = i;
                    format = candidate;
                    break;
                }
            }
            if (track < 0 || format == null) throw new IOException("No audio found in this file.");
            extractor.selectTrack(track);

            String mime = format.getString(MediaFormat.KEY_MIME);
            long durationUs = format.containsKey(MediaFormat.KEY_DURATION) ? format.getLong(MediaFormat.KEY_DURATION) : 0L;
            codec = MediaCodec.createDecoderByType(mime);
            codec.configure(format, null, null, 0);
            codec.start();

            int channels = 0;
            int sampleRate = 0;
            int encoding = AudioFormat.ENCODING_PCM_16BIT;
            boolean formatSent = false;
            boolean inputDone = false;
            boolean outputDone = false;
            boolean keepGoing = true;
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();

            while (!outputDone && keepGoing) {
                if (!inputDone) {
                    int inIndex = codec.dequeueInputBuffer(TIMEOUT_US);
                    if (inIndex >= 0) {
                        ByteBuffer input = codec.getInputBuffer(inIndex);
                        int size = input == null ? -1 : extractor.readSampleData(input, 0);
                        if (size < 0) {
                            codec.queueInputBuffer(inIndex, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                            inputDone = true;
                        } else {
                            codec.queueInputBuffer(inIndex, 0, size, extractor.getSampleTime(), 0);
                            extractor.advance();
                        }
                    }
                }

                int outIndex = codec.dequeueOutputBuffer(info, TIMEOUT_US);
                if (outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    MediaFormat out = codec.getOutputFormat();
                    channels = out.getInteger(MediaFormat.KEY_CHANNEL_COUNT);
                    sampleRate = out.getInteger(MediaFormat.KEY_SAMPLE_RATE);
                    encoding = out.containsKey(MediaFormat.KEY_PCM_ENCODING)
                            ? out.getInteger(MediaFormat.KEY_PCM_ENCODING) : AudioFormat.ENCODING_PCM_16BIT;
                    if (channels < 1 || channels > 2) throw new IOException("Only mono and stereo songs can be converted.");
                    if (!supportedRate(sampleRate)) throw new IOException("This song\u2019s sample rate can\u2019t be converted.");
                    if (!formatSent) {
                        sink.onFormat(channels, sampleRate, durationUs);
                        formatSent = true;
                    }
                } else if (outIndex >= 0) {
                    ByteBuffer buffer = codec.getOutputBuffer(outIndex);
                    if (buffer != null && info.size > 0 && formatSent) {
                        buffer.position(info.offset);
                        buffer.limit(info.offset + info.size);
                        ByteBuffer chunk = buffer.slice().order(ByteOrder.LITTLE_ENDIAN);
                        keepGoing = encoding == AudioFormat.ENCODING_PCM_FLOAT
                                ? deliverFloat(chunk, channels, sink)
                                : deliverShort(chunk, channels, sink);
                    }
                    codec.releaseOutputBuffer(outIndex, false);
                    if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) outputDone = true;
                }
            }
        } finally {
            if (codec != null) {
                try { codec.stop(); } catch (IllegalStateException ignored) { }
                codec.release();
            }
            extractor.release();
        }
    }

    private static boolean supportedRate(int rate) {
        for (int supported : MP3_RATES) {
            if (supported == rate) return true;
        }
        return false;
    }

    private static boolean deliverShort(ByteBuffer chunk, int channels, Sink sink) throws IOException {
        ShortBuffer samples = chunk.asShortBuffer();
        int frames = samples.remaining() / channels;
        short[] left = new short[frames];
        short[] right = channels == 2 ? new short[frames] : null;
        for (int f = 0; f < frames; f++) {
            left[f] = samples.get();
            if (right != null) right[f] = samples.get();
        }
        return frames == 0 || sink.onFrames(left, right, frames);
    }

    private static boolean deliverFloat(ByteBuffer chunk, int channels, Sink sink) throws IOException {
        FloatBuffer samples = chunk.asFloatBuffer();
        int frames = samples.remaining() / channels;
        short[] left = new short[frames];
        short[] right = channels == 2 ? new short[frames] : null;
        for (int f = 0; f < frames; f++) {
            left[f] = toShort(samples.get());
            if (right != null) right[f] = toShort(samples.get());
        }
        return frames == 0 || sink.onFrames(left, right, frames);
    }

    private static short toShort(float value) {
        float scaled = value * 32767f;
        if (scaled > 32767f) return 32767;
        if (scaled < -32768f) return -32768;
        return (short) Math.round(scaled);
    }
}
