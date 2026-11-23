package org.songsync.mobile;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/**
 * Acoustic and speech-rate forced aligner that aligns LRC (or plain) lyrics
 * directly to the decoded song audio's vocal energy and syllabic onset envelope.
 */
final class LyricAligner {
    static final int HOP_MS = 20;
    private static final int HOP_SAMPLES = (Matcher.RATE * HOP_MS) / 1000; // 120 samples @ 6000 Hz
    private static final int FFT_SIZE = 256;
    private static final int VOCAL_BIN_MIN = 12; // ~281 Hz
    private static final int VOCAL_BIN_MAX = 94; // ~2203 Hz

    private static final float[] HANN = new float[FFT_SIZE];
    private static final int[] BITREV = new int[FFT_SIZE];
    private static final double[] FFT_COS = new double[FFT_SIZE / 2];
    private static final double[] FFT_SIN = new double[FFT_SIZE / 2];

    static {
        for (int i = 0; i < FFT_SIZE; i++) {
            HANN[i] = (float) (0.5 * (1.0 - Math.cos(2.0 * Math.PI * i / FFT_SIZE)));
            int rev = 0;
            int x = i;
            for (int b = 0; b < 8; b++) {
                rev = (rev << 1) | (x & 1);
                x >>= 1;
            }
            BITREV[i] = rev;
        }
        for (int k = 0; k < FFT_SIZE / 2; k++) {
            double angle = -2.0 * Math.PI * k / FFT_SIZE;
            FFT_COS[k] = Math.cos(angle);
            FFT_SIN[k] = Math.sin(angle);
        }
    }

    static final class VocalFeatures {
        final int hopMs;
        final int durationMs;
        final int numFrames;
        final float[] activity;
        final float[] onset;
        final double[] prefActivity;
        final double[] prefOnset;
        volatile float[][] ctcLogProbs;

        VocalFeatures(int hopMs, int durationMs, float[] activity, float[] onset) {
            this.hopMs = hopMs;
            this.durationMs = Math.max(0, durationMs);
            this.numFrames = activity.length;
            this.activity = activity;
            this.onset = onset;
            this.prefActivity = new double[numFrames + 1];
            this.prefOnset = new double[numFrames + 1];
            for (int i = 0; i < numFrames; i++) {
                prefActivity[i + 1] = prefActivity[i] + activity[i];
                prefOnset[i + 1] = prefOnset[i] + onset[i];
            }
        }

        int frameForMs(double ms) {
            if (numFrames <= 0) return 0;
            int f = (int) Math.round(ms / hopMs);
            return Math.max(0, Math.min(numFrames - 1, f));
        }

        double meanActivityMs(double startMs, double endMs) {
            if (numFrames <= 0 || endMs <= startMs) return 0.0;
            int a = Math.max(0, Math.min(numFrames, (int) Math.floor(startMs / hopMs)));
            int b = Math.max(a + 1, Math.min(numFrames, (int) Math.ceil(endMs / hopMs)));
            if (b <= a) return 0.0;
            return (prefActivity[b] - prefActivity[a]) / (b - a);
        }

        double meanOnsetMs(double startMs, double endMs) {
            if (numFrames <= 0 || endMs <= startMs) return 0.0;
            int a = Math.max(0, Math.min(numFrames, (int) Math.floor(startMs / hopMs)));
            int b = Math.max(a + 1, Math.min(numFrames, (int) Math.ceil(endMs / hopMs)));
            if (b <= a) return 0.0;
            return (prefOnset[b] - prefOnset[a]) / (b - a);
        }

        double meanActivityFrames(int a, int b) {
            int lo = Math.max(0, Math.min(numFrames, a));
            int hi = Math.max(lo, Math.min(numFrames, b));
            if (hi <= lo) return 0.0;
            return (prefActivity[hi] - prefActivity[lo]) / (hi - lo);
        }

        double maxOnsetFrames(int a, int b) {
            int lo = Math.max(0, a);
            int hi = Math.min(numFrames - 1, b);
            double best = 0.0;
            for (int i = lo; i <= hi; i++) {
                if (onset[i] > best) best = onset[i];
            }
            return best;
        }
    }

    static VocalFeatures extractFeatures(AudioInput.Decoded decoded) {
        if (decoded == null || decoded.matching == null || decoded.matching.length == 0) {
            return new VocalFeatures(HOP_MS, 0, new float[0], new float[0]);
        }
        float[] centerBoost = computeStereoCenterBoost(decoded);
        VocalFeatures vf = extractFeatures(decoded.matching, decoded.durationMs(), centerBoost);
        if (CtcForcedAligner.isAvailable()) {
            vf.ctcLogProbs = CtcForcedAligner.computeLogProbs(decoded, null);
        }
        return vf;
    }

    static VocalFeatures extractFeatures(float[] matching6k) {
        if (matching6k == null || matching6k.length == 0) {
            return new VocalFeatures(HOP_MS, 0, new float[0], new float[0]);
        }
        int durMs = (int) Math.round(1000.0 * matching6k.length / Matcher.RATE);
        return extractFeatures(matching6k, durMs, null);
    }

