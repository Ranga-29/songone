package org.songsync.mobile;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

public final class PlaybackTimingTest {
    public static void main(String[] args) {
        long captureEnd = PlaybackTiming.captureEnd(20_000_000_000L, 16_000, 14_400, 16_000);
        near(19_900_000_000L, captureEnd);
        long now = captureEnd + 300_000_000L;
        double source = PlaybackTiming.positionAt(30_000, captureEnd, 1, now);
        near(30_300, source);
        double player = PlaybackTiming.positionAt(30_020, captureEnd, 1.02, now);
        near(30_326, player);
        near(0.9826667, PlaybackTiming.speedFor(source - player));
        near(1, PlaybackTiming.speedFor(14));
        near(0.965, PlaybackTiming.speedFor(-119));
        near(1.035, PlaybackTiming.speedFor(119));

        int seekLead = PlaybackTiming.seekLeadMs(180_000_000L);
        double expectedAtCompletion = PlaybackTiming.positionAt(source, now, 1, now + 180_000_000L);
        near(expectedAtCompletion, PlaybackTiming.targetMs(source + seekLead, 60_000));
        near(250, PlaybackTiming.seekLeadMs(1_000_000_000L));
        near(0, PlaybackTiming.targetMs(-25, 60_000));
        near(59_999, PlaybackTiming.targetMs(60_300, 60_000));

        // An isolated 61 ms shift in a user trace triggered a speed change after a missed match.
        check(PlaybackTiming.acceptObservation(8, Double.NaN, 0), "Small drift should pass immediately");
        check(!PlaybackTiming.acceptObservation(-61, Double.NaN, 0), "One large shift needs another match");
        check(!PlaybackTiming.acceptObservation(-61, 45, 1_500_000_000L), "A conflicting match should not confirm a jump");
        check(!PlaybackTiming.acceptObservation(-61, 0, 0), "The same observation cannot confirm a jump");
        check(!PlaybackTiming.acceptObservation(-61, 2, 6_100_000_000L), "An expired match cannot confirm a jump");
        check(PlaybackTiming.acceptObservation(-61, 9, 1_500_000_000L), "A fresh matching shift should pass");
        check(PlaybackTiming.acceptObservation(1700, -12, 4_500_000_000L), "Confirmed source seeks should pass");
        check(PlaybackTiming.pendingMature(-61, 750_000_000L), "Small shift should confirm in 750 ms");
        check(!PlaybackTiming.pendingMature(-67, 750_000_000L, true), "Speaker echo bounces must wait >= 1.5 s");
        check(PlaybackTiming.pendingMature(-67, 1_500_000_000L, true), "Sustained speaker shift confirms after >= 1.5 s");
        check(!PlaybackTiming.pendingMature(199, 750_000_000L), "Medium/large jump must wait >= 1.5 s of new audio");
        check(!PlaybackTiming.pendingMature(1700, 750_000_000L), "Large jump must wait >= 1.5 s of new audio");
        check(PlaybackTiming.pendingMature(1700, 1_500_000_000L), "Large jump should confirm once >= 1.5 s");

        testSampleCursor();
        testResamplingCursorAndClockSmoother();
        testMultiSongSyncLog();
        System.out.println("Playback timing tests passed.");
    }

    private static void testMultiSongSyncLog() {
        try {
            Path dir = Files.createTempDirectory("songsync-log-test");
            try {
                SyncLog log = new SyncLog(dir.toFile());
                log.markLine("{\"event\":\"session_summary\",\"track\":\"Song A\",\"abs_error_ms_avg\":3.2}");
                log.markLine("{\"event\":\"mark\",\"track\":\"Song B\",\"estimated_playback_error_ms\":11}");
                log.markLine("{\"event\":\"session_summary\",\"track\":\"Song B\",\"abs_error_ms_avg\":6.5}");
                check(log.hasMarks(), "SyncLog should report entries present");
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                log.export(out);
                String exported = new String(out.toByteArray(), StandardCharsets.UTF_8);
                check(exported.contains("Song A") && exported.contains("Song B"),
                    "Exported sync log must preserve multiple songs");
            } finally {
                Files.deleteIfExists(dir.resolve("sync-log.jsonl"));
                Files.deleteIfExists(dir.resolve("previous-sync-log.jsonl"));
                Files.deleteIfExists(dir);
            }
        } catch (IOException error) {
            throw new AssertionError(error);
        }
    }

