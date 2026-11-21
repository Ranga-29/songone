package org.songsync.mobile;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Persistent JSONL history log (metadata only, no raw audio) under filesDir/history.jsonl.
 */
final class HistoryStore {
    private static final int MAX_LINES = 600;
    private final File historyFile;

    HistoryStore(File filesDir) {
        this.historyFile = new File(filesDir, "history.jsonl");
    }

    synchronized void append(HistoryEntry entry) {
        if (entry == null) return;
        File parent = historyFile.getParentFile();
        if (parent != null && !parent.exists()) parent.mkdirs();
        JSONObject obj = new JSONObject();
        try {
            obj.put("timestamp_ms", entry.timestampMs);
            obj.put("type", entry.type.wireName);
            obj.put("recording_key", entry.recordingKey);
            obj.put("title", entry.title);
            obj.put("artist", entry.artist);
            obj.put("album", entry.album);
            obj.put("released", entry.released);
            obj.put("source", entry.source);
            obj.put("outcome", entry.outcome);
            if (Double.isFinite(entry.confidence)) {
                obj.put("confidence", Math.round(entry.confidence * 1000.0) / 1000.0);
            }
            byte[] line = (obj.toString() + "\n").getBytes(StandardCharsets.UTF_8);
            try (FileOutputStream fos = new FileOutputStream(historyFile, true)) {
                fos.write(line);
            }
        } catch (IOException | JSONException ignored) {
        }
    }

    synchronized List<HistoryEntry> load() {
        if (!historyFile.isFile()) return Collections.emptyList();
        List<HistoryEntry> out = new ArrayList<>();
        try (BufferedReader reader = new BufferedReader(
            new InputStreamReader(new FileInputStream(historyFile), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                String trimmed = line.trim();
                if (trimmed.isEmpty()) continue;
                try {
                    JSONObject obj = new JSONObject(trimmed);
                    out.add(new HistoryEntry(
                        obj.optLong("timestamp_ms", 0L),
                        HistoryEntry.EventType.fromWire(obj.optString("type", "recognized")),
                        obj.optString("recording_key", ""),
                        obj.optString("title", ""),
                        obj.optString("artist", ""),
                        obj.optString("album", ""),
                        obj.optString("released", ""),
                        obj.optString("source", ""),
                        obj.optString("outcome", ""),
                        obj.has("confidence") ? obj.optDouble("confidence", Double.NaN) : Double.NaN
                    ));
                } catch (JSONException ignored) {
                    // Skip partial/corrupted trailing line safely.
                }
            }
        } catch (IOException ignored) {
        }
        if (out.size() > MAX_LINES) {
            out = new ArrayList<>(out.subList(out.size() - MAX_LINES, out.size()));
            rewrite(out);
        }
        return out;
    }

    synchronized void clear() {
        if (historyFile.exists()) historyFile.delete();
    }

    synchronized boolean hasEntries() {
        return historyFile.isFile() && historyFile.length() > 0L;
    }

    synchronized void export(OutputStream output) throws IOException {
        if (output == null || !historyFile.isFile()) return;
        try (FileInputStream in = new FileInputStream(historyFile)) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) != -1) {
                output.write(buf, 0, n);
            }
        }
    }

    private void rewrite(List<HistoryEntry> entries) {
        File tmp = new File(historyFile.getParentFile(), "history.jsonl.tmp");
        try (FileOutputStream fos = new FileOutputStream(tmp)) {
            for (HistoryEntry entry : entries) {
                JSONObject obj = new JSONObject();
                obj.put("timestamp_ms", entry.timestampMs);
                obj.put("type", entry.type.wireName);
                obj.put("recording_key", entry.recordingKey);
                obj.put("title", entry.title);
                obj.put("artist", entry.artist);
                obj.put("album", entry.album);
                obj.put("released", entry.released);
                obj.put("source", entry.source);
                obj.put("outcome", entry.outcome);
                if (Double.isFinite(entry.confidence)) {
                    obj.put("confidence", Math.round(entry.confidence * 1000.0) / 1000.0);
                }
                fos.write((obj.toString() + "\n").getBytes(StandardCharsets.UTF_8));
            }
        } catch (IOException | JSONException ignored) {
            tmp.delete();
            return;
        }
        if (historyFile.exists()) historyFile.delete();
        if (!tmp.renameTo(historyFile)) tmp.delete();
    }
}