    private static VocalFeatures extractFeatures(
        float[] matching6k, int durationMs, float[] centerBoost
    ) {
        int nSamples = matching6k.length;
        int numFrames = Math.max(1, (nSamples + HOP_SAMPLES - 1) / HOP_SAMPLES);
        float[] rawEnergy = new float[numFrames];
        float[] rawFlux = new float[numFrames];
        float[] harmFactor = new float[numFrames];

        double[] re = new double[FFT_SIZE];
        double[] im = new double[FFT_SIZE];
        int bandCount = VOCAL_BIN_MAX - VOCAL_BIN_MIN + 1;
        float[][] magSpec = new float[numFrames][bandCount];

        for (int f = 0; f < numFrames; f++) {
            int start = f * HOP_SAMPLES - (FFT_SIZE - HOP_SAMPLES) / 2;
            for (int i = 0; i < FFT_SIZE; i++) {
                int idx = start + i;
                float s = (idx >= 0 && idx < nSamples) ? matching6k[idx] : 0.0f;
                re[i] = s * HANN[i];
                im[i] = 0.0;
            }
            fft256(re, im);

            float[] row = magSpec[f];
            for (int k = VOCAL_BIN_MIN; k <= VOCAL_BIN_MAX; k++) {
                int bi = k - VOCAL_BIN_MIN;
                double p = re[k] * re[k] + im[k] * im[k];
                row[bi] = (float) Math.sqrt(p);
            }
        }

        // Lightweight 2D median HPSS over the vocal band:
        // temporal 5-frame median (~100 ms) isolates sustained harmonic vocals while rejecting
        // brief drum transients; spectral 5-bin median isolates broadband percussion stripes.
        double[] prevSpec = new double[bandCount];
        double[] binPower = new double[bandCount];
        float[] tWin = new float[5];
        float[] fWin = new float[5];

        for (int f = 0; f < numFrames; f++) {
            float[] curRow = magSpec[f];
            double sumLog = 0.0;
            double totalPow = 0.0;
            double flux = 0.0;

            for (int bi = 0; bi < bandCount; bi++) {
                int tCount = 0;
                for (int dt = -2; dt <= 2; dt++) {
                    int tf = f + dt;
                    if (tf >= 0 && tf < numFrames) {
                        tWin[tCount++] = magSpec[tf][bi];
                    }
                }
                Arrays.sort(tWin, 0, tCount);
                float harmEst = tWin[tCount / 2];

                int fCount = 0;
                for (int df = -2; df <= 2; df++) {
                    int bf = bi + df;
                    if (bf >= 0 && bf < bandCount) {
                        fWin[fCount++] = curRow[bf];
                    }
                }
                Arrays.sort(fWin, 0, fCount);
                float percEst = fWin[fCount / 2];

                double h2 = (double) harmEst * harmEst;
                double p2 = (double) percEst * percEst;
                double mask = h2 / (h2 + p2 + 1e-18);
                double harmMag = curRow[bi] * (0.20 + 0.80 * mask);
                double harmPow = harmMag * harmMag;
                double lmag = Math.log1p(1200.0 * harmMag);

                binPower[bi] = harmPow;
                sumLog += lmag;
                totalPow += harmPow;
                int k = VOCAL_BIN_MIN + bi;
                if (f > 0 && k >= 14 && k <= 85) {
                    double diff = lmag - prevSpec[bi];
                    if (diff > 0.0) {
                        double w = (k >= 17 && k <= 72) ? 1.2 : 0.8;
                        flux += w * diff;
                    }
                }
                prevSpec[bi] = lmag;
            }

            // Harmonic / tonal prominence: top-6 bins vs total band energy resists broadband residual noise.
            double harm = 0.5;
            if (totalPow > 1e-12) {
                double top6 = sumTopK(binPower, 6);
                double ratio = top6 / totalPow;
                harm = clamp((ratio - 0.10) / 0.35, 0.35, 1.15);
            }
            float boost = (centerBoost != null && f < centerBoost.length) ? centerBoost[f] : 1.0f;
            rawEnergy[f] = (float) ((sumLog / bandCount) * boost);
            rawFlux[f] = (float) ((flux / bandCount) * harm * boost);
            harmFactor[f] = (float) harm;
        }

        // Smooth raw energy gently across 3 frames (~60 ms) to suppress single-frame drum spikes.
        float[] smoothEnergy = new float[numFrames];
        for (int f = 0; f < numFrames; f++) {
            float prev = f > 0 ? rawEnergy[f - 1] : rawEnergy[f];
            float next = f + 1 < numFrames ? rawEnergy[f + 1] : rawEnergy[f];
            smoothEnergy[f] = (0.25f * prev + 0.50f * rawEnergy[f] + 0.25f * next)
                * (0.75f + 0.25f * harmFactor[f]);
        }

        // Local adaptive background floor over 0.5s (25-frame) blocks using +/-2s sliding 20th-percentile.
        int blockSize = 25;
        int numBlocks = Math.max(1, (numFrames + blockSize - 1) / blockSize);
        float[] blockLow = new float[numBlocks];
        float[] blockHigh = new float[numBlocks];
        float[] scratch = new float[blockSize];
        for (int b = 0; b < numBlocks; b++) {
            int s = b * blockSize;
            int e = Math.min(numFrames, s + blockSize);
            int len = e - s;
            System.arraycopy(smoothEnergy, s, scratch, 0, len);
            Arrays.sort(scratch, 0, len);
            blockLow[b] = scratch[Math.max(0, (int) (0.20 * (len - 1)))];
            blockHigh[b] = scratch[Math.max(0, (int) (0.90 * (len - 1)))];
        }

        float[] localFloor = new float[numBlocks];
        float[] localCeil = new float[numBlocks];
        for (int b = 0; b < numBlocks; b++) {
            int lo = Math.max(0, b - 4);
            int hi = Math.min(numBlocks - 1, b + 4);
            float minLow = Float.MAX_VALUE;
            float maxHigh = 0.0f;
            for (int j = lo; j <= hi; j++) {
                if (blockLow[j] < minLow) minLow = blockLow[j];
            }
            int cLo = Math.max(0, b - 12);
            int cHi = Math.min(numBlocks - 1, b + 12);
            for (int j = cLo; j <= cHi; j++) {
                if (blockHigh[j] > maxHigh) maxHigh = blockHigh[j];
            }
            localFloor[b] = minLow;
            localCeil[b] = maxHigh;
        }

        float[] aboveBg = new float[numFrames];
        for (int f = 0; f < numFrames; f++) {
            float pos = (float) f / blockSize;
            int b0 = Math.min(numBlocks - 1, (int) pos);
            int b1 = Math.min(numBlocks - 1, b0 + 1);
            float t = pos - b0;
            float floor = localFloor[b0] * (1.0f - t) + localFloor[b1] * t;
            aboveBg[f] = Math.max(0.0f, smoothEnergy[f] - floor);
        }

        float globalScale = Math.max(0.18f, percentile(aboveBg, 0.88));
        float[] activity = new float[numFrames];
        for (int f = 0; f < numFrames; f++) {
            int b = Math.min(numBlocks - 1, f / blockSize);
            float localRange = Math.max(0.0f, localCeil[b] - localFloor[b]);
            float scale = Math.max(0.16f, 0.55f * globalScale + 0.45f * localRange);
            activity[f] = (float) clamp(aboveBg[f] / scale, 0.0, 1.0);
        }

        float fluxScale = Math.max(0.12f, percentile(rawFlux, 0.92));
        float[] onset = new float[numFrames];
        for (int f = 0; f < numFrames; f++) {
            onset[f] = (float) clamp(rawFlux[f] / fluxScale, 0.0, 2.5);
        }

        return new VocalFeatures(HOP_MS, durationMs, activity, onset);
    }

    private static float[] computeStereoCenterBoost(AudioInput.Decoded decoded) {
        if (decoded.channels != 2 || decoded.pcmChunks == null || decoded.sampleRate <= 0
            || decoded.totalFrames <= 0) {
            return null;
        }
        int totalPcm = decoded.totalFrames;
        double durMs = 1000.0 * totalPcm / decoded.sampleRate;
        int numFrames = Math.max(1, (int) Math.ceil(durMs / HOP_MS));
        double[] midE = new double[numFrames];
        double[] sideE = new double[numFrames];
        double framesPerHop = decoded.sampleRate * HOP_MS / 1000.0;
        double hpAlpha = Math.exp(-2.0 * Math.PI * 220.0 / decoded.sampleRate);
        double prevM = 0.0, hpM = 0.0;
        double prevS = 0.0, hpS = 0.0;
        double sumSide = 0.0;
        double sumMid = 0.0;

        int frameIdx = 0;
        int step = Math.max(1, decoded.sampleRate / 12000);
        for (int chIdx = 0; chIdx < decoded.pcmChunks.length; chIdx++) {
            short[] chunk = decoded.pcmChunks[chIdx];
            int n = chunk.length / 2;
            for (int i = 0; i < n; i += step) {
                double l = chunk[i * 2] / 32768.0;
                double r = chunk[i * 2 + 1] / 32768.0;
                double m = 0.5 * (l + r);
                double s = 0.5 * (l - r);
                hpM = hpAlpha * (hpM + m - prevM);
                prevM = m;
                hpS = hpAlpha * (hpS + s - prevS);
                prevS = s;
                int hop = Math.min(numFrames - 1, (int) (frameIdx / framesPerHop));
                double mp = hpM * hpM;
                double sp = hpS * hpS;
                midE[hop] += mp;
                sideE[hop] += sp;
                sumMid += mp;
                sumSide += sp;
                frameIdx += step;
            }
        }
        // Only apply center-channel vocal boost when recording actually has meaningful stereo separation.
        if (sumMid <= 1e-9 || sumSide / (sumMid + sumSide) < 0.05) {
            return null;
        }
        float[] boost = new float[numFrames];
        for (int f = 0; f < numFrames; f++) {
            double tot = midE[f] + sideE[f];
            double centerRatio = tot > 1e-12 ? (midE[f] / tot) : 0.5;
            boost[f] = (float) (0.65 + 0.55 * centerRatio);
        }
        return boost;
    }

    static LyricsService.Lyrics align(
        LyricsService.Lyrics lyrics,
        VocalFeatures features,
        Integer shazamHintAudioShiftMs
    ) {
        return alignInternal(lyrics, features, shazamHintAudioShiftMs, true, false);
    }

    static LyricsService.Lyrics alignFast(
        LyricsService.Lyrics lyrics,
        VocalFeatures features,
        Integer shazamHintAudioShiftMs
    ) {
        return alignInternal(lyrics, features, shazamHintAudioShiftMs, true, true);
    }

    static LyricsService.Lyrics alignSingle(
        LyricsService.Lyrics lyrics,
        VocalFeatures features,
        Integer shazamHintAudioShiftMs
    ) {
        return alignInternal(lyrics, features, shazamHintAudioShiftMs, false, false);
    }

    static LyricsService.Lyrics alignSingleFast(
        LyricsService.Lyrics lyrics,
        VocalFeatures features,
        Integer shazamHintAudioShiftMs
    ) {
        return alignInternal(lyrics, features, shazamHintAudioShiftMs, false, true);
    }

    private static LyricsService.Lyrics alignInternal(
        LyricsService.Lyrics lyrics,
        VocalFeatures features,
        Integer shazamHintAudioShiftMs,
        boolean evaluateAlternates,
        boolean fastMode
    ) {
        if (lyrics == null || lyrics.instrumental || features == null || features.numFrames < 10) {
            return lyrics;
        }
        if (!lyrics.hasSynced()) {
            return alignPlainLyrics(lyrics, features);
        }

        LyricsService.Lyrics chosen = lyrics;
        GlobalFit chosenFit = findGlobalFit(chosen, features, shazamHintAudioShiftMs, fastMode);

        if (evaluateAlternates && lyrics.alternates.size() > 1) {
            LyricsService.Lyrics bestAlt = chosen;
            GlobalFit bestAltFit = chosenFit;
            int maxAlts = fastMode ? Math.min(3, lyrics.alternates.size()) : lyrics.alternates.size();
            for (int i = 1; i < maxAlts; i++) {
                LyricsService.Lyrics alt = lyrics.alternates.get(i);
                if (alt == null || !alt.hasSynced()) continue;
                boolean altComparableCount = alt.synced.size() >= Math.max(4, (int) Math.ceil(bestAlt.synced.size() * 0.80));
                boolean altBetterDurFit = features.durationMs > 0
                    && alt.durationSec > 0 && bestAlt.durationSec > 0
                    && Math.abs(features.durationMs - alt.durationSec * 1000) + 4000
                        < Math.abs(features.durationMs - bestAlt.durationSec * 1000);
                if (!altComparableCount && !altBetterDurFit) continue;
                GlobalFit altFit = findGlobalFit(alt, features, shazamHintAudioShiftMs, fastMode);
                if (altFit.score > bestAltFit.score + 0.045) {
                    bestAlt = alt;
                    bestAltFit = altFit;
                }
            }
            if (bestAlt != chosen) {
                chosen = bestAlt;
                chosenFit = bestAltFit;
            }
        }

        List<LyricsService.Line> refined = refineLinesAndWords(chosen.synced, features, chosenFit);
        List<LyricsService.Lyrics> alts = lyrics.alternates;
        if (chosen != lyrics && !alts.isEmpty()) {
            List<LyricsService.Lyrics> reordered = new ArrayList<>(alts.size());
            reordered.add(chosen);
            for (LyricsService.Lyrics a : alts) {
                if (a != chosen) reordered.add(a);
            }
            alts = reordered;
        }
        return chosen.withAlignment(
            refined,
            chosenFit.offsetMs,
            chosenFit.tempoScale,
            chosenFit.confidence,
            alts
        );
    }

