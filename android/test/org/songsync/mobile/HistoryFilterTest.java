package org.songsync.mobile;

import java.util.Arrays;
import java.util.List;

public class HistoryFilterTest {
    public static void main(String[] args) {
        List<HistoryEntry> sample = Arrays.asList(
            new HistoryEntry(1000L, HistoryEntry.EventType.RECOGNIZED, "k1",
                "Free Bird", "Lynyrd Skynyrd", "Pronounced", "1973", "shazam", "confirmed", 0.92),
            new HistoryEntry(2000L, HistoryEntry.EventType.SYNC_STARTED, "k1",
                "Free Bird", "Lynyrd Skynyrd", "Pronounced", "1973", "online_download", "locked", 0.85),
            new HistoryEntry(3000L, HistoryEntry.EventType.RECOGNITION_FAILED, "",
                "", "", "", "", "shazam", "timeout", Double.NaN),
            new HistoryEntry(4000L, HistoryEntry.EventType.MANUAL_PLAY, "k2",
                "Dreams", "Fleetwood Mac", "Rumours", "1977", "library", "manual", 1.0),
            new HistoryEntry(5000L, HistoryEntry.EventType.RECOGNIZED, "k3",
                "Africa", "Toto", "Toto IV", "1982", "shazam", "confirmed", 0.95)
        );

        List<HistoryEntry> newest = HistoryFilter.filter(sample, "", null, HistoryFilter.SortOrder.NEWEST);
        check(newest.size() == 5 && newest.get(0).timestampMs == 5000L && newest.get(4).timestampMs == 1000L,
            "Newest sort order check failed");

        List<HistoryEntry> byTitle = HistoryFilter.filter(sample, "", null, HistoryFilter.SortOrder.TITLE);
        check("k3".equals(byTitle.get(0).recordingKey) && "k2".equals(byTitle.get(1).recordingKey),
            "Title A-Z sort must put Africa before Dreams");

        List<HistoryEntry> failedOnly = HistoryFilter.filter(
            sample, "timeout", HistoryEntry.EventType.RECOGNITION_FAILED, HistoryFilter.SortOrder.NEWEST);
        check(failedOnly.size() == 1 && "timeout".equals(failedOnly.get(0).outcome),
            "Type + query filter check failed");

        List<HistoryEntry> grouped = HistoryFilter.groupByRecording(sample);
        check(grouped.size() == 3
            && "k3".equals(grouped.get(0).recordingKey)
            && "k2".equals(grouped.get(1).recordingKey)
            && "k1".equals(grouped.get(2).recordingKey)
            && grouped.get(2).timestampMs == 2000L,
            "Grouping by recording key must collapse duplicates to newest timestamp");

        List<HistoryEntry> recent2 = HistoryFilter.recentDistinctSongs(sample, 2);
        check(recent2.size() == 2
            && "k3".equals(recent2.get(0).recordingKey)
            && "k2".equals(recent2.get(1).recordingKey),
            "Recent distinct songs must exclude failed recognitions and honor limit");

        check(HistoryEntry.EventType.fromWire("sync_ended") == HistoryEntry.EventType.SYNC_ENDED,
            "Wire round-trip check");
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
