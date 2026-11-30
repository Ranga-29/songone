package org.songsync.mobile;

import java.util.Arrays;

/** Clock math and sample-accurate playback cursor shared by playback, diagnostics, and JVM tests. */
final class PlaybackTiming {
    static final long FAST_CHECK_INTERVAL_NS = 450_000_000L;
    static final long RECOVERY_CHECK_INTERVAL_NS = 280_000_000L;
    static final long FAST_MODE_CHECK_INTERVAL_NS = 220_000_000L;
    static final long FAST_MODE_RECOVERY_INTERVAL_NS = 150_000_000L;
    static final long SHORT_MODE_CHECK_INTERVAL_NS = 180_000_000L;
    static final long SHORT_MODE_RECOVERY_INTERVAL_NS = 125_000_000L;
    static final int SHORT_TRACK_MS = 140_000; // 2:20 threshold for short-track 15-20s optimization
    static final long CHECK_INTERVAL_NS = 1_250_000_000L;
    static final long RETRY_INTERVAL_NS = 650_000_000L;
    static final long SILENCE_CHECK_INTERVAL_NS = 2_500_000_000L;
    static final long MAX_CAPTURE_AGE_NS = 350_000_000L;
    static final long MAX_MATCH_AGE_NS = 3_500_000_000L;
    static final long SPEAKER_HOLD_GRACE_NS = 6_000_000_000L;
    static final long CORRECTION_COOLDOWN_NS = 1_500_000_000L;
    static final long FAST_CORRECTION_COOLDOWN_NS = 260_000_000L;
    static final long LOOKUP_MAX_BUDGET_NS = 40_000_000_000L;
    static final long FAST_LOOKUP_MAX_BUDGET_NS = 22_000_000_000L;
    static final long AUTO_SCAN_IDLE_BUDGET_NS = 15_000_000_000L;
    static final int LOOKUP_MAX_RETRIES = 9;
    static final double SYNC_TOLERANCE_MS = 80.0;
    static final double DRIFT_TRIGGER_MS = 120.0;
    static final double MAX_STABLE_SPREAD_MS = 65.0;
    static final int VERIFICATION_OBSERVATIONS = 2;
    static final int LARGE_ERROR_MS = 120;
    static final int FAST_LARGE_ERROR_MS = 75;
    static final int DEAD_BAND_MS = 15;

    enum RecognitionOutcome {
        NONE,
        MATCHED,
        NO_MATCH,
        AMBIGUOUS,
        TIMEOUT,
        SERVICE_ERROR,
        POOR_AUDIO,
        CANCELLED
    }

    enum VersionStatus {
        UNVERIFIED,
        VERIFIED,
        AMBIGUOUS,
        MISMATCH_AUDIO,
        MISMATCH_TEMPO,
        MISMATCH_SECTION
    }

    enum SyncState {
        IDLE,
        LISTENING,
        IDENTIFYING,
        MATCH_CANDIDATE,
        VERIFYING,
        HOLDING,
        SYNCED,
        DRIFT_DETECTED,
        RESYNCING,
        NO_MATCH,
        ERROR
    }

    enum VerificationStatus {
        VERIFIED_SYNCED,
        UNVERIFIED_SYNC,
        INSUFFICIENT_EVIDENCE,
        SYNC_LOST,
        VERIFICATION_UNAVAILABLE
    }

    /**
     * Protect active playback against accidental backward jumps onto earlier repeated chorus sections
     * unless strongly corroborated or resuming from a genuine source pause.
     */
    static boolean isPlausibleSeekJump(
        double shiftMs, double score, boolean sourcePaused, double expectedPosMs, double durationMs
    ) {
        if (sourcePaused) return true;
        if (shiftMs < -5000.0) {
            return score >= 0.50;
        }
        return true;
    }

    /**
     * Explicit sign convention used everywhere:
     * alignmentErrorMs = observedSourcePositionMs - expectedSourcePositionMs.
     * Positive means external source is ahead (playback is behind).
     */
    static double alignmentErrorMs(double observedSourceMs, double expectedSourceMs) {
        return observedSourceMs - expectedSourceMs;
    }

