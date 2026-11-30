package org.songsync.mobile;

/**
 * Pure recognition state machine labels, incremental evidence agreement,
 * and adaptive low-volume normalization with soft limiting.
 */
final class RecognitionState {
    static boolean hasPositionHint(double offsetSec, long clipStartNs) {
        return Double.isFinite(offsetSec) && offsetSec >= -15.0 && clipStartNs > 0L;
    }

    static int lookupWindowStart(int capturedSamples, int captureRate, boolean fast) {
        return Math.max(0, capturedSamples - (fast ? 8 : 12) * captureRate);
    }

    enum Phase {
        LISTENING,
        IDENTIFYING,
        CANDIDATE_FOUND,
        VERIFYING,
        CONFIRMED,
        UNSURE,
        RECHECKING,
        NO_MATCH,
        ERROR
    }

    static String label(Phase phase) {
        if (phase == null) return "Listening…";
        switch (phase) {
            case LISTENING:
                return "Listening…";
            case IDENTIFYING:
                return "Identifying song…";
            case CANDIDATE_FOUND:
                return "Found a candidate · confirming…";
            case VERIFYING:
                return "Verifying match…";
            case CONFIRMED:
                return "Song confirmed";
            case UNSURE:
                return "Signal unclear · listening longer…";
            case RECHECKING:
                return "Rechecking with fresh audio…";
            case NO_MATCH:
                return "No song match found";
            case ERROR:
                return "Recognition error";
            default:
                return "Listening…";
        }
    }

    static final class RecognitionEvidence {
        static final double MAX_OFFSET_DRIFT_SEC = 1.5;

        static boolean agrees(
            String key1,
            double offset1Sec,
            long clipStart1Ns,
            String key2,
            double offset2Sec,
            long clipStart2Ns
        ) {
            if (key1 == null || key1.isEmpty() || !key1.equals(key2)) {
                return false;
            }
            if (Double.isFinite(offset1Sec) && Double.isFinite(offset2Sec)
                && offset1Sec >= 0.0 && offset2Sec >= 0.0
                && clipStart1Ns > 0L && clipStart2Ns > 0L) {
                double observedDiff = offset2Sec - offset1Sec;
                double elapsedDiff = (clipStart2Ns - clipStart1Ns) / 1_000_000_000.0;
                return Math.abs(observedDiff - elapsedDiff) <= MAX_OFFSET_DRIFT_SEC;
            }
            return true;
        }

        private RecognitionEvidence() { }
    }

    /**
     * Normalize captured 16-bit PCM for fingerprint encoding without amplifying pure noise
     * and using smooth tanh soft-limiting above high peaks.
     */
    static short[] prepareLookupClip(short[] raw, double noiseFloorRms) {
        return prepareLookupClip(raw, noiseFloorRms, false);
    }

    /**
     * Prepare 16 kHz mic audio for Shazam fingerprinting. In concert/fast mode, a 1st-order
     * ~200 Hz high-pass strips PA subwoofer rumble that otherwise crushes peak normalization below
     * Shazam's 250-5500 Hz fingerprint band.
     */
    static short[] prepareConcertLookupClip(short[] raw, double noiseFloorRms) {
        return prepareLookupClip(raw, noiseFloorRms, true);
    }

    /**
     * In Fast Mode, apply the 210 Hz concert high-pass filter only when low-frequency PA subwoofer
     * rumble dominates the signal, preserving fundamentals on normal room/speaker/Bluetooth audio.
     */
    static short[] prepareSmartFastLookupClip(short[] raw, double noiseFloorRms) {
        if (raw == null || raw.length < 64) return prepareLookupClip(raw, noiseFloorRms);
        double sum = 0.0;
        for (short s : raw) sum += s;
        double mean = sum / raw.length;
        double sumSq = 0.0;
        double peak = 0.0;
        double diffSq = 0.0;
        for (int i = 0; i < raw.length; i++) {
            double c = raw[i] - mean;
            sumSq += c * c;
            double abs = Math.abs(c);
            if (abs > peak) peak = abs;
            if (i > 0) {
                double d = raw[i] - raw[i - 1];
                diffSq += d * d;
            }
        }
        double rms = Math.sqrt(sumSq / raw.length);
        double diffRms = Math.sqrt(diffSq / (raw.length - 1));
        boolean heavySubBassBoom = peak > 6000.0 && rms > 500.0 && (diffRms / rms) < 0.16;
        return heavySubBassBoom
            ? prepareConcertLookupClip(raw, noiseFloorRms)
            : prepareLookupClip(raw, noiseFloorRms);
    }

    private static short[] prepareLookupClip(short[] raw, double noiseFloorRms, boolean highPassBass) {
        if (raw == null || raw.length == 0) return raw;
        short[] src = raw;
        if (highPassBass && raw.length >= 64) {
            short[] filtered = new short[raw.length];
            // 2nd-order Butterworth high-pass @ 210 Hz (fs = 16 kHz) to attenuate PA subwoofer boom
            // while keeping Shazam's 250-5500 Hz fingerprint band intact.
            final double b0 = 0.94335;
            final double b1 = -1.88671;
            final double b2 = 0.94335;
            final double a1 = -1.88349;
            final double a2 = 0.88992;
            double x1 = raw[0], x2 = raw[0];
            double y1 = 0.0, y2 = 0.0;
            for (int i = 0; i < raw.length; i++) {
                double x0 = raw[i];
                double y0 = b0 * x0 + b1 * x1 + b2 * x2 - a1 * y1 - a2 * y2;
                x2 = x1;
                x1 = x0;
                y2 = y1;
                y1 = y0;
                filtered[i] = (short) Math.max(-32767, Math.min(32767, Math.round(y0)));
            }
            src = filtered;
        }
        double sum = 0.0;
        for (short s : src) sum += s;
        double mean = sum / src.length;
        double sumSq = 0.0;
        double peak = 0.0;
        for (short s : src) {
            double centered = s - mean;
            sumSq += centered * centered;
            double abs = Math.abs(centered);
            if (abs > peak) peak = abs;
        }
        double rmsNorm = Math.sqrt(sumSq / src.length) / 32768.0;
        double rms = Math.sqrt(sumSq / src.length);
        boolean hasCalibratedNoise = Double.isFinite(noiseFloorRms) && noiseFloorRms > 0.0;
        boolean lowSnr = hasCalibratedNoise && rmsNorm < 2.0 * noiseFloorRms;
        double maxGain = lowSnr ? 12.0 : (peak < 500.0 ? 128.0 : (peak < 2000.0 ? 48.0 : 24.0));
        double gain = (rms > 2.5 && peak > 0.0 && peak < 14000.0)
            ? Math.min(maxGain, 18000.0 / peak)
            : 1.0;
        if (!highPassBass && Math.abs(mean) < 1.0 && gain <= 1.01) return src;
        short[] out = new short[src.length];
        double knee = 26000.0;
        double headroom = 32767.0 - knee;
        for (int i = 0; i < src.length; i++) {
            double v = (src[i] - mean) * gain;
            double av = Math.abs(v);
            if (av > knee && headroom > 1.0) {
                double excess = (av - knee) / headroom;
                v = Math.copySign(knee + headroom * Math.tanh(excess), v);
            }
            long rounded = Math.round(v);
            out[i] = (short) Math.max(-32767, Math.min(32767, rounded));
        }
        return out;
    }

    private RecognitionState() { }
}