    private static void testSampleCursor() {
        PlaybackTiming.SampleCursor cursor = new PlaybackTiming.SampleCursor(1000);

        // Initial block jumps straight to target with no crossfade.
        PlaybackTiming.Block b0 = cursor.nextBlock(3000.0, 100, 0, false, true);
        near(3000.0, b0.startFrame);
        near(1.0, b0.step);
        check(b0.jumpFromFrame == -1, "Initial block should not crossfade");

        // Error within deadband (<= 15 ms) stays at 1.0x speed.
        PlaybackTiming.Block b1 = cursor.nextBlock(3110.0, 100, 0, false, true);
        near(3100.0, b1.startFrame);
        near(1.0, b1.step);
        check(b1.jumpFromFrame == -1, "Deadband drift should not jump");

        // Drift of +60 ms (within 120 ms jump threshold) slews smoothly at 1.015x until converged.
        PlaybackTiming.Block b2 = cursor.nextBlock(3260.0, 100, 0, false, true);
        near(3200.0, b2.startFrame);
        near(1.015, b2.step);
        for (int i = 0; i < 40; i++) {
            cursor.nextBlock(3360.0 + i * 100.0, 100, 0, false, false);
        }
        PlaybackTiming.Block settled = cursor.nextBlock(7360.0, 100, 0, false, false);
        near(7360.0, settled.startFrame);
        near(1.0, settled.step);

        // Minor HAL timestamp jitter (<= 30 ms) between match checks should not wobble speed.
        PlaybackTiming.Block jitter = cursor.nextBlock(7480.0, 100, 0, false, false);
        near(7460.0, jitter.startFrame);
        near(1.0, jitter.step);

        // Pausing freezes drift correction, while manual advance still adjusts smoothly.
        PlaybackTiming.Block p1 = cursor.nextBlock(7560.0, 100, 0, true, false);
        near(7560.0, p1.startFrame);
        near(1.0, p1.step);
        PlaybackTiming.Block p2 = cursor.nextBlock(7750.0, 100, 0, true, true);
        near(7660.0, p2.startFrame);
        near(1.0, p2.step);
        PlaybackTiming.Block p3 = cursor.nextBlock(7850.0, 100, 25, true, false);
        near(7760.0, p3.startFrame);
        near(1.015, p3.step);

        // Unpausing with >= 120 ms error triggers an immediate crossfade jump.
        PlaybackTiming.Block jumped = cursor.nextBlock(8300.0, 100, 25, false, true);
        near(8325.0, jumped.startFrame);
        near(1.0, jumped.step);
        check(jumped.jumpFromFrame == 7862, "Large error should jump with crossfade from previous frame");
    }

