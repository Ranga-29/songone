package org.songsync.mobile;

import android.content.Context;
import android.media.AudioFormat;
import android.media.MediaCodec;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.net.Uri;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.function.BooleanSupplier;

final class AudioInput {
    interface Sink {
        void write(float sample) throws IOException;
    }

    static final class Decoded {
        static final int CHUNK_FRAMES = 4096;
        final float[] matching;
        final short[][] pcmChunks;
        final int sampleRate;
        final int channels;
        final int totalFrames;

        Decoded(float[] matching, short[][] pcmChunks, int sampleRate, int channels, int totalFrames) {
            this.matching = matching;
            this.pcmChunks = pcmChunks;
            this.sampleRate = sampleRate;
            this.channels = channels;
            this.totalFrames = totalFrames;
        }

        int durationMs() {
            return sampleRate <= 0 ? 0 : (int) Math.round(1000.0 * totalFrames / sampleRate);
        }

        short sampleAt(int frame, int channel) {
            if (frame < 0 || frame >= totalFrames) return 0;
            int chunk = frame / CHUNK_FRAMES;
            int offset = (frame % CHUNK_FRAMES) * channels + (channels == 1 ? 0 : channel);
            return pcmChunks[chunk][offset];
        }
    }

    static final class Downsampler {
        private static final double HP1_B0;
        private static final double HP1_B1;
        private static final double HP1_A1;
        private static final double HP2_B0;
        private static final double HP2_B1;
        private static final double HP2_B2;
        private static final double HP2_A1;
        private static final double HP2_A2;
        private static final double LP2_B0;
        private static final double LP2_B1;
        private static final double LP2_B2;
        private static final double LP2_A1;
        private static final double LP2_A2;

        static {
            double sqrt2 = Math.sqrt(2.0);
            double wh = Math.tan(Math.PI * 220.0 / Matcher.RATE);
            double n1 = 1.0 / (1.0 + wh);
            HP1_B0 = n1;
            HP1_B1 = -n1;
            HP1_A1 = (wh - 1.0) * n1;

            double n2 = 1.0 / (1.0 + sqrt2 * wh + wh * wh);
            HP2_B0 = n2;
            HP2_B1 = -2.0 * n2;
            HP2_B2 = n2;
            HP2_A1 = 2.0 * (wh * wh - 1.0) * n2;
            HP2_A2 = (1.0 - sqrt2 * wh + wh * wh) * n2;

            double wl = Math.tan(Math.PI * 2400.0 / Matcher.RATE);
            double nl = 1.0 / (1.0 + sqrt2 * wl + wl * wl);
            LP2_B0 = wl * wl * nl;
            LP2_B1 = 2.0 * LP2_B0;
            LP2_B2 = LP2_B0;
            LP2_A1 = 2.0 * (wl * wl - 1.0) * nl;
            LP2_A2 = (1.0 - sqrt2 * wl + wl * wl) * nl;
        }

        private final int inputRate;
        private final double aaAlpha;
        private int phase;
        private int count;
        private double aaState;
        private double sum;
        private double hp1z;
        private double hp2z1;
        private double hp2z2;
        private double lp2z1;
        private double lp2z2;

        Downsampler(int inputRate) throws IOException {
            if (inputRate < Matcher.RATE) throw new IOException("Unsupported audio sample rate.");
            this.inputRate = inputRate;
            this.aaAlpha = 1.0 - Math.exp(-2.0 * Math.PI * 2600.0 / inputRate);
        }

        void feed(float sample, Sink sink) throws IOException {
            aaState += aaAlpha * (sample - aaState);
            sum += aaState;
            count++;
            phase += Matcher.RATE;
            if (phase >= inputRate) {
                phase -= inputRate;
                double x = sum / count;
                sum = 0;
                count = 0;
                sink.write(filterSample(x));
            }
        }

        void feedReference(float sample, Reference ref) throws IOException {
            aaState += aaAlpha * (sample - aaState);
            sum += aaState;
            count++;
            phase += Matcher.RATE;
            if (phase >= inputRate) {
                phase -= inputRate;
                double x = sum / count;
                sum = 0;
                count = 0;
                ref.addSample(filterSample(x));
            }
        }

