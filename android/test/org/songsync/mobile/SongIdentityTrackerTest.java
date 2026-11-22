package org.songsync.mobile;

public class SongIdentityTrackerTest {
    public static void main(String[] args) {
        SongIdentityTracker tracker = new SongIdentityTracker();
        long t0 = 100_000L;
        tracker.confirm("songA", t0);
        check("songA".equals(tracker.confirmedKey()), "Initial confirm must lock songA");

        // Same song reinforces and stays locked.
        check(tracker.onOnlineResult(1L, "songA", true, 30.0, t0, t0 + 10_000L)
            == SongIdentityTracker.Decision.REINFORCE,
            "Matching confirmed key must return REINFORCE");

        // Single observation of another song only proposes a candidate (no instant switch).
        check(tracker.onOnlineResult(2L, "songB", true, 5.0, t0 + 10_000L, t0 + 12_000L)
            == SongIdentityTracker.Decision.CANDIDATE,
            "Single result for new song must require corroboration before switching");
        check("songA".equals(tracker.confirmedKey()), "Key must remain songA after 1 candidate");

        // Stale out-of-order response with smaller seq is ignored.
        check(tracker.onOnlineResult(1L, "songC", true, 12.0, t0 + 5_000L, t0 + 13_000L)
            == SongIdentityTracker.Decision.IGNORE,
            "Stale sequence must be ignored");

        // Disagreeing timestamp discontinuity resets candidate instead of false switch.
        check(tracker.onOnlineResult(3L, "songB", true, 40.0, t0 + 15_000L, t0 + 16_000L)
            == SongIdentityTracker.Decision.CANDIDATE,
            "Disagreeing offset jump must restart candidate rather than switch");
        check(tracker.candidateCount() == 1, "Candidate count must reset on discontinuity");

        // Agreeing fresh observation of songB after >= 6s without local match confirms SWITCH.
        check(tracker.onOnlineResult(4L, "songB", true, 45.0, t0 + 20_000L, t0 + 21_000L)
            == SongIdentityTracker.Decision.SWITCH,
            "Corroborated consistent candidate after unmatched interval must switch");
        check("songB".equals(tracker.confirmedKey()), "Confirmed key must switch to songB");

        // Local match clears any stray candidate.
        tracker.onOnlineResult(5L, "songC", true, 1.0, t0 + 25_000L, t0 + 26_000L);
        check("songC".equals(tracker.candidateKey()), "Candidate should be pending");
        tracker.onLocalMatch(t0 + 27_000L);
        check(tracker.candidateKey().isEmpty() && tracker.candidateCount() == 0,
            "Local match must clear pending switch candidate");

        // Anti-starvation: 4 consecutive agreeing non-confident observations eventually switch.
        SongIdentityTracker starv = new SongIdentityTracker();
        starv.confirm("oldSong", t0);
        for (int i = 0; i < 3; i++) {
            long clipMs = t0 + 8_000L + i * 5_000L;
            check(starv.onOnlineResult(i + 1L, "newSong", false, 10.0 + i * 5.0, clipMs, clipMs + 500L)
                == SongIdentityTracker.Decision.CANDIDATE,
                "Non-confident observations 1..3 should stay CANDIDATE");
        }
        long finalClipMs = t0 + 23_000L;
        check(starv.onOnlineResult(4L, "newSong", false, 25.0, finalClipMs, finalClipMs + 500L)
            == SongIdentityTracker.Decision.SWITCH,
            "4th consistent observation must switch even without confident flag (anti-starvation)");

        // Adaptive interval check.
        check(starv.nextCheckDelayMs(3_000L, true) == Long.MAX_VALUE,
            "< 6s without local match should not schedule switch check yet");
        check(starv.nextCheckDelayMs(8_000L, false) == Long.MAX_VALUE,
            "Quiet/non-audible audio must not schedule switch check");
        check(starv.nextCheckDelayMs(8_000L, true) == SongIdentityTracker.RECHECK_INTERVAL_MS,
            "Normal unmatched check uses 8s cadence");
        starv.onOnlineResult(5L, "candX", false, 5.0, finalClipMs + 10_000L, finalClipMs + 10_500L);
        check(starv.nextCheckDelayMs(10_000L, true) == SongIdentityTracker.CANDIDATE_RECHECK_INTERVAL_MS,
            "Pending candidate shortens cadence to 4.5s");

        // Fast/concert mode: continuous background polling even while local match is fresh,
        // rapid escalation on candidate, and confident switching without spurious blips.
        SongIdentityTracker fast = new SongIdentityTracker();
        long ft = 500_000L;
        fast.confirm("song1", ft);
        check(fast.nextCheckDelayMs(0L, true, true) == SongIdentityTracker.FAST_CONTINUOUS_POLL_MS,
            "Fast mode must poll continuously even while synced");
        check(fast.nextCheckDelayMs(0L, false, true) == Long.MAX_VALUE,
            "Fast mode pauses polling during complete silence");
        // Single non-confident blip while locally synced must NOT switch.
        SongIdentityTracker.Decision fd1 = fast.onOnlineResult(
            1L, "song2", false, 10.0, ft + 5_000L, ft + 5_200L, true);
        check(fd1 == SongIdentityTracker.Decision.CANDIDATE,
            "Non-confident single poll while synced must remain candidate only");
        check(fast.nextCheckDelayMs(0L, true, true) == SongIdentityTracker.FAST_CANDIDATE_POLL_MS,
            "Candidate detection in Fast mode escalates check cadence to 2s");
        // Second agreeing confident observation rapidly switches.
        SongIdentityTracker.Decision fd2 = fast.onOnlineResult(
            2L, "song2", true, 12.1, ft + 7_000L, ft + 7_300L, true);
        check(fd2 == SongIdentityTracker.Decision.SWITCH && "song2".equals(fast.confirmedKey()),
            "Agreeing fast-mode candidate must confirm song change quickly");
        // Confident Shazam change + sustained >= 4.5s local loss triggers direct confident switch.
        SongIdentityTracker.Decision fd3 = fast.onOnlineResult(
            3L, "song3", true, 22.0, ft + 15_000L, ft + 15_200L, true);
        check(fd3 == SongIdentityTracker.Decision.SWITCH && "song3".equals(fast.confirmedKey()),
            "Confident new track paired with >=4.5s local mismatch should switch immediately");

        // Short tracks (< 2:20) poll even more aggressively in Fast mode (3.5s steady / 1.5s candidate).
        check(fast.nextCheckDelayMs(0L, true, true, true) == SongIdentityTracker.SHORT_CONTINUOUS_POLL_MS,
            "Short track (< 2:20) polls continuously at 3.5s");
        fast.onOnlineResult(4L, "song4", false, 8.0, ft + 18_500L, ft + 18_700L, true);
        check(fast.nextCheckDelayMs(0L, true, true, true) == SongIdentityTracker.SHORT_CANDIDATE_POLL_MS,
            "Short track candidate polls escalate to 1.5s");

        // Moderate 2.5s crossfade frame offset jitter between consecutive detections still switches cleanly.
        SongIdentityTracker drift = new SongIdentityTracker();
        drift.confirm("songOld", ft);
        drift.onOnlineResult(1L, "songNew", false, 10.0, ft + 7_000L, ft + 7_200L, false);
        SongIdentityTracker.Decision driftSwitch = drift.onOnlineResult(
            2L, "songNew", true, 16.5, ft + 11_500L, ft + 11_700L, false);
        check(driftSwitch == SongIdentityTracker.Decision.SWITCH && "songNew".equals(drift.confirmedKey()),
            "Corroborating candidate within 5s offset jitter must still switch without resetting");

        // Pre-lock recovery (neverMatchedLocally=true): a single confident different song switches immediately.
        SongIdentityTracker preLock = new SongIdentityTracker();
        preLock.confirm("wrongDistantCover", ft);
        SongIdentityTracker.Decision preSwitch = preLock.onOnlineResult(
            1L, "realCloseSong", true, 15.0, ft + 8_000L, ft + 8_200L, false, true);
        check(preSwitch == SongIdentityTracker.Decision.SWITCH && "realCloseSong".equals(preLock.confirmedKey()),
            "Pre-lock confident re-identification must immediately recover from wrong distant guess");
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
