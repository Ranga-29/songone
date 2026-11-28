package org.songsync.mobile;

import java.io.BufferedInputStream;
import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/**
 * Persistent storage for user-uploaded local audio files and custom playlists under filesDir/uploads/.
 * Online-recognized songs are never persisted here; only user-uploaded files and playlists are stored.
 */
final class UploadLibrary {
    static final class UploadedSong {
        final String id;
        final String title;
        final String artist;
        final String album;
        final String fileName;
        final long sizeBytes;
        final int durationMs;
        final long addedAtMs;

        UploadedSong(
            String id,
            String title,
            String artist,
            String album,
            String fileName,
            long sizeBytes,
            int durationMs,
            long addedAtMs
        ) {
            this.id = id == null ? "" : id.trim();
            this.title = title == null ? "" : title.trim();
            this.artist = artist == null ? "" : artist.trim();
            this.album = album == null ? "" : album.trim();
            this.fileName = fileName == null ? "" : fileName.trim();
            this.sizeBytes = Math.max(0L, sizeBytes);
            this.durationMs = Math.max(0, durationMs);
            this.addedAtMs = addedAtMs;
        }

        String displayTitle() {
            if (!title.isEmpty()) return artist.isEmpty() ? title : title + " · " + artist;
            return fileName.isEmpty() ? "Uploaded audio" : fileName;
        }
    }

    static final class Playlist {
        final String id;
        final String name;
        final long createdAtMs;
        final List<String> songIds;

        Playlist(String id, String name, long createdAtMs, List<String> songIds) {
            this.id = id == null ? "" : id.trim();
            this.name = name == null ? "" : name.trim();
            this.createdAtMs = createdAtMs;
            this.songIds = songIds == null
                ? Collections.emptyList()
                : Collections.unmodifiableList(new ArrayList<>(songIds));
        }

        Playlist withName(String newName) {
            return new Playlist(id, newName, createdAtMs, songIds);
        }

        Playlist withSongs(List<String> nextSongIds) {
            return new Playlist(id, name, createdAtMs, nextSongIds);
        }
    }

    static final class Data {
        final List<UploadedSong> songs;
        final List<Playlist> playlists;

        Data(List<UploadedSong> songs, List<Playlist> playlists) {
            this.songs = Collections.unmodifiableList(new ArrayList<>(songs));
            this.playlists = Collections.unmodifiableList(new ArrayList<>(playlists));
        }

        Map<String, UploadedSong> songMap() {
            Map<String, UploadedSong> out = new LinkedHashMap<>();
            for (UploadedSong s : songs) {
                out.put(s.id, s);
            }
            return out;
        }
    }

    private final File dir;
    private final File indexFile;

    UploadLibrary(File filesDir) {
        this.dir = new File(filesDir, "uploads");
        this.indexFile = new File(this.dir, "uploads.db");
    }

    File audioFile(UploadedSong song) {
        if (song == null || song.fileName.isEmpty()) return null;
        String safe = new File(song.fileName).getName();
        if (safe.isEmpty() || ".".equals(safe) || "..".equals(safe)) return null;
        return new File(dir, safe);
    }

