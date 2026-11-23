package org.songsync.mobile;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;

/**
 * Pure persistent library index helpers (25-track FIFO cap) and manual playback queue state machine.
 */
final class QueueModel {
    static final int MAX_LIBRARY_SIZE = 25;

    static final class TrackEntry {
        final String key;
        final String title;
        final String artist;
        final String album;
        final String released;
        final String fileName;
        final String artworkUri;
        final String videoUrl;
        final int durationMs;
        final long savedAtMs;
        final int introShiftMs;

        TrackEntry(
            String key,
            String title,
            String artist,
            String album,
            String released,
            String fileName,
            String artworkUri,
            String videoUrl,
            int durationMs,
            long savedAtMs
        ) {
            this(key, title, artist, album, released, fileName, artworkUri, videoUrl, durationMs, savedAtMs, 0);
        }

        TrackEntry(
            String key,
            String title,
            String artist,
            String album,
            String released,
            String fileName,
            String artworkUri,
            String videoUrl,
            int durationMs,
            long savedAtMs,
            int introShiftMs
        ) {
            this.key = key == null ? "" : key.trim();
            this.title = title == null ? "" : title.trim();
            this.artist = artist == null ? "" : artist.trim();
            this.album = album == null ? "" : album.trim();
            this.released = released == null ? "" : released.trim();
            this.fileName = fileName == null ? "" : fileName.trim();
            this.artworkUri = artworkUri == null ? "" : artworkUri.trim();
            this.videoUrl = videoUrl == null ? "" : videoUrl.trim();
            this.durationMs = Math.max(0, durationMs);
            this.savedAtMs = savedAtMs;
            this.introShiftMs = introShiftMs;
        }

        TrackEntry withIntroShift(int shiftMs) {
            return new TrackEntry(key, title, artist, album, released, fileName, artworkUri, videoUrl, durationMs, savedAtMs, shiftMs);
        }

        String stableId() {
            return !key.isEmpty() ? key : (title + "|" + artist).toLowerCase(Locale.ROOT);
        }

        String displayName() {
            return artist.isEmpty() ? title : title + " · " + artist;
        }
    }

    static String sanitizeKey(String rawKey) {
        if (rawKey == null || rawKey.trim().isEmpty()) return "track_" + System.currentTimeMillis();
        String cleaned = rawKey.trim().replaceAll("[^A-Za-z0-9._-]+", "_");
        while (cleaned.startsWith("_")) cleaned = cleaned.substring(1);
        if (cleaned.isEmpty()) return "track";
        return cleaned.length() > 72 ? cleaned.substring(0, 72) : cleaned;
    }

    /**
     * Upserts entry by stableId, puts newest first, caps list at MAX_LIBRARY_SIZE, and returns evicted entries.
     */
    static List<TrackEntry> upsertAndEvict(List<TrackEntry> library, TrackEntry entry) {
        if (library == null || entry == null) return Collections.emptyList();
        String id = entry.stableId();
        Iterator<TrackEntry> it = library.iterator();
        while (it.hasNext()) {
            if (it.next().stableId().equals(id)) {
                it.remove();
            }
        }
        library.add(0, entry);
        Collections.sort(library, new Comparator<TrackEntry>() {
            @Override
            public int compare(TrackEntry a, TrackEntry b) {
                return Long.compare(b.savedAtMs, a.savedAtMs);
            }
        });
        if (library.size() <= MAX_LIBRARY_SIZE) return Collections.emptyList();
        List<TrackEntry> evicted = new ArrayList<>();
        while (library.size() > MAX_LIBRARY_SIZE) {
            evicted.add(library.remove(library.size() - 1));
        }
        return evicted;
    }

