package org.songsync.mobile;

/**
 * Pure recognition state machine labels, incremental evidence agreement,
 * and adaptive low-volume normalization with soft limiting.
 */
final class RecognitionState {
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
        if (raw == null || raw.length == 0) return raw;
        double sum = 0.0;
        for (short s : raw) sum += s;
        double mean = sum / raw.length;
        double sumSq = 0.0;
        double peak = 0.0;
        for (short s : raw) {
            double centered = s - mean;
            sumSq += centered * centered;
            double abs = Math.abs(centered);
            if (abs > peak) peak = abs;
        }
        double rmsNorm = Math.sqrt(sumSq / raw.length) / 32768.0;
        double rms = Math.sqrt(sumSq / raw.length);
        boolean allowHighGain = Double.isFinite(noiseFloorRms) && noiseFloorRms > 0.0
            && rmsNorm >= 2.0 * noiseFloorRms;
        double maxGain = allowHighGain ? 24.0 : 12.0;
        double gain = (rms > 6.0 && peak > 0.0 && peak < 12000.0)
            ? Math.min(maxGain, 18000.0 / peak)
            : 1.0;
        if (Math.abs(mean) < 1.0 && gain <= 1.01) return raw;
        short[] out = new short[raw.length];
        double knee = 26000.0;
        double headroom = 32767.0 - knee;
        for (int i = 0; i < raw.length; i++) {
            double v = (raw[i] - mean) * gain;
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
