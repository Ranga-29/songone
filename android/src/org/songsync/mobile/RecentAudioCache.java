package org.songsync.mobile;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

/**
 * Internal LRU cache of the last 3 synced online tracks for instant re-sync.
 * Stored inside an internal cache directory and never exposed as directly playable.
 */
final class RecentAudioCache {
    static final int MAX_ENTRIES = 3;
    private static final String INDEX_FILE = "index.db";
    private static final String MAGIC = "CACHE1";

    static final class Entry {
        final String id;
        final String key;
        final String title;
        final String artist;
        final boolean clean;
        final String videoUrl;
        final boolean hasIntroShift;
        final int introShiftMs;
        final File file;
        final long updatedAtMs;

        Entry(
            String id,
            String key,
            String title,
            String artist,
            boolean clean,
            String videoUrl,
            boolean hasIntroShift,
            int introShiftMs,
            File file,
            long updatedAtMs
        ) {
            this.id = safe(id);
            this.key = safe(key);
            this.title = safe(title);
            this.artist = safe(artist);
            this.clean = clean;
            this.videoUrl = safe(videoUrl);
            this.hasIntroShift = hasIntroShift;
            this.introShiftMs = introShiftMs;
            this.file = file;
            this.updatedAtMs = updatedAtMs;
        }

        boolean matches(String otherKey, String otherTitle, String otherArtist) {
            String k = safe(otherKey);
            if (!k.isEmpty() && !key.isEmpty()) {
                return k.equals(key);
            }
            String t = safe(otherTitle);
            if (t.isEmpty() || title.isEmpty()) return false;
            return t.equalsIgnoreCase(title) && safe(otherArtist).equalsIgnoreCase(artist);
        }
    }

    private final File dir;
    private final List<Entry> entries = new ArrayList<>();

    RecentAudioCache(File dir) {
        this.dir = dir;
        load();
    }

    synchronized List<Entry> entries() {
        return new ArrayList<>(entries);
    }

    synchronized Entry find(String key, String title, String artist, boolean requireClean) {
        boolean dirty = false;
        Iterator<Entry> it = entries.iterator();
        while (it.hasNext()) {
            Entry e = it.next();
            if (e.file == null || !e.file.isFile() || e.file.length() <= 0L) {
                it.remove();
                dirty = true;
                continue;
            }
            if (!e.matches(key, title, artist)) continue;
            if (requireClean && !e.clean) continue;
            it.remove();
            Entry promoted = new Entry(
                e.id, e.key, e.title, e.artist, e.clean, e.videoUrl,
                e.hasIntroShift, e.introShiftMs, e.file, System.currentTimeMillis());
            entries.add(0, promoted);
            save();
            return promoted;
        }
        if (dirty) save();
        return null;
    }

    synchronized Entry put(
        String key,
        String title,
        String artist,
        boolean clean,
        String videoUrl,
        boolean hasIntroShift,
        int introShiftMs,
        File sourceFile
    ) {
        if (sourceFile == null || !sourceFile.isFile() || sourceFile.length() <= 0L) return null;
        if (safe(title).isEmpty()) return null;
        if (!dir.exists() && !dir.mkdirs()) return null;

        String id = UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        File target = new File(dir, "cache-" + id + ".audio");
        if (!sourceFile.equals(target)) {
            if (!copyFile(sourceFile, target)) return null;
        }

        Iterator<Entry> it = entries.iterator();
        while (it.hasNext()) {
            Entry existing = it.next();
            if (existing.matches(key, title, artist)) {
                it.remove();
                if (existing.file != null && !existing.file.equals(target)) {
                    existing.file.delete();
                }
            }
        }

        Entry stored = new Entry(
            id, key, title, artist, clean, videoUrl,
            hasIntroShift, introShiftMs, target, System.currentTimeMillis());
        entries.add(0, stored);
        while (entries.size() > MAX_ENTRIES) {
            Entry evicted = entries.remove(entries.size() - 1);
            if (evicted.file != null && !evicted.file.equals(target)) {
                boolean inUse = false;
                for (Entry rem : entries) {
                    if (rem.file != null && rem.file.equals(evicted.file)) {
                        inUse = true;
                        break;
                    }
                }
                if (!inUse) evicted.file.delete();
            }
        }
        pruneOrphanedFiles();
        save();
        return stored;
    }

    private void pruneOrphanedFiles() {
        if (dir == null || !dir.isDirectory()) return;
        File[] children = dir.listFiles();
        if (children == null) return;
        for (File child : children) {
            if (child.isFile() && child.getName().startsWith("cache-") && child.getName().endsWith(".audio")) {
                boolean inUse = false;
                for (Entry e : entries) {
                    if (e.file != null && e.file.getName().equals(child.getName())) {
                        inUse = true;
                        break;
                    }
                }
                if (!inUse) {
                    child.delete();
                }
            }
        }
    }

    synchronized boolean ownsFile(File f) {
        if (f == null || dir == null) return false;
        File parent = f.getParentFile();
        return parent != null && parent.equals(dir);
    }

