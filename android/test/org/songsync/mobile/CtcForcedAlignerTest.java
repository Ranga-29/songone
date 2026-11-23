package org.songsync.mobile;

import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

/** Unit tests for CtcForcedAligner (G2P phoneme mapping, logSoftmax, and Constrained CTC Viterbi). */
public final class CtcForcedAlignerTest {
    public static void main(String[] args) throws Exception {
        String vocabJson = new String(
            Files.readAllBytes(Paths.get(".venv/android-onnx/vocab.json")), "UTF-8");
        Map<String, Integer> vocab = CtcForcedAligner.parseVocab(vocabJson);
        check(vocab.size() == 230, "Expected 230 IPA tokens, got " + vocab.size());

        // Verify Tamil, Devanagari, and English phoneme group extraction.
        List<CtcForcedAligner.WordPhonemes> tamilWords = CtcForcedAligner.tokenizeLineToPhonemes(
            "என் இதயம் உடைத்தாய் நொருங்கவே", vocab);
        check(tamilWords.size() == 4, "Expected 4 Tamil words, got " + tamilWords.size());
        for (CtcForcedAligner.WordPhonemes wp : tamilWords) {
            check(!wp.phonemeGroups.isEmpty(), "Empty phonemes for Tamil word: " + wp.text);
        }

        List<CtcForcedAligner.WordPhonemes> hindiWords = CtcForcedAligner.tokenizeLineToPhonemes(
            "दिल होते जो मेरे सीने में दो", vocab);
        check(hindiWords.size() == 7, "Expected 7 Hindi words, got " + hindiWords.size());

        List<CtcForcedAligner.WordPhonemes> enWords = CtcForcedAligner.tokenizeLineToPhonemes(
            "Hosanna in the highest", vocab);
        check(enWords.size() == 4, "Expected 4 English words, got " + enWords.size());

        // Verify logSoftmax sums to 1.0 in probability space.
        float[] logits = new float[230];
        logits[5] = 12.0f;
        float[] logP = CtcForcedAligner.logSoftmax(logits);
        double probSum = 0.0;
        for (float v : logP) probSum += Math.exp(v);
        check(Math.abs(probSum - 1.0) < 1e-4, "logSoftmax probabilities must sum to 1.0");

        // Synthetic CTC alignment test:
        // Place "en" around frames 10..20 (300..600ms) and "idayam" around frames 35..55 (1050..1650ms).
        int totalFrames = 80;
        float[][] simLogProbs = new float[totalFrames][230];
        for (int t = 0; t < totalFrames; t++) {
            Arrays.fill(simLogProbs[t], -12.0f);
            simLogProbs[t][0] = -0.05f; // high blank probability everywhere else
        }
        List<CtcForcedAligner.WordPhonemes> twoWords = CtcForcedAligner.tokenizeLineToPhonemes(
            "en idayam", vocab);
        check(twoWords.size() == 2, "Expected 2 words");

        // Paint word 0 ("en") across frames 10..19, word 1 ("idayam") across frames 35..54.
        paintWord(simLogProbs, 10, 19, twoWords.get(0));
        paintWord(simLogProbs, 35, 54, twoWords.get(1));

        List<LyricsService.Line> lines = Arrays.asList(
            new LyricsService.Line(200, 2000, "en idayam", java.util.Collections.<LyricsService.Line.Word>emptyList())
        );
        // Call alignLineWindow directly since global alignLyrics reads static vocabMap.
        CtcForcedAligner.AlignedResult res = alignWithVocab(simLogProbs, 0, totalFrames, twoWords);
        check(res != null && res.lines.size() == 1, "Expected 1 aligned line");
        List<LyricsService.Line.Word> wOut = res.lines.get(0).words;
        check(wOut.size() == 2, "Expected 2 aligned words");
        check(Math.abs(wOut.get(0).timeMs - 300) <= 90,
            "Word 0 should start near 300ms, got " + wOut.get(0).timeMs);
        check(Math.abs(wOut.get(1).timeMs - 1050) <= 90,
            "Word 1 should start near 1050ms, got " + wOut.get(1).timeMs);
        System.out.println("CtcForcedAlignerTest passed.");
    }

    private static CtcForcedAligner.AlignedResult alignWithVocab(
        float[][] logProbs, int startF, int endF, List<CtcForcedAligner.WordPhonemes> words
    ) {
        // Test alignLineWindow directly.
        try {
            java.lang.reflect.Method m = CtcForcedAligner.class.getDeclaredMethod(
                "alignLineWindow", float[][].class, int.class, int.class, List.class);
            m.setAccessible(true);
            Object alignedLine = m.invoke(null, logProbs, startF, endF, words);
            java.lang.reflect.Field wf = alignedLine.getClass().getDeclaredField("words");
            wf.setAccessible(true);
            @SuppressWarnings("unchecked")
            List<LyricsService.Line.Word> wordOut = (List<LyricsService.Line.Word>) wf.get(alignedLine);
            LyricsService.Line line = new LyricsService.Line(
                wordOut.get(0).timeMs, wordOut.get(wordOut.size() - 1).endMs, "en idayam", wordOut);
            return new CtcForcedAligner.AlignedResult(Arrays.asList(line), 0.0);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    private static void paintWord(
        float[][] logP, int startF, int endF, CtcForcedAligner.WordPhonemes wp
    ) {
        int nPh = wp.phonemeGroups.size();
        int span = endF - startF + 1;
        for (int i = 0; i < nPh; i++) {
            int f = startF + (i * span) / nPh;
            int id = wp.phonemeGroups.get(i)[0];
            logP[f][0] = -8.0f;
            logP[f][id] = -0.05f;
        }
    }

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError(msg);
    }
}