    static final class SyncTracker {
        SyncState state = SyncState.IDLE;
        VerificationStatus verification = VerificationStatus.INSUFFICIENT_EVIDENCE;
        String trackId = "";
        int attemptId;
        long lastVerifiedAtNs;
        long lastExternalMatchNs;
        int stabilityCount;
        int consecutiveMisses;
        int quietStreak;
        long lastCorrectionAtNs;
        int lastCorrectionDir;
        double lastAlignmentErrorMs;
        double lastAlignmentConfidence;
        double lastIdConfidence;
        double lastSignalQuality;
        VersionStatus versionStatus = VersionStatus.UNVERIFIED;
        String versionKind = "unknown";
        RecognitionOutcome lastRecognitionOutcome = RecognitionOutcome.NONE;
        int retryCount;
        long lastLookupDurationMs;
        String lastRejectionReason = "";
        final double[] recentErrorsMs = new double[4];
        int recentErrorCount;
        boolean requiresPostJumpVerification;

        int nextAttempt() {
            attemptId++;
            return attemptId;
        }

        void transition(SyncState next, long nowNs, String reason, String nextTrackId, boolean liveLink) {
            if (nextTrackId != null && !nextTrackId.isEmpty()) {
                this.trackId = nextTrackId;
            }
            this.state = next;
            if (next == SyncState.IDLE || next == SyncState.LISTENING || next == SyncState.IDENTIFYING) {
                this.verification = VerificationStatus.INSUFFICIENT_EVIDENCE;
                this.stabilityCount = 0;
                this.recentErrorCount = 0;
                this.lastVerifiedAtNs = 0L;
            } else if (next == SyncState.NO_MATCH || next == SyncState.ERROR) {
                this.verification = liveLink
                    ? VerificationStatus.VERIFICATION_UNAVAILABLE
                    : VerificationStatus.SYNC_LOST;
                this.stabilityCount = 0;
                this.recentErrorCount = 0;
            } else if (next == SyncState.HOLDING) {
                this.verification = VerificationStatus.INSUFFICIENT_EVIDENCE;
                this.stabilityCount = 0;
            } else if (next == SyncState.VERIFYING || next == SyncState.DRIFT_DETECTED || next == SyncState.RESYNCING) {
                this.verification = liveLink
                    ? VerificationStatus.VERIFICATION_UNAVAILABLE
                    : VerificationStatus.UNVERIFIED_SYNC;
                if (nowNs > 0L) this.lastExternalMatchNs = nowNs;
            }
        }

        void resetForListening() {
            state = SyncState.LISTENING;
            verification = VerificationStatus.INSUFFICIENT_EVIDENCE;
            trackId = "";
            lastVerifiedAtNs = 0L;
            lastExternalMatchNs = 0L;
            stabilityCount = 0;
            consecutiveMisses = 0;
            quietStreak = 0;
            recentErrorCount = 0;
            requiresPostJumpVerification = false;
            versionStatus = VersionStatus.UNVERIFIED;
            versionKind = "unknown";
            lastRejectionReason = "";
        }

        void onPlaybackStarted(String trackId, long nowNs, boolean liveLink) {
            this.trackId = trackId == null ? "" : trackId;
            this.state = SyncState.VERIFYING;
            this.verification = liveLink
                ? VerificationStatus.VERIFICATION_UNAVAILABLE
                : VerificationStatus.UNVERIFIED_SYNC;
            this.stabilityCount = 0;
            this.recentErrorCount = 0;
            this.requiresPostJumpVerification = true;
            this.lastExternalMatchNs = nowNs;
        }

        boolean canApplyCorrection(long nowNs, double alignmentErrorMs) {
            return canApplyCorrection(nowNs, alignmentErrorMs, false);
        }

        boolean canApplyCorrection(long nowNs, double alignmentErrorMs, boolean fastMode) {
            int dir = alignmentErrorMs > 0 ? 1 : (alignmentErrorMs < 0 ? -1 : 0);
            if (dir == 0) return false;
            long cooldown = fastMode ? FAST_CORRECTION_COOLDOWN_NS : CORRECTION_COOLDOWN_NS;
            if (lastCorrectionDir != 0 && dir != lastCorrectionDir
                && lastCorrectionAtNs > 0L && (nowNs - lastCorrectionAtNs) < cooldown
                && Math.abs(alignmentErrorMs) < (fastMode ? 120.0 : 250.0)) {
                return false;
            }
            return true;
        }

