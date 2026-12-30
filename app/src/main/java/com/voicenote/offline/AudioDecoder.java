package com.voicenote.offline;

import android.content.Context;
import android.media.AudioFormat;
import android.media.MediaCodec;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.net.Uri;
import android.os.ParcelFileDescriptor;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;

/**
 * Decodes a media file (mp3 / m4a / wav / ogg / aac / flac ... supported by MediaCodec)
 * into 16 kHz mono float PCM chunks for TinyASR.
 */
final class AudioDecoder {

    interface PcmSink {
        default void onDuration(long durationUs) {}
        void onPcm(float[] pcm) throws Exception;
    }

    static void decode(Context context, Uri uri, PcmSink sink) throws Exception {
        ParcelFileDescriptor pfd = null;
        MediaExtractor extractor = null;
        MediaCodec codec = null;
        try {
            pfd = context.getContentResolver().openFileDescriptor(uri, "r");
            if (pfd == null) throw new IOException("无法读取所选音频文件");

            extractor = new MediaExtractor();
            extractor.setDataSource(pfd.getFileDescriptor());

            int track = -1;
            MediaFormat format = null;
            for (int i = 0; i < extractor.getTrackCount(); i++) {
                MediaFormat f = extractor.getTrackFormat(i);
                String mime = f.getString(MediaFormat.KEY_MIME);
                if (mime != null && mime.startsWith("audio/")) {
                    track = i;
                    format = f;
                    break;
                }
            }
            if (track < 0 || format == null) throw new IOException("文件中没有音频轨道");
            extractor.selectTrack(track);
            if (format.containsKey(MediaFormat.KEY_DURATION)) {
                sink.onDuration(format.getLong(MediaFormat.KEY_DURATION));
            }

            String mime = format.getString(MediaFormat.KEY_MIME);
            codec = MediaCodec.createDecoderByType(mime);
            codec.configure(format, null, null, 0);
            codec.start();

            Resampler resampler = null;
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            boolean eof = false;
            long totalFrames = 0;

            while (true) {
                int inIdx = codec.dequeueInputBuffer(0);
                if (inIdx >= 0) {
                    ByteBuffer in = codec.getInputBuffer(inIdx);
                    in.clear();
                    int size = extractor.readSampleData(in, 0);
                    if (size < 0) {
                        codec.queueInputBuffer(inIdx, 0, 0, 0,
                                MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                        eof = true;
                    } else {
                        codec.queueInputBuffer(inIdx, 0, size, extractor.getSampleTime(), 0);
                        extractor.advance();
                    }
                }

                int outIdx = codec.dequeueOutputBuffer(info, 0);
                if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    MediaFormat of = codec.getOutputFormat();
                    int rate = of.getInteger(MediaFormat.KEY_SAMPLE_RATE);
                    int ch = of.getInteger(MediaFormat.KEY_CHANNEL_COUNT);
                    int enc = of.containsKey(MediaFormat.KEY_PCM_ENCODING)
                            ? of.getInteger(MediaFormat.KEY_PCM_ENCODING)
                            : AudioFormat.ENCODING_PCM_16BIT;
                    resampler = new Resampler(rate, ch, enc, sink);
                } else if (outIdx >= 0) {
                    if (resampler == null) {
                        MediaFormat of = codec.getOutputFormat();
                        int rate = of.getInteger(MediaFormat.KEY_SAMPLE_RATE);
                        int ch = of.getInteger(MediaFormat.KEY_CHANNEL_COUNT);
                        int enc = of.containsKey(MediaFormat.KEY_PCM_ENCODING)
                                ? of.getInteger(MediaFormat.KEY_PCM_ENCODING)
                                : AudioFormat.ENCODING_PCM_16BIT;
                        resampler = new Resampler(rate, ch, enc, sink);
                    }
                    ByteBuffer out = codec.getOutputBuffer(outIdx);
                    if (out != null && info.size > 0) {
                        out.order(ByteOrder.LITTLE_ENDIAN);
                        out.position(info.offset);
                        out.limit(info.offset + info.size);
                        // slice() 会把字节序重置为 BIG_ENDIAN，必须重新设为 SMALL_ENDIAN
                        ByteBuffer slice = out.slice();
                        slice.order(ByteOrder.LITTLE_ENDIAN);
                        resampler.feed(slice);
                        totalFrames += resampler.framesConsumed();
                    }
                    codec.releaseOutputBuffer(outIdx, false);
                    if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break;
                }
                if (eof && outIdx == MediaCodec.INFO_TRY_AGAIN_LATER) {
                    // decoder is still draining; keep polling
                }
            }
            if (resampler != null) resampler.flush();
            if (totalFrames < 1600) throw new IOException("音频太短，未检测到有效语音");
        } finally {
            if (codec != null) {
                try { codec.stop(); } catch (Exception ignored) {}
                try { codec.release(); } catch (Exception ignored) {}
            }
            if (extractor != null) {
                try { extractor.release(); } catch (Exception ignored) {}
            }
            if (pfd != null) {
                try { pfd.close(); } catch (Exception ignored) {}
            }
        }
    }

