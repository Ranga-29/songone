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

        OnlineService.Track metaTrack = new OnlineService.Track(
            "Free Bird", "Lynyrd Skynyrd", "shazam:fb1", null, "", null,
            "Pronounced 'Lĕh-'nérd 'Skin-'nérd", "1973-08-13T07:00:00Z");
        check("1973".equals(metaTrack.releasedYear()),
            "releasedYear extracts 4-digit year cleanly, got=" + metaTrack.releasedYear());
        check("Pronounced 'Lĕh-'nérd 'Skin-'nérd · 1973".equals(metaTrack.albumAndYear()),
            "albumAndYear joins album and year, got=" + metaTrack.albumAndYear());
        OnlineService.Track preserved = metaTrack.withVideo("https://www.youtube.com/watch?v=12345678901");
        check("1973".equals(preserved.releasedYear()) && preserved.album.equals(metaTrack.album),
            "withVideo must preserve album and released metadata");
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
