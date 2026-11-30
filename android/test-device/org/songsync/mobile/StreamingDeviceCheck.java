package org.songsync.mobile;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaDataSource;
import android.media.MediaFormat;
import android.media.MediaMuxer;
import android.media.MediaPlayer;
import android.os.Bundle;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/** Exercises the Android decoder and actual AudioTrack while the end of a fixture is unavailable. */
public final class StreamingDeviceCheck extends Instrumentation {
    private static final int RATE = 16_000;
    private static final int SECONDS = 36;
    private static final int QUERY_START_SEC = 9;
    private boolean realRecording;

    @Override
    public void onCreate(Bundle arguments) {
        super.onCreate(arguments);
        realRecording = arguments != null && "true".equals(arguments.getString("real_recording"));
        start();
    }

    @Override
    public void onStart() {
        if (realRecording) {
            verifyRealRecording();
            return;
        }
        Bundle result = new Bundle();
        Fixture fixture = null;
        AudioInput.Stream stream = null;
        int outcome = Activity.RESULT_CANCELED;
        try {
            fixture = new Fixture(getTargetContext());
            stream = new AudioInput.Stream(fixture, 3_000_000L);
            AudioInput.Decoded audio = stream.awaitBuffer(16_000, System.nanoTime() + 8_000_000_000L, () -> true);
            check(audio != null && audio.firstFrame >= 2 * RATE,
                "Android decoder did not seek to the requested section: "
                + (audio == null ? "no buffer" : "first_frame=" + audio.firstFrame + " end_ms=" + audio.bufferedEndMs())
                + " bytes_read_to=" + fixture.highWater + " phase=" + stream.phase + " done=" + stream.done);
            check(!stream.done && audio.bufferedEndMs() < audio.durationMs(), "First buffer waited for EOF");
            check(!fixture.tailRead, "The decoder already read the held-back section");
            Matcher.Hit hit = AudioInput.findStreamingLock(
                audio, new Matcher(audio.matching), fixture.query, QUERY_START_SEC);
            check(hit != null && Math.abs(hit.start - QUERY_START_SEC * Matcher.RATE) < Matcher.RATE / 8,
                "Buffered audio did not verify against the fixture reference: "
                + (hit == null ? "no hit" : "sample=" + hit.start + " score=" + hit.score)
                + " start_frame=" + audio.firstFrame + " buffered_to_ms=" + audio.bufferedEndMs());
            check(AudioInput.hasStreamingHeadroom(audio, hit.start * 1000.0 / Matcher.RATE),
                "Verified section has no playable headroom");
            int position = playMatchedAudio(stream, audio, hit, fixture);
            result.putString("stream", "matched_ms=" + hit.start * 1000 / Matcher.RATE
                + " played_to_ms=" + position + " buffered_to_ms=" + audio.bufferedEndMs()
                + " duration_ms=" + audio.durationMs() + " eof=false");
            outcome = Activity.RESULT_OK;
        } catch (Throwable error) {
            result.putString("stream_error", android.util.Log.getStackTraceString(error));
        } finally {
            if (fixture != null) fixture.releaseTail.countDown();
            if (stream != null) stream.close();
        }
        finish(outcome, result);
    }

