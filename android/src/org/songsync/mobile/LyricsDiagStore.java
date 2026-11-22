package org.songsync.mobile;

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
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Persistent per-song lyric diagnostics log (metadata only) under filesDir/lyrics-diag.jsonl,
 * preserving alignment, duration, version, and jump metrics across all played songs.
 */
final class LyricsDiagStore {
    private static final int MAX_ENTRIES = 100;
    private final File diagFile;

    static final class Entry {
        final long sessionId;
        final long timestampMs;
        final String track;
        final String source;
        final int audioDurMs;
        final int lrcDurSec;
        final int syncedCount;
        final boolean acousticallyAligned;
        final int alignedShiftMs;
        final double alignedTempoScale;
        final double alignedConfidence;
        final double shazamOffsetSec;
        final int preVerifiedIntroShiftMs;
        final int altIndex;
        final int altCount;
        final int backwardJumps;
        final String lastBackwardDesc;
        final String syncState;

        Entry(
            long sessionId,
            long timestampMs,
            String track,
            String source,
            int audioDurMs,
            int lrcDurSec,
            int syncedCount,
            boolean acousticallyAligned,
            int alignedShiftMs,
            double alignedTempoScale,
            double alignedConfidence,
            double shazamOffsetSec,
            int preVerifiedIntroShiftMs,
            int altIndex,
            int altCount,
            int backwardJumps,
            String lastBackwardDesc,
            String syncState
        ) {
            this.sessionId = sessionId;
            this.timestampMs = timestampMs;
            this.track = track == null ? "" : track;
            this.source = source == null ? "" : source;
            this.audioDurMs = Math.max(0, audioDurMs);
            this.lrcDurSec = Math.max(0, lrcDurSec);
            this.syncedCount = Math.max(0, syncedCount);
            this.acousticallyAligned = acousticallyAligned;
            this.alignedShiftMs = alignedShiftMs;
            this.alignedTempoScale = alignedTempoScale > 0.0 ? alignedTempoScale : 1.0;
            this.alignedConfidence = alignedConfidence;
            this.shazamOffsetSec = shazamOffsetSec;
            this.preVerifiedIntroShiftMs = preVerifiedIntroShiftMs;
            this.altIndex = Math.max(0, altIndex);
            this.altCount = Math.max(0, altCount);
            this.backwardJumps = Math.max(0, backwardJumps);
            this.lastBackwardDesc = lastBackwardDesc == null ? "" : lastBackwardDesc;
            this.syncState = syncState == null ? "" : syncState;
        }

        String toJsonLine() {
            StringBuilder sb = new StringBuilder(256);
            sb.append("{\"event\":\"lyrics_diag_summary\"");
            sb.append(",\"session_id\":").append(sessionId);
            sb.append(",\"timestamp_ms\":").append(timestampMs);
            sb.append(",\"track\":\"").append(escapeJson(track)).append('"');
            sb.append(",\"source\":\"").append(escapeJson(source)).append('"');
            sb.append(",\"audio_duration_ms\":").append(audioDurMs);
            sb.append(",\"lrc_duration_sec\":").append(lrcDurSec);
            sb.append(",\"synced_count\":").append(syncedCount);
            sb.append(",\"acoustically_aligned\":").append(acousticallyAligned);
            sb.append(",\"aligned_shift_ms\":").append(alignedShiftMs);
            sb.append(String.format(Locale.ROOT, ",\"aligned_tempo_scale\":%.4f", alignedTempoScale));
            sb.append(String.format(Locale.ROOT, ",\"aligned_confidence\":%.3f", alignedConfidence));
            if (Double.isFinite(shazamOffsetSec)) {
                sb.append(String.format(Locale.ROOT, ",\"shazam_offset_sec\":%.3f", shazamOffsetSec));
            }
            sb.append(",\"pre_verified_intro_shift_ms\":").append(preVerifiedIntroShiftMs);
            sb.append(",\"alt_index\":").append(altIndex);
            sb.append(",\"alt_count\":").append(altCount);
            sb.append(",\"backward_jumps\":").append(backwardJumps);
            if (!lastBackwardDesc.isEmpty()) {
                sb.append(",\"last_backward_desc\":\"").append(escapeJson(lastBackwardDesc)).append('"');
            }
            if (!syncState.isEmpty()) {
                sb.append(",\"sync_state\":\"").append(escapeJson(syncState)).append('"');
            }
            sb.append('}');
            return sb.toString();
        }