        void recordJumpCorrection(long nowNs, double alignmentErrorMs, boolean largeSeek) {
            lastCorrectionAtNs = nowNs;
            lastCorrectionDir = alignmentErrorMs > 0 ? 1 : -1;
            if (largeSeek) {
                state = SyncState.RESYNCING;
                verification = VerificationStatus.UNVERIFIED_SYNC;
                stabilityCount = 0;
                recentErrorCount = 0;
                requiresPostJumpVerification = true;
            }
        }

        void observeExternalMatch(
            long nowNs,
            String trackId,
            double alignmentErrorMs,
            double idConfidence,
            double alignmentConfidence,
            double signalQuality,
            boolean usableSignal,
            boolean postJumpPending
        ) {
            consecutiveMisses = 0;
            quietStreak = 0;
            lastExternalMatchNs = nowNs;
            lastAlignmentErrorMs = alignmentErrorMs;
            lastIdConfidence = idConfidence;
            lastAlignmentConfidence = alignmentConfidence;
            lastSignalQuality = signalQuality;
            String normalizedId = trackId == null ? "" : trackId;
            if (!normalizedId.equals(this.trackId) || postJumpPending) {
                this.trackId = normalizedId;
                this.stabilityCount = 0;
                this.recentErrorCount = 0;
                this.requiresPostJumpVerification = postJumpPending;
            }
            if (!usableSignal || !Double.isFinite(alignmentErrorMs) || alignmentConfidence < 0.22) {
                state = SyncState.VERIFYING;
                verification = VerificationStatus.INSUFFICIENT_EVIDENCE;
                stabilityCount = 0;
                recentErrorCount = 0;
                return;
            }
            if (Math.abs(alignmentErrorMs) > DRIFT_TRIGGER_MS) {
                state = SyncState.DRIFT_DETECTED;
                verification = VerificationStatus.UNVERIFIED_SYNC;
                stabilityCount = 0;
                recentErrorCount = 0;
                return;
            }
            if (Math.abs(alignmentErrorMs) <= SYNC_TOLERANCE_MS && !postJumpPending) {
                if (recentErrorCount < recentErrorsMs.length) {
                    recentErrorsMs[recentErrorCount++] = alignmentErrorMs;
                } else {
                    System.arraycopy(recentErrorsMs, 1, recentErrorsMs, 0, recentErrorsMs.length - 1);
                    recentErrorsMs[recentErrorsMs.length - 1] = alignmentErrorMs;
                }
                double spread = offsetSpreadMs();
                if (spread <= MAX_STABLE_SPREAD_MS) {
                    stabilityCount++;
                } else {
                    stabilityCount = 1;
                    recentErrorsMs[0] = alignmentErrorMs;
                    recentErrorCount = 1;
                }
                requiresPostJumpVerification = false;
                if (stabilityCount >= VERIFICATION_OBSERVATIONS) {
                    state = SyncState.SYNCED;
                    verification = VerificationStatus.VERIFIED_SYNCED;
                    lastVerifiedAtNs = nowNs;
                    return;
                }
            }
            state = SyncState.VERIFYING;
            verification = VerificationStatus.UNVERIFIED_SYNC;
        }

        void observeSpeakerHold(long nowNs) {
            if (lastVerifiedAtNs > 0L && (nowNs - lastVerifiedAtNs) <= SPEAKER_HOLD_GRACE_NS
                && state == SyncState.SYNCED) {
                verification = VerificationStatus.VERIFIED_SYNCED;
                return;
            }
            // Never claim confirmed SYNCED indefinitely from unverified self-echo alone.
            state = SyncState.VERIFYING;
            verification = VerificationStatus.UNVERIFIED_SYNC;
            stabilityCount = 0;
        }

