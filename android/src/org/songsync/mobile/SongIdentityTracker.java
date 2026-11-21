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
        if (!acceptSequence(seq)) return Decision.IGNORE;
        return onOnlineResult(key, confident, offsetSec, clipStartMs, nowMs);
    }

    synchronized Decision onOnlineResult(
        String key, boolean confident, double offsetSec, long clipStartMs, long nowMs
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

        boolean sameCand = key.equals(candidateKey)
            && (nowMs - candidateFirstAtMs) <= CANDIDATE_WINDOW_MS
            && RecognitionState.RecognitionEvidence.agrees(
                candidateKey, candidateOffsetSec, candidateClipStartMs * 1_000_000L,
                key, offsetSec, clipStartMs * 1_000_000L);
        if (!sameCand) {
            startCandidate(key, confident, offsetSec, clipStartMs, nowMs);
            return Decision.CANDIDATE;
        }

        candidateCount++;
        candidateOffsetSec = offsetSec;
        candidateClipStartMs = clipStartMs;
        candidateHadConfident = candidateHadConfident || confident;
        long msSinceLocal = nowMs - lastLocalMatchMs;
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
