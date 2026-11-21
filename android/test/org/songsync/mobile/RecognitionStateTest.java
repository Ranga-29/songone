package org.songsync.mobile;

public class RecognitionStateTest {
    public static void main(String[] args) {
        // Every Phase enum has a non-empty user-facing label.
        for (RecognitionState.Phase phase : RecognitionState.Phase.values()) {
            String lbl = RecognitionState.label(phase);
            check(lbl != null && !lbl.trim().isEmpty(), "Blank label for " + phase);
        }
        check(RecognitionState.Phase.values().length == 9, "Expected 9 recognition phases");

        // Evidence agreement validates both key and monotonic timeline continuity.
        check(RecognitionState.RecognitionEvidence.agrees(
            "k1", 10.0, 1_000_000_000L,
            "k1", 14.5, 5_000_000_000L),
            "Within 1.5s drift for same key must agree");
        check(!RecognitionState.RecognitionEvidence.agrees(
            "k1", 10.0, 1_000_000_000L,
            "k1", 18.0, 5_000_000_000L),
            "Large offset discontinuity (> 1.5s) must not blindly agree");
        check(!RecognitionState.RecognitionEvidence.agrees(
            "k1", 10.0, 1_000_000_000L,
            "k2", 14.0, 5_000_000_000L),
            "Different recording keys must disagree");
        check(RecognitionState.RecognitionEvidence.agrees(
            "k1", -5.0, 1_000_000_000L,
            "k1", -1.0, 5_000_000_000L),
            "Pre-intro negative offsets for matching keys remain tolerated safely");

        // Low-volume music well above ambient noise receives higher boost without hard clipping.
        short[] quietMusic = new short[1600];
        for (int i = 0; i < quietMusic.length; i++) {
            quietMusic[i] = (short) Math.round(350.0 * Math.sin(2.0 * Math.PI * 440.0 * i / 16000.0));
        }
        short[] boostedMusic = RecognitionState.prepareLookupClip(quietMusic, 0.002);
        int musicPeak = peakAbs(boostedMusic);
        check(musicPeak >= 6000 && musicPeak <= 32767,
            "Quiet music above noise floor should be boosted cleanly without overflow, peak=" + musicPeak);

        // Weak signal below 2x noise floor gets capped to 12x max gain instead of 24x noise blow-up.
        short[] quietNoise = new short[1600];
        for (int i = 0; i < quietNoise.length; i++) {
            quietNoise[i] = (short) Math.round(100.0 * Math.sin(2.0 * Math.PI * 220.0 * i / 16000.0));
        }
        short[] cappedNoise = RecognitionState.prepareLookupClip(quietNoise, 0.05);
        int noisePeak = peakAbs(cappedNoise);
        check(noisePeak <= 1250,
            "Low SNR signal below 2x noise floor must cap gain at 12x, peak=" + noisePeak);
    }

    private static int peakAbs(short[] samples) {
        int max = 0;
        for (short s : samples) {
            int abs = Math.abs(s);
            if (abs > max) max = abs;
        }
        return max;
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
