package org.songsync.mobile;

import java.util.Random;

public final class MultiHypothesisTrackerTest {
    public static void main(String[] args) {
        testChromaFindsEqDistortedPosition();
        testSeekHypothesisPromotionOutOfHold();
        testZeroNetworkLocalExplanationAndSeekVeto();
        System.out.println("MultiHypothesisTrackerTest passed");
    }

    private static float[] synthesizeProgression6k(int seconds) {
        int rate = Matcher.RATE;
        int n = seconds * rate;
        float[] out = new float[n];
        double[][] chords = {
            {261.63, 329.63, 392.00}, // C major (0..6s)
            {220.00, 261.63, 329.63}, // A minor (6..12s)
            {174.61, 220.00, 261.63}, // F major (12..18s)
            {196.00, 246.94, 293.66, 349.23}, // G7 (18..24s)
            {164.81, 207.65, 246.94}  // E major (24..30s)
        };
        for (int i = 0; i < n; i++) {
            double t = (double) i / rate;
            int sec = Math.min(chords.length - 1, (int) (t / 6.0));
            double[] chord = chords[sec];
            double sum = 0.0;
            for (int k = 0; k < chord.length; k++) {
                // Include subtle harmonic & melody modulation per second so exact timestamps stand out.
                double freq = chord[k];
                sum += 0.16 * Math.sin(2.0 * Math.PI * freq * t);
                sum += 0.07 * Math.sin(2.0 * Math.PI * (freq * 2.0) * t);
            }
            double leadFreq = chord[(int) t % chord.length] * 2.0;
            sum += 0.12 * Math.sin(2.0 * Math.PI * leadFreq * t);
            out[i] = (float) sum;
        }
        return out;
    }

    private static void testChromaFindsEqDistortedPosition() {
        float[] song = synthesizeProgression6k(30);
        MultiHypothesisTracker.ChromaIndex index = MultiHypothesisTracker.ChromaIndex.build(song);
        assertTrue(index.numFrames > 500, "expected chromagram frames");

        int trueSec = 19;
        int start = trueSec * Matcher.RATE;
        int len = 4 * Matcher.RATE;
        float[] query = new float[len];
        // Apply high-pass shelf EQ + mild noise simulating a distant 10 ft phone speaker.
        Random rng = new Random(99L);
        float prev = 0f;
        for (int i = 0; i < len; i++) {
            float x = song[start + i];
            float hp = x - 0.85f * prev;
            prev = x;
            query[i] = 0.45f * hp + 0.025f * (rng.nextFloat() * 2f - 1f);
        }

        MultiHypothesisTracker.ChromaHit[] hits = index.searchTopK(query, 3, 0.60, 4 * Matcher.RATE);
        assertTrue(hits.length >= 1, "expected chroma search to find distorted distant segment");
        double errSec = Math.abs((hits[0].startSample - start) / (double) Matcher.RATE);
        assertTrue(errSec <= 0.45, "expected chroma top hit near 19s, errSec=" + errSec);
    }

    private static void testSeekHypothesisPromotionOutOfHold() {
        float[] song = synthesizeProgression6k(30);
        Matcher matcher = new Matcher(song);
        MultiHypothesisTracker.ChromaIndex chroma = MultiHypothesisTracker.ChromaIndex.build(song);
        MultiHypothesisTracker tracker = new MultiHypothesisTracker();

        long baseNs = 10_000_000_000L;
        tracker.recordPrimary(5.0 * Matcher.RATE, baseNs, 0.55, "track");

        int seekSec = 21;
        int seekSample = seekSec * Matcher.RATE;
        int qLen = 6 * Matcher.RATE;
        float[] seekClip1 = new float[qLen];
        System.arraycopy(song, seekSample, seekClip1, 0, qLen);

        MultiHypothesisTracker.Hypothesis first = tracker.evaluateSeekHypothesis(
            matcher, chroma, seekClip1, baseNs + 1_000_000_000L, 6.0 * Matcher.RATE, true, false);
        // Clean strong chroma+waveform consensus can promote immediately OR on 2nd corroboration.
        if (first == null) {
            float[] seekClip2 = new float[qLen];
            System.arraycopy(song, seekSample + 4000, seekClip2, 0, qLen);
            first = tracker.evaluateSeekHypothesis(
                matcher, chroma, seekClip2, baseNs + 1_666_666_667L, 6.67 * Matcher.RATE, true, false);
        }
        assertTrue(first != null, "expected seek hypothesis to promote to 21s section");
        double promotedSec = first.anchorSample / (double) Matcher.RATE;
        assertTrue(Math.abs(promotedSec - seekSec) <= 1.2, "promotedSec=" + promotedSec);
    }

