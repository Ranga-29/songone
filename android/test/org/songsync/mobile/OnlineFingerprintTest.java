package org.songsync.mobile;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.Base64;
import java.util.Random;
import java.util.zip.CRC32;

public final class OnlineFingerprintTest {
    static short[] tones() {
        Random random = new Random(813);
        short[] samples = new short[8 * OnlineFingerprint.RATE];
        for (int block = 0; block < 48; block++) {
            int start = block * (samples.length / 48);
            int length = samples.length / 48;
            double frequency = 280 + random.nextDouble() * 5000;
            for (int i = 0; i < length; i++) {
                double envelope = Math.sin(Math.PI * i / length);
                double phase = 2 * Math.PI * frequency * i / OnlineFingerprint.RATE;
                samples[start + i] = (short) (11000 * envelope * Math.sin(phase));
            }
        }
        return samples;
    }

    public static void main(String[] args) {
        short[] samples = tones();
        for (int seconds : new int[]{2, 4, 6, 8}) {
            verifyClip(Arrays.copyOf(samples, seconds * OnlineFingerprint.RATE));
        }
        if (OnlineService.isConfidentMatch(2000, 0, 0.0, 0.0)
            || OnlineService.isConfidentMatch(4000, 0, 0.0, 0.0)
            || OnlineService.isConfidentMatch(6000, 0, 0.0, 0.0)
            || OnlineService.isConfidentMatch(8000, 0, 0.0, 0.0)
            || OnlineService.isConfidentMatch(2000, 1, 0.0, 0.0)
            || OnlineService.isConfidentMatch(2000, 1, 0.025, 0.0)) {
            throw new AssertionError("Uncorroborated or zero-match lookup must never be confident.");
        }
        if (!OnlineService.isConfidentMatch(2000, 1, 0.004, -0.003)
            || !OnlineService.isConfidentMatch(2000, 2, 0.0, 0.0)
            || !OnlineService.isConfidentMatch(4000, 1, 0.015, 0.01)) {
            throw new AssertionError("Clean aligned progressive match should pass.");
        }
        System.out.println("Android progressive fingerprinting (2s/4s/6s/8s) verified.");
    }

    private static void verifyClip(short[] samples) {
        String encoded = OnlineFingerprint.encode(samples);
        if (encoded == null || OnlineFingerprint.encode(new short[samples.length]) != null) {
            throw new AssertionError("The fingerprint did not distinguish tones from silence.");
        }
        byte[] buffer = Base64.getDecoder().decode(encoded.substring(encoded.indexOf(',') + 1));
        ByteBuffer data = ByteBuffer.wrap(buffer).order(ByteOrder.LITTLE_ENDIAN);
        CRC32 checksum = new CRC32();
        checksum.update(buffer, 8, buffer.length - 8);
        if (data.getInt(0) != 0xcafe2580 || data.getInt(4) != (int) checksum.getValue()
            || data.getInt(8) != buffer.length - 48 || data.getInt(40) != samples.length + 3840) {
            throw new AssertionError("Invalid fingerprint header.");
        }
        int previous = -1;
        int peaks = 0;
        data.position(56);
        while (data.hasRemaining()) {
            int band = data.getInt() - 0x60030040;
            int size = data.getInt();
            if (band <= previous || band > 3 || size <= 0) throw new AssertionError("Invalid band.");
            previous = band;
            int end = data.position() + size;
            while (data.position() < end) {
                if (Byte.toUnsignedInt(data.get()) == 255) {
                    data.getInt();
                    if (data.get() != 0) throw new AssertionError("Invalid extended frame.");
                }
                data.getShort();
                data.getShort();
                peaks++;
            }
            if (data.position() != end) throw new AssertionError("Invalid peak size.");
            data.position((end + 3) & ~3);
        }
        if (peaks < 8) throw new AssertionError("Too few peaks: " + peaks);
    }
}
