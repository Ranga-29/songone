package org.songsync.mobile;

import android.content.Context;
import android.util.Log;

import com.chaquo.python.PyException;
import com.chaquo.python.PyObject;
import com.chaquo.python.Python;
import com.chaquo.python.android.AndroidPlatform;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Supplier;

public final class EmbeddedDownloader {
    interface CandidateVerifier {
        String verify(File candidateFile, String link, String versionKind, String title);
    }

    public static final class DownloadState {
        private final BooleanSupplier active;
        private final Consumer<String> stages;
        private final Supplier<String> videoLookup;
        private final CandidateVerifier verifier;

        DownloadState(
            BooleanSupplier active,
            Consumer<String> stages,
            Supplier<String> videoLookup,
            CandidateVerifier verifier
        ) {
            this.active = active;
            this.stages = stages;
            this.videoLookup = videoLookup;
            this.verifier = verifier;
        }

        public boolean isActive() {
            return active.getAsBoolean();
        }

        public void stage(String message) {
            stages.accept(message);
        }

        public String lookupVideo() {
            return videoLookup == null ? null : videoLookup.get();
        }

        public String verifyCandidate(String filePath, String link, String versionKind, String title) {
            if (verifier == null || filePath == null) return "ok";
            return verifier.verify(new File(filePath), link, versionKind, title);
        }
    }

    static void warmUp(Context context) {
        final Context app = context.getApplicationContext();
        Thread t = new Thread(() -> {
            try {
                synchronized (EmbeddedDownloader.class) {
                    if (!Python.isStarted()) Python.start(new AndroidPlatform(app));
                }
                Python.getInstance().getModule("embedded_downloader");
            } catch (RuntimeException ignored) {
            }
        }, "song-sync python warmup");
        t.setDaemon(true);
        t.start();
    }

    static String fetch(
        Context context, OnlineService.Track track, File target, BooleanSupplier active,
        Consumer<String> stages
    ) throws IOException {
        return fetch(context, track, target, active, stages, null, null);
    }

    static String fetch(
        Context context, OnlineService.Track track, File target, BooleanSupplier active,
        Consumer<String> stages, Supplier<String> videoLookup
    ) throws IOException {
        return fetch(context, track, target, active, stages, videoLookup, null);
    }

    static String fetch(
        Context context, OnlineService.Track track, File target, BooleanSupplier active,
        Consumer<String> stages, Supplier<String> videoLookup, CandidateVerifier verifier
    ) throws IOException {
        return runPythonFetch(context, "fetch", track.video, track.title, track.artist,
            target, active, stages, videoLookup, verifier);
    }

    static boolean fetchHQ(
        Context context, String videoUrl, String title, String artist, File target,
        BooleanSupplier active
    ) {
        if (videoUrl == null || videoUrl.isEmpty() || !active.getAsBoolean()) return false;
        try {
            String video = runPythonFetch(context, "fetch_hq", videoUrl, title, artist,
                target, active, ignored -> { }, null, null);
            return video != null && target.isFile() && target.length() > 0;
        } catch (IOException ignored) {
            return false;
        }
    }

    private static String runPythonFetch(
        Context context, String attr, String videoUrl, String title, String artist,
        File target, BooleanSupplier active, Consumer<String> stages, Supplier<String> videoLookup,
        CandidateVerifier verifier
    ) throws IOException {
        if (!active.getAsBoolean()) return null;
        Context app = context.getApplicationContext();
        File engine = new File(app.getApplicationInfo().nativeLibraryDir, "libsongsync_quickjs.so");
        if (!engine.canExecute()) {
            throw new IOException("The installed build couldn’t start its audio engine.");
        }
        try {
            synchronized (EmbeddedDownloader.class) {
                if (!Python.isStarted()) Python.start(new AndroidPlatform(app));
            }
            if (!active.getAsBoolean()) return null;
            PyObject result = Python.getInstance().getModule("embedded_downloader")
                .callAttr(attr, videoUrl, title, artist,
                    target.getAbsolutePath(), engine.getAbsolutePath(),
                    new DownloadState(active, stages, videoLookup, verifier));
            if (!active.getAsBoolean()) return null;
            if (result == null) throw new IOException("The downloader stopped before returning audio.");
            JSONObject outcome = new JSONObject(result.toString());
            String error = outcome.optString("error");
            if (!error.isEmpty()) throw new IOException(error);
            String video = OnlineService.canonicalVideo(outcome.optString("video"));
            if (video == null || target.length() == 0) {
                throw new IOException("The video didn’t supply playable audio.");
            }
            return video;
        } catch (PyException | LinkageError | JSONException error) {
            Log.w("song-sync", "Built-in audio downloader failed", error);
            String kind = error.getClass().getSimpleName();
            if (error instanceof PyException && error.getMessage() != null) {
                String pythonKind = error.getMessage().split(":", 2)[0];
                if (pythonKind.matches("[A-Za-z_][A-Za-z0-9_.]{1,48}")) kind = pythonKind;
            }
            throw new IOException("The built-in downloader failed (" + kind + ").", error);
        }
    }

    private EmbeddedDownloader() { }
}