    private static final class WordToken {
        final int startChar;
        final int endChar;
        final double weight;
        final int syllables;

        WordToken(int startChar, int endChar, double weight, int syllables) {
            this.startChar = startChar;
            this.endChar = endChar;
            this.weight = weight;
            this.syllables = syllables;
        }
    }

    private static final class LineSpec {
        final int origIndex;
        final int lrcTimeMs;
        final int explicitEndMs;
        final int estSpeechMs;
        final boolean hasPreGap;
        final int preGapMs;
        final List<WordToken> tokens;

        LineSpec(
            int origIndex,
            int lrcTimeMs,
            int explicitEndMs,
            int estSpeechMs,
            boolean hasPreGap,
            int preGapMs,
            List<WordToken> tokens
        ) {
            this.origIndex = origIndex;
            this.lrcTimeMs = lrcTimeMs;
            this.explicitEndMs = explicitEndMs;
            this.estSpeechMs = estSpeechMs;
            this.hasPreGap = hasPreGap;
            this.preGapMs = preGapMs;
            this.tokens = tokens;
        }
    }

    private static final class GlobalFit {
        final int offsetMs;
        final double tempoScale;
        final double score;
        final double confidence;

        GlobalFit(int offsetMs, double tempoScale, double score, double confidence) {
            this.offsetMs = offsetMs;
            this.tempoScale = tempoScale;
            this.score = score;
            this.confidence = confidence;
        }
    }

    private static List<LineSpec> buildLineSpecs(List<LyricsService.Line> lines) {
        List<LineSpec> specs = new ArrayList<>();
        int prevEndMs = 0;
        for (int i = 0; i < lines.size(); i++) {
            LyricsService.Line l = lines.get(i);
            if ("♪".equals(l.text) || l.text.trim().isEmpty()) {
                if (l.timeMs > prevEndMs) prevEndMs = l.timeMs;
                continue;
            }
            List<WordToken> tokens = tokenizeLine(l.text);
            int nextTimeMs = -1;
            for (int j = i + 1; j < lines.size(); j++) {
                nextTimeMs = lines.get(j).timeMs;
                break;
            }
            int estSpeech = estimateLineSpeechMs(tokens);
            if (l.endTimeMs > l.timeMs) {
                estSpeech = Math.min(estSpeech, l.endTimeMs - l.timeMs);
            }
            if (nextTimeMs > l.timeMs) {
                estSpeech = Math.min(estSpeech, Math.max(250, nextTimeMs - l.timeMs - 40));
            }
            int gap = l.timeMs - prevEndMs;
            boolean hasPreGap = (i == 0 && l.timeMs >= 1500) || gap >= 420;
            specs.add(new LineSpec(i, l.timeMs, l.endTimeMs, Math.max(250, estSpeech), hasPreGap, Math.max(0, gap), tokens));
            prevEndMs = l.timeMs + estSpeech;
        }
        return specs;
    }

    private static GlobalFit findGlobalFit(
        LyricsService.Lyrics lyrics,
        VocalFeatures features,
        Integer shazamHintAudioShiftMs,
        boolean fastMode
    ) {
        List<LineSpec> specs = buildLineSpecs(lyrics.synced);
        if (specs.size() < 3) {
            return new GlobalFit(0, 1.0, 0.0, 0.0);
        }

        int audioDurMs = features.durationMs;
        int lrcDurMs = lyrics.durationSec > 0 ? lyrics.durationSec * 1000 : 0;

        boolean hasVerifiedHint = shazamHintAudioShiftMs != null;
        boolean hasStrongAcousticHint = hasVerifiedHint
            && Math.abs(shazamHintAudioShiftMs.intValue()) >= 3000;
        int minShift;
        int maxShift;
        if (hasVerifiedHint) {
            int hint = shazamHintAudioShiftMs.intValue();
            int radius = fastMode
                ? (hasStrongAcousticHint ? 4500 : 3800)
                : (hasStrongAcousticHint ? 6500 : 5500);
            minShift = hint - radius;
            maxShift = hint + radius;
        } else {
            minShift = fastMode ? -10_000 : -15_000;
            maxShift = fastMode ? 22_000 : 30_000;
            if (audioDurMs > 0 && lrcDurMs > 0) {
                int durDiff = audioDurMs - lrcDurMs;
                if (Math.abs(durDiff) <= 3500) {
                    // Studio audio and studio LRC already match duration within 3.5s:
                    // keep shift bounds tight so repeating chorus bars (~5s apart) cannot false-alias.
                    minShift = -4_200;
                    maxShift = 4_200;
                } else if (durDiff > 4000) {
                    // Longer audio (e.g. MV with intro): expand positive search around durDiff.
                    maxShift = Math.max(maxShift, durDiff + (fastMode ? 10_000 : 15_000));
                } else if (durDiff < -4000) {
                    // Shorter audio is usually outro-trimmed; allow modest negative shift only.
                    minShift = Math.min(minShift, fastMode ? -9_000 : -12_000);
                }
            }
        }
        minShift = Math.max(-95_000, minShift);
        maxShift = Math.min(95_000, maxShift);

        double[] tempoCandidates = buildTempoCandidates(audioDurMs, lrcDurMs, fastMode);
        double zeroScore = scoreGlobal(specs, features, 0, 1.0);

        final int topK = fastMode ? 3 : 4;
        int[] topOffsets = new int[topK];
        double[] topTempos = new double[topK];
        double[] topScores = new double[topK];
        Arrays.fill(topScores, Double.NEGATIVE_INFINITY);

        int coarseStep = fastMode ? 240 : 160;
        for (double alpha : tempoCandidates) {
            double tempoPriorPenalty = Math.abs(alpha - 1.0) > 1e-4
                ? (0.018 + 1.4 * Math.abs(alpha - 1.0))
                : 0.0;
            for (int off = minShift; off <= maxShift; off += coarseStep) {
                double s = scoreGlobal(specs, features, off, alpha)
                    + hintPrior(off, shazamHintAudioShiftMs, audioDurMs, lrcDurMs)
                    - tempoPriorPenalty;
                insertTopPeak(topOffsets, topTempos, topScores, off, alpha, s);
            }
        }

        int bestOffset = hasStrongAcousticHint ? shazamHintAudioShiftMs.intValue() : 0;
        double bestTempo = 1.0;
        double bestScore = hasStrongAcousticHint
            ? (scoreGlobal(specs, features, bestOffset, 1.0)
                + hintPrior(bestOffset, shazamHintAudioShiftMs, audioDurMs, lrcDurMs))
            : zeroScore;

        if (!hasStrongAcousticHint) {
            // Refine near 0 ms so small <250 ms LRC offsets are tested at 20 ms resolution.
            for (int fineOff = -240; fineOff <= 240; fineOff += 20) {
                double s = scoreGlobal(specs, features, fineOff, 1.0)
                    + hintPrior(fineOff, shazamHintAudioShiftMs, audioDurMs, lrcDurMs);
                if (s > bestScore) {
                    bestScore = s;
                    bestOffset = fineOff;
                    bestTempo = 1.0;
                }
            }
        }
        for (int p = 0; p < topK; p++) {
            if (!Double.isFinite(topScores[p])) continue;
            int center = topOffsets[p];
            double alpha = topTempos[p];
            double tempoPriorPenalty = Math.abs(alpha - 1.0) > 1e-4
                ? (0.018 + 1.4 * Math.abs(alpha - 1.0))
                : 0.0;
            int midBestOff = center;
            double midBestScore = Double.NEGATIVE_INFINITY;
            for (int off = center - 240; off <= center + 240; off += 40) {
                double s = scoreGlobal(specs, features, off, alpha)
                    + hintPrior(off, shazamHintAudioShiftMs, audioDurMs, lrcDurMs)
                    - tempoPriorPenalty;
                if (s > midBestScore) {
                    midBestScore = s;
                    midBestOff = off;
                }
            }
            for (int off = midBestOff - 60; off <= midBestOff + 60; off += 20) {
                double s = scoreGlobal(specs, features, off, alpha)
                    + hintPrior(off, shazamHintAudioShiftMs, audioDurMs, lrcDurMs)
                    - tempoPriorPenalty;
                if (s > bestScore) {
                    bestScore = s;
                    bestOffset = off;
                    bestTempo = alpha;
                }
            }
        }

        double gainOverZero = bestScore - zeroScore;
        boolean hintMatches = shazamHintAudioShiftMs != null
            && Math.abs(bestOffset - shazamHintAudioShiftMs.intValue()) <= 6500;

        boolean accept;
        if (hasStrongAcousticHint) {
            accept = true;
        } else if (Math.abs(bestOffset) <= 80 && Math.abs(bestTempo - 1.0) < 1e-4) {
            accept = gainOverZero > 0.010;
        } else if (Math.abs(bestOffset) <= 600 && Math.abs(bestTempo - 1.0) < 1e-4) {
            accept = gainOverZero > 0.018;
        } else {
            boolean matchingDurBigShift = audioDurMs > 0 && lrcDurMs > 0
                && Math.abs(audioDurMs - lrcDurMs) <= 3500
                && shazamHintAudioShiftMs == null
                && (bestOffset < -800 || bestOffset > 3200);
            boolean unverifiedIntroShift = shazamHintAudioShiftMs == null && bestOffset > 4000
                && gainOverZero < 0.14;
            double requiredMargin = hintMatches
                ? 0.014 : (unverifiedIntroShift ? 0.055 : (matchingDurBigShift ? 0.080 : 0.032));
            accept = gainOverZero > requiredMargin && !matchingDurBigShift;
        }

        if (!accept) {
            double conf = clamp(0.45 + 0.55 * zeroScore, 0.0, 1.0);
            return new GlobalFit(0, 1.0, zeroScore, conf);
        }

        double conf = clamp(0.45 + 0.55 * bestScore + Math.min(0.25, gainOverZero * 2.0), 0.0, 1.0);
        return new GlobalFit(bestOffset, bestTempo, bestScore, conf);
    }

