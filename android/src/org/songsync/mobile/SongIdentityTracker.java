package org.songsync.mobile;

/**
 * Pure continuous identity verification state machine. Prevents spurious track/language switches
 * during live playback unless corroborated fresh observations or anti-starvation threshold holds.
 */
final class SongIdentityTracker {
    enum Decision {
        IGNORE,
        REINFORCE,
        CANDIDATE,
        SWITCH
    }

    static final long CANDIDATE_WINDOW_MS = 45_000L;
    static final long MIN_UNMATCHED_FOR_SWITCH_MS = 6_000L;
    static final long RECHECK_INTERVAL_MS = 8_000L;
    static final long CANDIDATE_RECHECK_INTERVAL_MS = 4_500L;
    static final int ANTI_STARVATION_COUNT = 4;

    // Fast/concert continuous song-change detection constants.
    static final long FAST_CONTINUOUS_POLL_MS = 5_000L;
    static final long FAST_CANDIDATE_POLL_MS = 2_000L;
    static final long SHORT_CONTINUOUS_POLL_MS = 3_500L;
    static final long SHORT_CANDIDATE_POLL_MS = 1_500L;
    static final long FAST_MIN_UNMATCHED_FOR_SINGLE_CONFIDENT_MS = 4_500L;
    static final long FAST_MIN_UNMATCHED_FOR_CORROBORATED_MS = 1_500L;
    static final int FAST_ANTI_STARVATION_COUNT = 3;

    private String confirmedKey = "";
    private long confirmedAtMs;
    private long lastLocalMatchMs;
    private long lastAppliedSeq;

    private String candidateKey = "";
    private double candidateOffsetSec = Double.NaN;
    private long candidateClipStartMs;
    private long candidateFirstAtMs;
    private boolean candidateHadConfident;
    private int candidateCount;

    synchronized void confirm(String key, long nowMs) {
        this.confirmedKey = key == null ? "" : key;
        this.confirmedAtMs = nowMs;
        this.lastLocalMatchMs = nowMs;
        clearCandidate();
    }

    synchronized String confirmedKey() {
        return confirmedKey;
    }

    synchronized String candidateKey() {
        return candidateKey;
    }

    synchronized int candidateCount() {
        return candidateCount;
    }

    synchronized void onLocalMatch(long nowMs) {
        this.lastLocalMatchMs = nowMs;
        clearCandidate();
    }

    synchronized boolean acceptSequence(long seq) {
        if (seq < lastAppliedSeq) return false;
        lastAppliedSeq = seq;
        return true;
    }

    synchronized Decision onOnlineResult(
        long seq, String key, boolean confident, double offsetSec, long clipStartMs, long nowMs
    ) {
        return onOnlineResult(seq, key, confident, offsetSec, clipStartMs, nowMs, false);
    }

    synchronized Decision onOnlineResult(
        long seq, String key, boolean confident, double offsetSec, long clipStartMs, long nowMs, boolean fastMode
    ) {
        return onOnlineResult(seq, key, confident, offsetSec, clipStartMs, nowMs, fastMode, false);
    }

    synchronized Decision onOnlineResult(
        long seq, String key, boolean confident, double offsetSec, long clipStartMs, long nowMs,
        boolean fastMode, boolean neverLockedLocally
    ) {
        if (!acceptSequence(seq)) return Decision.IGNORE;
        return onOnlineResult(key, confident, offsetSec, clipStartMs, nowMs, fastMode, neverLockedLocally);
    }

    synchronized Decision onOnlineResult(
        String key, boolean confident, double offsetSec, long clipStartMs, long nowMs
    ) {
        return onOnlineResult(key, confident, offsetSec, clipStartMs, nowMs, false, false);
    }

    synchronized Decision onOnlineResult(
        String key, boolean confident, double offsetSec, long clipStartMs, long nowMs, boolean fastMode
    ) {
        return onOnlineResult(key, confident, offsetSec, clipStartMs, nowMs, fastMode, false);
    }