    private static void testZeroNetworkLocalExplanationAndSeekVeto() {
        float[] song6k = synthesizeProgression6k(30);
        Matcher matcher = new Matcher(song6k);
        MultiHypothesisTracker.ChromaIndex chroma = MultiHypothesisTracker.ChromaIndex.build(song6k);

        // Upsample 6 kHz section at 8s to 16 kHz PCM as capture input.
        int start6 = 8 * Matcher.RATE;
        short[] current16k = upsample6kTo16k(song6k, start6, 5);
        MultiHypothesisTracker.LocalExplainResult curRes = MultiHypothesisTracker.evaluateLocalAudio(
            current16k, matcher, chroma, start6, true);
        assertTrue(curRes.kind == MultiHypothesisTracker.LocalExplainKind.EXPLAINED_CURRENT_POSITION,
            "expected same-song audio near cursor to be locally vetoed, got " + curRes.kind);

        // Same song sought to 24s while cursor is still at 8s.
        short[] seek16k = upsample6kTo16k(song6k, 24 * Matcher.RATE, 5);
        MultiHypothesisTracker.LocalExplainResult seekRes = MultiHypothesisTracker.evaluateLocalAudio(
            seek16k, matcher, chroma, start6, true);
        assertTrue(seekRes.kind == MultiHypothesisTracker.LocalExplainKind.EXPLAINED_CURRENT_SEEK,
            "expected same-song seek audio to trigger EXPLAINED_CURRENT_SEEK, got " + seekRes.kind);
        assertTrue(Math.abs(seekRes.seekSample - 24 * Matcher.RATE) <= Matcher.RATE,
            "expected local seek near 24s, got " + (seekRes.seekSample / (double) Matcher.RATE));

        // Completely unrelated dissonance/chord song at 16 kHz.
        short[] other16k = new short[5 * 16000];
        for (int i = 0; i < other16k.length; i++) {
            double t = i / 16000.0;
            double sig = 0.25 * Math.sin(2.0 * Math.PI * 233.08 * t) // Bb
                + 0.22 * Math.sin(2.0 * Math.PI * 311.13 * t)        // Eb
                + 0.18 * Math.sin(2.0 * Math.PI * 369.99 * t);       // F#
            other16k[i] = (short) Math.round(sig * 32767.0);
        }
        MultiHypothesisTracker.LocalExplainResult otherRes = MultiHypothesisTracker.evaluateLocalAudio(
            other16k, matcher, chroma, start6, true);
        assertTrue(otherRes.kind == MultiHypothesisTracker.LocalExplainKind.UNEXPLAINED_EXTERNAL,
            "expected distinct external song to require Shazam lookup, got " + otherRes.kind);
    }

    private static short[] upsample6kTo16k(float[] mono6k, int startSample, int seconds) {
        int outLen = seconds * 16000;
        short[] out = new short[outLen];
        double step = 6000.0 / 16000.0;
        for (int i = 0; i < outLen; i++) {
            double pos = startSample + i * step;
            int idx = Math.min(mono6k.length - 2, Math.max(0, (int) pos));
            float frac = (float) (pos - idx);
            float s = mono6k[idx] + frac * (mono6k[idx + 1] - mono6k[idx]);
            out[i] = (short) Math.max(Short.MIN_VALUE, Math.min(Short.MAX_VALUE, Math.round(s * 32767f)));
        }
        return out;
    }

    private static void assertTrue(boolean cond, String message) {
        if (!cond) {
            throw new AssertionError(message);
        }
    }
}
