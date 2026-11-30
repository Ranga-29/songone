package org.songsync.mobile;

public class RecognitionStateTest {
    public static void main(String[] args) {
        // Every Phase enum has a non-empty user-facing label.
        for (RecognitionState.Phase phase : RecognitionState.Phase.values()) {
            String lbl = RecognitionState.label(phase);
            check(lbl != null && !lbl.trim().isEmpty(), "Blank label for " + phase);
        }
        check(RecognitionState.Phase.values().length == 9, "Expected 9 recognition phases");

        int rate = 16_000;
        check(RecognitionState.lookupWindowStart(6 * rate, rate, true) == 0, "Early probes use all captured audio");
        check(RecognitionState.lookupWindowStart(13 * rate, rate, true) == 5 * rate, "Fast probes use fresh audio");
        check(RecognitionState.lookupWindowStart(18 * rate, rate, false) == 6 * rate, "Normal probes preserve longer clips");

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
        testConcertBassFilterPreservesVocals();
        testSmartFastClipPreservesNormalAudio();
    }

    private static void testSmartFastClipPreservesNormalAudio() {
        int n = 2 * 16000;
        short[] subHeavy = new short[n];
        short[] normalMusic = new short[n];
        for (int i = 0; i < n; i++) {
            double t = i / 16000.0;
            subHeavy[i] = (short) Math.round(
                22000.0 * Math.sin(2.0 * Math.PI * 65.0 * t)
                    + 1400.0 * Math.sin(2.0 * Math.PI * 900.0 * t));
            normalMusic[i] = (short) Math.round(
                4500.0 * Math.sin(2.0 * Math.PI * 440.0 * t)
                    + 3500.0 * Math.sin(2.0 * Math.PI * 1200.0 * t));
        }
        short[] smartSub = RecognitionState.prepareSmartFastLookupClip(subHeavy, 0.002);
        check(goertzelMag(smartSub, 16000, 900.0) / Math.max(1e-6, goertzelMag(smartSub, 16000, 65.0))
            > goertzelMag(subHeavy, 16000, 900.0) / Math.max(1e-6, goertzelMag(subHeavy, 16000, 65.0)) * 8.0,
            "Smart fast filter should still suppress genuine PA subwoofer boom");

        short[] smartNormal = RecognitionState.prepareSmartFastLookupClip(normalMusic, 0.002);
        double ratioRaw = goertzelMag(normalMusic, 16000, 440.0) / Math.max(1e-6, goertzelMag(normalMusic, 16000, 1200.0));
        double ratioSmart = goertzelMag(smartNormal, 16000, 440.0) / Math.max(1e-6, goertzelMag(smartNormal, 16000, 1200.0));
        check(Math.abs(ratioSmart - ratioRaw) < 0.25 * ratioRaw,
            "Smart fast filter should preserve normal room/Bluetooth audio spectrum");
    }

    private static void testConcertBassFilterPreservesVocals() {
        int n = 2 * 16000;
        short[] subHeavy = new short[n];
        for (int i = 0; i < n; i++) {
            double t = i / 16000.0;
            // Heavy 65 Hz PA subwoofer boom + moderate 900 Hz vocal/synth signal.
            double sample = 22000.0 * Math.sin(2.0 * Math.PI * 65.0 * t)
                + 1400.0 * Math.sin(2.0 * Math.PI * 900.0 * t);
            subHeavy[i] = (short) Math.round(sample);
        }
        short[] cleaned = RecognitionState.prepareConcertLookupClip(subHeavy, 0.002);
        double rawBass = goertzelMag(subHeavy, 16000, 65.0);
        double rawVocal = goertzelMag(subHeavy, 16000, 900.0);
        double cleanBass = goertzelMag(cleaned, 16000, 65.0);
        double cleanVocal = goertzelMag(cleaned, 16000, 900.0);
        double ratioBefore = rawVocal / Math.max(1e-6, rawBass);
        double ratioAfter = cleanVocal / Math.max(1e-6, cleanBass);
        check(ratioAfter >= ratioBefore * 8.0,
            "Concert filter should strongly improve vocal-to-sub-bass ratio, before="
                + ratioBefore + " after=" + ratioAfter);
        check(cleanVocal > rawVocal * 4.0,
            "Concert filter should normalize and boost preserved 900Hz vocal signal, before="
                + rawVocal + " after=" + cleanVocal);
    }

    private static double goertzelMag(short[] samples, int rate, double freq) {
        double omega = 2.0 * Math.PI * freq / rate;
        double re = 0.0, im = 0.0;
        for (int i = 0; i < samples.length; i++) {
            re += samples[i] * Math.cos(omega * i);
            im += samples[i] * Math.sin(omega * i);
        }
        return Math.hypot(re, im) / samples.length;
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