    private static void testResamplingCursorAndClockSmoother() {
        // Resampling 44100 Hz source into 48000 Hz output in 480-frame (10 ms) blocks.
        PlaybackTiming.SampleCursor cursor = new PlaybackTiming.SampleCursor(44100, 48000);
        PlaybackTiming.Block b0 = cursor.nextBlock(1000.0, 480, 48000, 0, false, true, false);
        near(44100.0, b0.startFrame);
        near(1.0, b0.speed);
        near(44100.0 / 48000.0, b0.step);
        near(44541.0, cursor.index());

        // forceJump triggers immediate snap even for a 40 ms (< 120 ms) calibration offset change.
        PlaybackTiming.Block b1 = cursor.nextBlock(1050.0, 480, 48000, 0, false, false, true);
        near(46305.0, b1.startFrame);
        near(1.0, b1.speed);
        check(b1.jumpFromFrame == 44541, "forceJump must snap immediately with crossfade");

        // Sanitizer bounds for output presentation and mic capture end.
        long now = 50_000_000_000L;
        check(PlaybackTiming.sanitizeOutputPresentationNs(now - 10_000_000L, now) == -1L,
            "Presentation > 5 ms in past must be rejected");
        check(PlaybackTiming.sanitizeOutputPresentationNs(now - 3_000_000L, now) == now,
            "Tiny negative presentation within 5 ms must clamp to now");
        check(PlaybackTiming.sanitizeOutputPresentationNs(now + 80_000_000L, now) == now + 80_000_000L,
            "Future presentation within 1 s must pass");
        check(PlaybackTiming.sanitizeMicCaptureEndNs(now + 20_000_000L, now) == -1L,
            "Mic capture > 15 ms in future must be rejected");
        check(PlaybackTiming.sanitizeMicCaptureEndNs(now + 5_000_000L, now) == now,
            "Tiny future mic capture within 15 ms must clamp to now");

        // OutputClockSmoother rejects single-sample HAL jitter spike and resets on underrun.
        PlaybackTiming.OutputClockSmoother smoother = new PlaybackTiming.OutputClockSmoother();
        int rate = 48000;
        long t0 = 100_000_000_000L;
        for (int i = 1; i <= 5; i++) {
            long framePos = i * 480L;
            long written = framePos + 2400L; // steady 50 ms queue
            long tsNs = t0 + i * 10_000_000L;
            long callNow = tsNs;
            long res = smoother.update(callNow, true, tsNs, framePos, written, rate, 0);
            check(res == callNow + 50_000_000L, "Expected steady 50 ms presentation, got " + (res - callNow));
        }
        // Inject 10 ms jitter outlier on block 6.
        long ts6 = t0 + 60_000_000L;
        long res6 = smoother.update(ts6, true, ts6 + 10_000_000L, 6 * 480L, 6 * 480L + 2400L, rate, 0);
        check(Math.abs((res6 - ts6) - 50_000_000L) <= 500_000L,
            "Median smoother must damp single-sample jitter spike");
        // Trigger underrun reset with a new baseline.
        long ts7 = t0 + 70_000_000L;
        long res7 = smoother.update(ts7, true, ts7, 7 * 480L, 7 * 480L + 3840L, rate, 1);
        check(res7 == ts7 + 80_000_000L,
            "Underrun count increment must reset smoother history");

        // Pause detection, faster verified large seek confirmation, and lost-sync auto-scan thresholds.
        check(PlaybackTiming.pendingMature(5000.0, 700_000_000L, true),
            "Confirmed large seek (> 3s) must mature promptly even on built-in speaker");
        check(!PlaybackTiming.pendingMature(5000.0, 300_000_000L, false),
            "Single-check jump must wait for confirmation");
        check(!PlaybackTiming.shouldAutoPause(3500L, 3, true),
            "Brief quiet dip < 4.5s must not pause playback prematurely");
        check(PlaybackTiming.shouldAutoPause(4700L, 4, true),
            "Sustained quiet room >= 4.5s must auto-pause playback");
        check(!PlaybackTiming.shouldAutoPause(4000L, 4, false),
            "Short unmatched streak < 7s must not trigger jarring false pause");
        check(PlaybackTiming.shouldAutoPause(7200L, 6, false),
            "Repeated unmatched checks >= 7s must auto-pause playback");
        check(!PlaybackTiming.shouldAutoPause(7500L, 6, false, true),
            "Loud audible music must not falsely pause playback after only 6 unmatched checks");
        check(PlaybackTiming.shouldAutoPause(12500L, 10, false, true),
            "Sustained loss >= 12s must still auto-pause even with ambient/external noise");
        check(!PlaybackTiming.shouldAutoScanNextSong(12000L, 10000L, 0L),
            "Brief pause or short lost sync (<20s) should not trigger next-song scan yet");
        check(PlaybackTiming.shouldAutoScanNextSong(22500L, 20500L, 0L),
            "Extended unmatched audible music (>=20s) must trigger next-song scan");
        check(!PlaybackTiming.shouldAutoScanNextSong(35000L, 0L, 35000L),
            "Pure sustained silence without unmatched music must NEVER trigger next-song scan");
        check(!PlaybackTiming.shouldAutoScanNextSong(40000L, 9000L, 30000L),
            "Silence subtracted from elapsed loss (effective 10s < 28s) must not prematurely rescan");
        check(PlaybackTiming.shouldAutoScanNextSong(28500L, 8500L, 0L),
            "Extended lost sync (>=28s non-quiet) with audible unmatched music (>=8s) must trigger next-song scan");

        check(!PlaybackTiming.confirmWeakInitialMatch(220_000_000L, 20.0),
            "One brief weak lock cannot start online playback");
        check(!PlaybackTiming.confirmWeakInitialMatch(750_000_000L, 55_900.0),
            "A repeated chorus far away cannot confirm a weak initial lock");
        check(PlaybackTiming.confirmWeakInitialMatch(750_000_000L, 30.0),
            "An advancing weak lock can start online playback");
        check(!PlaybackTiming.shouldAutoScanAfterSyncLoss(9_000, 8_000, 0, true, false, true, false),
            "Built-in speaker recovery must outlast the fast fallback threshold");
        check(PlaybackTiming.shouldAutoScanAfterSyncLoss(9_000, 8_000, 0, true, false, false, false),
            "Other output routes keep fast fallback");
        check(!PlaybackTiming.shouldAutoScanAfterSyncLoss(30_000, 28_000, 0, true, false, true, true),
            "Recent external recognition of the same song keeps the session alive");
        check(PlaybackTiming.shouldAutoScanAfterSyncLoss(30_000, 28_000, 0, true, false, true, false),
            "Sustained unmatched speaker playback still permits fallback");

        // v14 SyncTracker state machine, signed alignment error, mandatory verification, and Marana Mass regression.
        near(250.0, PlaybackTiming.alignmentErrorMs(10250.0, 10000.0));
        near(-500.0, PlaybackTiming.alignmentErrorMs(9500.0, 10000.0));

        PlaybackTiming.SyncTracker tracker = new PlaybackTiming.SyncTracker();
        long ns = 1_000_000_000L;
        tracker.onPlaybackStarted("Marana Mass (Live)", ns, true);
        check(tracker.state == PlaybackTiming.SyncState.VERIFYING
            && tracker.verification == PlaybackTiming.VerificationStatus.VERIFICATION_UNAVAILABLE,
            "Live link playback start must remain unverified (VERIFICATION_UNAVAILABLE)");

        // Even with aligned local timestamps on unverified live link, huge live discrepancy must never mark SYNCED.
        tracker.observeExternalMatch(ns + 450_000_000L, "Marana Mass", 650.0, 0.95, 0.85, 0.8, true, false);
        check(tracker.state == PlaybackTiming.SyncState.DRIFT_DETECTED
            && tracker.verification != PlaybackTiming.VerificationStatus.VERIFIED_SYNCED,
            "Out-of-sync Marana Mass live match must stay out of SYNCED");

        // Normal local/downloaded session requires VERIFICATION_OBSERVATIONS (2) stable obs before SYNCED.
        PlaybackTiming.SyncTracker local = new PlaybackTiming.SyncTracker();
        local.onPlaybackStarted("Track A", ns, false);
        local.observeExternalMatch(ns + 450_000_000L, "Track A", 12.0, 0.95, 0.85, 0.85, true, false);
        check(local.state == PlaybackTiming.SyncState.VERIFYING
            && local.verification == PlaybackTiming.VerificationStatus.UNVERIFIED_SYNC,
            "First single observation must stay in VERIFYING, not SYNCED");
        local.observeExternalMatch(ns + 900_000_000L, "Track A", 18.0, 0.95, 0.88, 0.85, true, false);
        check(local.state == PlaybackTiming.SyncState.SYNCED
            && local.verification == PlaybackTiming.VerificationStatus.VERIFIED_SYNCED,
            "Second stable observation within tolerance must promote to SYNCED");

        // Drift (> 120 ms) immediately leaves SYNCED.
        local.observeExternalMatch(ns + 2_150_000_000L, "Track A", -250.0, 0.95, 0.80, 0.85, true, true);
        check(local.state == PlaybackTiming.SyncState.DRIFT_DETECTED,
            "Drift > 120ms must immediately leave SYNCED");

        // Correction cooldown blocks opposite-direction oscillation within CORRECTION_COOLDOWN_NS.
        local.recordJumpCorrection(ns + 2_150_000_000L, -200.0, false);
        check(!local.canApplyCorrection(ns + 2_600_000_000L, 120.0),
            "Opposite-direction correction within cooldown must be suppressed");
        check(local.canApplyCorrection(ns + 4_000_000_000L, 120.0),
            "Correction after cooldown expires must be allowed");

        // Bounded speaker hold expires after SPEAKER_HOLD_GRACE_NS (6s).
        local.observeExternalMatch(ns + 4_450_000_000L, "Track A", 8.0, 0.95, 0.85, 0.85, true, false);
        local.observeExternalMatch(ns + 4_900_000_000L, "Track A", 6.0, 0.95, 0.85, 0.85, true, false);
        check(local.state == PlaybackTiming.SyncState.SYNCED, "Should be SYNCED before hold");
        local.observeSpeakerHold(ns + 7_000_000_000L);
        check(local.state == PlaybackTiming.SyncState.SYNCED, "Speaker hold within grace stays SYNCED");
        local.observeSpeakerHold(ns + 12_000_000_000L);
        check(local.state == PlaybackTiming.SyncState.VERIFYING,
            "Speaker hold past 6s grace must downgrade to VERIFYING");

        // Adaptive intervals: fast retry during verify/drift, stable check during SYNCED, 2.5s in sustained silence.
        check(local.nextCheckIntervalNs(true) == PlaybackTiming.FAST_CHECK_INTERVAL_NS,
            "Verifying/recovering state must use fast 450ms interval");
        local.observeMiss(ns + 12_500_000_000L, true, true);
        local.observeMiss(ns + 13_000_000_000L, true, true);
        local.observeMiss(ns + 15_500_000_000L, true, true);
        check(local.state == PlaybackTiming.SyncState.HOLDING,
            "Sustained silence with an active track must transition to HOLDING rather than NO_MATCH");
        check(local.nextCheckIntervalNs(true) == PlaybackTiming.SILENCE_CHECK_INTERVAL_NS,
            "Sustained silence must widen interval to 2.5s");
        local.observeMiss(ns + 70_000_000_000L, true, true);
        check(local.state == PlaybackTiming.SyncState.HOLDING,
            "Extended silence (60s+) must still remain in HOLDING, not NO_MATCH");

        // v19.5 bounded lookup constants (expanded for 30s incremental lookup) and explicit outcome/version tracking.
        check(PlaybackTiming.LOOKUP_MAX_BUDGET_NS <= 45_000_000_000L,
            "Lookup budget must remain bounded within 45s");
        check(PlaybackTiming.AUTO_SCAN_IDLE_BUDGET_NS <= 20_000_000_000L,
            "Auto scan idle wait must stay bounded");
        check(local.lastRecognitionOutcome == PlaybackTiming.RecognitionOutcome.NONE,
            "Initial outcome should default to NONE");
        check(local.versionStatus == PlaybackTiming.VersionStatus.UNVERIFIED,
            "Version status starts UNVERIFIED until audio check passes");

        // v19 immediate trailing auto-pause thresholds.
        check(!PlaybackTiming.shouldAutoPauseImmediate(450L, 1, true, false),
            "Single brief trailing dip must not pause prematurely");
        check(PlaybackTiming.shouldAutoPauseImmediate(900L, 2, true, false),
            "Confirmed low/no sound trailing miss >= 850ms must auto-pause immediately");
        check(PlaybackTiming.shouldAutoPauseImmediate(1400L, 3, false, false),
            "Confirmed non-matching non-loud trailing window must auto-pause quickly");
        check(!PlaybackTiming.shouldAutoPauseImmediate(1400L, 3, false, true),
            "Loud audible music briefly unmatched must wait for 5 trailing checks");
        check(PlaybackTiming.shouldAutoPauseImmediate(2600L, 5, false, true),
            "Sustained confirmed non-match even with ambient noise must auto-pause");

        // Fast mode convergence: 4.5% smooth slew, 85ms snap, fast pendingMature & auto-scan.
        PlaybackTiming.SampleCursor fastCursor = new PlaybackTiming.SampleCursor(1000);
        fastCursor.nextBlock(3000.0, 100, 1000, 0, false, true, false, true);
        PlaybackTiming.Block fastSlew = fastCursor.nextBlock(3160.0, 100, 1000, 0, false, true, false, true);
        near(1.045, fastSlew.step);
        PlaybackTiming.Block fastSnap = fastCursor.nextBlock(3360.0, 100, 1000, 0, false, true, false, true);
        check(fastSnap.jumpFromFrame >= 0, "Fast mode should crossfade snap errors >= 85ms");
        check(PlaybackTiming.pendingMature(600.0, 360_000_000L, false, true),
            "Fast mode confirms shifts in 350ms");
        check(PlaybackTiming.pendingMature(4000.0, 230_000_000L, false, true),
            "Fast mode confirms large seeks in 220ms");
        check(PlaybackTiming.shouldAutoScanNextSong(10_500L, 9_000L, 0L, true),
            "Fast mode triggers next-song scan quickly when music stops matching");

        // Short tracks (< 2:20 = 140s) get even faster end-of-song transition detection.
        check(PlaybackTiming.isShortTrack(139_999), "< 2:20 must qualify as short track");
        check(!PlaybackTiming.isShortTrack(140_000), ">= 2:20 must use standard timing");
        check(PlaybackTiming.shouldAutoScanNextSong(8_200L, 6_600L, 0L, true, true),
            "Short track (< 2:20) in Fast mode triggers next-song scan after 6.5s unmatched / 8s lost");
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    private static void near(double expected, double actual) {
        if (Math.abs(expected - actual) > 0.000_001) {
            throw new AssertionError("Expected " + expected + ", got " + actual);
        }
    }
}