    private static void insertTopPeak(
        int[] offsets, double[] tempos, double[] scores, int off, double tempo, double score
    ) {
        // Merge peaks within 400 ms at the same tempo so the top-K covers distinct hypotheses.
        for (int i = 0; i < scores.length; i++) {
            if (Double.isFinite(scores[i]) && Math.abs(tempos[i] - tempo) < 1e-4
                && Math.abs(offsets[i] - off) <= 400) {
                if (score > scores[i]) {
                    scores[i] = score;
                    offsets[i] = off;
                }
                return;
            }
        }
        int minIdx = 0;
        for (int i = 1; i < scores.length; i++) {
            if (scores[i] < scores[minIdx]) minIdx = i;
        }
        if (score > scores[minIdx]) {
            scores[minIdx] = score;
            offsets[minIdx] = off;
            tempos[minIdx] = tempo;
        }
    }

    private static double[] buildTempoCandidates(int audioDurMs, int lrcDurMs, boolean fastMode) {
        double[] base = fastMode
            ? new double[] {1.0, 0.990, 1.010}
            : new double[] {1.0, 0.985, 0.990, 0.995, 1.005, 1.010, 1.015};
        if (audioDurMs > 0 && lrcDurMs > 0) {
            double ratio = (double) audioDurMs / lrcDurMs;
            if (ratio >= 0.92 && ratio <= 1.08 && Math.abs(ratio - 1.0) >= 0.004) {
                double[] ext = Arrays.copyOf(base, base.length + 1);
                ext[base.length] = ratio;
                return ext;
            }
        }
        return base;
    }

    private static double hintPrior(
        int offsetMs, Integer shazamHintAudioShiftMs, int audioDurMs, int lrcDurMs
    ) {
        double bonus = 0.0;
        if (shazamHintAudioShiftMs != null) {
            double diff = (offsetMs - shazamHintAudioShiftMs.intValue()) / 2400.0;
            double peak = Math.abs(shazamHintAudioShiftMs.intValue()) >= 3000 ? 0.22 : 0.08;
            bonus += peak * Math.exp(-0.5 * diff * diff);
        } else if (audioDurMs > 0 && lrcDurMs > 0) {
            int durDiff = audioDurMs - lrcDurMs;
            if (Math.abs(durDiff) <= 3500) {
                double dev = Math.abs(offsetMs) / 1000.0;
                bonus -= 0.08 * dev * dev;
            } else if (durDiff > 10_000 && offsetMs < -3000) {
                bonus -= 0.08;
            }
        }
        return bonus;
    }

    private static double scoreGlobal(
        List<LineSpec> specs, VocalFeatures features, int offsetMs, double alpha
    ) {
        int durMs = features.durationMs;
        double sum = 0.0;
        double wSum = 0.0;
        for (int i = 0; i < specs.size(); i++) {
            LineSpec sp = specs.get(i);
            double sMs = offsetMs + alpha * sp.lrcTimeMs;
            double eMs = sMs + alpha * sp.estSpeechMs;
            if (sMs < -500 || sMs > durMs + 1500) {
                sum -= 0.85;
                wSum += 1.0;
                continue;
            }
            if (eMs <= 0 || sMs >= durMs) {
                sum -= 0.25;
                wSum += 1.0;
                continue;
            }
            double cs = Math.max(0.0, sMs);
            double ce = Math.min(durMs, Math.max(cs + 60.0, eMs));
            double inLineAct = features.meanActivityMs(cs, ce);
            double onsetNow = features.meanOnsetMs(sMs - 60.0, sMs + 160.0);
            double onsetPre = features.meanOnsetMs(sMs - 340.0, sMs - 100.0);
            double onsetJump = onsetNow - 0.55 * onsetPre;

            double lineScore = 0.45 * inLineAct + 0.55 * onsetJump;
            if (sp.hasPreGap && sMs > 120.0) {
                double gapSpan = Math.min(850.0, Math.max(200.0, sp.preGapMs * 0.7));
                double gapAct = features.meanActivityMs(Math.max(0.0, sMs - gapSpan), Math.max(20.0, sMs - 60.0));
                lineScore += 0.42 * (inLineAct - gapAct);
            }
            // Downweight the very first 2.5s slightly in case LRC starts with an early credit line.
            double w = (i == 0 && sp.lrcTimeMs < 2500) ? 0.45 : 1.0;
            sum += w * lineScore;
            wSum += w;
        }
        return wSum > 0.0 ? (sum / wSum) : 0.0;
    }

