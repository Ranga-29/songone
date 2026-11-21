package org.songsync.mobile;

public class SelfPlaybackGuardTest {
    public static void main(String[] args) {
        // Own speaker playing same song within 2.5s of current position -> suppressed as self-echo.
        check(SelfPlaybackGuard.isLikelySelfEcho(
            "shazam:123", "shazam:123", 45_200.0, 44_900.0, true, true),
            "Same song at matching local speaker position must be flagged as self-echo");

        // Headphones / Bluetooth -> never self-speaker acoustic echo.
        check(!SelfPlaybackGuard.isLikelySelfEcho(
            "shazam:123", "shazam:123", 45_200.0, 44_900.0, false, true),
            "Headphones/Bluetooth output must not be classified as speaker echo");

        // External player playing a DIFFERENT song -> real song change.
        check(!SelfPlaybackGuard.isLikelySelfEcho(
            "shazam:999", "shazam:123", 12_000.0, 44_900.0, true, true),
            "Different song key must never be treated as self-echo");

        // External player playing the SAME song at a clearly different position -> real external event.
        check(!SelfPlaybackGuard.isLikelySelfEcho(
            "shazam:123", "shazam:123", 12_000.0, 44_900.0, true, true),
            "Same song at >2.5s different position reflects external playback, not self-echo");

        // Local playback paused -> not self-echo.
        check(!SelfPlaybackGuard.isLikelySelfEcho(
            "shazam:123", "shazam:123", 45_200.0, 44_900.0, true, false),
            "Paused local player cannot cause self-echo");
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