    private void verifyRealRecording() {
        Bundle result = new Bundle();
        Activity activity = null;
        AtomicReference<MediaPlayer> source = new AtomicReference<>();
        int outcome = Activity.RESULT_CANCELED;
        try {
            File reference = new File(getTargetContext().getCacheDir(), "songsync-reference.audio");
            check(reference.isFile() && reference.length() > 0, "The local reference recording is missing.");
            Intent launch = new Intent(Intent.ACTION_MAIN).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            launch.setComponent(new ComponentName(getTargetContext().getPackageName(), MainActivity.class.getName()));
            activity = startActivitySync(launch);
            Activity target = activity;
            Method identify = MainActivity.class.getDeclaredMethod("startOnlineLookup");
            identify.setAccessible(true);
            CountDownLatch playing = new CountDownLatch(1);
            AtomicReference<Exception> startError = new AtomicReference<>();
            runOnMainSync(() -> {
                try (FileInputStream input = new FileInputStream(reference)) {
                    MediaPlayer player = new MediaPlayer();
                    source.set(player);
                    player.setDataSource(input.getFD());
                    player.prepare();
                    player.setVolume(0.60f, 0.60f);
                    player.setOnSeekCompleteListener(seeked -> {
                        try {
                            seeked.start();
                            identify.invoke(target);
                        } catch (Exception error) {
                            startError.set(error);
                        } finally {
                            playing.countDown();
                        }
                    });
                    player.seekTo(90_000, MediaPlayer.SEEK_CLOSEST);
                } catch (Exception error) {
                    startError.set(error);
                    playing.countDown();
                }
            });
            check(playing.await(5, TimeUnit.SECONDS), "The independent source player did not start.");
            if (startError.get() != null) throw startError.get();
            Field currentSession = field(MainActivity.class, "session");
            Field playerField = field(MainActivity.class, "pcmPlayer");
            Object player = null;
            long deadline = System.nanoTime() + 75_000_000_000L;
            while (player == null && System.nanoTime() < deadline) {
                player = playerField.get(target);
                if (player == null) Thread.sleep(250);
            }
            Object session = currentSession.get(target);
            check(player != null && session != null, "Real recording did not reach playback.");
            OnlineService.Track selected = (OnlineService.Track) field(session.getClass(), "discoveredTrack").get(session);
            check(selected != null && "Go Your Own Way".equals(selected.title), "Playback started for the wrong track.");
            AudioInput.Stream stream = (AudioInput.Stream) field(session.getClass(), "stream").get(session);
            check(stream != null, "The real recording fell back to a downloaded copy.");
            AudioInput.Decoded buffered = stream.audio;
            check(buffered != null && !stream.done && buffered.bufferedEndMs() < buffered.durationMs(),
                "The real recording was fully buffered before the playback check.");
            Method position = player.getClass().getDeclaredMethod("positionMs");
            position.setAccessible(true);
            int maxDifference = 0;
            for (int i = 0; i < 8; i++) {
                Thread.sleep(600);
                check(playerField.get(target) == player && source.get().isPlaying(), "The real stream stopped during verification.");
                int songPosition = source.get().getCurrentPosition();
                int syncPosition = (Integer) position.invoke(player);
                maxDifference = Math.max(maxDifference, Math.abs(songPosition - syncPosition));
            }
            check(maxDifference <= 200, "Real stream drifted from the source by " + maxDifference + " ms.");
            result.putString("real_stream", "track=Go Your Own Way max_difference_ms=" + maxDifference
                + " buffered_to_ms=" + buffered.bufferedEndMs() + " duration_ms=" + buffered.durationMs() + " eof=false");
            outcome = Activity.RESULT_OK;
        } catch (Throwable error) {
            result.putString("stream_error", android.util.Log.getStackTraceString(error));
        } finally {
            Activity target = activity;
            runOnMainSync(() -> {
                MediaPlayer media = source.get();
                if (media != null) media.release();
                if (target != null) {
                    try {
                        Method stop = MainActivity.class.getDeclaredMethod("finishSession", String.class);
                        stop.setAccessible(true);
                        stop.invoke(target, "Real recording check complete.");
                    } catch (ReflectiveOperationException error) {
                        android.util.Log.w("StreamingDeviceCheck", "Could not close the test session", error);
                    }
                    target.finish();
                }
            });
        }
        finish(outcome, result);
    }