    private static void applyPiecewiseLineDtw(
        List<LyricsService.Line> lines,
        List<Integer> vocalIndices,
        int[] nomStartMs,
        int[] nomEndMs,
        VocalFeatures features
    ) {
        int nv = vocalIndices.size();
        if (nv < 3 || features.numFrames <= 0 || features.durationMs <= 0) return;

        final int stepMs = 40;
        final int halfStates = 12; // +/- 480 ms local non-linear warp for line-onset snapping
        final int numStates = halfStates * 2 + 1;
        double[][] emit = new double[nv][numStates];
        double zeroTotal = 0.0;

        for (int k = 0; k < nv; k++) {
            int idx = vocalIndices.get(k).intValue();
            int base = nomStartMs[idx];
            int nextBase = k + 1 < nv ? nomStartMs[vocalIndices.get(k + 1).intValue()] : features.durationMs;
            int rawSpan = nomEndMs[idx] > base ? nomEndMs[idx] - base : Math.max(400, nextBase - base);
            double evalSpan = Math.min(1800.0, Math.max(350.0, rawSpan * 0.75));
            boolean hasGap = k == 0 ? base >= 450 : (base - nomStartMs[vocalIndices.get(k - 1).intValue()]) >= 1600;

            for (int s = 0; s < numStates; s++) {
                int shift = (s - halfStates) * stepMs;
                double sMs = base + shift;
                if (sMs < 0.0 || sMs >= features.durationMs - 120.0) {
                    emit[k][s] = -10.0;
                    continue;
                }
                double eMs = Math.min(features.durationMs, sMs + evalSpan);
                double inAct = features.meanActivityMs(sMs + 20.0, eMs);
                double onset = features.maxOnsetFrames(
                    features.frameForMs(sMs - 140.0), features.frameForMs(sMs + 160.0));
                double preContrast = hasGap && sMs > 120.0
                    ? inAct - features.meanActivityMs(Math.max(0.0, sMs - 650.0), Math.max(20.0, sMs - 80.0))
                    : 0.0;
                double prior = 0.08 * (shift / 300.0) * (shift / 300.0);
                emit[k][s] = 0.42 * inAct + 0.35 * onset + 0.30 * preContrast - prior;
            }
            zeroTotal += emit[k][halfStates];
        }

        double[][] dp = new double[nv][numStates];
        int[][] back = new int[nv][numStates];
        System.arraycopy(emit[0], 0, dp[0], 0, numStates);

        for (int k = 1; k < nv; k++) {
            int curBase = nomStartMs[vocalIndices.get(k).intValue()];
            int prevBase = nomStartMs[vocalIndices.get(k - 1).intValue()];
            Arrays.fill(dp[k], Double.NEGATIVE_INFINITY);
            for (int s = 0; s < numStates; s++) {
                if (emit[k][s] <= -9.0) continue;
                int curShift = (s - halfStates) * stepMs;
                int curPos = curBase + curShift;
                int pLo = Math.max(0, s - 6);
                int pHi = Math.min(numStates - 1, s + 6);
                double bestVal = Double.NEGATIVE_INFINITY;
                int bestP = s;
                for (int p = pLo; p <= pHi; p++) {
                    if (!Double.isFinite(dp[k - 1][p])) continue;
                    int prevShift = (p - halfStates) * stepMs;
                    int prevPos = prevBase + prevShift;
                    if (curPos - prevPos < 120) continue;
                    double deltaSteps = Math.abs(s - p);
                    double val = dp[k - 1][p] + emit[k][s] - 0.08 * deltaSteps * deltaSteps;
                    if (val > bestVal) {
                        bestVal = val;
                        bestP = p;
                    }
                }
                if (Double.isFinite(bestVal)) {
                    dp[k][s] = bestVal;
                    back[k][s] = bestP;
                }
            }
        }

        int bestFinalState = halfStates;
        double bestFinalVal = Double.NEGATIVE_INFINITY;
        for (int s = 0; s < numStates; s++) {
            if (dp[nv - 1][s] > bestFinalVal) {
                bestFinalVal = dp[nv - 1][s];
                bestFinalState = s;
            }
        }
        if (!Double.isFinite(bestFinalVal) || bestFinalVal < zeroTotal + 0.03 * nv) {
            return;
        }

        int[] shifts = new int[nv];
        int curState = bestFinalState;
        for (int k = nv - 1; k >= 0; k--) {
            shifts[k] = (curState - halfStates) * stepMs;
            curState = back[k][curState];
        }
        for (int k = 0; k < nv; k++) {
            int idx = vocalIndices.get(k).intValue();
            nomStartMs[idx] = Math.max(0, nomStartMs[idx] + shifts[k]);
            if (nomEndMs[idx] > 0) {
                nomEndMs[idx] = Math.max(nomStartMs[idx] + 1, nomEndMs[idx] + shifts[k]);
            }
        }
    }

    private static List<LyricsService.Line> refineLinesAndWords(
        List<LyricsService.Line> originalLines,
        VocalFeatures features,
        GlobalFit fit
    ) {
        int totalLines = originalLines.size();
        int[] nomStartMs = new int[totalLines];
        int[] nomEndMs = new int[totalLines];
        boolean[] isVocal = new boolean[totalLines];
        List<Integer> vocalIndices = new ArrayList<>();

        for (int i = 0; i < totalLines; i++) {
            LyricsService.Line l = originalLines.get(i);
            int t = Math.max(0, (int) Math.round(fit.offsetMs + fit.tempoScale * l.timeMs));
            nomStartMs[i] = t;
            nomEndMs[i] = l.endTimeMs > l.timeMs
                ? Math.max(t + 1, (int) Math.round(fit.offsetMs + fit.tempoScale * l.endTimeMs))
                : -1;
            if (!"♪".equals(l.text) && !l.text.trim().isEmpty()) {
                isVocal[i] = true;
                vocalIndices.add(Integer.valueOf(i));
            }
        }

        // Stage 3A.0: Piecewise monotonic DTW line-shift refinement (tracks guitar solos/bridge cuts
        // up to +/- 3.6 s before fine onset snapping).
        int[] snappedStartMs = Arrays.copyOf(nomStartMs, totalLines);
        int nv = vocalIndices.size();
        if (nv >= 3) {
            applyPiecewiseLineDtw(originalLines, vocalIndices, nomStartMs, nomEndMs, features);
            System.arraycopy(nomStartMs, 0, snappedStartMs, 0, totalLines);
        }

        // Stage 3A: Monotonic DP snapping of each vocal line's start timestamp onto nearby vocal onset.
        if (nv > 0) {
            final int maxRadiusFrames = 32; // +/- 640 ms
            int[] minF = new int[nv];
            int[] maxF = new int[nv];
            int[] nomF = new int[nv];
            for (int k = 0; k < nv; k++) {
                int idx = vocalIndices.get(k).intValue();
                int nf = features.frameForMs(nomStartMs[idx]);
                nomF[k] = nf;
                int rad = maxRadiusFrames;
                if (k > 0) {
                    int prevNom = features.frameForMs(nomStartMs[vocalIndices.get(k - 1).intValue()]);
                    rad = Math.min(rad, Math.max(4, (nf - prevNom) / 2));
                }
                if (k + 1 < nv) {
                    int nextNom = features.frameForMs(nomStartMs[vocalIndices.get(k + 1).intValue()]);
                    rad = Math.min(rad, Math.max(4, (nextNom - nf) / 2));
                }
                minF[k] = Math.max(0, nf - rad);
                maxF[k] = Math.min(features.numFrames - 1, nf + rad);
            }

            double[][] nodeScore = new double[nv][];
            for (int k = 0; k < nv; k++) {
                int len = maxF[k] - minF[k] + 1;
                nodeScore[k] = new double[len];
                for (int j = 0; j < len; j++) {
                    int f = minF[k] + j;
                    double onset = features.maxOnsetFrames(f - 1, f + 2);
                    double actAfter = features.meanActivityFrames(f, f + 10);
                    double actBefore = features.meanActivityFrames(f - 10, f);
                    double jump = actAfter - actBefore;
                    double dist = (f - nomF[k]) / (double) maxRadiusFrames;
                    nodeScore[k][j] = 0.50 * onset + 0.45 * jump - 0.32 * dist * dist;
                }
            }

            double[][] dp = new double[nv][];
            int[][] back = new int[nv][];
            dp[0] = Arrays.copyOf(nodeScore[0], nodeScore[0].length);
            back[0] = new int[nodeScore[0].length];
            for (int k = 1; k < nv; k++) {
                int curLen = nodeScore[k].length;
                int prevLen = nodeScore[k - 1].length;
                dp[k] = new double[curLen];
                back[k] = new int[curLen];
                Arrays.fill(dp[k], Double.NEGATIVE_INFINITY);
                int nomGap = Math.max(3, nomF[k] - nomF[k - 1]);
                int minGap = Math.min(4, Math.max(1, nomGap / 2));
                for (int j = 0; j < curLen; j++) {
                    int cf = minF[k] + j;
                    double bestVal = Double.NEGATIVE_INFINITY;
                    int bestPrev = 0;
                    for (int p = 0; p < prevLen; p++) {
                        int pf = minF[k - 1] + p;
                        if (cf < pf + minGap) break;
                        double gapDiff = ((cf - pf) - nomGap) / 25.0;
                        double val = dp[k - 1][p] + nodeScore[k][j] - 0.10 * gapDiff * gapDiff;
                        if (val > bestVal) {
                            bestVal = val;
                            bestPrev = p;
                        }
                    }
                    if (!Double.isFinite(bestVal)) {
                        // Safety fallback if search windows squeezed tightly.
                        bestPrev = 0;
                        bestVal = dp[k - 1][0] + nodeScore[k][j];
                    }
                    dp[k][j] = bestVal;
                    back[k][j] = bestPrev;
                }
            }

            int bestIdx = 0;
            for (int j = 1; j < dp[nv - 1].length; j++) {
                if (dp[nv - 1][j] > dp[nv - 1][bestIdx]) bestIdx = j;
            }
            for (int k = nv - 1; k >= 0; k--) {
                int origIdx = vocalIndices.get(k).intValue();
                snappedStartMs[origIdx] = (minF[k] + bestIdx) * HOP_MS;
                if (k > 0) bestIdx = back[k][bestIdx];
            }
        }

        // Keep placeholder ♪ timestamps cleanly bounded between surrounding vocal lines.
        for (int i = 0; i < totalLines; i++) {
            if (!isVocal[i]) {
                int prev = i > 0 ? snappedStartMs[i - 1] : 0;
                int nextVocal = -1;
                for (int j = i + 1; j < totalLines; j++) {
                    if (isVocal[j]) {
                        nextVocal = snappedStartMs[j];
                        break;
                    }
                }
                int clamped = Math.max(prev + 20, nomStartMs[i]);
                if (nextVocal > prev + 40) {
                    clamped = Math.min(clamped, nextVocal - 20);
                }
                snappedStartMs[i] = clamped;
            } else {
                int prevVocal = -1;
                for (int j = i - 1; j >= 0; j--) {
                    if (isVocal[j]) {
                        prevVocal = snappedStartMs[j];
                        break;
                    }
                }
                if (prevVocal >= 0 && snappedStartMs[i] <= prevVocal) {
                    snappedStartMs[i] = prevVocal + 40;
                }
            }
        }

        // Stage 3B: Per-line vocal end + speed-based word Viterbi alignment.
        List<LyricsService.Line> out = new ArrayList<>(totalLines);
        for (int i = 0; i < totalLines; i++) {
            LyricsService.Line orig = originalLines.get(i);
            int lineStart = snappedStartMs[i];
            int nextStart = i + 1 < totalLines ? snappedStartMs[i + 1] : -1;

            if (!isVocal[i]) {
                out.add(new LyricsService.Line(lineStart, orig.text));
                continue;
            }

            if (!orig.words.isEmpty()) {
                // Preserve explicit LRCLIB inline word timings, shifted/scaled into audio timeline.
                int shiftFromNom = lineStart - nomStartMs[i];
                List<LyricsService.Line.Word> shiftedWords = new ArrayList<>(orig.words.size());
                for (LyricsService.Line.Word w : orig.words) {
                    int ws = Math.max(lineStart,
                        (int) Math.round(fit.offsetMs + fit.tempoScale * w.timeMs) + shiftFromNom);
                    int we = w.endMs > w.timeMs
                        ? Math.max(ws + 20,
                            (int) Math.round(fit.offsetMs + fit.tempoScale * w.endMs) + shiftFromNom)
                        : -1;
                    if (nextStart > lineStart && we > nextStart) we = nextStart;
                    shiftedWords.add(new LyricsService.Line.Word(ws, we, w.startChar, w.endChar));
                }
                int lineEnd = nomEndMs[i] > lineStart ? nomEndMs[i] : -1;
                if (nextStart > lineStart && lineEnd > nextStart) lineEnd = nextStart;
                out.add(new LyricsService.Line(lineStart, lineEnd, orig.text, shiftedWords));
                continue;
            }

            List<WordToken> tokens = tokenizeLine(orig.text);
            int lineEnd = estimateLineEndMs(
                lineStart, nomEndMs[i], nextStart, tokens, features);
            List<LyricsService.Line.Word> alignedWords = alignWordsInLine(
                lineStart, lineEnd, tokens, features);
            out.add(new LyricsService.Line(lineStart, lineEnd, orig.text, alignedWords));
        }
        if (features.ctcLogProbs != null && CtcForcedAligner.isAvailable()) {
            CtcForcedAligner.AlignedResult ctc = CtcForcedAligner.alignLyrics(
                out, features.ctcLogProbs, features.durationMs);
            if (ctc != null && ctc.lines != null && ctc.lines.size() == out.size()) {
                return ctc.lines;
            }
        }
        return out;
    }