    private static final int TARGET_RATE = 16000;

    private static final class Resampler {
        private final int srcRate;
        private final int channels;
        private final int encoding;
        private final int bytesPerSample;
        private final PcmSink sink;
        private final float[] out = new float[1600]; // 100 ms
        private int outLen = 0;
        private double pos = 0.0;
        private long consumed = 0;

        Resampler(int srcRate, int channels, int encoding, PcmSink sink) throws IOException {
            if (srcRate <= 0 || channels <= 0) throw new IOException("音频格式异常");
            if (encoding != AudioFormat.ENCODING_PCM_16BIT
                    && encoding != AudioFormat.ENCODING_PCM_FLOAT
                    && encoding != AudioFormat.ENCODING_PCM_32BIT) {
                throw new IOException("不支持的音频编码：" + encoding);
            }
            this.srcRate = srcRate;
            this.channels = channels;
            this.encoding = encoding;
            this.bytesPerSample = encoding == AudioFormat.ENCODING_PCM_FLOAT ? 4
                    : encoding == AudioFormat.ENCODING_PCM_32BIT ? 4 : 2;
            this.sink = sink;
        }

        long framesConsumed() {
            long c = consumed;
            consumed = 0;
            return c;
        }

        void feed(ByteBuffer buf) throws Exception {
            int frameBytes = channels * bytesPerSample;
            int frames = buf.remaining() / frameBytes;
            consumed += frames;
            double step = (double) srcRate / TARGET_RATE;
            while (true) {
                int i0 = (int) pos;
                if (i0 >= frames - 1) break;
                int i1 = i0 + 1;
                double frac = pos - i0;
                float s0 = frame(buf, i0, frameBytes);
                float s1 = frame(buf, i1, frameBytes);
                out[outLen++] = (float) (s0 + (s1 - s0) * frac);
                pos += step;
                if (outLen == out.length) {
                    sink.onPcm(Arrays.copyOf(out, out.length));
                    outLen = 0;
                }
            }
            pos -= frames;
            if (pos < 0) pos = 0;
        }

        void flush() throws Exception {
            if (outLen > 0) {
                sink.onPcm(Arrays.copyOf(out, outLen));
                outLen = 0;
            }
        }

        private float frame(ByteBuffer buf, int index, int frameBytes) {
            int base = index * frameBytes;
            float sum = 0f;
            for (int c = 0; c < channels; c++) {
                int off = base + c * bytesPerSample;
                if (encoding == AudioFormat.ENCODING_PCM_FLOAT) {
                    sum += buf.getFloat(off);
                } else if (encoding == AudioFormat.ENCODING_PCM_32BIT) {
                    sum += buf.getInt(off) / 2147483648f;
                } else {
                    sum += buf.getShort(off) / 32768f;
                }
            }
            return sum / channels;
        }
    }
}
