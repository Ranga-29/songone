package org.songsync.mobile;

// Adapted from shazamio-core (MIT, Copyright (c) 2024 dotX12).
// See android/notices/shazamio-core.txt.

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.Base64;
import java.util.zip.CRC32;

final class OnlineFingerprint {
    static final int RATE = 16000;
    private static final int FRAME = 2048;
    private static final int HOP = 128;
    private static final int BINS = FRAME / 2 + 1;
    private static final int HISTORY = 256;
    private static final int[] FREQUENCY_DISTANCES = {2, 3, 6, 9};
    private static final int[] TIME_DISTANCES = {4, 7, 14, 21, 28, 35, 42};
    private static final int[] SPREAD_LAGS = {1, 3, 6};

    static String encode(short[] samples) {
        float[] window = new float[FRAME];
        float[] re = new float[FRAME];
        float[] im = new float[FRAME];
        float[][] power = new float[HISTORY][BINS];
        float[][] spread = new float[HISTORY][BINS];
        ByteArrayOutputStream[] bands = new ByteArrayOutputStream[4];
        int[] lastFrame = new int[bands.length];
        for (int i = 0; i < FRAME; i++) {
            double weight = Math.sin(Math.PI * (i + 1) / (FRAME + 1));
            window[i] = (float) (weight * weight);
        }
        for (int i = 0; i < bands.length; i++) bands[i] = new ByteArrayOutputStream();

        for (int frame = 0; (frame + 1) * HOP <= samples.length; frame++) {
            int start = (frame + 1) * HOP - FRAME;
            for (int i = 0; i < FRAME; i++) {
                re[i] = start + i < 0 ? 0 : samples[start + i] * window[i];
            }
            Arrays.fill(im, 0);
            Matcher.fft(re, im, false);
            float[] p = power[slot(frame)];
            float[] s = spread[slot(frame)];
            for (int i = 0; i < BINS; i++) {
                p[i] = Math.max(1e-10f, (re[i] * re[i] + im[i] * im[i]) / 131072f);
            }
            for (int i = 0; i < BINS; i++) {
                s[i] = i + 2 < BINS ? Math.max(p[i], Math.max(p[i + 1], p[i + 2])) : p[i];
            }
            for (int lag : SPREAD_LAGS) {
                float[] earlier = spread[slot(frame - lag)];
                for (int bin = 0; bin < BINS; bin++) earlier[bin] = Math.max(earlier[bin], s[bin]);
            }
            if (frame < 45) continue;
            float[] candidate = power[slot(frame - 45)];
            float[] neighbors = spread[slot(frame - 48)];
            for (int bin = 10; bin <= 1014; bin++) {
                float peak = candidate[bin];
                if (peak < 1f / 64 || peak < neighbors[bin - 1]
                    || !isPeak(peak, bin - 1, frame - 48, neighbors, spread)) continue;
                double magnitude = magnitude(peak);
                double lower = magnitude(candidate[bin - 1]);
                double upper = magnitude(candidate[bin + 1]);
                double curvature = 2 * magnitude - lower - upper;
                if (curvature <= 0) continue;
                int refinedBin = bin * 64 + (int) ((upper - lower) * 32 / curvature);
                int band = band(refinedBin * 125 / 1024);
                if (band < 0) continue;
                ByteArrayOutputStream output = bands[band];
                int peakFrame = frame - 45;
                int delta = peakFrame - lastFrame[band];
                if (delta >= 255) {
                    output.write(255);
                    littleEndian(output, peakFrame, 4);
                    delta = 0;
                }
                output.write(delta);
                littleEndian(output, (int) magnitude, 2);
                littleEndian(output, refinedBin, 2);
                lastFrame[band] = peakFrame;
            }
        }
        return serialize(bands, samples.length);
    }

    private static boolean isPeak(float peak, int bin, int frame, float[] neighbors, float[][] spread) {
        for (int distance : FREQUENCY_DISTANCES) {
            if (peak <= neighbors[bin - distance] || peak <= neighbors[bin + distance]) return false;
        }
        for (int distance : TIME_DISTANCES) {
            if (peak <= spread[slot(frame - distance)][bin] || peak <= spread[slot(frame + distance)][bin]) {
                return false;
            }
        }
        return true;
    }

    private static int slot(int frame) {
        return frame & (HISTORY - 1);
    }

    private static double magnitude(float power) {
        return Math.log(Math.max(1f / 64, power)) * 1477.3 + 6144;
    }

    private static int band(int hertz) {
        if (hertz < 250 || hertz > 5500) return -1;
        if (hertz < 520) return 0;
        if (hertz < 1450) return 1;
        return hertz < 3500 ? 2 : 3;
    }

    private static String serialize(ByteArrayOutputStream[] bands, int sampleCount) {
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        for (int i = 0; i < bands.length; i++) {
            byte[] bytes = bands[i].toByteArray();
            if (bytes.length == 0) continue;
            littleEndian(body, 0x60030040 + i, 4);
            littleEndian(body, bytes.length, 4);
            body.write(bytes, 0, bytes.length);
            while (body.size() % 4 != 0) body.write(0);
        }
        if (body.size() == 0) return null;
        int length = body.size() + 8;
        ByteBuffer buffer = ByteBuffer.allocate(48 + length).order(ByteOrder.LITTLE_ENDIAN);
        buffer.putInt(0xcafe2580).putInt(0).putInt(length).putInt(0x94119c00);
        buffer.putInt(0).putInt(0).putInt(0).putInt(3 << 27);
        buffer.putInt(0).putInt(0).putInt(sampleCount + 3840).putInt(0x007c0000);
        buffer.putInt(0x40000000).putInt(length).put(body.toByteArray());
        byte[] data = buffer.array();
        CRC32 crc = new CRC32();
        crc.update(data, 8, data.length - 8);
        buffer.putInt(4, (int) crc.getValue());
        return "data:audio/vnd.shazam.sig;base64," + Base64.getEncoder().encodeToString(data);
    }

    private static void littleEndian(ByteArrayOutputStream output, int value, int bytes) {
        for (int i = 0; i < bytes; i++) output.write((value >>> (8 * i)) & 255);
    }

    private OnlineFingerprint() { }
}