        void observeMiss(long nowNs, boolean quiet, boolean hasTrack) {
            if (quiet) {
                quietStreak++;
                if (hasTrack && lastVerifiedAtNs > 0L) {
                    state = SyncState.HOLDING;
                    verification = VerificationStatus.INSUFFICIENT_EVIDENCE;
                    stabilityCount = 0;
                    return;
                }
                if (!hasTrack) {
                    state = SyncState.LISTENING;
                    verification = VerificationStatus.INSUFFICIENT_EVIDENCE;
                }
                return;
            }
            quietStreak = 0;
            consecutiveMisses++;
            long age = lastVerifiedAtNs > 0L ? (nowNs - lastVerifiedAtNs) : Long.MAX_VALUE;
            if (state == SyncState.SYNCED) {
                if (age > MAX_MATCH_AGE_NS || consecutiveMisses >= 2) {
                    state = SyncState.DRIFT_DETECTED;
                    verification = VerificationStatus.UNVERIFIED_SYNC;
                    stabilityCount = 0;
                }
            } else if (hasTrack) {
                if (consecutiveMisses >= 4 || age > MAX_MATCH_AGE_NS * 2) {
                    state = SyncState.NO_MATCH;
                    verification = VerificationStatus.SYNC_LOST;
                    stabilityCount = 0;
                } else {
                    state = SyncState.VERIFYING;
                    verification = VerificationStatus.UNVERIFIED_SYNC;
                }
            } else {
                state = SyncState.NO_MATCH;
                verification = VerificationStatus.INSUFFICIENT_EVIDENCE;
            }
        }

        long nextCheckIntervalNs(boolean hasStarted) {
            return nextCheckIntervalNs(hasStarted, false);
        }

        long nextCheckIntervalNs(boolean hasStarted, boolean fastMode) {
            if (state == SyncState.HOLDING || quietStreak >= 3) {
                return fastMode ? CHECK_INTERVAL_NS : SILENCE_CHECK_INTERVAL_NS;
            }
            if (!hasStarted || state == SyncState.VERIFYING || state == SyncState.DRIFT_DETECTED
                || state == SyncState.RESYNCING || state == SyncState.NO_MATCH) {
                return fastMode ? FAST_MODE_RECOVERY_INTERVAL_NS : FAST_CHECK_INTERVAL_NS;
            }
            return fastMode ? FAST_MODE_CHECK_INTERVAL_NS : CHECK_INTERVAL_NS;
        }

        double offsetSpreadMs() {
            if (recentErrorCount < 2) return 0.0;
            double min = recentErrorsMs[0];
            double max = recentErrorsMs[0];
            for (int i = 1; i < recentErrorCount; i++) {
                if (recentErrorsMs[i] < min) min = recentErrorsMs[i];
                if (recentErrorsMs[i] > max) max = recentErrorsMs[i];
            }
            return max - min;
        }
    }

    static final class Block {
        final double startFrame;
        final double step;
        final double speed;
        final int jumpFromFrame;

        Block(double startFrame, double step, int jumpFromFrame) {
            this(startFrame, step, step, jumpFromFrame);
        }

        Block(double startFrame, double step, double speed, int jumpFromFrame) {
            this.startFrame = startFrame;
            this.step = step;
            this.speed = speed;
            this.jumpFromFrame = jumpFromFrame;
        }
    }

    static final class SampleCursor {
        private final int sourceRate;
        private final int outputRate;
        private final int thresholdFrames;
        private final int largeErrorFrames;
        private double index;
        private double remaining;
        private int appliedAdvanceMs;
        private boolean initialized;
        private boolean wasPaused;

        SampleCursor(int rate) {
            this(rate, rate);
        }

        SampleCursor(int sourceRate, int outputRate) {
            this.sourceRate = sourceRate;
            this.outputRate = outputRate;
            this.thresholdFrames = Math.round(DEAD_BAND_MS * sourceRate / 1000.0f);
            this.largeErrorFrames = Math.round(LARGE_ERROR_MS * sourceRate / 1000.0f);
        }

        Block nextBlock(
            double expectedSourceMsAtPresentation,
            int frames,
            int advanceMs,
            boolean paused,
            boolean forceRecheck
        ) {
            return nextBlock(expectedSourceMsAtPresentation, frames, outputRate, advanceMs, paused,
                forceRecheck, false);
        }

        Block nextBlock(
            double expectedSourceMsAtPresentation,
            int outputFrames,
            int outputRate,
            int advanceMs,
            boolean paused,
            boolean forceRecheck,
            boolean forceJump
        ) {
            return nextBlock(expectedSourceMsAtPresentation, outputFrames, outputRate, advanceMs,
                paused, forceRecheck, forceJump, false);
        }