        private float filterSample(double x) {
            double y1 = HP1_B0 * x + hp1z;
            hp1z = HP1_B1 * x - HP1_A1 * y1;

            double y2 = HP2_B0 * y1 + hp2z1;
            hp2z1 = HP2_B1 * y1 - HP2_A1 * y2 + hp2z2;
            hp2z2 = HP2_B2 * y1 - HP2_A2 * y2;

            double y3 = LP2_B0 * y2 + lp2z1;
            lp2z1 = LP2_B1 * y2 - LP2_A1 * y3 + lp2z2;
            lp2z2 = LP2_B2 * y2 - LP2_A2 * y3;

            return (float) y3;
        }
    }

    private static final class PcmAccumulator {
        final int sampleRate;
        final int channels;
        private final List<short[]> chunks = new ArrayList<>();
        private short[] current;
        private int chunkFrames;
        int totalFrames;

        PcmAccumulator(int sampleRate, int channels) {
            this.sampleRate = sampleRate;
            this.channels = channels;
            this.current = new short[Decoded.CHUNK_FRAMES * channels];
        }

        void addFrame(short left, short right) {
            if (chunkFrames == Decoded.CHUNK_FRAMES) {
                chunks.add(current);
                current = new short[Decoded.CHUNK_FRAMES * channels];
                chunkFrames = 0;
            }
            int offset = chunkFrames * channels;
            current[offset] = left;
            if (channels == 2) current[offset + 1] = right;
            chunkFrames++;
            totalFrames++;
        }

        void addMono16(short[] src, int frameCount) {
            int idx = 0;
            while (idx < frameCount) {
                if (chunkFrames == Decoded.CHUNK_FRAMES) {
                    chunks.add(current);
                    current = new short[Decoded.CHUNK_FRAMES * channels];
                    chunkFrames = 0;
                }
                int space = Decoded.CHUNK_FRAMES - chunkFrames;
                int batch = Math.min(space, frameCount - idx);
                if (channels == 1) {
                    System.arraycopy(src, idx, current, chunkFrames, batch);
                } else {
                    int dst = chunkFrames * 2;
                    for (int i = 0; i < batch; i++) {
                        short s = src[idx + i];
                        current[dst++] = s;
                        current[dst++] = s;
                    }
                }
                idx += batch;
                chunkFrames += batch;
                totalFrames += batch;
            }
        }

        void addStereo16(short[] src, int frameCount) {
            int idx = 0;
            while (idx < frameCount) {
                if (chunkFrames == Decoded.CHUNK_FRAMES) {
                    chunks.add(current);
                    current = new short[Decoded.CHUNK_FRAMES * channels];
                    chunkFrames = 0;
                }
                int space = Decoded.CHUNK_FRAMES - chunkFrames;
                int batch = Math.min(space, frameCount - idx);
                System.arraycopy(src, idx * 2, current, chunkFrames * 2, batch * 2);
                idx += batch;
                chunkFrames += batch;
                totalFrames += batch;
            }
        }

        short[][] finish() {
            if (chunkFrames > 0) {
                chunks.add(Arrays.copyOf(current, chunkFrames * channels));
            }
            return chunks.toArray(new short[0][]);
        }
    }

    private static final class Reference implements Sink {
        private float[] samples = new float[30 * Matcher.RATE];
        private int size;

        @Override
        public void write(float sample) throws IOException {
            addSample(sample);
        }

        void addSample(float sample) throws IOException {
            if (size == Matcher.MAX_SAMPLES) {
                throw new IOException("Choose an audio file no longer than 12 minutes.");
            }
            if (size == samples.length) {
                samples = Arrays.copyOf(samples, Math.min(size * 2, Matcher.MAX_SAMPLES));
            }
            samples[size++] = sample;
        }
    }

    static float[] decode(Context context, Uri uri, BooleanSupplier active) throws IOException {
        return decodeAudio(context, uri, active).matching;
    }

