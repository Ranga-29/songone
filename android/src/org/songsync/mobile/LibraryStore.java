package org.songsync.mobile;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Set;

/**
 * Persistent on-device audio library (capped at 25 downloaded tracks) under filesDir/library/.
 */
final class LibraryStore {
    private final File dir;
    private final File indexFile;

    LibraryStore(File filesDir) {
        this.dir = new File(filesDir, "library");
        this.indexFile = new File(this.dir, "library.json");
    }

    File audioFile(QueueModel.TrackEntry entry) {
        if (entry == null || entry.fileName.isEmpty()) return null;
        String safeName = new File(entry.fileName).getName();
        if (safeName.isEmpty() || ".".equals(safeName) || "..".equals(safeName)) return null;
        return new File(dir, safeName);
    }

    synchronized List<QueueModel.TrackEntry> load() {
        List<QueueModel.TrackEntry> out = new ArrayList<>();
        if (!indexFile.isFile()) return out;
        try {
            String raw = readUtf8(indexFile);
            if (raw.trim().isEmpty()) return out;
            JSONArray arr = new JSONArray(raw);
            boolean droppedMissing = false;
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o == null) continue;
                QueueModel.TrackEntry entry = new QueueModel.TrackEntry(
                    o.optString("key"),
                    o.optString("title"),
                    o.optString("artist"),
                    o.optString("album"),
                    o.optString("released"),
                    o.optString("fileName"),
                    o.optString("artworkUri"),
                    o.optString("videoUrl"),
                    o.optInt("durationMs", 0),
                    o.optLong("savedAtMs", 0L),
                    o.optInt("introShiftMs", 0)
                );
                File f = audioFile(entry);
                if (f != null && f.isFile() && f.length() > 0L) {
                    out.add(entry);
                } else {
                    droppedMissing = true;
                }
            }
            if (droppedMissing) saveList(out);
        } catch (IOException | JSONException ignored) {
        }
        return out;
    }

    synchronized List<QueueModel.TrackEntry> saveRecording(
        OnlineService.Track track, File sourceAudio, int durationMs
    ) {
        return saveRecording(track, sourceAudio, durationMs, 0);
    }

    synchronized List<QueueModel.TrackEntry> saveRecording(
        OnlineService.Track track, File sourceAudio, int durationMs, int introShiftMs
    ) {
        List<QueueModel.TrackEntry> list = load();
        if (track == null || track.title.isEmpty() || sourceAudio == null
            || !sourceAudio.isFile() || sourceAudio.length() <= 0L) {
            return list;
        }
        if (!dir.exists() && !dir.mkdirs()) return list;
        String rawKey = (track.key != null && !track.key.isEmpty())
            ? track.key : (track.title + "_" + track.artist);
        String fileName = QueueModel.sanitizeKey(rawKey) + ".audio";
        File dest = new File(dir, fileName);
        if (!dest.getAbsolutePath().equals(sourceAudio.getAbsolutePath())) {
            File tmp = new File(dir, fileName + ".tmp");
            try {
                copyFile(sourceAudio, tmp);
                if (dest.exists()) dest.delete();
                if (!tmp.renameTo(dest)) {
                    tmp.delete();
                    return list;
                }
            } catch (IOException ignored) {
                tmp.delete();
                return list;
            }
        }
        QueueModel.TrackEntry entry = new QueueModel.TrackEntry(
            track.key,
            track.title,
            track.artist,
            track.album,
            track.releasedYear(),
            fileName,
            track.artwork != null ? track.artwork.toString() : "",
            track.video != null ? track.video : "",
            durationMs,
            System.currentTimeMillis(),
            introShiftMs
        );
        List<QueueModel.TrackEntry> evicted = QueueModel.upsertAndEvict(list, entry);
        Set<String> keepFiles = new HashSet<>();
        for (QueueModel.TrackEntry keep : list) keepFiles.add(keep.fileName);
        for (QueueModel.TrackEntry drop : evicted) {
            if (!keepFiles.contains(drop.fileName)) {
                File f = audioFile(drop);
                if (f != null && f.exists()) f.delete();
            }
        }
        saveList(list);
        return list;
    }

    synchronized QueueModel.TrackEntry findEntry(OnlineService.Track track) {
        if (track == null) return null;
        List<QueueModel.TrackEntry> list = load();
        for (QueueModel.TrackEntry e : list) {
            if (track.key != null && !track.key.isEmpty() && track.key.equals(e.key)) {
                return e;
            }
            if (!track.title.isEmpty() && track.title.equalsIgnoreCase(e.title)) {
                if (track.artist.isEmpty() || e.artist.isEmpty()
                    || track.artist.equalsIgnoreCase(e.artist)
                    || track.artist.contains(e.artist) || e.artist.contains(track.artist)) {
                    return e;
                }
            }
        }
        return null;
    }

    synchronized File findAudioFile(OnlineService.Track track) {
        QueueModel.TrackEntry e = findEntry(track);
        if (e == null) return null;
        File f = audioFile(e);
        return (f != null && f.isFile() && f.length() > 0L) ? f : null;
    }

    synchronized boolean updateIntroShift(String keyOrTitle, int introShiftMs) {
        if (keyOrTitle == null || keyOrTitle.isEmpty() || introShiftMs == 0) return false;
        List<QueueModel.TrackEntry> list = load();
        boolean changed = false;
        for (int i = 0; i < list.size(); i++) {
            QueueModel.TrackEntry e = list.get(i);
            boolean match = keyOrTitle.equals(e.key) || keyOrTitle.equalsIgnoreCase(e.title);
            if (match && e.introShiftMs != introShiftMs) {
                list.set(i, e.withIntroShift(introShiftMs));
                changed = true;
            }
        }
        if (changed) {
            saveList(list);
        }
        return changed;
    }

    synchronized boolean updateDuration(String keyOrTitle, int durationMs) {
        if (keyOrTitle == null || keyOrTitle.isEmpty() || durationMs <= 0) return false;
        List<QueueModel.TrackEntry> list = load();
        boolean changed = false;
        for (int i = 0; i < list.size(); i++) {
            QueueModel.TrackEntry e = list.get(i);
            boolean match = keyOrTitle.equals(e.key) || keyOrTitle.equalsIgnoreCase(e.title);
            if (match && e.durationMs <= 0) {
                list.set(i, new QueueModel.TrackEntry(
                    e.key, e.title, e.artist, e.album, e.released,
                    e.fileName, e.artworkUri, e.videoUrl, durationMs, e.savedAtMs, e.introShiftMs));
                changed = true;
            }
        }
        if (changed) {
            saveList(list);
        }
        return changed;
    }

    synchronized List<QueueModel.TrackEntry> remove(QueueModel.TrackEntry entry) {
        List<QueueModel.TrackEntry> list = load();
        if (entry == null) return list;
        String id = entry.stableId();
        Iterator<QueueModel.TrackEntry> it = list.iterator();
        while (it.hasNext()) {
            if (it.next().stableId().equals(id)) it.remove();
        }
        File f = audioFile(entry);
        if (f != null && f.exists()) f.delete();
        saveList(list);
        return list;
    }

    private void saveList(List<QueueModel.TrackEntry> entries) {
        if (!dir.exists() && !dir.mkdirs()) return;
        JSONArray arr = new JSONArray();
        for (QueueModel.TrackEntry e : entries) {
            JSONObject o = new JSONObject();
            try {
                o.put("key", e.key);
                o.put("title", e.title);
                o.put("artist", e.artist);
                o.put("album", e.album);
                o.put("released", e.released);
                o.put("fileName", e.fileName);
                o.put("artworkUri", e.artworkUri);
                o.put("videoUrl", e.videoUrl);
                o.put("durationMs", e.durationMs);
                o.put("savedAtMs", e.savedAtMs);
                o.put("introShiftMs", e.introShiftMs);
                arr.put(o);
            } catch (JSONException ignored) {
            }
        }
        File tmp = new File(dir, "library.json.tmp");
        try (FileOutputStream fos = new FileOutputStream(tmp)) {
            fos.write(arr.toString().getBytes(StandardCharsets.UTF_8));
        } catch (IOException ignored) {
            tmp.delete();
            return;
        }
        if (indexFile.exists()) indexFile.delete();
        if (!tmp.renameTo(indexFile)) tmp.delete();
    }

    private static void copyFile(File src, File dst) throws IOException {
        try (FileInputStream in = new FileInputStream(src);
             FileOutputStream out = new FileOutputStream(dst)) {
            byte[] buf = new byte[16384];
            int n;
            while ((n = in.read(buf)) != -1) {
                out.write(buf, 0, n);
            }
        }
    }

    private static String readUtf8(File f) throws IOException {
        try (FileInputStream in = new FileInputStream(f);
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) != -1) {
                out.write(buf, 0, n);
            }
            return out.toString("UTF-8");
        }
    }
}