    private static int estimateLineEndMs(
        int lineStartMs,
        int explicitNomEndMs,
        int nextStartMs,
        List<WordToken> tokens,
        VocalFeatures features
    ) {
        int estSpeech = estimateLineSpeechMs(tokens);
        int hardMax = nextStartMs > lineStartMs
            ? Math.max(lineStartMs + 160, nextStartMs - 20)
            : Math.min(features.durationMs, lineStartMs + Math.max(estSpeech + 1800, 6200));
        if (hardMax <= lineStartMs + 120) return lineStartMs + 120;

        if (explicitNomEndMs > lineStartMs) {
            return Math.min(hardMax, explicitNomEndMs);
        }

        int minDur = Math.min(hardMax - lineStartMs, Math.max(300, (int) Math.round(estSpeech * 0.55)));
        int targetDur = Math.min(hardMax - lineStartMs, estSpeech);
        int maxDur = Math.min(hardMax - lineStartMs,
            Math.max(4200, Math.max(targetDur + 1200, (int) Math.round(estSpeech * 2.40))));
        if (nextStartMs > lineStartMs && nextStartMs - lineStartMs <= maxDur + 180) {
            // Back-to-back line with no instrumental pause: use full span up to next line.
            return hardMax;
        }

        int startF = features.frameForMs(lineStartMs);
        int loF = Math.min(features.numFrames - 1, startF + minDur / HOP_MS);
        int hiF = Math.min(features.numFrames - 1, startF + maxDur / HOP_MS);
        int targetF = Math.min(hiF, startF + targetDur / HOP_MS);

        // Scan backward from maxDur to find the last sustained vocal activity before an instrumental break,
        // so brief mid-line pauses do not truncate the rest of the line.
        for (int f = hiF; f >= loF; f--) {
            double act = features.meanActivityFrames(Math.max(startF, f - 5), f + 1);
            if (act >= 0.24) {
                int endMs = Math.min(hardMax, (f + 4) * HOP_MS);
                return Math.max(lineStartMs + minDur, endMs);
            }
        }
        return Math.max(lineStartMs + minDur, Math.min(hardMax, targetF * HOP_MS));
    }

    private static List<LyricsService.Line.Word> alignWordsInLine(
        int lineStartMs,
        int lineEndMs,
        List<WordToken> tokens,
        VocalFeatures features
    ) {
        if (tokens.isEmpty()) return Collections.emptyList();
        int kCount = tokens.size();
        int spanMs = Math.max(120, lineEndMs - lineStartMs);
        int startFrame = features.frameForMs(lineStartMs);
        int totalFrames = Math.max(kCount * 2, (int) Math.round((double) spanMs / HOP_MS));
        if (startFrame + totalFrames > features.numFrames) {
            totalFrames = Math.max(kCount * 2, features.numFrames - startFrame);
        }

        double totalWeight = 0.0;
        for (WordToken t : tokens) totalWeight += t.weight;
        if (totalWeight <= 0.0) totalWeight = kCount;

        if (kCount == 1) {
            WordToken only = tokens.get(0);
            int endMs = Math.max(lineStartMs + 100, lineEndMs);
            return Collections.singletonList(
                new LyricsService.Line.Word(lineStartMs, endMs, only.startChar, only.endChar));
        }

        // If line is super fast relative to frame resolution, fall back to weight-proportional splits.
        if (totalFrames < kCount * 3 || totalFrames > 600) {
            return proportionalWords(lineStartMs, spanMs, tokens, totalWeight);
        }

        double[] nomDur = new double[kCount];
        int[] minDur = new int[kCount];
        int[] maxDur = new int[kCount];
        int sumMin = 0;
        int sumMax = 0;
        for (int k = 0; k < kCount; k++) {
            nomDur[k] = Math.max(2.0, totalFrames * (tokens.get(k).weight / totalWeight));
            minDur[k] = Math.max(2, (int) Math.floor(0.42 * nomDur[k]));
            maxDur[k] = Math.max(minDur[k] + 2, (int) Math.ceil(2.35 * nomDur[k]));
            sumMin += minDur[k];
            sumMax += maxDur[k];
        }
        if (sumMin > totalFrames) {
            for (int k = 0; k < kCount; k++) minDur[k] = 2;
        }
        if (sumMax < totalFrames) {
            int extra = totalFrames - sumMax + kCount;
            for (int k = 0; k < kCount; k++) maxDur[k] += extra;
        }

        // dp[k][f] = best score placing end of word k at relative frame f (0..totalFrames).
        double[][] dp = new double[kCount][totalFrames + 1];
        int[][] back = new int[kCount][totalFrames + 1];
        for (int k = 0; k < kCount; k++) {
            Arrays.fill(dp[k], Double.NEGATIVE_INFINITY);
        }

        // First word starts at relative frame 0.
        for (int b = minDur[0]; b <= Math.min(totalFrames, maxDur[0]); b++) {
            double spdRatio = Math.log(b / nomDur[0]);
            double voc = features.meanActivityFrames(startFrame, startFrame + b);
            dp[0][b] = 0.40 * voc - 0.70 * spdRatio * spdRatio;
            back[0][b] = 0;
        }

        for (int k = 1; k < kCount; k++) {
            int remMin = 0;
            for (int r = k + 1; r < kCount; r++) remMin += minDur[r];
            int maxB = totalFrames - remMin;
            for (int b = minDur[k]; b <= maxB; b++) {
                int aLo = Math.max(k * 2, b - maxDur[k]);
                int aHi = b - minDur[k];
                double bestVal = Double.NEGATIVE_INFINITY;
                int bestA = -1;
                for (int a = aLo; a <= aHi; a++) {
                    double prev = dp[k - 1][a];
                    if (!Double.isFinite(prev)) continue;
                    int dur = b - a;
                    int absA = startFrame + a;
                    int absB = startFrame + b;
                    double spdRatio = Math.log(dur / nomDur[k]);
                    double onset = features.maxOnsetFrames(absA - 1, absA + 1);
                    double dip = Math.max(0.0,
                        features.meanActivityFrames(absA, absA + 2)
                            - features.meanActivityFrames(absA - 2, absA));
                    double voc = features.meanActivityFrames(absA, absB);
                    double score = prev + 0.55 * onset + 0.22 * dip + 0.40 * voc
                        - 0.70 * spdRatio * spdRatio;
                    if (score > bestVal) {
                        bestVal = score;
                        bestA = a;
                    }
                }
                if (bestA >= 0) {
                    dp[k][b] = bestVal;
                    back[k][b] = bestA;
                }
            }
        }

        // Allow final word to finish slightly earlier if vocal energy drops before lineEndMs.
        int minFinalB = Math.max(kCount * 2, (int) Math.round(totalFrames * 0.58));
        int bestFinalB = -1;
        double bestFinalScore = Double.NEGATIVE_INFINITY;
        for (int b = minFinalB; b <= totalFrames; b++) {
            if (!Double.isFinite(dp[kCount - 1][b])) continue;
            // Small preference for using available vocal span unless trailing frames are silent.
            double tailPenalty = 0.0;
            if (b < totalFrames) {
                double tailAct = features.meanActivityFrames(startFrame + b, startFrame + totalFrames);
                tailPenalty = 0.25 * tailAct * ((totalFrames - b) / (double) Math.max(1, totalFrames));
            }
            double s = dp[kCount - 1][b] - tailPenalty;
            if (s > bestFinalScore) {
                bestFinalScore = s;
                bestFinalB = b;
            }
        }

        if (bestFinalB < 0) {
            return proportionalWords(lineStartMs, spanMs, tokens, totalWeight);
        }

        int[] boundaries = new int[kCount + 1];
        boundaries[kCount] = bestFinalB;
        for (int k = kCount - 1; k >= 0; k--) {
            boundaries[k] = back[k][boundaries[k + 1]];
        }

        List<LyricsService.Line.Word> words = new ArrayList<>(kCount);
        for (int k = 0; k < kCount; k++) {
            WordToken t = tokens.get(k);
            int bf = boundaries[k];
            int ef = boundaries[k + 1];
            int absStart = startFrame + bf;
            int absEnd = startFrame + ef;
            if (ef - bf > 6) {
                int minEnd = absStart + Math.max(4, (ef - bf) / 4);
                int trimmedEnd = absEnd;
                for (int f = absEnd - 1; f >= minEnd; f--) {
                    if (features.meanActivityFrames(Math.max(absStart, f - 2), f + 1) >= 0.22) {
                        trimmedEnd = Math.min(absEnd, f + 2);
                        break;
                    }
                    trimmedEnd = f;
                }
                if (trimmedEnd > minEnd && trimmedEnd < absEnd - 3) {
                    ef = trimmedEnd - startFrame;
                }
            }
            int ws = lineStartMs + bf * HOP_MS;
            int we = lineStartMs + ef * HOP_MS;
            if (k == 0) ws = lineStartMs;
            if (we <= ws) we = ws + 20;
            words.add(new LyricsService.Line.Word(ws, we, t.startChar, t.endChar));
        }
        return words;
    }

