package org.songsync.mobile;

import java.util.ArrayList;
import java.util.List;

public class QueueModelTest {
    private static QueueModel.TrackEntry entry(String id, String title, long ts) {
        return new QueueModel.TrackEntry(
            id, title, "Artist " + id, "Album", "2024",
            QueueModel.sanitizeKey(id) + ".audio", "", "", 180_000, ts);
    }

    public static void main(String[] args) {
        // Key sanitization strips unsafe filesystem characters.
        String safe = QueueModel.sanitizeKey("shazam:123/abc?foo");
        check(!safe.contains("/") && !safe.contains(":") && !safe.contains("?"),
            "Sanitized key must be filesystem-safe, got=" + safe);

        // Library cap at 25 evicts oldest saved entries cleanly.
        List<QueueModel.TrackEntry> lib = new ArrayList<>();
        for (int i = 1; i <= 27; i++) {
            QueueModel.upsertAndEvict(lib, entry("k" + i, "Song " + i, 1000L + i));
        }
        check(lib.size() == QueueModel.MAX_LIBRARY_SIZE, "Library must cap at 25, got=" + lib.size());
        check("k27".equals(lib.get(0).key) && "k3".equals(lib.get(24).key),
            "Newest stays first and k1,k2 oldest evicted");

        // Re-saving existing entry deduplicates rather than adding duplicate rows.
        List<QueueModel.TrackEntry> dupEvicted = QueueModel.upsertAndEvict(lib, entry("k10", "Song 10 Updated", 5000L));
        check(dupEvicted.isEmpty() && lib.size() == 25 && "k10".equals(lib.get(0).key),
            "Updating existing library item must deduplicate and refresh timestamp order");

        // Filter search matches title, artist, album.
        check(QueueModel.filterLibrary(lib, "Artist k27").size() == 1, "Search by artist");
        check(QueueModel.filterLibrary(lib, "").size() == 25, "Empty search returns all");

        // Queue operations: append, playNext, next, previous, move, removeAt.
        QueueModel q = new QueueModel();
        QueueModel.TrackEntry a = entry("a", "A", 1);
        QueueModel.TrackEntry b = entry("b", "B", 2);
        QueueModel.TrackEntry c = entry("c", "C", 3);
        q.append(a);
        q.append(b);
        q.playNext(c);
        check(q.size() == 3 && q.currentIndex() == 0 && "a".equals(q.current().key), "Initial queue position a");
        check("c".equals(q.items().get(1).key), "playNext inserts immediately after current");
        check(q.hasNext() && !q.hasPrevious(), "Bounds at start of queue");
        check("c".equals(q.next().key) && q.currentIndex() == 1, "next advances to c");
        check("b".equals(q.next().key) && !q.hasNext(), "next advances to b at end");
        check("c".equals(q.previous().key) && q.currentIndex() == 1, "previous moves back to c");

        // Moving element swaps order and keeps current pointing to same song "c".
        q.move(1, 2);
        check("c".equals(q.current().key) && q.currentIndex() == 2, "move preserves current song index");
        q.removeAt(0);
        check(q.size() == 2 && "c".equals(q.current().key) && q.currentIndex() == 1,
            "removeAt before current shifts currentIndex cleanly");
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