    synchronized void removeSong(String key, String title, String artist) {
        boolean changed = false;
        Iterator<Entry> it = entries.iterator();
        while (it.hasNext()) {
            Entry e = it.next();
            if (e.matches(key, title, artist)) {
                it.remove();
                if (e.file != null) e.file.delete();
                changed = true;
            }
        }
        if (changed) save();
    }

    synchronized void clear() {
        entries.clear();
        File[] children = dir == null ? null : dir.listFiles();
        if (children != null) {
            for (File child : children) {
                if (child.isFile()) child.delete();
            }
        }
    }

    private void load() {
        entries.clear();
        if (dir == null || !dir.isDirectory()) return;
        File index = new File(dir, INDEX_FILE);
        if (!index.isFile()) return;
        String text = readText(index);
        if (text == null) return;
        String[] lines = text.split("\\r?\\n");
        if (lines.length == 0 || !MAGIC.equals(lines[0])) return;
        boolean dirty = false;
        for (int i = 1; i < lines.length; i++) {
            String line = lines[i];
            if (line.isEmpty()) continue;
            String[] cols = line.split("\t", -1);
            if (cols.length < 11 || !"ENTRY".equals(cols[0])) continue;
            File audioFile = new File(dir, unescape(cols[9]));
            if (!audioFile.isFile() || audioFile.length() <= 0L) {
                dirty = true;
                continue;
            }
            boolean duplicate = false;
            for (Entry ex : entries) {
                if (ex.matches(unescape(cols[2]), unescape(cols[3]), unescape(cols[4]))) {
                    duplicate = true;
                    break;
                }
            }
            if (duplicate) {
                dirty = true;
                continue;
            }
            if (entries.size() >= MAX_ENTRIES) {
                boolean inUse = false;
                for (Entry ex : entries) {
                    if (ex.file != null && ex.file.equals(audioFile)) {
                        inUse = true;
                        break;
                    }
                }
                if (!inUse) audioFile.delete();
                dirty = true;
                continue;
            }
            entries.add(new Entry(
                unescape(cols[1]),
                unescape(cols[2]),
                unescape(cols[3]),
                unescape(cols[4]),
                "1".equals(cols[5]),
                unescape(cols[6]),
                "1".equals(cols[7]),
                parseInt(cols[8], 0),
                audioFile,
                parseLong(cols[10], 0L)));
        }
        pruneOrphanedFiles();
        if (dirty) save();
    }

    private void save() {
        if (dir == null || (!dir.exists() && !dir.mkdirs())) return;
        StringBuilder sb = new StringBuilder();
        sb.append(MAGIC).append('\n');
        for (Entry e : entries) {
            sb.append("ENTRY\t")
                .append(escape(e.id)).append('\t')
                .append(escape(e.key)).append('\t')
                .append(escape(e.title)).append('\t')
                .append(escape(e.artist)).append('\t')
                .append(e.clean ? "1" : "0").append('\t')
                .append(escape(e.videoUrl)).append('\t')
                .append(e.hasIntroShift ? "1" : "0").append('\t')
                .append(e.introShiftMs).append('\t')
                .append(escape(e.file != null ? e.file.getName() : "")).append('\t')
                .append(e.updatedAtMs).append('\n');
        }
        File tmp = new File(dir, INDEX_FILE + ".tmp");
        File dst = new File(dir, INDEX_FILE);
        try (FileOutputStream out = new FileOutputStream(tmp)) {
            out.write(sb.toString().getBytes(StandardCharsets.UTF_8));
            out.getFD().sync();
        } catch (IOException ignored) {
            tmp.delete();
            return;
        }
        if (!tmp.renameTo(dst)) {
            dst.delete();
            tmp.renameTo(dst);
        }
    }

    private static boolean copyFile(File src, File dst) {
        try (FileInputStream in = new FileInputStream(src);
             FileOutputStream out = new FileOutputStream(dst)) {
            byte[] buf = new byte[16384];
            int n;
            while ((n = in.read(buf)) != -1) {
                out.write(buf, 0, n);
            }
            out.getFD().sync();
            return dst.isFile() && dst.length() > 0L;
        } catch (IOException ignored) {
            dst.delete();
            return false;
        }
    }

    private static String readText(File file) {
        try (FileInputStream in = new FileInputStream(file)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) != -1) out.write(buf, 0, n);
            return out.toString(StandardCharsets.UTF_8.name());
        } catch (IOException ignored) {
            return null;
        }
    }

    private static String safe(String s) {
        return s == null ? "" : s.trim();
    }

    private static String escape(String s) {
        if (s == null || s.isEmpty()) return "";
        return s.replace("\\", "\\\\")
            .replace("\t", "\\t")
            .replace("\n", "\\n")
            .replace("\r", "");
    }

    private static String unescape(String s) {
        if (s == null || s.isEmpty()) return "";
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\\' && i + 1 < s.length()) {
                char next = s.charAt(++i);
                if (next == 't') sb.append('\t');
                else if (next == 'n') sb.append('\n');
                else sb.append(next);
            } else {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    private static int parseInt(String s, int fallback) {
        try {
            return Integer.parseInt(s);
        } catch (NumberFormatException ignored) {
            return fallback;
        }
    }

    private static long parseLong(String s, long fallback) {
        try {
            return Long.parseLong(s);
        } catch (NumberFormatException ignored) {
            return fallback;
        }
    }
}