        Block nextBlock(
            double expectedSourceMsAtPresentation,
            int outputFrames,
            int outputRate,
            int advanceMs,
            boolean paused,
            boolean forceRecheck,
            boolean forceJump,
            boolean fastMode
        ) {
            int jumpFromFrame = -1;
            double nominalSourceFrames = (double) outputFrames * sourceRate / outputRate;
            double targetFrame = Math.max(0.0,
                (expectedSourceMsAtPresentation + advanceMs) * sourceRate / 1000.0);
            int snapErrorFrames = fastMode
                ? Math.round(FAST_LARGE_ERROR_MS * sourceRate / 1000.0f)
                : largeErrorFrames;
            if (paused && initialized) {
                if (!wasPaused) remaining = 0;
                remaining += (advanceMs - appliedAdvanceMs) * sourceRate / 1000.0;
                wasPaused = true;
                appliedAdvanceMs = advanceMs;
            } else {
                boolean resumed = wasPaused;
                wasPaused = false;
                if (!initialized || forceRecheck || forceJump || resumed || advanceMs != appliedAdvanceMs
                    || (remaining == 0 && Math.abs(targetFrame - index) > 2 * thresholdFrames)) {
                    double error = targetFrame - index;
                    if (!initialized || forceJump || Math.abs(error) >= snapErrorFrames) {
                        jumpFromFrame = initialized ? (int) Math.round(index) : -1;
                        index = targetFrame;
                        remaining = 0;
                        initialized = true;
                    } else if (advanceMs != appliedAdvanceMs || Math.abs(error) > thresholdFrames) {
                        remaining = error;
                    } else {
                        remaining = 0;
                    }
                    appliedAdvanceMs = advanceMs;
                }
            }
            double slewRate = fastMode ? 0.045 : 0.015;
            double maxCorrection = slewRate * nominalSourceFrames;
            double correction = Math.max(-maxCorrection, Math.min(maxCorrection, remaining));
            remaining -= correction;
            double start = index;
            double speed = (nominalSourceFrames + correction) / nominalSourceFrames;
            double step = (nominalSourceFrames + correction) / outputFrames;
            index += nominalSourceFrames + correction;
            return new Block(start, step, speed, jumpFromFrame);
        }

        double index() {
            return index;
        }

        void seekToMs(double ms) {
            index = Math.max(0.0, ms * sourceRate / 1000.0);
            remaining = 0.0;
            initialized = true;
            wasPaused = false;
        }

        double remainingMs() {
            return 1000.0 * remaining / sourceRate;
        }
    }

    static long sanitizeOutputPresentationNs(long predictedNs, long nowNs) {
        if (predictedNs < nowNs - 5_000_000L || predictedNs > nowNs + 1_000_000_000L) {
            return -1L;
        }
        return Math.max(predictedNs, nowNs);
    }

    static long sanitizeMicCaptureEndNs(long predictedNs, long nowNs) {
        if (predictedNs < nowNs - 250_000_000L || predictedNs > nowNs + 15_000_000L) {
            return -1L;
        }
        return Math.min(predictedNs, nowNs);
    }

    static final class OutputClockSmoother {
        private static final int WINDOW = 5;
        private final double[] offsets = new double[WINDOW];
        private int count;
        private int next;
        private long baseNs;
        private boolean hasBase;
        private long lastFramePosition = -1L;
        private long lastTimestampNs = -1L;
        private long lastValidAtNs;
        private int lastUnderrunCount;

        void reset() {
            count = 0;
            next = 0;
            hasBase = false;
            lastFramePosition = -1L;
            lastTimestampNs = -1L;
            lastValidAtNs = 0L;
        }

