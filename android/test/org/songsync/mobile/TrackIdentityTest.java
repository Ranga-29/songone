package org.songsync.mobile;

public class TrackIdentityTest {
    public static void main(String[] args) {
        OnlineService.Track hindi = new OnlineService.Track(
            "Shape of Mix", "Composer", "shazam:hindi_01", null, "", null);
        OnlineService.Track tamil = new OnlineService.Track(
            "Shape of Mix", "Composer", "shazam:tamil_02", null, "", null);
        OnlineService.Track hindiSameKey = new OnlineService.Track(
            "Shape of Mix (Remastered)", "Composer", "shazam:hindi_01", null, "", null);

        check(!hindi.sameSong(tamil),
            "Different non-empty recording keys with identical title/artist must NOT be treated as interchangeable");
        check(hindi.sameSong(hindiSameKey),
            "Identical non-empty recording keys represent the same locked recording");

        OnlineService.Track noKey1 = new OnlineService.Track(
            "Song One", "Artist A", "", null, "", null);
        OnlineService.Track noKey2 = new OnlineService.Track(
            "song one", "artist a", "", null, "", null);
        check(noKey1.sameSong(noKey2),
            "Empty keys fall back cleanly to case-insensitive title+artist equality");
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