        static Entry fromJsonLine(String line) {
            Map<String, String> fields = parseFlatJsonObject(line);
            if (fields == null || fields.isEmpty()) return null;
            return new Entry(
                parseLong(fields.get("session_id"), 0L),
                parseLong(fields.get("timestamp_ms"), 0L),
                fields.containsKey("track") ? fields.get("track") : "",
                fields.containsKey("source") ? fields.get("source") : "",
                parseInt(fields.get("audio_duration_ms"), 0),
                parseInt(fields.get("lrc_duration_sec"), 0),
                parseInt(fields.get("synced_count"), 0),
                Boolean.parseBoolean(fields.get("acoustically_aligned")),
                parseInt(fields.get("aligned_shift_ms"), 0),
                parseDouble(fields.get("aligned_tempo_scale"), 1.0),
                parseDouble(fields.get("aligned_confidence"), 0.0),
                fields.containsKey("shazam_offset_sec") ? parseDouble(fields.get("shazam_offset_sec"), Double.NaN) : Double.NaN,
                parseInt(fields.get("pre_verified_intro_shift_ms"), 0),
                parseInt(fields.get("alt_index"), 0),
                parseInt(fields.get("alt_count"), 0),
                parseInt(fields.get("backward_jumps"), 0),
                fields.containsKey("last_backward_desc") ? fields.get("last_backward_desc") : "",
                fields.containsKey("sync_state") ? fields.get("sync_state") : ""
            );
        }

        String formatSummary() {
            String title = track.isEmpty() ? "(unknown track)" : track;
            String align = acousticallyAligned
                ? String.format(Locale.ROOT, "%+dms@%.3fx(c=%.2f)", alignedShiftMs, alignedTempoScale, alignedConfidence)
                : "none";
            String aud = fmtSec(audioDurMs);
            String lrc = lrcDurSec > 0 ? fmtSec(lrcDurSec * 1000) : "--";
            String shz = Double.isFinite(shazamOffsetSec)
                ? String.format(Locale.ROOT, "%.2fs", shazamOffsetSec) : "-";
            return String.format(Locale.ROOT,
                "• %s\n  %s(%dL) ver=%d/%d dur=%s/%s align=%s shz=%s pre=%+dms bwd=%d%s",
                title,
                source.isEmpty() ? "none" : source,
                syncedCount,
                altIndex + 1,
                Math.max(1, altCount),
                aud,
                lrc,
                align,
                shz,
                preVerifiedIntroShiftMs,
                backwardJumps,
                lastBackwardDesc.isEmpty() ? "" : ("[" + lastBackwardDesc + "]"));
        }

        private static String fmtSec(int ms) {
            if (ms <= 0) return "--";
            int s = Math.round(ms / 1000.0f);
            return String.format(Locale.ROOT, "%d:%02d", s / 60, s % 60);
        }
    }

    LyricsDiagStore(File filesDir) {
        this.diagFile = new File(filesDir, "lyrics-diag.jsonl");
    }

    synchronized List<Entry> upsert(Entry entry) {
        List<Entry> all = loadRaw();
        if (entry != null) {
            int matchIdx = -1;
            if (entry.sessionId > 0L) {
                for (int i = all.size() - 1; i >= 0; i--) {
                    if (all.get(i).sessionId == entry.sessionId) {
                        matchIdx = i;
                        break;
                    }
                }
            }
            if (matchIdx >= 0) {
                all.set(matchIdx, entry);
            } else {
                all.add(entry);
            }
            if (all.size() > MAX_ENTRIES) {
                all = new ArrayList<>(all.subList(all.size() - MAX_ENTRIES, all.size()));
            }
            rewrite(all);
        }
        List<Entry> newestFirst = new ArrayList<>(all);
        Collections.reverse(newestFirst);
        return newestFirst;
    }

    synchronized List<Entry> loadNewestFirst() {
        List<Entry> out = loadRaw();
        Collections.reverse(out);
        return out;
    }