    private int playMatchedAudio(
        AudioInput.Stream stream, AudioInput.Decoded audio, Matcher.Hit hit, Fixture fixture
    ) throws Exception {
        Intent intent = new Intent(Intent.ACTION_MAIN).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        intent.setComponent(new ComponentName(getTargetContext().getPackageName(), MainActivity.class.getName()));
        Activity activity = startActivitySync(intent);
        Class<?> sessionClass = Class.forName("org.songsync.mobile.MainActivity$Session");
        Constructor<?> newSession = sessionClass.getDeclaredConstructor(android.net.Uri.class, boolean.class);
        newSession.setAccessible(true);
        Object session = newSession.newInstance(null, false);
        field(sessionClass, "stream").set(session, stream);
        field(sessionClass, "decoded").set(session, audio);
        field(sessionClass, "matching").setBoolean(session, true);
        Class<?> observationClass = Class.forName("org.songsync.mobile.MainActivity$Observation");
        Constructor<?> newObservation = observationClass.getDeclaredConstructor(
            int.class, long.class, long.class, double.class, boolean.class, String.class);
        newObservation.setAccessible(true);
        Field activitySession = field(MainActivity.class, "session");
        Field playerField = field(MainActivity.class, "pcmPlayer");
        Method applySync = MainActivity.class.getDeclaredMethod("applySync", sessionClass, observationClass);
        applySync.setAccessible(true);
        AtomicReference<Exception> uiError = new AtomicReference<>();
        runOnMainSync(() -> {
            try {
                long now = System.nanoTime();
                Object observation = newObservation.newInstance(hit.start, now, now, hit.score, false, hit.method);
                field(sessionClass, "sync").set(session, observation);
                activitySession.set(activity, session);
                applySync.invoke(activity, session, observation);
            } catch (Exception error) {
                uiError.set(error);
            }
        });
        try {
            if (uiError.get() != null) throw uiError.get();
            Object player = playerField.get(activity);
            check(player != null, "Song Sync did not start its player from the verified buffer");
            Method positionMs = player.getClass().getDeclaredMethod("positionMs");
            positionMs.setAccessible(true);
            Thread.sleep(400);
            int position = (Integer) positionMs.invoke(player);
            check(position >= QUERY_START_SEC * 1000 + 200 && position <= QUERY_START_SEC * 1000 + 1250,
                "Playback did not advance from the matched position: " + position);
            check(!stream.done && !fixture.tailRead, "Playback waited for the held-back ending");
            return position;
        } finally {
            Method finishSession = MainActivity.class.getDeclaredMethod("finishSession", String.class);
            finishSession.setAccessible(true);
            runOnMainSync(() -> {
                try {
                    finishSession.invoke(activity, "Streaming check complete.");
                    activity.finish();
                } catch (Exception error) {
                    uiError.set(error);
                }
            });
        }
    }

    private static Field field(Class<?> type, String name) throws NoSuchFieldException {
        Field field = type.getDeclaredField(name);
        field.setAccessible(true);
        return field;
    }

    private static void check(boolean ok, String message) throws IOException {
        if (!ok) throw new IOException(message);
    }

    private static final class Fixture extends MediaDataSource {
        final byte[] bytes;
        final float[] query;
        final CountDownLatch releaseTail = new CountDownLatch(1);
        volatile long highWater;
        volatile boolean tailRead;
        final int firstWithheld;
        final int endWithheld;

        Fixture(Context context) throws IOException {
            short[] samples = new short[RATE * SECONDS];
            Random random = new Random(17);
            for (int i = 0; i < RATE * SECONDS; i++) {
                samples[i] = (short) (random.nextInt(1200) - 600);
            }
            bytes = encodeM4a(context, samples);
            ByteBuffer mp4 = ByteBuffer.wrap(bytes);
            int mediaOffset = -1;
            int mediaLength = 0;
            while (mp4.remaining() >= 8) {
                int offset = mp4.position();
                long length = mp4.getInt() & 0xFFFFFFFFL;
                int type = mp4.getInt();
                if (length == 1 && mp4.remaining() >= 8) length = mp4.getLong();
                if (length == 0) length = bytes.length - offset;
                int headerLength = mp4.position() - offset;
                if (length < headerLength || length > bytes.length - offset) break;
                if (type == 0x6d646174) {
                    mediaOffset = mp4.position();
                    mediaLength = (int) length - headerLength;
                    break;
                }
                mp4.position(offset + (int) length);
            }
            check(mediaOffset >= 0 && mediaLength > 1024, "Synthetic AAC had no payload");
            firstWithheld = mediaOffset + mediaLength * 3 / 4;
            endWithheld = mediaOffset + mediaLength;
            // Separately decode the external recording as the source of the simulated microphone clip.
            File remote = File.createTempFile("streaming-reference", ".m4a", context.getCacheDir());
            try {
                Files.write(remote.toPath(), bytes);
                float[] reference = AudioInput.decode(context, android.net.Uri.fromFile(remote), () -> true);
                query = Arrays.copyOfRange(reference, QUERY_START_SEC * Matcher.RATE, (QUERY_START_SEC + 4) * Matcher.RATE);
            } finally {
                remote.delete();
            }
        }

