package org.songsync.mobile;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.List;
import java.util.Map;

public class UploadLibraryTest {
    public static void main(String[] args) throws Exception {
        File tmpRoot = Files.createTempDirectory("songsync-uploads-test").toFile();
        try {
            UploadLibrary store = new UploadLibrary(tmpRoot);
            File stageA = new File(tmpRoot, "song_a.mp3");
            File stageB = new File(tmpRoot, "song_b.m4a");
            try (FileOutputStream out = new FileOutputStream(stageA)) {
                out.write("dummy-audio-alpha-123456".getBytes(StandardCharsets.UTF_8));
            }
            try (FileOutputStream out = new FileOutputStream(stageB)) {
                out.write("dummy-audio-beta-789012345".getBytes(StandardCharsets.UTF_8));
            }

            UploadLibrary.UploadedSong s1 = store.addUpload(
                stageA, "Midnight City.mp3", "Midnight City", "M83", "Hurry Up", 243_000);
            UploadLibrary.UploadedSong s2 = store.addUpload(
                stageB, "Go Your Own Way.m4a", "", "Fleetwood Mac", "Rumours", 218_000);
            check(s1 != null && s2 != null, "Uploaded songs must be created");
            check("Go Your Own Way".equals(s2.title), "Fallback title should strip extension");
            UploadLibrary.UploadedSong dup = store.addUpload(
                stageA, "Midnight City.mp3", "Midnight City", "M83", "Hurry Up", 243_000);
            check(dup != null && dup.id.equals(s1.id), "Duplicate upload should reuse existing entry");

            UploadLibrary.Playlist p1 = store.createPlaylist("Road Trip");
            check(p1 != null, "Playlist must be created");
            store.addSongToPlaylist(p1.id, s1.id);
            store.addSongToPlaylist(p1.id, s1.id); // duplicate add ignored
            store.addSongToPlaylist(p1.id, s2.id);

            UploadLibrary.Data loaded = store.load();
            check(loaded.songs.size() == 2, "Expected 2 songs, got=" + loaded.songs.size());
            check(loaded.playlists.size() == 1, "Expected 1 playlist");
            check(loaded.playlists.get(0).songIds.size() == 2, "Playlist should contain 2 unique songs");

            Map<String, UploadLibrary.UploadedSong> byId = loaded.songMap();
            List<UploadLibrary.UploadedSong> filteredSongs = UploadLibrary.filterSongs(loaded.songs, "fleetwood");
            check(filteredSongs.size() == 1 && filteredSongs.get(0).id.equals(s2.id), "Song filter should match artist");
            List<UploadLibrary.Playlist> filteredPl = UploadLibrary.filterPlaylists(loaded.playlists, byId, "m83");
            check(filteredPl.size() == 1 && filteredPl.get(0).id.equals(p1.id), "Playlist filter should match song inside playlist");

            store.renamePlaylist(p1.id, "Night Drive");
            store.removeSongFromPlaylist(p1.id, s1.id);
            loaded = store.load();
            check("Night Drive".equals(loaded.playlists.get(0).name), "Playlist rename must persist");
            check(loaded.playlists.get(0).songIds.size() == 1, "Removed song must leave playlist");

            store.removeUpload(s2.id);
            loaded = store.load();
            check(loaded.songs.size() == 1, "Upload removal must delete song");
            check(loaded.playlists.get(0).songIds.isEmpty(), "Deleting song must prune it from playlists");

            store.deletePlaylist(p1.id);
            loaded = store.load();
            check(loaded.playlists.isEmpty(), "Playlist delete must remove playlist");

            byte[] differentAudio = Files.readAllBytes(stageA.toPath());
            differentAudio[0] ^= 1;
            Files.write(stageA.toPath(), differentAudio);
            UploadLibrary.UploadedSong version = store.addUpload(
                stageA, "Midnight City.mp3", "Midnight City", "M83", "Hurry Up", 243_000);
            check(version != null && !version.id.equals(s1.id),
                "Distinct recordings with the same title and byte size must stay separate");

            File uploadDir = store.audioFile(s1).getParentFile();
            File blockedIndexWrite = new File(uploadDir, "uploads.db.tmp");
            check(blockedIndexWrite.mkdir(), "Create an obstacle to writing the index");
            check(store.addUpload(stageB, "Another Song.m4a", "", "", "", 218_000) == null,
                "A failed index write must fail the upload");
            check(store.removeUpload(s1.id).songs.size() == 2 && store.audioFile(s1).isFile(),
                "A failed index write must preserve the audio and library entry");
            check(uploadDir.listFiles((dir, name) -> name.endsWith(".audio")).length == 2,
                "A failed upload must remove its copied audio");
            check(new UploadLibrary(tmpRoot).load().songs.size() == 2,
                "A failed index write must preserve the last saved index");
            System.out.println("UploadLibraryTest passed (uploads, dedup, playlists, search, write failures).");
        } finally {
            deleteTree(tmpRoot);
        }
    }

    private static void check(boolean ok, String msg) {
        if (!ok) throw new AssertionError(msg);
    }

    private static void deleteTree(File f) {
        if (f == null || !f.exists()) return;
        File[] kids = f.listFiles();
        if (kids != null) {
            for (File k : kids) deleteTree(k);
        }
        f.delete();
    }
}