    private static List<LyricsService.Line.Word> proportionalWords(
        int lineStartMs, int spanMs, List<WordToken> tokens, double totalWeight
    ) {
        List<LyricsService.Line.Word> words = new ArrayList<>(tokens.size());
        double acc = 0.0;
        for (int k = 0; k < tokens.size(); k++) {
            WordToken t = tokens.get(k);
            int ws = lineStartMs + (int) Math.round(spanMs * (acc / totalWeight));
            acc += t.weight;
            int we = lineStartMs + (int) Math.round(spanMs * (acc / totalWeight));
            if (we <= ws) we = ws + 20;
            words.add(new LyricsService.Line.Word(ws, we, t.startChar, t.endChar));
        }
        return words;
    }

    private static LyricsService.Lyrics alignPlainLyrics(
        LyricsService.Lyrics lyrics,
        VocalFeatures features
    ) {
        String[] raw = lyrics.plain.replace("\r\n", "\n").replace('\r', '\n').split("\n", -1);
        List<String> lines = new ArrayList<>();
        List<Boolean> stanzaBreaks = new ArrayList<>();
        boolean sawBlank = false;
        for (String r : raw) {
            String t = r.trim();
            if (t.isEmpty()) {
                sawBlank = true;
                continue;
            }
            // Skip pure metadata section markers like [Chorus], [Verse 1] so they don't steal vocal time.
            if (t.startsWith("[") && t.endsWith("]") && t.length() <= 32) {
                sawBlank = true;
                continue;
            }
            lines.add(t);
            stanzaBreaks.add(Boolean.valueOf(sawBlank));
            sawBlank = false;
        }
        if (lines.size() < 4 || features.durationMs < 15_000) {
            return lyrics;
        }

        // Locate overall vocal span [firstVocalMs, lastVocalMs].
        int firstF = -1;
        int lastF = -1;
        for (int f = 0; f <= features.numFrames - 10; f++) {
            if (features.meanActivityFrames(f, f + 10) >= 0.34) {
                firstF = f;
                break;
            }
        }
        for (int f = features.numFrames - 1; f >= 10; f--) {
            if (features.meanActivityFrames(f - 10, f) >= 0.28) {
                lastF = f;
                break;
            }
        }
        if (firstF < 0 || lastF <= firstF || (lastF - firstF) * HOP_MS < 10_000) {
            return lyrics;
        }

        // Build active vocal regions (skipping long >=2.5s instrumental gaps, ignoring short beat blips).
        List<int[]> regions = new ArrayList<>();
        int regStart = -1;
        int activeRun = 0;
        int quietRun = 0;
        for (int f = firstF; f <= lastF; f++) {
            boolean active = features.meanActivityFrames(
                Math.max(0, f - 4), Math.min(features.numFrames, f + 5)) >= 0.24;
            if (active) {
                activeRun++;
                if (regStart < 0 && activeRun >= 8) {
                    regStart = Math.max(firstF, f - activeRun + 1);
                    quietRun = 0;
                } else if (regStart >= 0 && activeRun >= 6) {
                    quietRun = 0;
                }
            } else {
                activeRun = 0;
                if (regStart >= 0) {
                    quietRun++;
                    if (quietRun >= 110) { // >= 2.2s quiet/instrumental break
                        int regEnd = f - quietRun + 1;
                        if (regEnd - regStart >= 20) regions.add(new int[] {regStart, regEnd});
                        regStart = -1;
                        quietRun = 0;
                    }
                }
            }
        }
        if (regStart >= 0) {
            int regEnd = Math.min(features.numFrames, lastF + 5);
            if (regEnd - regStart >= 20) regions.add(new int[] {regStart, regEnd});
        }
        if (regions.isEmpty()) {
            regions.add(new int[] {firstF, lastF});
        }

        int totalActiveFrames = 0;
        for (int[] r : regions) totalActiveFrames += (r[1] - r[0]);
        if (totalActiveFrames < 400) return lyrics;

        int n = lines.size();
        List<int[]> stanzas = new ArrayList<>();
        int stStart = 0;
        for (int i = 1; i < n; i++) {
            if (stanzaBreaks.get(i).booleanValue()) {
                stanzas.add(new int[] {stStart, i});
                stStart = i;
            }
        }
        stanzas.add(new int[] {stStart, n});

        double[] weights = new double[n];
        for (int i = 0; i < n; i++) {
            List<WordToken> toks = tokenizeLine(lines.get(i));
            weights[i] = estimateLineSpeechMs(toks) / 1000.0 + 0.2;
        }

        List<LyricsService.Line> rough = new ArrayList<>(n);
        if (stanzas.size() == regions.size()) {
            for (int s = 0; s < stanzas.size(); s++) {
                int[] st = stanzas.get(s);
                int[] reg = regions.get(s);
                double stW = 0.0;
                for (int i = st[0]; i < st[1]; i++) stW += weights[i];
                double acc = 0.0;
                int regLen = Math.max(1, reg[1] - reg[0]);
                for (int i = st[0]; i < st[1]; i++) {
                    int tMs = (int) Math.round((reg[0] + regLen * (acc / stW)) * HOP_MS);
                    acc += weights[i];
                    int endMs = (int) Math.round((reg[0] + regLen * (acc / stW)) * HOP_MS);
                    rough.add(new LyricsService.Line(tMs, Math.max(tMs + 250, endMs), lines.get(i),
                        Collections.<LyricsService.Line.Word>emptyList()));
                }
            }
        } else {
            double totalW = 0.0;
            for (int i = 0; i < n; i++) {
                if (i > 0 && stanzaBreaks.get(i).booleanValue()) totalW += 0.9;
                totalW += weights[i];
            }
            double acc = 0.0;
            for (int i = 0; i < n; i++) {
                if (i > 0 && stanzaBreaks.get(i).booleanValue()) acc += 0.9;
                double startActiveF = totalActiveFrames * (acc / totalW);
                acc += weights[i];
                double endActiveF = totalActiveFrames * (acc / totalW);
                int tMs = mapActiveFrameToMs(regions, startActiveF);
                int endMs = mapActiveFrameToMs(regions, endActiveF);
                rough.add(new LyricsService.Line(tMs, Math.max(tMs + 250, endMs), lines.get(i),
                    Collections.<LyricsService.Line.Word>emptyList()));
            }
        }
        GlobalFit fit = new GlobalFit(0, 1.0, 0.5, 0.55);
        List<LyricsService.Line> aligned = refineLinesAndWords(rough, features, fit);
        return lyrics.withAlignment(aligned, 0, 1.0, 0.55, lyrics.alternates);
    }