    static Decoded decodeAudio(Context context, Uri uri, BooleanSupplier active) throws IOException {
        MediaExtractor extractor = new MediaExtractor();
        MediaCodec codec = null;
        try {
            extractor.setDataSource(context, uri, null);
            MediaFormat format = null;
            String mime = null;
            for (int i = 0; i < extractor.getTrackCount(); i++) {
                MediaFormat candidate = extractor.getTrackFormat(i);
                String type = candidate.getString(MediaFormat.KEY_MIME);
                if (type != null && type.startsWith("audio/")) {
                    extractor.selectTrack(i);
                    format = candidate;
                    mime = type;
                    break;
                }
            }
            if (format == null) throw new IOException("This file has no playable audio.");
            codec = MediaCodec.createDecoderByType(mime);
            codec.configure(format, null, null, 0);
            codec.start();
            return decodeFrames(extractor, codec, format, active);
        } finally {
            if (codec != null) codec.release();
            extractor.release();
        }
    }

    private static short toShort(float sample) {
        if (!Float.isFinite(sample)) return 0;
        float clamped = Math.max(-1.0f, Math.min(1.0f, sample));
        return (short) Math.round(clamped * 32767.0f);
    }

    private static Decoded decodeFrames(
        MediaExtractor extractor, MediaCodec codec, MediaFormat format, BooleanSupplier active
    ) throws IOException {
        Reference reference = new Reference();
        int sampleRate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE);
        int channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT);
        if (channels < 1) throw new IOException("This audio file has no channels.");
        int encoding = format.containsKey(MediaFormat.KEY_PCM_ENCODING)
            ? format.getInteger(MediaFormat.KEY_PCM_ENCODING)
            : AudioFormat.ENCODING_PCM_16BIT;
        if (encoding != AudioFormat.ENCODING_PCM_16BIT
            && encoding != AudioFormat.ENCODING_PCM_FLOAT) {
            throw new IOException("This audio format uses an unsupported PCM encoding.");
        }
        Downsampler rate = new Downsampler(sampleRate);
        PcmAccumulator pcm = new PcmAccumulator(sampleRate, channels == 2 ? 2 : 1);
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        boolean inputDone = false;
        boolean outputDone = false;
        long lastOutput = System.nanoTime();
        short[] shortBuf = new short[4096];
        float[] floatBuf = new float[4096];
        while (active.getAsBoolean() && !outputDone) {
            boolean queuedAny = false;
            while (!inputDone) {
                int inIdx = codec.dequeueInputBuffer(0);
                if (inIdx < 0) break;
                queuedAny = true;
                ByteBuffer input = codec.getInputBuffer(inIdx);
                if (input == null) throw new IOException("Audio decoder input is unavailable.");
                int bytes = extractor.readSampleData(input, 0);
                if (bytes < 0) {
                    codec.queueInputBuffer(inIdx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                    inputDone = true;
                } else {
                    codec.queueInputBuffer(inIdx, 0, bytes, extractor.getSampleTime(), 0);
                    extractor.advance();
                }
            }
            boolean drainedAny = false;
            while (active.getAsBoolean()) {
                long timeoutUs = (!queuedAny && !drainedAny) ? 2000L : 0L;
                int index = codec.dequeueOutputBuffer(info, timeoutUs);
                if (index == MediaCodec.INFO_TRY_AGAIN_LATER) {
                    break;
                }
                if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    MediaFormat output = codec.getOutputFormat();
                    sampleRate = output.getInteger(MediaFormat.KEY_SAMPLE_RATE);
                    channels = output.getInteger(MediaFormat.KEY_CHANNEL_COUNT);
                    if (channels < 1) throw new IOException("This audio file has no channels.");
                    if (output.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
                        encoding = output.getInteger(MediaFormat.KEY_PCM_ENCODING);
                    }
                    if (encoding != AudioFormat.ENCODING_PCM_16BIT
                        && encoding != AudioFormat.ENCODING_PCM_FLOAT) {
                        throw new IOException("This audio format uses an unsupported PCM encoding.");
                    }
                    if (pcm.totalFrames == 0 && reference.size == 0) {
                        rate = new Downsampler(sampleRate);
                        pcm = new PcmAccumulator(sampleRate, channels == 2 ? 2 : 1);
                    }
                    continue;
                }
                if (index < 0) {
                    continue;
                }
                drainedAny = true;
                lastOutput = System.nanoTime();
                ByteBuffer output = codec.getOutputBuffer(index);
                if (output != null && info.size > 0
                    && (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                    output.order(ByteOrder.nativeOrder());
                    output.position(info.offset);
                    output.limit(info.offset + info.size);
                    boolean floating = encoding == AudioFormat.ENCODING_PCM_FLOAT;
                    if (floating) {
                        java.nio.FloatBuffer fb = output.asFloatBuffer();
                        int maxBatch = (floatBuf.length / channels) * channels;
                        while (fb.remaining() >= channels) {
                            int batch = (Math.min(fb.remaining(), maxBatch) / channels) * channels;
                            if (batch <= 0) break;
                            fb.get(floatBuf, 0, batch);
                            if (channels == 1) {
                                for (int i = 0; i < batch; i++) {
                                    float f = floatBuf[i];
                                    short s = toShort(f);
                                    pcm.addFrame(s, s);
                                    rate.feedReference(f, reference);
                                }
                            } else if (channels == 2) {
                                for (int i = 0; i < batch; i += 2) {
                                    float l = floatBuf[i];
                                    float r = floatBuf[i + 1];
                                    pcm.addFrame(toShort(l), toShort(r));
                                    rate.feedReference((l + r) * 0.5f, reference);
                                }
                            } else {
                                for (int i = 0; i < batch; i += channels) {
                                    double sum = 0;
                                    for (int c = 0; c < channels; c++) sum += floatBuf[i + c];
                                    float mono = (float) (sum / channels);
                                    short s = toShort(mono);
                                    pcm.addFrame(s, s);
                                    rate.feedReference(mono, reference);
                                }
                            }
                        }
                    } else {
                        java.nio.ShortBuffer sb = output.asShortBuffer();
                        int maxBatch = (shortBuf.length / channels) * channels;
                        while (sb.remaining() >= channels) {
                            int batch = (Math.min(sb.remaining(), maxBatch) / channels) * channels;
                            if (batch <= 0) break;
                            sb.get(shortBuf, 0, batch);
                            if (channels == 1) {
                                pcm.addMono16(shortBuf, batch);
                                for (int i = 0; i < batch; i++) {
                                    rate.feedReference(shortBuf[i] * (1.0f / 32768f), reference);
                                }
                            } else if (channels == 2) {
                                int frames = batch >> 1;
                                pcm.addStereo16(shortBuf, frames);
                                for (int i = 0; i < batch; i += 2) {
                                    rate.feedReference((shortBuf[i] + shortBuf[i + 1]) * (1.0f / 65536f), reference);
                                }
                            } else {
                                for (int i = 0; i < batch; i += channels) {
                                    int sum = 0;
                                    for (int c = 0; c < channels; c++) sum += shortBuf[i + c];
                                    float mono = sum / (32768f * channels);
                                    short s = toShort(mono);
                                    pcm.addFrame(s, s);
                                    rate.feedReference(mono, reference);
                                }
                            }
                        }
                    }
                }
                codec.releaseOutputBuffer(index, false);
                if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                    outputDone = true;
                    break;
                }
            }
            if (!outputDone && !drainedAny && System.nanoTime() - lastOutput > 5_000_000_000L) {
                throw new IOException("Audio decoding stalled.");
            }
        }
        return new Decoded(
            Arrays.copyOf(reference.samples, reference.size),
            pcm.finish(),
            pcm.sampleRate,
            pcm.channels,
            pcm.totalFrames
        );
    }

    /**
     * Detect anomalous back-to-back segment duplication (>= 4s sample-exact loop) produced by
     * corrupt fragmented/concatenated media streams while leaving natural musical choruses intact.
     */
    static boolean detectAnomalousRepeat(float[] matching6k) {
        int blockLen = 4 * Matcher.RATE;
        if (matching6k == null || matching6k.length < 3 * blockLen) return false;
        int step = Math.max(1, blockLen / 4);
        for (int i = 0; i <= matching6k.length - 2 * blockLen; i += step) {
            double e1 = 0.0;
            double diffSq = 0.0;
            for (int k = 0; k < blockLen; k++) {
                double a = matching6k[i + k];
                double b = matching6k[i + blockLen + k];
                e1 += a * a;
                double d = a - b;
                diffSq += d * d;
            }
            if (e1 > 1e-3 && (diffSq / e1) < 1e-4) {
                return true;
            }
        }
        return false;
    }

    private AudioInput() { }
}
