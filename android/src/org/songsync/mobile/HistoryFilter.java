package org.songsync.mobile;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Pure filtering, sorting, and per-recording grouping helpers for recognition/sync history.
 */
final class HistoryFilter {
    enum SortOrder {
        NEWEST("Newest first"),
        OLDEST("Oldest first"),
        TITLE("Title A-Z");

        final String label;

        SortOrder(String label) {
            this.label = label;
        }
    }

    static List<HistoryEntry> filter(
        List<HistoryEntry> entries,
        String query,
        HistoryEntry.EventType typeFilter,
        SortOrder sort
    ) {
        if (entries == null || entries.isEmpty()) return Collections.emptyList();
        String q = query == null ? "" : query.trim().toLowerCase(Locale.ROOT);
        List<HistoryEntry> out = new ArrayList<>();
        for (HistoryEntry e : entries) {
            if (e == null) continue;
            if (typeFilter != null && e.type != typeFilter) continue;
            if (!q.isEmpty()) {
                String hay = (e.title + " " + e.artist + " " + e.album + " "
                    + e.outcome + " " + e.source + " " + e.type.label).toLowerCase(Locale.ROOT);
                if (!hay.contains(q)) continue;
            }
            out.add(e);
        }
        final SortOrder order = sort == null ? SortOrder.NEWEST : sort;
        Collections.sort(out, new Comparator<HistoryEntry>() {
            @Override
            public int compare(HistoryEntry a, HistoryEntry b) {
                if (order == SortOrder.OLDEST) {
                    return Long.compare(a.timestampMs, b.timestampMs);
                }
                if (order == SortOrder.TITLE) {
                    int c = a.displayTitle().compareToIgnoreCase(b.displayTitle());
                    return c != 0 ? c : Long.compare(b.timestampMs, a.timestampMs);
                }
                return Long.compare(b.timestampMs, a.timestampMs);
            }
        });
        return out;
    }

    static List<HistoryEntry> groupByRecording(List<HistoryEntry> entries) {
        if (entries == null || entries.isEmpty()) return Collections.emptyList();
        List<HistoryEntry> sorted = filter(entries, "", null, SortOrder.NEWEST);
        Map<String, HistoryEntry> latest = new LinkedHashMap<>();
        for (HistoryEntry e : sorted) {
            if (e.title.isEmpty()) continue;
            String gk = e.stableGroupKey();
            if (!latest.containsKey(gk)) {
                latest.put(gk, e);
            }
        }
        return new ArrayList<>(latest.values());
    }

    static List<HistoryEntry> recentDistinctSongs(List<HistoryEntry> entries, int limit) {
        if (entries == null || entries.isEmpty() || limit <= 0) return Collections.emptyList();
        List<HistoryEntry> sorted = filter(entries, "", null, SortOrder.NEWEST);
        Map<String, HistoryEntry> distinct = new LinkedHashMap<>();
        for (HistoryEntry e : sorted) {
            if (e.title.isEmpty() || e.type == HistoryEntry.EventType.RECOGNITION_FAILED) continue;
            String gk = e.stableGroupKey();
            if (!distinct.containsKey(gk)) {
                distinct.put(gk, e);
                if (distinct.size() >= limit) break;
            }
        }
        return new ArrayList<>(distinct.values());
    }

    private HistoryFilter() { }
}
