package org.songsync.mobile;

import java.io.IOException;

public final class StreamingAudioTest {
    public static void main(String[] args) throws Exception {
        check(HttpRangeAudioSource.validateRange("bytes 65536-69999/70000", 65536, 131071, 70000) == 70000);
        expectBadRange("bytes 0-4463/70000", 70000);
        expectBadRange("bytes 65536-69998/70000", 70000);
        expectBadRange("bytes 65536-69999/80000", 70000);
        expectBadRange(null, -1);

        short[][] chunks = {{123, 456}};
        AudioInput.Decoded audio = new AudioInput.Decoded(new float[0], chunks, 10, 1, 32, 30, 9000);
        check(audio.sampleAt(29, 0) == 0 && audio.sampleAt(30, 0) == 123 && audio.sampleAt(31, 0) == 456);
        check(audio.sampleAt(32, 0) == 0 && audio.bufferedEndMs() == 3200 && audio.durationMs() == 9000);
        check(!AudioInput.hasStreamingHeadroom(audio, 2900) && !AudioInput.hasStreamingHeadroom(audio, 3000));
        AudioInput.Decoded longer = new AudioInput.Decoded(new float[0], chunks, 10, 1, 60, 30, 9000);
        check(AudioInput.hasStreamingHeadroom(longer, 4400) && !AudioInput.hasStreamingHeadroom(longer, 4600));
        System.out.println("Streaming ranges and absolute PCM timeline verified.");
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
