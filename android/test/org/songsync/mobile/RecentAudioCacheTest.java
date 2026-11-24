package org.songsync.mobile;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

public final class RecentAudioCacheTest {
    public static void main(String[] args) throws Exception {
        File tmpRoot = Files.createTempDirectory("recent-cache-test").toFile();
        try {
            File cacheDir = new File(tmpRoot, "cache");
            RecentAudioCache cache = new RecentAudioCache(cacheDir);

            File s1 = writeSample(tmpRoot, "s1.audio", "audio-one");
            File s2 = writeSample(tmpRoot, "s2.audio", "audio-two");
            File s3 = writeSample(tmpRoot, "s3.audio", "audio-three");
            File s4 = writeSample(tmpRoot, "s4.audio", "audio-four");

            RecentAudioCache.Entry e1 = cache.put("k1", "Song One", "Artist A", false, "https://youtu.be/1", false, 0, s1);
            RecentAudioCache.Entry e2 = cache.put("k2", "Song Two", "Artist B", true, "https://youtu.be/2", true, 2400, s2);
            RecentAudioCache.Entry e3 = cache.put("k3", "Song Three", "Artist C", false, "https://youtu.be/3", false, 0, s3);
            check(e1 != null && e2 != null && e3 != null, "First 3 entries stored");
            check(cache.entries().size() == 3, "Cache holds 3 entries");

            // Finding k1 promotes it to MRU so k2 is oldest, then putting k4 evicts k2.
            RecentAudioCache.Entry hit1 = cache.find("k1", "Song One", "Artist A", false);
            check(hit1 != null && hit1.file.isFile(), "k1 found and promoted");
            RecentAudioCache.Entry e4 = cache.put("k4", "Song Four", "Artist D", true, "https://youtu.be/4", false, 0, s4);
            check(e4 != null && cache.entries().size() == 3, "Cache capped at 3 entries");
            check(!e2.file.exists(), "LRU entry e2 file evicted from disk");
            check(e1.file.isFile() && e3.file.isFile() && e4.file.isFile(), "Active 3 files remain on disk");

            // requireClean skips non-clean entries and returns clean entries.
            check(cache.find("k1", "Song One", "Artist A", true) == null, "Non-clean k1 skipped when clean required");
            RecentAudioCache.Entry cleanHit = cache.find("k4", "Song Four", "Artist D", true);
            check(cleanHit != null && cleanHit.clean, "Clean k4 returned when clean required");

            // Reloading from disk restores persisted entries.
            RecentAudioCache reloaded = new RecentAudioCache(cacheDir);
            check(reloaded.entries().size() == 3, "Reloaded cache preserves 3 entries");
            check(reloaded.find("k3", "Song Three", "Artist C", false) != null, "Reloaded cache finds k3");

            // Clear deletes all cached files.
            reloaded.clear();
            check(reloaded.entries().isEmpty(), "Clear empties entries");
            check(!e1.file.exists() && !e3.file.exists() && !e4.file.exists(), "Clear deletes all audio files");
            System.out.println("RecentAudioCacheTest passed (LRU 3-song cap, promotion, clean filter, clear).");
        } finally {
            deleteDir(tmpRoot);
        }
    }

    private static File writeSample(File dir, String name, String content) throws IOException {
        File f = new File(dir, name);
        try (FileOutputStream out = new FileOutputStream(f)) {
            out.write(content.getBytes(StandardCharsets.UTF_8));
        }
        return f;
    }

    private static void deleteDir(File dir) {
        File[] children = dir.listFiles();
        if (children != null) {
            for (File c : children) {
                if (c.isDirectory()) deleteDir(c);
                else c.delete();
            }
        }
        dir.delete();
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