    static List<TrackEntry> filterLibrary(List<TrackEntry> library, String query) {
        if (library == null || library.isEmpty()) return Collections.emptyList();
        String q = query == null ? "" : query.trim().toLowerCase(Locale.ROOT);
        if (q.isEmpty()) return new ArrayList<>(library);
        List<TrackEntry> out = new ArrayList<>();
        for (TrackEntry e : library) {
            String hay = (e.title + " " + e.artist + " " + e.album).toLowerCase(Locale.ROOT);
            if (hay.contains(q)) out.add(e);
        }
        return out;
    }

    private final List<TrackEntry> queue = new ArrayList<>();
    private int currentIndex = -1;

    synchronized List<TrackEntry> items() {
        return Collections.unmodifiableList(new ArrayList<>(queue));
    }

    synchronized int size() {
        return queue.size();
    }

    synchronized int currentIndex() {
        return currentIndex;
    }

    synchronized TrackEntry current() {
        return (currentIndex >= 0 && currentIndex < queue.size()) ? queue.get(currentIndex) : null;
    }

    synchronized boolean hasNext() {
        return currentIndex >= 0 && currentIndex + 1 < queue.size();
    }

    synchronized boolean hasPrevious() {
        return currentIndex > 0 && currentIndex < queue.size();
    }

    synchronized void playNow(TrackEntry entry) {
        if (entry == null) return;
        if (queue.isEmpty()) {
            queue.add(entry);
            currentIndex = 0;
            return;
        }
        int existing = findById(entry.stableId());
        if (existing >= 0) {
            queue.set(existing, entry);
            currentIndex = existing;
            return;
        }
        int insertAt = Math.max(0, Math.min(queue.size(), currentIndex + 1));
        queue.add(insertAt, entry);
        currentIndex = insertAt;
    }

    synchronized void setQueueAndPlay(List<TrackEntry> entries, int index) {
        queue.clear();
        if (entries != null) queue.addAll(entries);
        currentIndex = (index >= 0 && index < queue.size()) ? index : (queue.isEmpty() ? -1 : 0);
    }

    synchronized void append(TrackEntry entry) {
        if (entry == null) return;
        queue.add(entry);
        if (currentIndex < 0) currentIndex = 0;
    }

    synchronized void playNext(TrackEntry entry) {
        if (entry == null) return;
        int insertAt = currentIndex >= 0 ? Math.min(queue.size(), currentIndex + 1) : 0;
        queue.add(insertAt, entry);
        if (currentIndex < 0) currentIndex = 0;
    }

    synchronized TrackEntry next() {
        if (!hasNext()) return null;
        currentIndex++;
        return queue.get(currentIndex);
    }

    synchronized TrackEntry previous() {
        if (!hasPrevious()) return null;
        currentIndex--;
        return queue.get(currentIndex);
    }

    synchronized boolean removeAt(int index) {
        if (index < 0 || index >= queue.size()) return false;
        queue.remove(index);
        if (queue.isEmpty()) {
            currentIndex = -1;
        } else if (index < currentIndex) {
            currentIndex--;
        } else if (currentIndex >= queue.size()) {
            currentIndex = queue.size() - 1;
        }
        return true;
    }

    synchronized boolean move(int fromIndex, int toIndex) {
        if (fromIndex < 0 || fromIndex >= queue.size() || toIndex < 0 || toIndex >= queue.size()) {
            return false;
        }
        if (fromIndex == toIndex) return true;
        TrackEntry moved = queue.remove(fromIndex);
        queue.add(toIndex, moved);
        if (currentIndex == fromIndex) {
            currentIndex = toIndex;
        } else if (fromIndex < currentIndex && toIndex >= currentIndex) {
            currentIndex--;
        } else if (fromIndex > currentIndex && toIndex <= currentIndex) {
            currentIndex++;
        }
        return true;
    }

    synchronized void clear() {
        queue.clear();
        currentIndex = -1;
    }

    private int findById(String id) {
        for (int i = 0; i < queue.size(); i++) {
            if (queue.get(i).stableId().equals(id)) return i;
        }
        return -1;
    }
}
