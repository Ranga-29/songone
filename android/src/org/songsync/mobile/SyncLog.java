package org.songsync.mobile;

import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

final class SyncLog {
    static final long MAX_FILE_BYTES = 2L * 1024 * 1024;
    private final File file;
    private final File older;

    SyncLog(File directory) {
        file = new File(directory, "sync-log.jsonl");
        older = new File(directory, "previous-sync-log.jsonl");
    }

    synchronized void mark(JSONObject event) throws IOException {
        markLine(event.toString());
    }

    synchronized void markLine(String jsonLine) throws IOException {
        if (file.length() >= MAX_FILE_BYTES) {
            Files.move(file.toPath(), older.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        }
        try (FileOutputStream out = new FileOutputStream(file, true)) {
            out.write((jsonLine + "\n").getBytes(StandardCharsets.UTF_8));
        }
    }

    synchronized boolean hasMarks() {
        return file.length() != 0 || older.length() != 0;
    }

    synchronized void export(OutputStream output) throws IOException {
        if (older.isFile()) Files.copy(older.toPath(), output);
        if (file.isFile()) Files.copy(file.toPath(), output);
    }

    synchronized void clear() {
        file.delete();
        older.delete();
    }
}
