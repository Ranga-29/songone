package org.songsync.mobile;

/**
 * Pure acoustic self-playback guard distinguishing the phone's own speaker output
 * from an external playback source of the same recording at a different position or route.
 */
final class SelfPlaybackGuard {
    static final double MAX_SELF_ECHO_DIFF_MS = 2500.0;

    static boolean isLikelySelfEcho(
        String resultKey,
        String localKey,
        double shazamOffsetMs,
        double localPosMsAtClipStart,
        boolean routedToBuiltInSpeaker,
        boolean localPlaying
    ) {
        if (!localPlaying || !routedToBuiltInSpeaker) return false;
        if (resultKey == null || resultKey.isEmpty() || !resultKey.equals(localKey)) {
            return false;
        }
        if (!Double.isFinite(shazamOffsetMs) || !Double.isFinite(localPosMsAtClipStart)
            || shazamOffsetMs < 0.0 || localPosMsAtClipStart < 0.0) {
            return false;
        }
        return Math.abs(shazamOffsetMs - localPosMsAtClipStart) <= MAX_SELF_ECHO_DIFF_MS;
    }

    private SelfPlaybackGuard() { }
}
