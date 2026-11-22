package org.songsync.mobile;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/** Unit tests for acoustic and speech-rate forced lyric alignment. */
public final class LyricAlignerTest {
    public static void main(String[] args) {
        testRecoversSubFiveSecondOffsetFromVocalEnvelope();
        testRecoversLargeIntroOffsetAndTempoSkew();
        testSpeedBasedWordAlignmentTracksAsymmetricVocalBursts();
        testSelectsBestMatchingAlternateFromAudio();
        testPlainLyricsSkipInstrumentalGapAndPreserveTamilTokens();
        testRespectsStrongAcousticIntroHintOverSkitIntroNoise();
        testOutroTrimmedTrackWithSmallHintDoesNotJumpBackAcrossIntro();
        testFastModeAlignsShiftedVocalsAccurately();
        testPreservesFullLineCountAlternateAndAvoidsMatchingDurBarAlias();
        testOutroExtendedAudioDoesNotShiftLyricsIntoMiddle();
        System.out.println("LyricAlignerTest: ok");
    }

    private static float[] synthSong(int durationMs, int[][] vocalSpansMs, double bgNoise) {
        int n = (int) Math.round(durationMs * (double) Matcher.RATE / 1000.0);
        float[] out = new float[n];
        for (int i = 0; i < n; i++) {
            double t = (double) i / Matcher.RATE;
            // Gentle broadband percussion-like background pulse every 500ms.
            double drum = ((i % 3000) < 90) ? 0.03 * Math.sin(2.0 * Math.PI * 250.0 * t) : 0.0;
            out[i] = (float) (bgNoise * Math.sin(2.0 * Math.PI * 240.0 * t) + drum);
        }
        for (int[] span : vocalSpansMs) {
            int s = Math.max(0, (int) Math.round(span[0] * (double) Matcher.RATE / 1000.0));
            int e = Math.min(n, (int) Math.round(span[1] * (double) Matcher.RATE / 1000.0));
            for (int i = s; i < e; i++) {
                double t = (double) i / Matcher.RATE;
                double env = 1.0;
                if (i - s < 120) env = (i - s) / 120.0;
                if (e - i < 120) env = Math.min(env, (e - i) / 120.0);
                // Harmonic vocal formant stack inside 440..1760 Hz.
                double voice = 0.25 * Math.sin(2.0 * Math.PI * 440.0 * t)
                    + 0.20 * Math.sin(2.0 * Math.PI * 880.0 * t)
                    + 0.14 * Math.sin(2.0 * Math.PI * 1320.0 * t);
                out[i] += (float) (env * voice);
            }
        }
        return out;
    }

    private static void testRecoversSubFiveSecondOffsetFromVocalEnvelope() {
        // LRC lines start at 4s, 9s, 15s, 21s, 27s; audio actually sings them +2600 ms later.
        int shiftMs = 2600;
        int[][] spans = {
            {4000 + shiftMs, 6800 + shiftMs},
            {9000 + shiftMs, 11800 + shiftMs},
            {15000 + shiftMs, 18200 + shiftMs},
            {21000 + shiftMs, 24000 + shiftMs},
            {27000 + shiftMs, 30000 + shiftMs},
        };
        float[] audio = synthSong(34000, spans, 0.015);
        LyricAligner.VocalFeatures feat = LyricAligner.extractFeatures(audio);

        LyricsService.Lyrics lrc = new LyricsService.Lyrics(
            "Test Song", "Artist", 32, false,
            LyricsService.parseLrc(
                "[00:04.00]First line begins right here\n"
                    + "[00:09.00]Second line follows after pause\n"
                    + "[00:15.00]Third line keeps singing along\n"
                    + "[00:21.00]Fourth line hits the chorus\n"
                    + "[00:27.00]Fifth line ends the verse\n"),
            "", "lrclib");

        LyricsService.Lyrics aligned = LyricAligner.align(lrc, feat, null);
        assertTrue(aligned.acousticallyAligned, "should mark acousticallyAligned");
        assertTrue(Math.abs(aligned.alignedShiftMs - shiftMs) <= 220,
            "sub-5s offset must be recovered accurately, got " + aligned.alignedShiftMs);
        assertTrue(Math.abs(aligned.synced.get(0).timeMs - (4000 + shiftMs)) <= 240,
            "first line snapped near actual vocal entry, got " + aligned.synced.get(0).timeMs);
        assertTrue(!aligned.synced.get(0).words.isEmpty(),
            "word-level timings should be generated");
    }

