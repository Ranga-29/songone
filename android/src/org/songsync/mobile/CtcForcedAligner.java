package org.songsync.mobile;

import android.content.Context;
import android.content.res.AssetManager;

import ai.onnxruntime.OnnxTensor;
import ai.onnxruntime.OrtEnvironment;
import ai.onnxruntime.OrtSession;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.FloatBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.BooleanSupplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * On-device universal phoneme CTC forced aligner powered by ONNX Runtime + Allosaurus (230 IPA tokens).
 * Extracts 16 kHz center-channel vocals from decoded audio, runs batched 30s LSTM-CTC inference,
 * and runs Constrained Viterbi alignment against Tamil, Hindi (Devanagari), and English lyrics.
 */
final class CtcForcedAligner {
    static final int SAMPLE_RATE = 16000;
    static final int FRAME_MS = 30;
    static final int SAMPLES_PER_FRAME = 480; // 30 ms @ 16 kHz
    static final int CHUNK_FRAMES = 1000;     // 30 s per chunk
    static final int CHUNK_SAMPLES = CHUNK_FRAMES * SAMPLES_PER_FRAME;
    static final int NUM_TOKENS = 230;
    static final int BLANK_ID = 0;

    private static volatile boolean initialized;
    private static volatile boolean initFailed;
    private static OrtEnvironment ortEnv;
    private static OrtSession ortSession;
    private static Map<String, Integer> vocabMap = Collections.emptyMap();

    static final class WordPhonemes {
        final String text;
        final int startChar;
        final int endChar;
        final List<int[]> phonemeGroups;

        WordPhonemes(String text, int startChar, int endChar, List<int[]> phonemeGroups) {
            this.text = text;
            this.startChar = startChar;
            this.endChar = endChar;
            this.phonemeGroups = phonemeGroups;
        }
    }

    static final class AlignedResult {
        final List<LyricsService.Line> lines;
        final double meanLogProb;

        AlignedResult(List<LyricsService.Line> lines, double meanLogProb) {
            this.lines = lines;
            this.meanLogProb = meanLogProb;
        }
    }

    static synchronized void init(Context context) {
        if (initialized || initFailed || context == null) return;
        try {
            AssetManager assets = context.getApplicationContext().getAssets();
            String vocabJson = readAssetText(assets, "ctc/vocab.json");
            vocabMap = parseVocab(vocabJson);
            byte[] modelBytes = readAssetBytes(assets, "ctc/allosaurus.onnx");
            ortEnv = OrtEnvironment.getEnvironment();
            OrtSession.SessionOptions opts = new OrtSession.SessionOptions();
            opts.setIntraOpNumThreads(Math.max(2, Math.min(4, Runtime.getRuntime().availableProcessors() / 2)));
            ortSession = ortEnv.createSession(modelBytes, opts);
            initialized = true;
        } catch (Throwable err) {
            initFailed = true;
            vocabMap = Collections.emptyMap();
        }
    }

    static boolean isAvailable() {
        return initialized && ortSession != null && !vocabMap.isEmpty();
    }

    static Map<String, Integer> parseVocab(String jsonText) {
        Map<String, Integer> map = new HashMap<>();
        int vIdx = jsonText.indexOf("\"vocab\"");
        String body = vIdx >= 0 ? jsonText.substring(vIdx) : jsonText;
        Matcher m = Pattern.compile("\"((?:\\\\.|[^\"\\\\])*)\"\\s*:\\s*(\\d+)").matcher(body);
        while (m.find()) {
            String key = unescapeJson(m.group(1));
            int id = Integer.parseInt(m.group(2));
            map.put(key, Integer.valueOf(id));
        }
        return Collections.unmodifiableMap(map);
    }