        long update(
            long nowNs,
            boolean hasTimestamp,
            long timestampNs,
            long framePosition,
            long writtenFrames,
            int outputRate,
            int underrunCount
        ) {
            if (underrunCount != lastUnderrunCount) {
                lastUnderrunCount = underrunCount;
                reset();
            }
            if (hasTimestamp && timestampNs > 0 && framePosition > 0
                && Math.abs(nowNs - timestampNs) < 2_000_000_000L) {
                long rawPredicted = captureEnd(timestampNs, framePosition, writtenFrames, outputRate);
                if (sanitizeOutputPresentationNs(rawPredicted, nowNs) >= 0) {
                    if (!hasBase) {
                        baseNs = timestampNs;
                        hasBase = true;
                    }
                    if (framePosition != lastFramePosition || timestampNs != lastTimestampNs) {
                        double frame0OffsetNs = (double) (timestampNs - baseNs)
                            - (double) framePosition * 1_000_000_000.0 / outputRate;
                        offsets[next] = frame0OffsetNs;
                        next = (next + 1) % WINDOW;
                        if (count < WINDOW) count++;
                        lastFramePosition = framePosition;
                        lastTimestampNs = timestampNs;
                    }
                    lastValidAtNs = nowNs;
                }
            }
            if (count > 0 && nowNs - lastValidAtNs < 2_000_000_000L) {
                double[] sorted = Arrays.copyOf(offsets, count);
                Arrays.sort(sorted);
                double medOffset = (count % 2 == 1)
                    ? sorted[count / 2]
                    : 0.5 * (sorted[count / 2 - 1] + sorted[count / 2]);
                long smoothedPredicted = baseNs + Math.round(
                    medOffset + (double) writtenFrames * 1_000_000_000.0 / outputRate);
                return sanitizeOutputPresentationNs(smoothedPredicted, nowNs);
            }
            return -1L;
        }
    }

    static double positionAt(double anchorMs, long anchorNs, double rate, long nowNs) {
        return anchorMs + (nowNs - anchorNs) / 1_000_000.0 * rate;
    }

    static int samplesBeforeTrackStart(double positionMs, int querySamples, int sampleRate) {
        return (int) Math.min(querySamples, Math.max(0, Math.ceil(-positionMs * sampleRate / 1000.0)));
    }

    static long captureEnd(long timestampNs, long timestampFrame, long frames, int rate) {
        return timestampNs + (frames - timestampFrame) * 1_000_000_000L / rate;
    }

    static boolean acceptObservation(double shiftMs, double differenceFromPendingMs, long pendingAgeNs) {
        return Math.abs(shiftMs) <= 30 || (Math.abs(differenceFromPendingMs) <= 20
            && pendingAgeNs > 0 && pendingAgeNs <= 6_000_000_000L);
    }

    static boolean pendingMature(double shiftFromLastMs, long pendingAgeNs) {
        return pendingMature(shiftFromLastMs, pendingAgeNs, false);
    }

    static boolean pendingMature(double shiftFromLastMs, long pendingAgeNs, boolean speakerOutput) {
        return pendingMature(shiftFromLastMs, pendingAgeNs, speakerOutput, false);
    }

    static boolean pendingMature(
        double shiftFromLastMs, long pendingAgeNs, boolean speakerOutput, boolean fastMode
    ) {
        if (fastMode) {
            if (speakerOutput) {
                return Math.abs(shiftFromLastMs) > 3000.0
                    ? pendingAgeNs >= 220_000_000L
                    : pendingAgeNs >= 450_000_000L;
            }
            if (Math.abs(shiftFromLastMs) > 3000.0) {
                return pendingAgeNs >= 220_000_000L;
            }
            return Math.abs(shiftFromLastMs) <= 150.0
                ? pendingAgeNs > 0
                : pendingAgeNs >= 350_000_000L;
        }
        if (speakerOutput) {
            return Math.abs(shiftFromLastMs) > 3000.0
                ? pendingAgeNs >= 650_000_000L
                : pendingAgeNs >= 1_500_000_000L;
        }
        if (Math.abs(shiftFromLastMs) > 3000.0) {
            return pendingAgeNs >= 650_000_000L;
        }
        return Math.abs(shiftFromLastMs) <= 150.0
            ? pendingAgeNs > 0
            : pendingAgeNs >= 1_500_000_000L;
    }

    static boolean shouldAutoPause(
        long msSinceRealMatch, int consecutiveMisses, boolean quietMic
    ) {
        return shouldAutoPause(msSinceRealMatch, consecutiveMisses, quietMic, false);
    }