    synchronized void export(OutputStream output) throws IOException {
        if (!diagFile.isFile()) return;
        try (FileInputStream in = new FileInputStream(diagFile)) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) != -1) {
                output.write(buf, 0, n);
            }
        }
    }

    synchronized void clear() {
        diagFile.delete();
    }

    private List<Entry> loadRaw() {
        if (!diagFile.isFile()) return new ArrayList<>();
        List<Entry> out = new ArrayList<>();
        try (BufferedReader reader = new BufferedReader(
            new InputStreamReader(new FileInputStream(diagFile), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                String trimmed = line.trim();
                if (trimmed.isEmpty()) continue;
                Entry parsed = Entry.fromJsonLine(trimmed);
                if (parsed != null) out.add(parsed);
            }
        } catch (IOException ignored) {
        }
        return out;
    }

    private void rewrite(List<Entry> entries) {
        File parent = diagFile.getParentFile();
        if (parent != null && !parent.exists()) parent.mkdirs();
        File tmp = new File(diagFile.getParentFile(), diagFile.getName() + ".tmp");
        try (FileOutputStream fos = new FileOutputStream(tmp, false)) {
            for (Entry e : entries) {
                fos.write((e.toJsonLine() + "\n").getBytes(StandardCharsets.UTF_8));
            }
        } catch (IOException ignored) {
            tmp.delete();
            return;
        }
        if (!tmp.renameTo(diagFile)) {
            try (FileOutputStream fos = new FileOutputStream(diagFile, false)) {
                for (Entry e : entries) {
                    fos.write((e.toJsonLine() + "\n").getBytes(StandardCharsets.UTF_8));
                }
            } catch (IOException ignored) {
            }
            tmp.delete();
        }
    }

    private static String escapeJson(String s) {
        if (s == null || s.isEmpty()) return "";
        StringBuilder out = new StringBuilder(s.length() + 8);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"': out.append("\\\""); break;
                case '\\': out.append("\\\\"); break;
                case '\b': out.append("\\b"); break;
                case '\f': out.append("\\f"); break;
                case '\n': out.append("\\n"); break;
                case '\r': out.append("\\r"); break;
                case '\t': out.append("\\t"); break;
                default:
                    if (c < 0x20) {
                        out.append(String.format(Locale.ROOT, "\\u%04x", (int) c));
                    } else {
                        out.append(c);
                    }
                    break;
            }
        }
        return out.toString();
    }

    private static Map<String, String> parseFlatJsonObject(String raw) {
        if (raw == null || raw.length() < 2 || raw.charAt(0) != '{' || raw.charAt(raw.length() - 1) != '}') {
            return null;
        }
        Map<String, String> map = new HashMap<>();
        int n = raw.length() - 1;
        int i = 1;
        while (i < n) {
            while (i < n && (raw.charAt(i) <= ' ' || raw.charAt(i) == ',')) i++;
            if (i >= n || raw.charAt(i) != '"') return null;
            int[] next = new int[1];
            String key = readJsonString(raw, i, n, next);
            if (key == null) return null;
            i = next[0];
            while (i < n && raw.charAt(i) <= ' ') i++;
            if (i >= n || raw.charAt(i) != ':') return null;
            i++;
            while (i < n && raw.charAt(i) <= ' ') i++;
            if (i >= n) return null;
            String val;
            if (raw.charAt(i) == '"') {
                val = readJsonString(raw, i, n, next);
                if (val == null) return null;
                i = next[0];
            } else {
                int start = i;
                while (i < n && raw.charAt(i) != ',' && raw.charAt(i) > ' ') i++;
                val = raw.substring(start, i);
                if ("null".equals(val)) val = "";
            }
            map.put(key, val);
        }
        return map;
    }

    private static String readJsonString(String s, int quoteStart, int limit, int[] outNext) {
        StringBuilder sb = new StringBuilder();
        int i = quoteStart + 1;
        while (i < limit) {
            char c = s.charAt(i++);
            if (c == '"') {
                outNext[0] = i;
                return sb.toString();
            }
            if (c == '\\' && i < limit) {
                char esc = s.charAt(i++);
                switch (esc) {
                    case '"': sb.append('"'); break;
                    case '\\': sb.append('\\'); break;
                    case '/': sb.append('/'); break;
                    case 'b': sb.append('\b'); break;
                    case 'f': sb.append('\f'); break;
                    case 'n': sb.append('\n'); break;
                    case 'r': sb.append('\r'); break;
                    case 't': sb.append('\t'); break;
                    case 'u':
                        if (i + 4 <= limit) {
                            try {
                                sb.append((char) Integer.parseInt(s.substring(i, i + 4), 16));
                                i += 4;
                            } catch (NumberFormatException ignored) {
                                return null;
                            }
                        } else {
                            return null;
                        }
                        break;
                    default: sb.append(esc); break;
                }
            } else {
                sb.append(c);
            }
        }
        return null;
    }

    private static int parseInt(String s, int fallback) {
        if (s == null || s.isEmpty()) return fallback;
        try {
            return Integer.parseInt(s);
        } catch (NumberFormatException ignored) {
            return fallback;
        }
    }

    private static long parseLong(String s, long fallback) {
        if (s == null || s.isEmpty()) return fallback;
        try {
            return Long.parseLong(s);
        } catch (NumberFormatException ignored) {
            return fallback;
        }
    }

    private static double parseDouble(String s, double fallback) {
        if (s == null || s.isEmpty()) return fallback;
        try {
            return Double.parseDouble(s);
        } catch (NumberFormatException ignored) {
            return fallback;
        }
    }
}