    private static void testRecoversLargeIntroOffsetAndTempoSkew() {
        // Audio has +12.5s MV intro and plays at 1.015x tempo relative to LRC.
        int introMs = 12500;
        double tempo = 1.015;
        int[] lrcTimes = {5000, 11000, 17000, 24000, 31000, 38000};
        int[][] spans = new int[lrcTimes.length][2];
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < lrcTimes.length; i++) {
            int s = introMs + (int) Math.round(tempo * lrcTimes[i]);
            spans[i][0] = s;
            spans[i][1] = s + 2800;
            int min = lrcTimes[i] / 60000;
            int sec = (lrcTimes[i] % 60000) / 1000;
            sb.append(String.format("[%02d:%02d.00]Line number %d with vocal phrasing\n", min, sec, i + 1));
        }
        float[] audio = synthSong(56000, spans, 0.015);
        LyricAligner.VocalFeatures feat = LyricAligner.extractFeatures(audio);
        LyricsService.Lyrics lrc = new LyricsService.Lyrics(
            "MV Song", "Artist", 42, false, LyricsService.parseLrc(sb.toString()), "", "lrclib");

        LyricsService.Lyrics aligned = LyricAligner.align(lrc, feat, null);
        assertTrue(aligned.acousticallyAligned, "MV track should align");
        int lastAligned = aligned.synced.get(lrcTimes.length - 1).timeMs;
        int lastExpected = spans[lrcTimes.length - 1][0];
        assertTrue(Math.abs(lastAligned - lastExpected) <= 350,
            "last line should track MV intro + tempo skew, expected=" + lastExpected + " actual=" + lastAligned);
    }

    private static void testSpeedBasedWordAlignmentTracksAsymmetricVocalBursts() {
        // Single line at 2000..6200ms where word 1 ("Wait") is brief (2000..2350),
        // followed by a pause, then word 2 ("now") at 3600..4100, and word 3 ("sing") at 4300..5900.
        int[][] spans = {
            {2000, 2360},
            {3600, 4120},
            {4300, 5950},
            {7500, 9500},
            {11000, 13000},
        };
        float[] audio = synthSong(15000, spans, 0.01);
        LyricAligner.VocalFeatures feat = LyricAligner.extractFeatures(audio);
        LyricsService.Lyrics lrc = new LyricsService.Lyrics(
            "Pace", "Artist", 15, false,
            LyricsService.parseLrc(
                "[00:02.00]Wait now sing\n"
                    + "[00:07.50]Second verse phrase\n"
                    + "[00:11.00]Third verse phrase\n"),
            "", "lrclib");

        LyricsService.Lyrics aligned = LyricAligner.align(lrc, feat, null);
        List<LyricsService.Line.Word> words = aligned.synced.get(0).words;
        assertEqual(3, words.size(), "three words aligned");
        // Word 2 ("now") should jump across the 2360..3600 pause rather than starting at uniform ~3400 or earlier.
        assertTrue(words.get(1).timeMs >= 2900 && words.get(1).timeMs <= 3900,
            "second word should adapt to pause before burst at 3600ms, got " + words.get(1).timeMs);
        assertTrue(words.get(2).endMs >= 5200,
            "held final word should cover sustained vocal tail, got " + words.get(2).endMs);
    }

    private static void testSelectsBestMatchingAlternateFromAudio() {
        int[][] spans = {
            {12000, 14500},
            {18000, 20500},
            {24000, 26800},
            {30000, 32500},
        };
        float[] audio = synthSong(36000, spans, 0.015);
        LyricAligner.VocalFeatures feat = LyricAligner.extractFeatures(audio);

        // Bad alternate has completely different rhythm/gaps, good alternate matches 12s, 18s, 24s, 30s.
        LyricsService.Lyrics wrongAlt = new LyricsService.Lyrics(
            "Song", "Artist", 36, false,
            LyricsService.parseLrc(
                "[00:02.00]One\n[00:04.00]Two\n[00:06.00]Three\n[00:08.00]Four\n"),
            "", "lrclib");
        LyricsService.Lyrics rightAlt = new LyricsService.Lyrics(
            "Song", "Artist", 36, false,
            LyricsService.parseLrc(
                "[00:12.00]One line here\n[00:18.00]Two line here\n[00:24.00]Three line here\n[00:30.00]Four line here\n"),
            "", "lrclib");
        LyricsService.Lyrics bundle = wrongAlt.withAlternates(Arrays.asList(wrongAlt, rightAlt));

        LyricsService.Lyrics aligned = LyricAligner.align(bundle, feat, null);
        assertTrue(aligned.synced.get(0).text.contains("One line here"),
            "aligner should promote the alternate matching actual vocal phrasing");
    }

    private static void testPlainLyricsSkipInstrumentalGapAndPreserveTamilTokens() {
        int[][] spans = {
            {2000, 4500},
            {5000, 7500},
            // 5.5 second instrumental break from 7.5s to 13s
            {13000, 15500},
            {16000, 18500},
        };
        float[] audio = synthSong(21000, spans, 0.01);
        LyricAligner.VocalFeatures feat = LyricAligner.extractFeatures(audio);

        String plain = "சரவெடி ஆயிரம்\nஅடுத்த வரி\n\nமூன்றாவது வரி\nநான்காவது வரி";
        LyricsService.Lyrics plainOnly = new LyricsService.Lyrics(
            "Tamil", "Artist", 21, false, Collections.<LyricsService.Line>emptyList(), plain, "lrclib");

        LyricsService.Lyrics aligned = LyricAligner.align(plainOnly, feat, null);
        assertTrue(aligned.acousticallyAligned && aligned.hasSynced(),
            "plain lyrics should auto-align onto vocal regions");
        assertEqual(4, aligned.synced.size(), "four lines kept");
        assertTrue(aligned.synced.get(2).timeMs >= 11500,
            "third line should land after the instrumental gap (~13s), got " + aligned.synced.get(2).timeMs);
        assertEqual(2, aligned.synced.get(0).words.size(), "Tamil words tokenized cleanly");
    }

    private static void testRespectsStrongAcousticIntroHintOverSkitIntroNoise() {
        // Music video has spoken/skit activity during 0..48s before song starts at +50s.
        int introMs = 50000;
        int[][] spans = {
            {5000, 12000},   // MV spoken skit noise
            {20000, 34000},  // MV spoken skit noise
            {15000 + introMs, 18000 + introMs},
            {22000 + introMs, 25000 + introMs},
            {30000 + introMs, 33000 + introMs},
            {38000 + introMs, 41000 + introMs},
        };
        float[] audio = synthSong(100000, spans, 0.015);
        LyricAligner.VocalFeatures feat = LyricAligner.extractFeatures(audio);
        LyricsService.Lyrics lrc = new LyricsService.Lyrics(
            "MV Track", "Artist", 95, false,
            LyricsService.parseLrc(
                "[00:15.00]First sung line\n"
                    + "[00:22.00]Second sung line\n"
                    + "[00:30.00]Third sung line\n"
                    + "[00:38.00]Fourth sung line\n"),
            "", "lrclib");

        LyricsService.Lyrics aligned = LyricAligner.align(lrc, feat, Integer.valueOf(50190));
        assertTrue(Math.abs(aligned.alignedShiftMs - introMs) <= 2500,
            "strong acoustic intro hint (+50s) must anchor alignment instead of jumping to skit intro, got "
                + aligned.alignedShiftMs);
    }

    private static void testOutroTrimmedTrackWithSmallHintDoesNotJumpBackAcrossIntro() {
        // Simulates Oh Baby Girl: outro-trimmed audio (90s vs 122s LRC = -32s dur diff),
        // 26s flute/intro melody (modeled by low intro activity), vocals start at 26s, small verified hint -1854ms.
        int shiftMs = -1800;
        int[][] spans = {
            {4000, 14000},             // melodic flute intro activity
            {26000 + shiftMs, 29000 + shiftMs},
            {34000 + shiftMs, 37000 + shiftMs},
            {42000 + shiftMs, 45000 + shiftMs},
            {52000 + shiftMs, 55000 + shiftMs},
            {62000 + shiftMs, 65000 + shiftMs},
        };
        float[] audio = synthSong(90000, spans, 0.015);
        LyricAligner.VocalFeatures feat = LyricAligner.extractFeatures(audio);
        LyricsService.Lyrics lrc = new LyricsService.Lyrics(
            "Oh Baby Girl", "Hemachandra", 122, false,
            LyricsService.parseLrc(
                "[00:26.00]Hay pennae en pennae\n"
                    + "[00:34.00]Second line\n"
                    + "[00:42.00]Third line\n"
                    + "[00:52.00]Fourth line\n"
                    + "[01:02.00]Fifth line\n"),
            "", "lrclib");

        LyricsService.Lyrics aligned = LyricAligner.align(lrc, feat, Integer.valueOf(-1854));
        assertTrue(Math.abs(aligned.alignedShiftMs - shiftMs) <= 1500,
            "outro-trimmed track with small verified hint must stay near -1800ms, got " + aligned.alignedShiftMs);
    }

    private static void testFastModeAlignsShiftedVocalsAccurately() {
        int shiftMs = 3200;
        int[][] spans = {
            {4000 + shiftMs, 6400 + shiftMs},
            {10000 + shiftMs, 12800 + shiftMs},
            {17000 + shiftMs, 19500 + shiftMs},
            {24000 + shiftMs, 26600 + shiftMs},
        };
        float[] audio = synthSong(34000, spans, 0.015);
        LyricAligner.VocalFeatures feat = LyricAligner.extractFeatures(audio);
        LyricsService.Lyrics lrc = new LyricsService.Lyrics(
            "Concert Fast", "Artist", 30, false,
            LyricsService.parseLrc(
                "[00:04.00]First concert line\n"
                    + "[00:10.00]Second concert line\n"
                    + "[00:17.00]Third concert line\n"
                    + "[00:24.00]Fourth concert line\n"),
            "", "lrclib");
        LyricsService.Lyrics aligned = LyricAligner.alignFast(lrc, feat, null);
        assertTrue(aligned.acousticallyAligned && Math.abs(aligned.alignedShiftMs - shiftMs) <= 400,
            "fast mode alignment should lock within +/-400ms of true +3200ms shift, got " + aligned.alignedShiftMs);
    }

    private static void testPreservesFullLineCountAlternateAndAvoidsMatchingDurBarAlias() {
        // Periodic 5s vocal bursts spanning 45s matching both studio duration (45s) and 5s bar rhythm.
        int[][] spans = {
            {5000, 7200},
            {10000, 12200},
            {15000, 17200},
            {20000, 22200},
            {25000, 27200},
            {30000, 32200},
            {35000, 37200},
            {40000, 42200},
        };
        float[] audio = synthSong(45000, spans, 0.015);
        LyricAligner.VocalFeatures feat = LyricAligner.extractFeatures(audio);
        LyricsService.Lyrics full = new LyricsService.Lyrics(
            "Periodic", "Artist", 45, false,
            LyricsService.parseLrc(
                "[00:05.00]Line 1\n[00:10.00]Line 2\n[00:15.00]Line 3\n[00:20.00]Line 4\n"
                    + "[00:25.00]Line 5\n[00:30.00]Line 6\n[00:35.00]Line 7\n[00:40.00]Line 8\n"),
            "", "lrclib");
        LyricsService.Lyrics sparseAlt = new LyricsService.Lyrics(
            "Periodic", "Artist", 45, false,
            LyricsService.parseLrc(
                "[00:10.00]Only chorus 2\n[00:20.00]Only chorus 4\n[00:30.00]Only chorus 6\n"),
            "", "lrclib");
        LyricsService.Lyrics aligned = LyricAligner.align(
            full.withAlternates(Arrays.asList(full, sparseAlt)), feat, null);
        assertEqual(8, aligned.synced.size(),
            "aligner must keep complete 8-line lyrics over incomplete 3-line sparse subset");
        assertTrue(Math.abs(aligned.alignedShiftMs) <= 600,
            "matching duration periodic song must stay anchored near 0ms instead of jumping +/-5s bar alias, got "
                + aligned.alignedShiftMs);
    }

    private static void testOutroExtendedAudioDoesNotShiftLyricsIntoMiddle() {
        // Vocals start near 1s and align cleanly at 0ms, while audio has an extra +12s outro tail
        // (54s audio vs 42s LRC) — aligner must NOT invent a +12s intro shift just to match durations.
        int[][] spans = {
            {1000, 3600},
            {7000, 9600},
            {14000, 16600},
            {21000, 23600},
            {28000, 30600},
            {35000, 37600},
        };
        float[] audio = synthSong(54000, spans, 0.015);
        LyricAligner.VocalFeatures feat = LyricAligner.extractFeatures(audio);
        LyricsService.Lyrics lrc = new LyricsService.Lyrics(
            "OutroExtended", "Artist", 42, false,
            LyricsService.parseLrc(
                "[00:01.00]Line one starts early\n[00:07.00]Line two follows cleanly\n"
                    + "[00:14.00]Line three stays aligned\n[00:21.00]Line four stays aligned\n"
                    + "[00:28.00]Line five stays aligned\n[00:35.00]Line six finishes\n"),
            "", "lrclib");
        LyricsService.Lyrics aligned = LyricAligner.alignFast(lrc, feat, null);
        assertTrue(Math.abs(aligned.alignedShiftMs) <= 600,
            "outro-extended audio must stay near 0ms instead of shifting +12s into middle, got "
                + aligned.alignedShiftMs);
    }

    private static void assertTrue(boolean cond, String message) {
        if (!cond) throw new AssertionError(message);
    }

    private static void assertEqual(Object expected, Object actual, String message) {
        if (expected == null ? actual != null : !expected.equals(actual)) {
            throw new AssertionError(message + ": expected=" + expected + " actual=" + actual);
        }
    }
}
