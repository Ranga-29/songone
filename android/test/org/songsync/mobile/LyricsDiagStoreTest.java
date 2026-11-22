package org.songsync.mobile;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.List;

/** Unit tests for persistent multi-song lyric diagnostics history. */
public final class LyricsDiagStoreTest {
    public static void main(String[] args) throws Exception {
        File dir = Files.createTempDirectory("lyrics-diag-test").toFile();
        try {
            LyricsDiagStore store = new LyricsDiagStore(dir);
            store.upsert(new LyricsDiagStore.Entry(
                101L, 1000L, "Beauty and a Beat · Justin Bieber", "lrclib",
                293000, 233, 52, true, 50190, 1.0, 0.88,
                2.5, -50190, 0, 5, 0, "", "SYNCED"
            ));
            store.upsert(new LyricsDiagStore.Entry(
                202L, 2000L, "Oh Baby Girl · Hemachandra", "lrclib",
                194490, 226, 59, true, -1850, 1.0, 0.85,
                7.397, 1854, 2, 5, 0, "", "VERIFYING"
            ));
            // Upserting the same sessionId updates in place without duplicating.
            store.upsert(new LyricsDiagStore.Entry(
                202L, 2500L, "Oh Baby Girl · Hemachandra", "lrclib",
                194490, 226, 59, true, -1850, 1.0, 0.91,
                7.397, 1854, 2, 5, 1, "26->25 (-800ms)", "SYNCED"
            ));

            LyricsDiagStore reloaded = new LyricsDiagStore(dir);
            List<LyricsDiagStore.Entry> entries = reloaded.loadNewestFirst();
            assertEqual(2, entries.size(), "should retain both songs across reloads");
            assertEqual(202L, entries.get(0).sessionId, "newest song comes first");
            assertEqual(1, entries.get(0).backwardJumps, "upsert updates existing session metrics");
            assertEqual(101L, entries.get(1).sessionId, "previous song diagnostics preserved");

            ByteArrayOutputStream exported = new ByteArrayOutputStream();
            reloaded.export(exported);
            String jsonl = new String(exported.toByteArray(), StandardCharsets.UTF_8);
            assertTrue(jsonl.contains("Beauty and a Beat") && jsonl.contains("Oh Baby Girl"),
                "export must include diagnostics from all played songs");
            System.out.println("LyricsDiagStoreTest: ok");
        } finally {
            for (File f : dir.listFiles() != null ? dir.listFiles() : new File[0]) f.delete();
            dir.delete();
        }
    }

    private static void assertTrue(boolean cond, String msg) {
        if (!cond) throw new AssertionError(msg);
    }

    private static void assertEqual(Object expected, Object actual, String msg) {
        if (expected == null ? actual != null : !expected.equals(actual)) {
            throw new AssertionError(msg + ": expected=" + expected + " actual=" + actual);
        }
    }
}