    private static String unescapeJson(String s) {
        if (s.indexOf('\\') < 0) return s;
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\\' && i + 1 < s.length()) {
                char next = s.charAt(++i);
                if (next == 'u' && i + 4 < s.length()) {
                    sb.append((char) Integer.parseInt(s.substring(i + 1, i + 5), 16));
                    i += 4;
                } else {
                    sb.append(next);
                }
            } else {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    static float[][] computeLogProbs(AudioInput.Decoded decoded, BooleanSupplier active) {
        if (!isAvailable() || decoded == null || decoded.pcmChunks == null || decoded.totalFrames <= 0) {
            return null;
        }
        float[] mono16k = extractCenter16k(decoded);
        if (mono16k.length < SAMPLES_PER_FRAME) return null;

        int totalFrames = mono16k.length / SAMPLES_PER_FRAME;
        float[][] out = new float[totalFrames][];
        int frameOffset = 0;

        for (int startSample = 0; startSample < mono16k.length; startSample += CHUNK_SAMPLES) {
            if (active != null && !active.getAsBoolean()) return null;
            int len = Math.min(CHUNK_SAMPLES, mono16k.length - startSample);
            if (len < SAMPLES_PER_FRAME) break;
            // Pad tail chunk to a clean multiple of SAMPLES_PER_FRAME.
            int chunkFrames = len / SAMPLES_PER_FRAME;
            int paddedLen = chunkFrames * SAMPLES_PER_FRAME;
            FloatBuffer fb = FloatBuffer.wrap(mono16k, startSample, paddedLen);
            long[] shape = new long[]{1L, (long) paddedLen};
            try (OnnxTensor inputTensor = OnnxTensor.createTensor(ortEnv, fb, shape);
                 OrtSession.Result result = ortSession.run(
                     Collections.singletonMap("wav", inputTensor))) {
                float[][][] logits = (float[][][]) result.get(0).getValue();
                float[][] seq = logits[0];
                int copyCount = Math.min(seq.length, totalFrames - frameOffset);
                for (int t = 0; t < copyCount; t++) {
                    out[frameOffset + t] = logSoftmax(seq[t]);
                }
                frameOffset += copyCount;
            } catch (Throwable err) {
                return null;
            }
        }
        if (frameOffset < totalFrames) {
            return Arrays.copyOf(out, frameOffset);
        }
        return out;
    }

    static float[] extractCenter16k(AudioInput.Decoded decoded) {
        int srcRate = decoded.sampleRate > 0 ? decoded.sampleRate : 44100;
        int totalSrc = decoded.totalFrames;
        int outLen = (int) Math.floor((double) totalSrc * SAMPLE_RATE / srcRate);
        if (outLen <= 0) return new float[0];
        float[] out = new float[outLen];
        double step = (double) srcRate / SAMPLE_RATE;

        // 1st-order high-pass at ~140 Hz (at 16 kHz) to attenuate kick/bass rumble while keeping vocals.
        final double alpha = 0.946;
        double prevX = 0.0;
        double prevY = 0.0;
        for (int i = 0; i < outLen; i++) {
            double srcPos = i * step;
            int idx0 = Math.min(totalSrc - 1, (int) srcPos);
            int idx1 = Math.min(totalSrc - 1, idx0 + 1);
            double frac = srcPos - idx0;
            double s0 = centerSample(decoded, idx0);
            double s1 = centerSample(decoded, idx1);
            double x = s0 + frac * (s1 - s0);
            double y = alpha * (prevY + x - prevX);
            prevX = x;
            prevY = y;
            out[i] = (float) y;
        }
        return out;
    }

    private static double centerSample(AudioInput.Decoded decoded, int frame) {
        if (decoded.channels <= 1) {
            return decoded.sampleAt(frame, 0) / 32768.0;
        }
        double l = decoded.sampleAt(frame, 0) / 32768.0;
        double r = decoded.sampleAt(frame, 1) / 32768.0;
        return 0.5 * (l + r);
    }

    static float[] logSoftmax(float[] logits) {
        int n = logits.length;
        float max = Float.NEGATIVE_INFINITY;
        for (int i = 0; i < n; i++) {
            if (logits[i] > max) max = logits[i];
        }
        double sum = 0.0;
        for (int i = 0; i < n; i++) {
            sum += Math.exp(logits[i] - max);
        }
        float logZ = (float) (max + Math.log(sum));
        float[] out = new float[n];
        for (int i = 0; i < n; i++) {
            out[i] = logits[i] - logZ;
        }
        return out;
    }

    static AlignedResult alignLyrics(
        List<LyricsService.Line> lines,
        float[][] logProbs,
        int durationMs
    ) {
        if (lines == null || lines.isEmpty() || logProbs == null || logProbs.length < 4) {
            return null;
        }
        int totalFrames = logProbs.length;
        int nLines = lines.size();
        List<LyricsService.Line> out = new ArrayList<>(nLines);

        double totalScore = 0.0;
        int scoredLines = 0;
        int prevLineEndFrame = 0;

        for (int i = 0; i < nLines; i++) {
            LyricsService.Line orig = lines.get(i);
            if ("♪".equals(orig.text) || orig.text.trim().isEmpty()) {
                out.add(orig);
                continue;
            }
            List<WordPhonemes> wordList = tokenizeLineToPhonemes(orig.text, vocabMap);
            if (wordList.isEmpty()) {
                out.add(orig);
                continue;
            }
            int nextNomMs = durationMs > 0 ? durationMs : totalFrames * FRAME_MS;
            for (int j = i + 1; j < nLines; j++) {
                if (lines.get(j).timeMs > orig.timeMs) {
                    nextNomMs = lines.get(j).timeMs;
                    break;
                }
            }
            int nomEndMs = orig.endTimeMs > orig.timeMs ? orig.endTimeMs : nextNomMs;
            int padBeforeFrames = 20; // 600 ms before nominal start
            int padAfterFrames = 16;  // 480 ms after nominal end
            int winStart = Math.max(prevLineEndFrame, (orig.timeMs / FRAME_MS) - padBeforeFrames);
            int winEnd = Math.min(totalFrames, (nomEndMs / FRAME_MS) + padAfterFrames);
            if (winEnd - winStart < 4) {
                out.add(orig);
                continue;
            }

            AlignedLine aligned = alignLineWindow(logProbs, winStart, winEnd, wordList);
            if (aligned == null || aligned.words.isEmpty()) {
                out.add(orig);
                continue;
            }
            int lineStartMs = aligned.words.get(0).timeMs;
            int lineEndMs = aligned.words.get(aligned.words.size() - 1).endMs;
            prevLineEndFrame = Math.max(prevLineEndFrame, lineEndMs / FRAME_MS);
            out.add(new LyricsService.Line(lineStartMs, lineEndMs, orig.text, aligned.words));
            totalScore += aligned.avgFrameLogProb;
            scoredLines++;
        }

        if (scoredLines == 0) return null;
        return new AlignedResult(out, totalScore / scoredLines);
    }

    private static final class AlignedLine {
        final List<LyricsService.Line.Word> words;
        final double avgFrameLogProb;

        AlignedLine(List<LyricsService.Line.Word> words, double avgFrameLogProb) {
            this.words = words;
            this.avgFrameLogProb = avgFrameLogProb;
        }
    }

    static AlignedLine alignLineWindow(
        float[][] logProbs,
        int winStart,
        int winEnd,
        List<WordPhonemes> wordList
    ) {
        List<int[]> flatPhonemes = new ArrayList<>();
        int[] wordStartPhoneme = new int[wordList.size()];
        int[] wordEndPhoneme = new int[wordList.size()];
        for (int w = 0; w < wordList.size(); w++) {
            wordStartPhoneme[w] = flatPhonemes.size();
            flatPhonemes.addAll(wordList.get(w).phonemeGroups);
            wordEndPhoneme[w] = flatPhonemes.size() - 1;
        }
        int m = flatPhonemes.size();
        int tLen = winEnd - winStart;
        if (m == 0 || tLen < m) {
            return null;
        }

        // Standard CTC forced-alignment graph: 2*m + 1 states (even = blank, odd = phoneme).
        int numStates = 2 * m + 1;
        double[] prevDp = new double[numStates];
        double[] curDp = new double[numStates];
        int[][] back = new int[tLen][numStates];
        Arrays.fill(prevDp, Double.NEGATIVE_INFINITY);
        prevDp[0] = logProbs[winStart][BLANK_ID];
        prevDp[1] = maxGroupLogProb(logProbs[winStart], flatPhonemes.get(0));

        for (int t = 1; t < tLen; t++) {
            float[] frameLogP = logProbs[winStart + t];
            Arrays.fill(curDp, Double.NEGATIVE_INFINITY);
            for (int s = 0; s < numStates; s++) {
                double bestPrev = prevDp[s];
                int bestP = s;
                if (s > 0 && prevDp[s - 1] > bestPrev) {
                    bestPrev = prevDp[s - 1];
                    bestP = s - 1;
                }
                if ((s & 1) == 1 && s >= 3) {
                    int curPh = (s - 1) >> 1;
                    int prevPh = (s - 3) >> 1;
                    if (!Arrays.equals(flatPhonemes.get(curPh), flatPhonemes.get(prevPh))
                        && prevDp[s - 2] > bestPrev) {
                        bestPrev = prevDp[s - 2];
                        bestP = s - 2;
                    }
                }
                if (!Double.isFinite(bestPrev)) continue;
                double emit = ((s & 1) == 0)
                    ? frameLogP[BLANK_ID]
                    : maxGroupLogProb(frameLogP, flatPhonemes.get((s - 1) >> 1));
                curDp[s] = bestPrev + emit;
                back[t][s] = bestP;
            }
            double[] tmp = prevDp;
            prevDp = curDp;
            curDp = tmp;
        }

        int finalState = prevDp[numStates - 1] >= prevDp[numStates - 2]
            ? numStates - 1 : numStates - 2;
        double bestTotal = prevDp[finalState];
        if (!Double.isFinite(bestTotal)) return null;

        int[] path = new int[tLen];
        int st = finalState;
        for (int t = tLen - 1; t >= 0; t--) {
            path[t] = st;
            if (t > 0) st = back[t][st];
        }

        int[] phFirstFrame = new int[m];
        int[] phLastFrame = new int[m];
        Arrays.fill(phFirstFrame, -1);
        Arrays.fill(phLastFrame, -1);
        for (int t = 0; t < tLen; t++) {
            int s = path[t];
            if ((s & 1) == 1) {
                int ph = (s - 1) >> 1;
                if (phFirstFrame[ph] < 0) phFirstFrame[ph] = winStart + t;
                phLastFrame[ph] = winStart + t;
            }
        }

        List<LyricsService.Line.Word> alignedWords = new ArrayList<>(wordList.size());
        int prevEndMs = winStart * FRAME_MS;
        for (int w = 0; w < wordList.size(); w++) {
            WordPhonemes wp = wordList.get(w);
            int p0 = wordStartPhoneme[w];
            int p1 = wordEndPhoneme[w];
            int fStart = phFirstFrame[p0];
            int fEnd = phLastFrame[p1];
            if (fStart < 0) fStart = prevEndMs / FRAME_MS;
            if (fEnd < fStart) fEnd = fStart + 1;
            int wStartMs = Math.max(prevEndMs, fStart * FRAME_MS);
            int wEndMs = Math.max(wStartMs + 40, (fEnd + 1) * FRAME_MS);
            alignedWords.add(new LyricsService.Line.Word(wStartMs, wEndMs, wp.startChar, wp.endChar));
            prevEndMs = wEndMs;
        }
        return new AlignedLine(alignedWords, bestTotal / tLen);
    }

    private static double maxGroupLogProb(float[] frameLogP, int[] group) {
        double best = Double.NEGATIVE_INFINITY;
        for (int id : group) {
            if (id >= 0 && id < frameLogP.length && frameLogP[id] > best) {
                best = frameLogP[id];
            }
        }
        return Double.isFinite(best) ? best : -15.0;
    }

    static List<WordPhonemes> tokenizeLineToPhonemes(String text, Map<String, Integer> vocab) {
        if (text == null || text.isEmpty() || vocab == null || vocab.isEmpty()) {
            return Collections.emptyList();
        }
        List<WordPhonemes> out = new ArrayList<>();
        int n = text.length();
        int i = 0;
        while (i < n) {
            while (i < n && !isWordChar(text.charAt(i))) i++;
            if (i >= n) break;
            int start = i;
            while (i < n && isWordChar(text.charAt(i))) i++;
            String word = text.substring(start, i);
            List<int[]> groups = wordToPhonemeGroups(word, vocab);
            if (!groups.isEmpty()) {
                out.add(new WordPhonemes(word, start, i, groups));
            }
        }
        return out;
    }

    private static boolean isWordChar(char c) {
        return Character.isLetterOrDigit(c) || c == '\'' || c == '’'
            || (c >= 0x0900 && c <= 0x0D7F); // Indic combining marks & vowel signs
    }

    static List<int[]> wordToPhonemeGroups(String word, Map<String, Integer> vocab) {
        List<int[]> out = new ArrayList<>();
        boolean hasTamil = false;
        boolean hasDeva = false;
        for (int i = 0; i < word.length(); i++) {
            char c = word.charAt(i);
            if (c >= 0x0B80 && c <= 0x0BFF) hasTamil = true;
            else if (c >= 0x0900 && c <= 0x097F) hasDeva = true;
        }
        if (hasTamil) {
            tamilToPhonemes(word, vocab, out);
        } else if (hasDeva) {
            devanagariToPhonemes(word, vocab, out);
        } else {
            latinToPhonemes(word.toLowerCase(Locale.ROOT), vocab, out);
        }
        return out;
    }

    private static void tamilToPhonemes(String word, Map<String, Integer> vocab, List<int[]> out) {
        int n = word.length();
        for (int i = 0; i < n; i++) {
            char c = word.charAt(i);
            boolean nextPulli = (i + 1 < n && word.charAt(i + 1) == '\u0BCD');
            boolean nextMatra = (i + 1 < n && word.charAt(i + 1) >= '\u0BBE' && word.charAt(i + 1) <= '\u0BCC');
            String[] cons = tamilConsonant(c);
            if (cons != null) {
                addGroup(out, vocab, cons);
                if (!nextPulli && !nextMatra) {
                    addGroup(out, vocab, new String[]{"a", "ʌ", "ə", "ɐ"});
                }
                continue;
            }
            String[] vow = tamilVowel(c);
            if (vow != null) {
                addGroup(out, vocab, vow);
            }
        }
    }

    private static String[] tamilConsonant(char c) {
        switch (c) {
            case 'க': return new String[]{"k", "ɡ", "h", "x", "kʰ"};
            case 'ங': return new String[]{"ŋ", "n", "ɴ"};
            case 'ச': return new String[]{"t͡ʃ", "tʃ", "s", "ʃ", "d͡ʒ", "ɕ"};
            case 'ஜ': return new String[]{"d͡ʒ", "dʒ", "z", "j"};
            case 'ஞ': return new String[]{"ɲ", "n", "nj"};
            case 'ட': return new String[]{"ʈ", "ɖ̤", "d", "t", "ɽ", "ɾ"};
            case 'ண': return new String[]{"ɳ", "n", "ɴ"};
            case 'த': return new String[]{"t̪", "d̪", "ð", "t", "d", "ɾ"};
            case 'ந': case 'ன': return new String[]{"n", "n̪", "ɴ", "ɳ"};
            case 'ப': return new String[]{"p", "b", "pʰ", "f"};
            case 'ம': return new String[]{"m", "ɱ"};
            case 'ய': return new String[]{"j", "ʝ", "i"};
            case 'ர': case 'ற': return new String[]{"ɾ", "r", "ʁ", "ɽ", "t"};
            case 'ல': case 'ள': return new String[]{"l", "l̪", "ɫ", "ɭ"};
            case 'ழ': return new String[]{"ɻ", "ʐ", "j", "l"};
            case 'வ': return new String[]{"ʋ", "v", "w", "β"};
            case 'ஷ': case 'ஶ': return new String[]{"ʃ", "ʂ", "s"};
            case 'ஸ': return new String[]{"s", "z"};
            case 'ஹ': return new String[]{"h", "ɦ", "x"};
            default: return null;
        }
    }

    private static String[] tamilVowel(char c) {
        switch (c) {
            case 'அ': return new String[]{"a", "ʌ", "ɐ", "ə"};
            case 'ஆ': case '\u0BBE': return new String[]{"aː", "a", "ɑ", "ɒ"};
            case 'இ': case '\u0BBF': return new String[]{"i", "ɪ", "e"};
            case 'ஈ': case '\u0BC0': return new String[]{"iː", "i", "ɪ"};
            case 'உ': case '\u0BC1': return new String[]{"u", "ʊ", "uə", "ɯ"};
            case 'ஊ': case '\u0BC2': return new String[]{"uː", "u", "ʊ"};
            case 'எ': case '\u0BC6': return new String[]{"e", "ɛ", "e̞"};
            case 'ஏ': case '\u0BC7': return new String[]{"eː", "e", "ɛ"};
            case 'ஐ': case '\u0BC8': return new String[]{"a", "i", "j", "ai"};
            case 'ஒ': case '\u0BCA': return new String[]{"o", "ɔ", "o̞"};
            case 'ஓ': case '\u0BCB': return new String[]{"oː", "o", "ɔ"};
            case 'ஔ': case '\u0BCC': return new String[]{"a", "u", "w"};
            default: return null;
        }
    }

    private static void devanagariToPhonemes(String word, Map<String, Integer> vocab, List<int[]> out) {
        int n = word.length();
        for (int i = 0; i < n; i++) {
            char c = word.charAt(i);
            boolean nextHalant = (i + 1 < n && word.charAt(i + 1) == '\u094D');
            boolean nextMatra = (i + 1 < n && word.charAt(i + 1) >= '\u093E' && word.charAt(i + 1) <= '\u094C');
            String[] cons = devaConsonant(c);
            if (cons != null) {
                addGroup(out, vocab, cons);
                if (!nextHalant && !nextMatra && i + 1 < n) {
                    addGroup(out, vocab, new String[]{"ə", "a", "ʌ", "ɐ"});
                }
                continue;
            }
            String[] vow = devaVowel(c);
            if (vow != null) {
                addGroup(out, vocab, vow);
            }
        }
    }

    private static String[] devaConsonant(char c) {
        switch (c) {
            case 'क': case 'ख': return new String[]{"k", "kʰ", "ɡ"};
            case 'ग': case 'घ': return new String[]{"ɡ", "ɡ̤", "k"};
            case 'च': case 'छ': return new String[]{"t͡ʃ", "tʃ", "ɕ"};
            case 'ज': case 'झ': return new String[]{"d͡ʒ", "dʒ", "z"};
            case 'ट': case 'ठ': return new String[]{"ʈ", "t", "tʰ"};
            case 'ड': case 'ढ': case '\u095C': return new String[]{"ɖ̤", "d", "ɽ", "ɾ"};
            case 'त': case 'थ': return new String[]{"t̪", "t̪ʰ", "t"};
            case 'द': case 'ध': return new String[]{"d̪", "d", "ð"};
            case 'न': case 'ण': case 'ं': return new String[]{"n", "n̪", "ɳ", "ɴ"};
            case 'प': case 'फ': return new String[]{"p", "pʰ", "f"};
            case 'ब': case 'भ': return new String[]{"b", "b̤", "p"};
            case 'म': return new String[]{"m", "ɱ"};
            case 'य': return new String[]{"j", "ʝ", "i"};
            case 'र': return new String[]{"ɾ", "r", "ʁ"};
            case 'ल': return new String[]{"l", "l̪", "ɫ"};
            case 'व': return new String[]{"ʋ", "v", "w"};
            case 'श': case 'ष': return new String[]{"ʃ", "ʂ", "s"};
            case 'स': return new String[]{"s", "z"};
            case 'ह': return new String[]{"h", "ɦ"};
            default: return null;
        }
    }

    private static String[] devaVowel(char c) {
        switch (c) {
            case 'अ': return new String[]{"ə", "a", "ʌ"};
            case 'आ': case 'ा': return new String[]{"aː", "a", "ɑ"};
            case 'इ': case 'ि': return new String[]{"i", "ɪ"};
            case 'ई': case 'ी': return new String[]{"iː", "i"};
            case 'उ': case 'ु': return new String[]{"u", "ʊ"};
            case 'ऊ': case 'ू': return new String[]{"uː", "u"};
            case 'ए': case 'े': return new String[]{"e", "eː", "ɛ"};
            case 'ऐ': case 'ै': return new String[]{"ɛ", "æ", "e"};
            case 'ओ': case 'ो': return new String[]{"o", "oː", "ɔ"};
            case 'औ': case 'ौ': return new String[]{"ɔ", "o", "a"};
            default: return null;
        }
    }

    private static void latinToPhonemes(String word, Map<String, Integer> vocab, List<int[]> out) {
        int n = word.length();
        for (int i = 0; i < n; i++) {
            char c = word.charAt(i);
            char next = i + 1 < n ? word.charAt(i + 1) : 0;
            if (c == 'c' && next == 'h') {
                addGroup(out, vocab, new String[]{"t͡ʃ", "tʃ", "ʃ"});
                i++;
            } else if (c == 's' && next == 'h') {
                addGroup(out, vocab, new String[]{"ʃ", "ʂ", "s"});
                i++;
            } else if (c == 't' && next == 'h') {
                addGroup(out, vocab, new String[]{"θ", "ð", "t̪", "d̪"});
                i++;
            } else if (c == 'n' && next == 'g') {
                addGroup(out, vocab, new String[]{"ŋ", "n", "ɡ"});
                i++;
            } else if (c == 'o' && next == 'o') {
                addGroup(out, vocab, new String[]{"uː", "u", "ʊ"});
                i++;
            } else if (c == 'e' && next == 'e') {
                addGroup(out, vocab, new String[]{"iː", "i", "ɪ"});
                i++;
            } else {
                String[] s = latinSingle(c);
                if (s != null) addGroup(out, vocab, s);
            }
        }
    }

    private static String[] latinSingle(char c) {
        switch (c) {
            case 'a': return new String[]{"a", "æ", "ɑ", "ʌ", "ə", "e"};
            case 'b': return new String[]{"b", "p"};
            case 'c': return new String[]{"k", "s"};
            case 'd': return new String[]{"d", "d̪", "ɾ"};
            case 'e': return new String[]{"e", "ɛ", "ə", "i"};
            case 'f': return new String[]{"f", "v"};
            case 'g': return new String[]{"ɡ", "d͡ʒ", "k"};
            case 'h': return new String[]{"h", "ɦ"};
            case 'i': return new String[]{"i", "ɪ", "a"};
            case 'j': return new String[]{"d͡ʒ", "dʒ", "j"};
            case 'k': return new String[]{"k", "kʰ", "ɡ"};
            case 'l': return new String[]{"l", "ɫ"};
            case 'm': return new String[]{"m", "ɱ"};
            case 'n': return new String[]{"n", "n̪", "ŋ"};
            case 'o': return new String[]{"o", "ɔ", "ɒ", "ʌ", "u"};
            case 'p': return new String[]{"p", "pʰ", "b"};
            case 'q': return new String[]{"k", "q"};
            case 'r': return new String[]{"ɹ", "ɾ", "r", "ʁ"};
            case 's': return new String[]{"s", "z", "ʃ"};
            case 't': return new String[]{"t", "tʰ", "t̪", "ɾ"};
            case 'u': return new String[]{"u", "ʊ", "ʌ", "ju"};
            case 'v': return new String[]{"v", "ʋ", "f"};
            case 'w': return new String[]{"w", "ʋ", "u"};
            case 'x': return new String[]{"k", "s"};
            case 'y': return new String[]{"j", "i", "ɪ"};
            case 'z': return new String[]{"z", "s"};
            default: return null;
        }
    }

    private static void addGroup(List<int[]> out, Map<String, Integer> vocab, String[] candidates) {
        int[] ids = new int[candidates.length];
        int count = 0;
        for (String tok : candidates) {
            Integer id = vocab.get(tok);
            if (id != null && id.intValue() > 0) {
                ids[count++] = id.intValue();
            }
        }
        if (count > 0) {
            out.add(count == ids.length ? ids : Arrays.copyOf(ids, count));
        }
    }

    private static String readAssetText(AssetManager assets, String path) throws IOException {
        return new String(readAssetBytes(assets, path), "UTF-8");
    }

    private static byte[] readAssetBytes(AssetManager assets, String path) throws IOException {
        try (InputStream in = assets.open(path);
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buf = new byte[16384];
            int n;
            while ((n = in.read(buf)) != -1) {
                out.write(buf, 0, n);
            }
            return out.toByteArray();
        }
    }

    private CtcForcedAligner() { }
}