        private static byte[] encodeM4a(Context context, short[] samples) throws IOException {
            File path = File.createTempFile("streaming-fixture", ".m4a", context.getCacheDir());
            MediaCodec encoder = null;
            MediaMuxer muxer = null;
            try {
                MediaFormat format = MediaFormat.createAudioFormat("audio/mp4a-latm", RATE, 1);
                format.setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC);
                format.setInteger(MediaFormat.KEY_BIT_RATE, 64_000);
                encoder = MediaCodec.createEncoderByType("audio/mp4a-latm");
                encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
                encoder.start();
                muxer = new MediaMuxer(path.getAbsolutePath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
                int cursor = 0;
                int track = -1;
                boolean inputDone = false;
                MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
                long deadline = System.nanoTime() + 15_000_000_000L;
                while (System.nanoTime() < deadline) {
                    if (!inputDone) {
                        int index = encoder.dequeueInputBuffer(5000L);
                        if (index >= 0) {
                            ByteBuffer input = encoder.getInputBuffer(index);
                            input.clear();
                            input.order(ByteOrder.nativeOrder());
                            int count = Math.min(input.remaining() / 2, samples.length - cursor);
                            input.asShortBuffer().put(samples, cursor, count);
                            inputDone = count == 0;
                            encoder.queueInputBuffer(index, 0, count * 2, cursor * 1_000_000L / RATE,
                                inputDone ? MediaCodec.BUFFER_FLAG_END_OF_STREAM : 0);
                            cursor += count;
                        }
                    }
                    int index = encoder.dequeueOutputBuffer(info, 5000L);
                    if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        track = muxer.addTrack(encoder.getOutputFormat());
                        muxer.start();
                    } else if (index >= 0) {
                        if (info.size > 0 && (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                            muxer.writeSampleData(track, encoder.getOutputBuffer(index), info);
                        }
                        boolean eof = (info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
                        encoder.releaseOutputBuffer(index, false);
                        if (eof) {
                            muxer.stop();
                            return Files.readAllBytes(path.toPath());
                        }
                    }
                }
                throw new IOException("Timed out encoding the synthetic AAC fixture.");
            } finally {
                if (encoder != null) encoder.release();
                if (muxer != null) muxer.release();
                path.delete();
            }
        }

        @Override
        public long getSize() {
            return bytes.length;
        }

        @Override
        public int readAt(long position, byte[] buffer, int offset, int size) throws IOException {
            if (size == 0) return 0;
            if (position >= bytes.length) return -1;
            int available = bytes.length;
            if (position < firstWithheld) {
                available = firstWithheld;
            } else if (position < endWithheld) {
                try {
                    if (!releaseTail.await(10, TimeUnit.SECONDS)) throw new IOException("Fixture tail withheld");
                    tailRead = true;
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IOException(interrupted);
                }
            }
            int count = Math.min(size, available - (int) position);
            System.arraycopy(bytes, (int) position, buffer, offset, count);
            highWater = Math.max(highWater, position + count);
            return count;
        }

        @Override
        public void close() {
            releaseTail.countDown();
        }
    }
}