    synchronized Data load() {
        List<UploadedSong> songs = new ArrayList<>();
        List<Playlist> playlists = new ArrayList<>();
        if (!indexFile.isFile()) return new Data(songs, playlists);
        boolean dirty = false;
        try (BufferedReader reader = new BufferedReader(
            new InputStreamReader(new FileInputStream(indexFile), StandardCharsets.UTF_8))) {
            Map<String, UploadedSong> validIds = new LinkedHashMap<>();
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.isEmpty()) continue;
                String[] parts = line.split("\t", -1);
                if (parts.length == 0) continue;
                if ("S".equals(parts[0]) && parts.length >= 9) {
                    UploadedSong s = new UploadedSong(
                        unescape(parts[1]),
                        unescape(parts[2]),
                        unescape(parts[3]),
                        unescape(parts[4]),
                        unescape(parts[5]),
                        parseLong(parts[6], 0L),
                        (int) parseLong(parts[7], 0L),
                        parseLong(parts[8], 0L));
                    File f = audioFile(s);
                    if (!s.id.isEmpty() && f != null && f.isFile() && f.length() > 0L) {
                        songs.add(s);
                        validIds.put(s.id, s);
                    } else {
                        dirty = true;
                    }
                } else if ("P".equals(parts[0]) && parts.length >= 4) {
                    String pid = unescape(parts[1]).trim();
                    String pname = unescape(parts[2]).trim();
                    long created = parseLong(parts[3], 0L);
                    if (pid.isEmpty() || pname.isEmpty()) {
                        dirty = true;
                        continue;
                    }
                    List<String> ids = new ArrayList<>();
                    if (parts.length >= 5 && !parts[4].isEmpty()) {
                        for (String rawSid : parts[4].split(",")) {
                            String sid = unescape(rawSid).trim();
                            if (validIds.containsKey(sid) && !ids.contains(sid)) {
                                ids.add(sid);
                            } else if (!sid.isEmpty()) {
                                dirty = true;
                            }
                        }
                    }
                    playlists.add(new Playlist(pid, pname, created, ids));
                }
            }
        } catch (IOException ignored) {
            return new Data(songs, playlists);
        }
        if (dirty) saveData(songs, playlists);
        return new Data(songs, playlists);
    }

    synchronized UploadedSong addUpload(
        File stagedFile, String displayName, String title, String artist, String album, int durationMs
    ) {
        Data data = load();
        if (stagedFile == null || !stagedFile.isFile() || stagedFile.length() <= 0L) return null;
        if (!dir.exists() && !dir.mkdirs()) return null;
        String cleanTitle = (title == null || title.trim().isEmpty())
            ? stripExtension(displayName) : title.trim();
        if (cleanTitle.isEmpty()) cleanTitle = "Uploaded audio";
        long size = stagedFile.length();
        for (UploadedSong existing : data.songs) {
            if (existing.sizeBytes == size && existing.title.equalsIgnoreCase(cleanTitle)) {
                File f = audioFile(existing);
                if (f != null && f.isFile() && f.length() == size && sameAudio(stagedFile, f)) {
                    return existing;
                }
            }
        }
        String id = "up_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        String fileName = id + ".audio";
        File dest = new File(dir, fileName);
        if (!stagedFile.getAbsolutePath().equals(dest.getAbsolutePath())) {
            try {
                copyFile(stagedFile, dest);
            } catch (IOException error) {
                if (dest.exists()) dest.delete();
                return null;
            }
        }
        UploadedSong created = new UploadedSong(
            id, cleanTitle, artist, album, fileName, size, durationMs, System.currentTimeMillis());
        List<UploadedSong> nextSongs = new ArrayList<>(data.songs);
        nextSongs.add(0, created);
        if (saveData(nextSongs, data.playlists)) return created;
        dest.delete();
        return null;
    }

    synchronized Data removeUpload(String songId) {
        Data data = load();
        if (songId == null || songId.trim().isEmpty()) return data;
        List<UploadedSong> nextSongs = new ArrayList<>();
        File removed = null;
        for (UploadedSong s : data.songs) {
            if (s.id.equals(songId)) {
                removed = audioFile(s);
            } else {
                nextSongs.add(s);
            }
        }
        List<Playlist> nextPlaylists = new ArrayList<>();
        for (Playlist p : data.playlists) {
            List<String> kept = new ArrayList<>();
            for (String sid : p.songIds) {
                if (!sid.equals(songId)) kept.add(sid);
            }
            nextPlaylists.add(p.withSongs(kept));
        }
        if (!saveData(nextSongs, nextPlaylists)) return data;
        if (removed != null) removed.delete();
        return new Data(nextSongs, nextPlaylists);
    }

    synchronized Playlist createPlaylist(String name) {
        String clean = name == null ? "" : name.trim();
        if (clean.isEmpty()) return null;
        Data data = load();
        for (Playlist existing : data.playlists) {
            if (existing.name.equalsIgnoreCase(clean)) {
                return existing;
            }
        }
        String id = "pl_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        Playlist created = new Playlist(id, clean, System.currentTimeMillis(), Collections.emptyList());
        List<Playlist> nextPlaylists = new ArrayList<>(data.playlists);
        nextPlaylists.add(0, created);
        return saveData(data.songs, nextPlaylists) ? created : null;
    }

    synchronized Data renamePlaylist(String playlistId, String newName) {
        String clean = newName == null ? "" : newName.trim();
        Data data = load();
        if (clean.isEmpty() || playlistId == null) return data;
        List<Playlist> nextPlaylists = new ArrayList<>(data.playlists.size());
        for (Playlist p : data.playlists) {
            nextPlaylists.add(p.id.equals(playlistId) ? p.withName(clean) : p);
        }
        return saveData(data.songs, nextPlaylists) ? new Data(data.songs, nextPlaylists) : data;
    }

    synchronized Data deletePlaylist(String playlistId) {
        Data data = load();
        if (playlistId == null) return data;
        List<Playlist> nextPlaylists = new ArrayList<>();
        for (Playlist p : data.playlists) {
            if (!p.id.equals(playlistId)) nextPlaylists.add(p);
        }
        return saveData(data.songs, nextPlaylists) ? new Data(data.songs, nextPlaylists) : data;
    }

    synchronized Data addSongToPlaylist(String playlistId, String songId) {
        Data data = load();
        if (playlistId == null || songId == null) return data;
        boolean songExists = false;
        for (UploadedSong s : data.songs) {
            if (s.id.equals(songId)) {
                songExists = true;
                break;
            }
        }
        if (!songExists) return data;
        List<Playlist> nextPlaylists = new ArrayList<>(data.playlists.size());
        for (Playlist p : data.playlists) {
            if (p.id.equals(playlistId)) {
                List<String> nextIds = new ArrayList<>(p.songIds);
                if (!nextIds.contains(songId)) nextIds.add(songId);
                nextPlaylists.add(p.withSongs(nextIds));
            } else {
                nextPlaylists.add(p);
            }
        }
        return saveData(data.songs, nextPlaylists) ? new Data(data.songs, nextPlaylists) : data;
    }

    synchronized Data removeSongFromPlaylist(String playlistId, String songId) {
        Data data = load();
        if (playlistId == null || songId == null) return data;
        List<Playlist> nextPlaylists = new ArrayList<>(data.playlists.size());
        for (Playlist p : data.playlists) {
            if (p.id.equals(playlistId)) {
                List<String> nextIds = new ArrayList<>();
                for (String sid : p.songIds) {
                    if (!sid.equals(songId)) nextIds.add(sid);
                }
                nextPlaylists.add(p.withSongs(nextIds));
            } else {
                nextPlaylists.add(p);
            }
        }
        return saveData(data.songs, nextPlaylists) ? new Data(data.songs, nextPlaylists) : data;
    }

    static List<UploadedSong> filterSongs(List<UploadedSong> songs, String query) {
        if (songs == null || songs.isEmpty()) return Collections.emptyList();
        String q = query == null ? "" : query.trim().toLowerCase(Locale.ROOT);
        if (q.isEmpty()) return new ArrayList<>(songs);
        List<UploadedSong> out = new ArrayList<>();
        for (UploadedSong s : songs) {
            String hay = (s.title + " " + s.artist + " " + s.album + " " + s.fileName)
                .toLowerCase(Locale.ROOT);
            if (hay.contains(q)) out.add(s);
        }
        return out;
    }

    static List<Playlist> filterPlaylists(
        List<Playlist> playlists, Map<String, UploadedSong> byId, String query
    ) {
        if (playlists == null || playlists.isEmpty()) return Collections.emptyList();
        String q = query == null ? "" : query.trim().toLowerCase(Locale.ROOT);
        if (q.isEmpty()) return new ArrayList<>(playlists);
        List<Playlist> out = new ArrayList<>();
        for (Playlist p : playlists) {
            if (p.name.toLowerCase(Locale.ROOT).contains(q)) {
                out.add(p);
                continue;
            }
            if (byId != null) {
                for (String sid : p.songIds) {
                    UploadedSong s = byId.get(sid);
                    if (s != null) {
                        String hay = (s.title + " " + s.artist + " " + s.album).toLowerCase(Locale.ROOT);
                        if (hay.contains(q)) {
                            out.add(p);
                            break;
                        }
                    }
                }
            }
        }
        return out;
    }

    private static String stripExtension(String name) {
        if (name == null) return "";
        String trimmed = name.trim();
        int dot = trimmed.lastIndexOf('.');
        return dot > 0 ? trimmed.substring(0, dot).trim() : trimmed;
    }

    private boolean saveData(List<UploadedSong> songs, List<Playlist> playlists) {
        if (!dir.exists() && !dir.mkdirs()) return false;
        StringBuilder sb = new StringBuilder();
        for (UploadedSong s : songs) {
            sb.append("S\t")
                .append(escape(s.id)).append('\t')
                .append(escape(s.title)).append('\t')
                .append(escape(s.artist)).append('\t')
                .append(escape(s.album)).append('\t')
                .append(escape(s.fileName)).append('\t')
                .append(s.sizeBytes).append('\t')
                .append(s.durationMs).append('\t')
                .append(s.addedAtMs).append('\n');
        }
        for (Playlist p : playlists) {
            sb.append("P\t")
                .append(escape(p.id)).append('\t')
                .append(escape(p.name)).append('\t')
                .append(p.createdAtMs).append('\t');
            for (int i = 0; i < p.songIds.size(); i++) {
                if (i > 0) sb.append(',');
                sb.append(escape(p.songIds.get(i)));
            }
            sb.append('\n');
        }
        File tmp = new File(dir, "uploads.db.tmp");
        try {
            try (FileOutputStream fos = new FileOutputStream(tmp)) {
                fos.write(sb.toString().getBytes(StandardCharsets.UTF_8));
            }
            Files.move(tmp.toPath(), indexFile.toPath(),
                StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            return true;
        } catch (IOException ignored) {
            if (tmp.isFile()) tmp.delete();
            return false;
        }
    }

    private static String escape(String v) {
        if (v == null || v.isEmpty()) return "";
        StringBuilder out = new StringBuilder(v.length());
        for (int i = 0; i < v.length(); i++) {
            char c = v.charAt(i);
            if (c == '\\') out.append("\\\\");
            else if (c == '\t') out.append("\\t");
            else if (c == '\n') out.append("\\n");
            else if (c == '\r') out.append("\\r");
            else if (c == ',') out.append("\\c");
            else out.append(c);
        }
        return out.toString();
    }

    private static String unescape(String v) {
        if (v == null || v.isEmpty()) return "";
        StringBuilder out = new StringBuilder(v.length());
        for (int i = 0; i < v.length(); i++) {
            char c = v.charAt(i);
            if (c == '\\' && i + 1 < v.length()) {
                char n = v.charAt(++i);
                if (n == 't') out.append('\t');
                else if (n == 'n') out.append('\n');
                else if (n == 'r') out.append('\r');
                else if (n == 'c') out.append(',');
                else out.append(n);
            } else {
                out.append(c);
            }
        }
        return out.toString();
    }

    private static long parseLong(String s, long fallback) {
        try {
            return Long.parseLong(s.trim());
        } catch (RuntimeException ignored) {
            return fallback;
        }
    }

    private static boolean sameAudio(File first, File second) {
        try (BufferedInputStream left = new BufferedInputStream(new FileInputStream(first));
             BufferedInputStream right = new BufferedInputStream(new FileInputStream(second))) {
            int value;
            while ((value = left.read()) != -1) {
                if (value != right.read()) return false;
            }
            return right.read() == -1;
        } catch (IOException ignored) {
            return false;
        }
    }

    private static void copyFile(File src, File dst) throws IOException {
        try (FileInputStream in = new FileInputStream(src);
             FileOutputStream out = new FileOutputStream(dst)) {
            byte[] buf = new byte[16384];
            int n;
            while ((n = in.read(buf)) != -1) {
                out.write(buf, 0, n);
            }
            out.flush();
        }
    }
}