    synchronized Decision onOnlineResult(
        String key, boolean confident, double offsetSec, long clipStartMs, long nowMs,
        boolean fastMode, boolean neverLockedLocally
    ) {
        if (key == null || key.isEmpty()) return Decision.IGNORE;
        if (!confirmedKey.isEmpty() && confirmedKey.equals(key)) {
            clearCandidate();
            return Decision.REINFORCE;
        }
        if (confirmedKey.isEmpty()) {
            if (confident) {
                confirm(key, nowMs);
                return Decision.SWITCH;
            }
            boolean sameCand = key.equals(candidateKey)
                && (nowMs - candidateFirstAtMs) <= CANDIDATE_WINDOW_MS
                && RecognitionState.RecognitionEvidence.agrees(
                    candidateKey, candidateOffsetSec, candidateClipStartMs * 1_000_000L,
                    key, offsetSec, clipStartMs * 1_000_000L);
            if (sameCand) {
                confirm(key, nowMs);
                return Decision.SWITCH;
            }
            startCandidate(key, confident, offsetSec, clipStartMs, nowMs);
            return Decision.CANDIDATE;
        }

        long msSinceLocal = nowMs - lastLocalMatchMs;
        // If current downloaded track has never locked locally at all (e.g. a weak 10ft Shazam guess
        // of the wrong cover), a confident new Shazam identification should switch immediately.
        if (neverLockedLocally && confident) {
            confirm(key, nowMs);
            return Decision.SWITCH;
        }
        // In Fast/concert mode, a confident different Shazam match when local correlation
        // has continuously missed the current song for >= 4.5s is strong dual-signal evidence.
        if (fastMode && confident && msSinceLocal >= FAST_MIN_UNMATCHED_FOR_SINGLE_CONFIDENT_MS) {
            confirm(key, nowMs);
            return Decision.SWITCH;
        }

        boolean sameCand = key.equals(candidateKey)
            && (nowMs - candidateFirstAtMs) <= CANDIDATE_WINDOW_MS
            && candidateAgrees(
                candidateKey, candidateOffsetSec, candidateClipStartMs,
                key, offsetSec, clipStartMs);
        if (!sameCand) {
            startCandidate(key, confident, offsetSec, clipStartMs, nowMs);
            return Decision.CANDIDATE;
        }

        candidateCount++;
        candidateOffsetSec = offsetSec;
        candidateClipStartMs = clipStartMs;
        candidateHadConfident = candidateHadConfident || confident;
        if (fastMode) {
            if ((candidateCount >= 2 && candidateHadConfident)
                || (candidateCount >= 2 && msSinceLocal >= FAST_MIN_UNMATCHED_FOR_CORROBORATED_MS)
                || candidateCount >= FAST_ANTI_STARVATION_COUNT) {
                confirm(key, nowMs);
                return Decision.SWITCH;
            }
            return Decision.CANDIDATE;
        }
        if ((candidateCount >= 2 && candidateHadConfident && msSinceLocal >= MIN_UNMATCHED_FOR_SWITCH_MS)
            || candidateCount >= ANTI_STARVATION_COUNT) {
            confirm(key, nowMs);
            return Decision.SWITCH;
        }
        return Decision.CANDIDATE;
    }

    synchronized long nextCheckDelayMs(long msSinceLocalMatch, boolean audibleUnmatched) {
        if (!audibleUnmatched || msSinceLocalMatch < MIN_UNMATCHED_FOR_SWITCH_MS) {
            return Long.MAX_VALUE;
        }
        return candidateKey.isEmpty() ? RECHECK_INTERVAL_MS : CANDIDATE_RECHECK_INTERVAL_MS;
    }

    synchronized long nextCheckDelayMs(
        long msSinceLocalMatch, boolean audibleExternal, boolean fastMode
    ) {
        return nextCheckDelayMs(msSinceLocalMatch, audibleExternal, fastMode, false);
    }

    synchronized long nextCheckDelayMs(
        long msSinceLocalMatch, boolean audibleExternal, boolean fastMode, boolean shortTrack
    ) {
        if (!fastMode) {
            return nextCheckDelayMs(msSinceLocalMatch, audibleExternal);
        }
        if (!audibleExternal) {
            return Long.MAX_VALUE;
        }
        if (!candidateKey.isEmpty() || msSinceLocalMatch >= 2_000L) {
            return shortTrack ? SHORT_CANDIDATE_POLL_MS : FAST_CANDIDATE_POLL_MS;
        }
        return shortTrack ? SHORT_CONTINUOUS_POLL_MS : FAST_CONTINUOUS_POLL_MS;
    }

    private static boolean candidateAgrees(
        String key1, double offset1Sec, long clipStart1Ms,
        String key2, double offset2Sec, long clipStart2Ms
    ) {
        if (key1 == null || key1.isEmpty() || !key1.equals(key2)) return false;
        if (Double.isFinite(offset1Sec) && Double.isFinite(offset2Sec)
            && offset1Sec >= 0.0 && offset2Sec >= 0.0
            && clipStart1Ms > 0L && clipStart2Ms > 0L) {
            double observedDiff = offset2Sec - offset1Sec;
            double elapsedDiff = (clipStart2Ms - clipStart1Ms) / 1000.0;
            // Allow up to 5s drift across song crossfade windows while still rejecting discontinuous jumps.
            return Math.abs(observedDiff - elapsedDiff) <= 5.0;
        }
        return true;
    }

    private void startCandidate(
        String key, boolean confident, double offsetSec, long clipStartMs, long nowMs
    ) {
        candidateKey = key;
        candidateOffsetSec = offsetSec;
        candidateClipStartMs = clipStartMs;
        candidateFirstAtMs = nowMs;
        candidateHadConfident = confident;
        candidateCount = 1;
    }

    private void clearCandidate() {
        candidateKey = "";
        candidateOffsetSec = Double.NaN;
        candidateClipStartMs = 0L;
        candidateFirstAtMs = 0L;
        candidateHadConfident = false;
        candidateCount = 0;
    }
}