    private static int mapActiveFrameToMs(List<int[]> regions, double activeFrame) {
        double rem = Math.max(0.0, activeFrame);
        for (int i = 0; i < regions.size(); i++) {
            int[] r = regions.get(i);
            int len = r[1] - r[0];
            if (rem <= len || i == regions.size() - 1) {
                return (int) Math.round((r[0] + Math.min(len, rem)) * HOP_MS);
            }
            rem -= len;
        }
        return 0;
    }

    static List<WordToken> tokenizeLine(String text) {
        if (text == null || text.isEmpty()) return Collections.emptyList();
        List<WordToken> tokens = new ArrayList<>();
        for (int i = 0; i < text.length();) {
            int start = i;
            boolean space = Character.isWhitespace(text.codePointAt(i));
            do {
                i += Character.charCount(text.codePointAt(i));
            } while (i < text.length() && Character.isWhitespace(text.codePointAt(i)) == space);
            if (!space) {
                int syl = countSyllables(text, start, i);
                int letters = 0;
                double pause = 0.0;
                for (int p = start; p < i;) {
                    int cp = text.codePointAt(p);
                    p += Character.charCount(cp);
                    if (Character.isLetterOrDigit(cp)) letters++;
                    else if (cp == ',' || cp == ';' || cp == ':') pause = Math.max(pause, 0.75);
                    else if (cp == '.' || cp == '!' || cp == '?' || cp == '\u2014' || cp == '\u2026') {
                        pause = Math.max(pause, 1.2);
                    }
                }
                double weight = Math.max(0.75, syl + 0.16 * letters + pause);
                tokens.add(new WordToken(start, i, weight, syl));
            }
        }
        return tokens;
    }

    static int countSyllables(String text, int start, int end) {
        int count = 0;
        boolean prevVowel = false;
        int latinLetters = 0;
        int lastLetterCp = 0;
        for (int i = start; i < end;) {
            int cp = text.codePointAt(i);
            i += Character.charCount(cp);
            if (isHangulSyllable(cp) || isCjkOrKana(cp)) {
                count++;
                prevVowel = false;
                continue;
            }
            if (isIndicVirama(cp)) {
                // Virama / pulli suppresses the inherent vowel of the preceding consonant.
                if (count > 0) count--;
                prevVowel = false;
                continue;
            }
            if (isIndicDependentVowel(cp)) {
                // Dependent vowel sign replaces the inherent vowel already counted on its consonant.
                prevVowel = false;
                continue;
            }
            if (isIndicConsonantOrIndependentVowel(cp)) {
                count++;
                prevVowel = false;
                continue;
            }
            if (Character.isLetter(cp)) {
                latinLetters++;
                lastLetterCp = Character.toLowerCase(cp);
                boolean vowel = isLatinVowel(lastLetterCp);
                if (vowel && !prevVowel) count++;
                prevVowel = vowel;
            } else if (Character.isDigit(cp)) {
                count++;
                prevVowel = false;
            } else {
                prevVowel = false;
            }
        }
        // Adjust common silent trailing 'e' in English words (e.g. "time", "dance") when > 1 vowel group.
        if (latinLetters >= 3 && lastLetterCp == 'e' && count > 1) {
            count--;
        }
        return Math.max(1, count);
    }

    private static int estimateLineSpeechMs(List<WordToken> tokens) {
        if (tokens.isEmpty()) return 1200;
        double sum = 0.0;
        for (WordToken t : tokens) sum += t.weight;
        return (int) Math.max(650, Math.min(6800, Math.round(sum * 195.0 + 180.0)));
    }

    private static boolean isLatinVowel(int cp) {
        switch (cp) {
            case 'a': case 'e': case 'i': case 'o': case 'u': case 'y':
            case 0x00E0: case 0x00E1: case 0x00E2: case 0x00E3: case 0x00E4: case 0x00E5:
            case 0x00E8: case 0x00E9: case 0x00EA: case 0x00EB:
            case 0x00EC: case 0x00ED: case 0x00EE: case 0x00EF:
            case 0x00F2: case 0x00F3: case 0x00F4: case 0x00F5: case 0x00F6:
            case 0x00F9: case 0x00FA: case 0x00FB: case 0x00FC: case 0x00FD: case 0x00FF:
                return true;
            default:
                return false;
        }
    }

    private static boolean isHangulSyllable(int cp) {
        return cp >= 0xAC00 && cp <= 0xD7AF;
    }

    private static boolean isCjkOrKana(int cp) {
        return (cp >= 0x4E00 && cp <= 0x9FFF)
            || (cp >= 0x3040 && cp <= 0x30FF);
    }

    private static boolean isIndicVirama(int cp) {
        return cp == 0x0BCD || cp == 0x094D || cp == 0x0C4D || cp == 0x0CCD
            || cp == 0x0D4D || cp == 0x09CD || cp == 0x0A4D || cp == 0x0ACD || cp == 0x0B4D;
    }

    private static boolean isIndicDependentVowel(int cp) {
        // Tamil (0BBE..0BCC), Devanagari (093E..094C), Telugu/Kannada/Malayalam/Bengali/Gujarati/Oriya/Gurmukhi.
        return (cp >= 0x0BBE && cp <= 0x0BCC)
            || (cp >= 0x093E && cp <= 0x094C)
            || (cp >= 0x09BE && cp <= 0x09CC)
            || (cp >= 0x0A3E && cp <= 0x0A4C)
            || (cp >= 0x0ABE && cp <= 0x0ACC)
            || (cp >= 0x0B3E && cp <= 0x0B4C)
            || (cp >= 0x0C3E && cp <= 0x0C4C)
            || (cp >= 0x0CBE && cp <= 0x0CCC)
            || (cp >= 0x0D3E && cp <= 0x0D4C);
    }

    private static boolean isIndicConsonantOrIndependentVowel(int cp) {
        return cp >= 0x0900 && cp <= 0x0D7F && Character.isLetter(cp);
    }

    private static void fft256(double[] re, double[] im) {
        for (int i = 0; i < FFT_SIZE; i++) {
            int j = BITREV[i];
            if (i < j) {
                double tr = re[i]; re[i] = re[j]; re[j] = tr;
                double ti = im[i]; im[i] = im[j]; im[j] = ti;
            }
        }
        for (int size = 2; size <= FFT_SIZE; size <<= 1) {
            int half = size >> 1;
            int step = FFT_SIZE / size;
            for (int start = 0; start < FFT_SIZE; start += size) {
                for (int k = 0; k < half; k++) {
                    int tw = k * step;
                    double wr = FFT_COS[tw];
                    double wi = FFT_SIN[tw];
                    int even = start + k;
                    int odd = even + half;
                    double tr = wr * re[odd] - wi * im[odd];
                    double ti = wr * im[odd] + wi * re[odd];
                    re[odd] = re[even] - tr;
                    im[odd] = im[even] - ti;
                    re[even] += tr;
                    im[even] += ti;
                }
            }
        }
    }

    private static double sumTopK(double[] values, int k) {
        double[] top = new double[k];
        for (double v : values) {
            if (v <= top[0]) continue;
            top[0] = v;
            for (int i = 1; i < k && top[i - 1] > top[i]; i++) {
                double tmp = top[i];
                top[i] = top[i - 1];
                top[i - 1] = tmp;
            }
        }
        double sum = 0.0;
        for (double v : top) sum += v;
        return sum;
    }

    private static float percentile(float[] values, double q) {
        if (values.length == 0) return 0.0f;
        float[] copy = Arrays.copyOf(values, values.length);
        Arrays.sort(copy);
        int idx = Math.max(0, Math.min(copy.length - 1, (int) Math.round(q * (copy.length - 1))));
        return copy[idx];
    }

    private static double clamp(double v, double lo, double hi) {
        return Math.max(lo, Math.min(hi, v));
    }

    private LyricAligner() { }
}
