package org.songsync.mobile;

import java.util.Random;

public final class AdaptiveEchoCancellerTest {
    public static void main(String[] args) {
        testMultiTapRoomEchoCancellation6k();
        testDoubleTalkPreservesExternalAudio16k();
        testEchoBufferIntegration6k();
        testDegenerateAndHardwareFallbackSafe();
        System.out.println("AdaptiveEchoCancellerTest passed");
    }

    private static void testMultiTapRoomEchoCancellation6k() {
        int rate = 6000;
        int micLen = 4 * rate; // 4 s
        int pre = AdaptiveEchoCanceller.PRE_SAMPLES_6K;
        int post = AdaptiveEchoCanceller.POST_SAMPLES_6K;
        int refLen = pre + micLen + post;

        Random rng = new Random(42L);
        float[] ref = new float[refLen];
        for (int i = 0; i < refLen; i++) {
            ref[i] = (float) (0.35 * Math.sin(2.0 * Math.PI * 220.0 * i / rate)
                + 0.25 * Math.sin(2.0 * Math.PI * 554.37 * i / rate)
                + 0.12 * (rng.nextFloat() * 2f - 1f));
        }

        // Simulate 92 ms reverberant speaker path (direct + mid + late reflection).
        float[] mic = new float[micLen];
        int d1 = 42;   // 7 ms
        int d2 = 240;  // 40 ms
        int d3 = 552;  // 92 ms
        for (int i = 0; i < micLen; i++) {
            float echo = 0.65f * ref[post + i - d1]
                + 0.35f * ref[post + i - d2]
                + 0.22f * ref[post + i - d3];
            mic[i] = echo;
        }

        AdaptiveEchoCanceller.Result res = AdaptiveEchoCanceller.cancel6k(mic, ref, pre, post);
        assertTrue(res.active, "expected PBFDAF to activate on 92 ms reverberant room echo");
        assertTrue(res.erleDb >= 7.0, "expected strong ERLE on 92 ms multi-tap echo, got " + res.erleDb);
    }

    private static void testDoubleTalkPreservesExternalAudio16k() {
        int rate = 16000;
        int micLen = 4 * rate;
        int pre = AdaptiveEchoCanceller.PRE_SAMPLES_16K;
        int post = AdaptiveEchoCanceller.POST_SAMPLES_16K;
        int refLen = pre + micLen + post;

        Random rng = new Random(1337L);
        float[] ref = new float[refLen];
        float[] external = new float[micLen];
        short[] mic16 = new short[micLen];

        for (int i = 0; i < refLen; i++) {
            ref[i] = (float) (0.28 * Math.sin(2.0 * Math.PI * 196.0 * i / rate)
                + 0.14 * (rng.nextFloat() * 2f - 1f));
        }
        int d1 = 160;   // 10 ms
        int d2 = 1280;  // 80 ms reflection
        for (int i = 0; i < micLen; i++) {
            external[i] = (float) (0.18 * Math.sin(2.0 * Math.PI * 660.0 * i / rate)
                + 0.10 * Math.sin(2.0 * Math.PI * 990.0 * i / rate));
            float echo = 0.50f * ref[post + i - d1] + 0.25f * ref[post + i - d2];
            float combined = Math.max(-0.98f, Math.min(0.98f, external[i] + echo));
            mic16[i] = (short) Math.round(combined * 32767f);
        }

        short[] clean16 = AdaptiveEchoCanceller.cancel16kPcm(mic16, ref, pre, post);
        // Check cosine similarity against true external signal in second half (steady-state).
        double dot = 0.0;
        double ePow = 0.0;
        double cPow = 0.0;
        for (int i = micLen / 2; i < micLen; i++) {
            double ext = external[i];
            double cln = clean16[i] / 32768.0;
            dot += ext * cln;
            ePow += ext * ext;
            cPow += cln * cln;
        }
        double corr = dot / Math.sqrt(ePow * cPow + 1e-12);
        assertTrue(corr >= 0.78, "expected external 16 kHz foreground to survive double-talk AEC cleanly, corr=" + corr);
    }

    private static void testEchoBufferIntegration6k() {
        int rate = Matcher.RATE;
        SpeakerSync.EchoBuffer buf = new SpeakerSync.EchoBuffer();
        int totalPlay = 6 * rate;
        float[] played = new float[totalPlay];
        Random rng = new Random(77L);
        for (int i = 0; i < totalPlay; i++) {
            played[i] = (float) (0.30 * Math.sin(2.0 * Math.PI * 310.0 * i / rate)
                + 0.12 * (rng.nextFloat() * 2f - 1f));
            buf.write(played[i]);
        }
        long ringEndNs = 10_000_000_000L;
        buf.markBlock(ringEndNs);

        // Simulate 45 ms acoustic delay (270 samples @ 6k) while nominal lagNs is 20 ms.
        int acousticDelaySamples = 270; // 45 ms
        int micLen = 3 * rate;
        long micEndNs = ringEndNs - 100_000_000L;
        int micEndInPlayed = totalPlay - 1 - (int) Math.round(100_000_000.0 * rate / 1e9);
        float[] mic = new float[micLen];
        for (int i = 0; i < micLen; i++) {
            int pIdx = micEndInPlayed - (micLen - 1 - i) - acousticDelaySamples;
            mic[i] = 0.70f * played[pIdx];
        }
        float[] aligned = buf.extractAligned(
            micEndNs, micLen, 20_000_000L,
            AdaptiveEchoCanceller.PRE_SAMPLES_6K, AdaptiveEchoCanceller.POST_SAMPLES_6K);
        assertTrue(aligned != null, "EchoBuffer.extractAligned should return non-null");
        AdaptiveEchoCanceller.Result res = AdaptiveEchoCanceller.cancel6k(
            mic, aligned, AdaptiveEchoCanceller.PRE_SAMPLES_6K, AdaptiveEchoCanceller.POST_SAMPLES_6K);
        assertTrue(res.active && res.erleDb >= 7.0,
            "expected end-to-end EchoBuffer + PBFDAF cancellation with 20ms fallback lag, erle=" + res.erleDb);
    }

    private static void testDegenerateAndHardwareFallbackSafe() {
        float[] tiny = new float[64];
        float[] ref = new float[32];
        AdaptiveEchoCanceller.Result res = AdaptiveEchoCanceller.cancel6k(tiny, ref, 10, 10);
        assertTrue(!res.active && res.residual == tiny, "expected tiny/short reference to safely no-op");
        AdaptiveEchoCanceller.HardwareAecHandle handle = AdaptiveEchoCanceller.HardwareAecHandle.attach(0);
        assertTrue(handle == null, "invalid session id should safely return null HardwareAecHandle");
    }

    private static void assertTrue(boolean cond, String message) {
        if (!cond) {
            throw new AssertionError(message);
        }
    }
}
