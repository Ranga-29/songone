package org.songsync.mobile;

import java.util.Locale;

/**
 * Pure metadata-only history record (recognized, sync_started, sync_ended, recognition_failed, manual_play).
 */
final class HistoryEntry {
    enum EventType {
        RECOGNIZED("recognized", "Recognized"),
        SYNC_STARTED("sync_started", "Sync started"),
        SYNC_ENDED("sync_ended", "Sync ended"),
        RECOGNITION_FAILED("recognition_failed", "Recognition failed"),
        MANUAL_PLAY("manual_play", "Manual play");

        final String wireName;
        final String label;

        EventType(String wireName, String label) {
            this.wireName = wireName;
            this.label = label;
        }

        static EventType fromWire(String value) {
            if (value == null) return RECOGNIZED;
            for (EventType t : values()) {
                if (t.wireName.equalsIgnoreCase(value) || t.name().equalsIgnoreCase(value)) {
                    return t;
                }
            }
            return RECOGNIZED;
        }
    }

    final long timestampMs;
    final EventType type;
    final String recordingKey;
    final String title;
    final String artist;
    final String album;
    final String released;
    final String source;
    final String outcome;
    final double confidence;

    HistoryEntry(
        long timestampMs,
        EventType type,
        String recordingKey,
        String title,
        String artist,
        String album,
        String released,
        String source,
        String outcome,
        double confidence
    ) {
        this.timestampMs = timestampMs;
        this.type = type == null ? EventType.RECOGNIZED : type;
        this.recordingKey = recordingKey == null ? "" : recordingKey.trim();
        this.title = title == null ? "" : title.trim();
        this.artist = artist == null ? "" : artist.trim();
        this.album = album == null ? "" : album.trim();
        this.released = released == null ? "" : released.trim();
        this.source = source == null ? "" : source.trim();
        this.outcome = outcome == null ? "" : outcome.trim();
        this.confidence = Double.isFinite(confidence) ? confidence : Double.NaN;
    }

    String stableGroupKey() {
        if (!recordingKey.isEmpty()) return recordingKey;
        return (title + "|" + artist).toLowerCase(Locale.ROOT);
    }

    String displayTitle() {
        if (!title.isEmpty()) return artist.isEmpty() ? title : title + " · " + artist;
        return !outcome.isEmpty() ? outcome : type.label;
    }
}