    static boolean shouldAutoPause(
        long msSinceRealMatch, int consecutiveMisses, boolean quietMic, boolean audibleExternalAudio
    ) {
        if (quietMic) {
            return consecutiveMisses >= 4 && msSinceRealMatch >= 4500L;
        }
        if (!audibleExternalAudio) {
            return consecutiveMisses >= 6 && msSinceRealMatch >= 7000L;
        }
        // Keep playing across transient unmatched bridges/choruses while external audio is still audible.
        return consecutiveMisses >= 10 && msSinceRealMatch >= 12000L;
    }

    /**
     * Fast confirmed auto-pause decision based on a fresh trailing audio window (~1.5 s)
     * paired with background track matching every ~450 ms.
     */
    static boolean shouldAutoPauseImmediate(
        long msSinceTrailingMatch,
        int trailingMisses,
        boolean trailingLowSound,
        boolean audibleUnmatchedExternal
    ) {
        if (trailingLowSound) {
            return trailingMisses >= 2 && msSinceTrailingMatch >= 850L;
        }
        if (!audibleUnmatchedExternal) {
            return trailingMisses >= 3 && msSinceTrailingMatch >= 1350L;
        }
        return trailingMisses >= 5 && msSinceTrailingMatch >= 2500L;
    }

    static boolean shouldAutoScanNextSong(
        long msSinceRealMatch, long msUnmatchedMusic, long msQuietSinceReal
    ) {
        return shouldAutoScanNextSong(msSinceRealMatch, msUnmatchedMusic, msQuietSinceReal, false);
    }

    static boolean isShortTrack(int durationMs) {
        return durationMs > 0 && durationMs < SHORT_TRACK_MS;
    }

    static boolean confirmWeakInitialMatch(long ageNs, double shiftMs) {
        return ageNs >= 450_000_000L && ageNs <= 4_000_000_000L && Math.abs(shiftMs) <= 150.0;
    }

    static boolean shouldAutoScanAfterSyncLoss(
        long msSinceRealMatch, long msUnmatchedMusic, long msQuietSinceReal,
        boolean fastMode, boolean shortTrack, boolean speakerOutput, boolean sameRecordingRecently
    ) {
        if (sameRecordingRecently) return false;
        // With speaker output, unmatched sound can be our own playback. Give the matcher
        // and background identity check time to recover or confirm a different recording.
        return shouldAutoScanNextSong(
            msSinceRealMatch, msUnmatchedMusic, msQuietSinceReal, fastMode && !speakerOutput, shortTrack);
    }

    static boolean shouldAutoScanNextSong(
        long msSinceRealMatch, long msUnmatchedMusic, long msQuietSinceReal, boolean fastMode
    ) {
        return shouldAutoScanNextSong(msSinceRealMatch, msUnmatchedMusic, msQuietSinceReal, fastMode, false);
    }

    static boolean shouldAutoScanNextSong(
        long msSinceRealMatch, long msUnmatchedMusic, long msQuietSinceReal, boolean fastMode, boolean shortTrack
    ) {
        long effectiveLostMs = Math.max(0L, msSinceRealMatch - Math.max(0L, msQuietSinceReal));
        if (shortTrack && fastMode) {
            if (msUnmatchedMusic >= 4_500L && effectiveLostMs >= 6_000L) {
                return true;
            }
            return msUnmatchedMusic >= 3_000L && effectiveLostMs >= 8_500L;
        }
        if (fastMode) {
            if (msUnmatchedMusic >= 6_000L && effectiveLostMs >= 7_500L) {
                return true;
            }
            return msUnmatchedMusic >= 3_500L && effectiveLostMs >= 10_000L;
        }
        if (msUnmatchedMusic >= 20_000L && effectiveLostMs >= 22_000L) {
            return true;
        }
        return msUnmatchedMusic >= 8_000L && effectiveLostMs >= 28_000L;
    }

    static float speedFor(double errorMs) {
        if (Math.abs(errorMs) < DEAD_BAND_MS) return 1f;
        return (float) (1 + Math.max(-0.035, Math.min(0.035, errorMs / 1500)));
    }

    static int seekLeadMs(long durationNs) {
        return (int) Math.max(0, Math.min(250, durationNs / 1_000_000L));
    }

    static int targetMs(double expected, int duration) {
        return (int) Math.max(0, Math.min(Math.round(expected), duration - 1));
    }

    private PlaybackTiming() { }
}
