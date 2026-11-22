package org.songsync.mobile;

import java.util.Random;

public final class AudioEffectsTest {
    public static void main(String[] args) {
        testFadeEnvelopeSmoothness();
        testBassAndTrebleShelfEq();
        testAnomalousRepeatVsMusicAndBackwardJumpGuard();
        System.out.println("AudioEffects, repeat detector, and backward chorus jump guard passed.");
    }

    private static void testFadeEnvelopeSmoothness() {
        AudioEffects.FadeEnvelope fade = new AudioEffects.FadeEnvelope(48000, 180.0, 120.0);
        if (fade.currentGain() > 0.01) throw new AssertionError("Fade-in must start from silence.");
        double prev = fade.nextSampleGain();
        double maxStep = 0.0;
        for (int i = 0; i < 48000 / 4; i++) {
            double g = fade.nextSampleGain();
            maxStep = Math.max(maxStep, Math.abs(g - prev));
            prev = g;
        }
        if (Math.abs(fade.currentGain() - 1.0) > 1e-4) {
            throw new AssertionError("Fade-in did not reach 1.0.");
        }
        if (maxStep > 0.001) {
            throw new AssertionError("Fade step too steep, risk of click: " + maxStep);
        }
        fade.startFadeOut();
        for (int i = 0; i < 48000 / 5; i++) fade.nextSampleGain();
        if (!fade.isSettledSilent()) throw new AssertionError("Fade-out must settle to silence.");
    }

    private static void testBassAndTrebleShelfEq() {
        int rate = 48000;
        double lowIn = sineRms(new AudioEffects.BiquadShelfFilter(AudioEffects.AudioMode.NORMAL, rate, 2), 80.0, rate);
        double lowBass = sineRms(new AudioEffects.BiquadShelfFilter(AudioEffects.AudioMode.BASS_FOCUS, rate, 2), 80.0, rate);
        double highNorm = sineRms(new AudioEffects.BiquadShelfFilter(AudioEffects.AudioMode.NORMAL, rate, 2), 6500.0, rate);
        double highBass = sineRms(new AudioEffects.BiquadShelfFilter(AudioEffects.AudioMode.BASS_FOCUS, rate, 2), 6500.0, rate);
        double highTreble = sineRms(new AudioEffects.BiquadShelfFilter(AudioEffects.AudioMode.TREBLE_FOCUS, rate, 2), 6500.0, rate);
        double lowTreble = sineRms(new AudioEffects.BiquadShelfFilter(AudioEffects.AudioMode.TREBLE_FOCUS, rate, 2), 80.0, rate);

        if ((lowBass / highBass) <= (lowIn / highNorm) * 8.0) {
            throw new AssertionError("Bass Focus must strongly isolate lows over highs (ratio="
                + (lowBass / highBass) + ")");
        }
        if ((highTreble / lowTreble) <= (highNorm / lowIn) * 8.0) {
            throw new AssertionError("Treble Focus must strongly isolate highs over lows (ratio="
                + (highTreble / lowTreble) + ")");
        }

        // Vocals Only mode: must preserve centered 1 kHz voice while cutting low bass, high cymbals,
        // and wide stereo side accompaniment (L = +x, R = -x).
        AudioEffects.BiquadShelfFilter vocalEq =
            new AudioEffects.BiquadShelfFilter(AudioEffects.AudioMode.VOCAL_FOCUS, rate, 2);
        double[] centerOut = stereoRms(vocalEq, 1000.0, rate, false);
        double[] lowOut = stereoRms(vocalEq, 80.0, rate, false);
        double[] airOut = stereoRms(vocalEq, 9000.0, rate, false);
        double[] sideOut = stereoRms(vocalEq, 1000.0, rate, true);
        if (centerOut[0] < 4000.0 || centerOut[0] <= lowOut[0] * 10.0) {
            throw new AssertionError("Vocals Only must keep 1kHz vocals clear while cutting 80Hz bass: "
                + centerOut[0] + " vs " + lowOut[0]);
        }
        if (centerOut[0] <= airOut[0] * 3.0) {
            throw new AssertionError("Vocals Only must roll off high air/cymbals above 3.4kHz: "
                + centerOut[0] + " vs " + airOut[0]);
        }
        if (sideOut[0] >= centerOut[0] * 0.05) {
            throw new AssertionError("Vocals Only must cancel wide stereo side instruments: "
                + sideOut[0] + " vs " + centerOut[0]);
        }
    }

    private static double[] stereoRms(
        AudioEffects.BiquadShelfFilter eq, double freq, int rate, boolean oppositeSide
    ) {
        double sumSqL = 0.0;
        double sumSqR = 0.0;
        double[] pair = new double[2];
        int n = rate / 2;
        for (int i = 0; i < n; i++) {
            double s = 12000.0 * Math.sin(2.0 * Math.PI * freq * i / rate);
            eq.processStereoFrame(s, oppositeSide ? -s : s, pair);
            if (i >= n / 4) {
                sumSqL += pair[0] * pair[0];
                sumSqR += pair[1] * pair[1];
            }
        }
        double denom = 3.0 * n / 4;
        return new double[]{Math.sqrt(sumSqL / denom), Math.sqrt(sumSqR / denom)};
    }

    private static double sineRms(AudioEffects.BiquadShelfFilter eq, double freq, int rate) {
        double sumSq = 0.0;
        int n = rate / 2;
        for (int i = 0; i < n; i++) {
            double s = 12000.0 * Math.sin(2.0 * Math.PI * freq * i / rate);
            double y = eq.processSample(s, 0);
            if (i >= n / 4) sumSq += y * y;
        }
        return Math.sqrt(sumSq / (3.0 * n / 4));
    }

    private static void testAnomalousRepeatVsMusicAndBackwardJumpGuard() {
        int rate = Matcher.RATE;
        Random rng = new Random(123);
        float[] natural = new float[20 * rate];
        for (int i = 0; i < natural.length; i++) natural[i] = (rng.nextFloat() - 0.5f) * 0.4f;
        if (AudioInput.detectAnomalousRepeat(natural)) {
            throw new AssertionError("Natural varied audio must not trigger corrupt repeat alarm.");
        }
        // Simulate corrupt concatenated 4s segment back-to-back.
        for (int i = 0; i < 4 * rate; i++) {
            natural[8 * rate + i] = natural[4 * rate + i];
        }
        if (!AudioInput.detectAnomalousRepeat(natural)) {
            throw new AssertionError("Sample-identical 4s concatenated segment must be caught.");
        }

        if (PlaybackTiming.isPlausibleSeekJump(-45000.0, 0.35, false, 120_000.0, 240_000.0)) {
            throw new AssertionError("Marginal chorus match must not jump backward 45s mid-song.");
        }
        if (PlaybackTiming.isPlausibleSeekJump(-102420.0, 0.382, false, 262_459.0, 268_980.0)) {
            throw new AssertionError("Marginal late-song chorus match must not jump backward 102s near track end.");
        }
        if (!PlaybackTiming.isPlausibleSeekJump(-45000.0, 0.72, false, 120_000.0, 240_000.0)) {
            throw new AssertionError("High-confidence user seek backward must still be honored.");
        }
    }
}
