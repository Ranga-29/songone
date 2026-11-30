package org.songsync.mobile;

import java.io.EOFException;
import java.io.IOException;
import java.util.Arrays;
import java.util.Random;

public final class StreamingAudioTest {
    public static void main(String[] args) throws Exception {
        check(HttpRangeAudioSource.validateRange("bytes 65536-69999/70000", 65536, 131071, 70000) == 70000);
        expectBadRange("bytes 0-4463/70000", 70000);
        expectBadRange("bytes 65536-69998/70000", 70000);
        expectBadRange("bytes 65536-69999/80000", 70000);
        expectBadRange(null, -1);

        int[] requests = {0};
        byte[] recovered = HttpRangeAudioSource.readRangeWithRetry(() -> {
            if (++requests[0] == 1) throw new EOFException("Short response");
            return new byte[]{42};
        }, () -> true);
        check(recovered[0] == 42 && requests[0] == 2);
        requests[0] = 0;
        try {
            HttpRangeAudioSource.readRangeWithRetry(() -> {
                requests[0]++;
                throw new IOException("Stream did not accept byte ranges (HTTP 403).");
            }, () -> true);
            throw new AssertionError("Forbidden range was accepted");
        } catch (IOException expected) {
            check(requests[0] == 1);
        }
        requests[0] = 0;
        try {
            HttpRangeAudioSource.readRangeWithRetry(() -> {
                requests[0]++;
                throw new EOFException("Short response");
            }, () -> false);
            throw new AssertionError("Cancelled range was accepted");
        } catch (EOFException expected) {
            check(requests[0] == 1);
        }

        short[][] chunks = {{123, 456}};
        AudioInput.Decoded audio = new AudioInput.Decoded(new float[0], chunks, 10, 1, 32, 30, 9000);
        check(audio.sampleAt(29, 0) == 0 && audio.sampleAt(30, 0) == 123 && audio.sampleAt(31, 0) == 456);
        check(audio.sampleAt(32, 0) == 0 && audio.bufferedEndMs() == 3200 && audio.durationMs() == 9000);
        check(!AudioInput.hasStreamingHeadroom(audio, 2900) && !AudioInput.hasStreamingHeadroom(audio, 3000));
        AudioInput.Decoded longer = new AudioInput.Decoded(new float[0], chunks, 10, 1, 60, 30, 9000);
        check(AudioInput.hasStreamingHeadroom(longer, 4400) && !AudioInput.hasStreamingHeadroom(longer, 4600));
        verifyNearStartAlignment();
        System.out.println("Streaming ranges and absolute PCM timeline verified.");
    }

    private static void verifyNearStartAlignment() {
        long clipStartNs = 1_000_000_000L;
        double offsetSec = -1.014;
        check(RecognitionState.hasPositionHint(offsetSec, clipStartNs));
        check(!RecognitionState.hasPositionHint(-15.01, clipStartNs));
        check(!RecognitionState.hasPositionHint(Double.NaN, clipStartNs));
        check(!RecognitionState.hasPositionHint(offsetSec, 0L));
        double positionAtBufferRequestMs = PlaybackTiming.positionAt(offsetSec * 1000, clipStartNs, 1,
            clipStartNs + 5_000_000_000L);
        check(positionAtBufferRequestMs == 3986.0);

        int rate = Matcher.RATE;
        int leadSamples = 1014 * rate / 1000;
        float[] reference = new float[8 * rate];
        Random random = new Random(52);
        for (int i = 0; i < reference.length; i++) reference[i] = random.nextFloat() - 0.5f;
        float[] recorded = new float[leadSamples + 4 * rate];
        System.arraycopy(reference, 0, recorded, leadSamples, 4 * rate);
        int preRoll = PlaybackTiming.samplesBeforeTrackStart(offsetSec * 1000, recorded.length, rate);
        check(preRoll == leadSamples);
        float[] query = Arrays.copyOfRange(recorded, preRoll, recorded.length);
        double queryOffsetSec = offsetSec + preRoll / (double) rate;
        AudioInput.Decoded buffer = new AudioInput.Decoded(reference, new short[0][], rate, 1, reference.length, 0, 36_000);
        Matcher.Hit lock = AudioInput.findStreamingLock(buffer, new Matcher(reference), query, queryOffsetSec);
        check(lock != null && lock.start == 0);
    }

    private static void expectBadRange(String header, long knownSize) throws IOException {
        try {
            HttpRangeAudioSource.validateRange(header, 65536, 131071, knownSize);
        } catch (IOException expected) {
            return;
        }
        throw new AssertionError("Invalid Content-Range was accepted: " + header);
    }

    private static void check(boolean condition) {
        if (!condition) throw new AssertionError("Unexpected streaming range or PCM offset.");
    }
}
