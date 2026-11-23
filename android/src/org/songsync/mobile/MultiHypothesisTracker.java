package org.songsync.mobile;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/**
 * Multi-hypothesis position tracker with 12-bin harmonic Chroma indexing and zero-network
 * local echo/seek/cache vetting.
 *
 * Designed to complement time-domain waveform/landmark correlation: Chroma stays robust across
 * speaker EQ, distance attenuation (1-10+ ft), and room reverb where raw waveform phase degrades.
 */
final class MultiHypothesisTracker {
    static final int CHROMA_BINS = 12;
    static final int CHROMA_HOP_SAMPLES = 300; // 50 ms @ 6000 Hz (20 fps)
    static final int CHROMA_FFT_SIZE = 1024;
    private static final int MAX_HYPOTHESES = 4;
    private static final long HYPOTHESIS_TTL_NS = 7_000_000_000L;

    static final class ChromaHit {
        final int startSample;
        final double cosine;
        final double combinedScore;

        ChromaHit(int startSample, double cosine, double combinedScore) {
            this.startSample = startSample;
            this.cosine = cosine;
            this.combinedScore = combinedScore;
        }
    }

    static final class Hypothesis {
        double anchorSample;
        long anchorNs;
        double smoothedScore;
        double lastChroma;
        int consecutiveHits;
        long lastUpdatedNs;
        String method;

        Hypothesis(
            double anchorSample,
            long anchorNs,
            double score,
            double chroma,
            String method
        ) {
            this.anchorSample = anchorSample;
            this.anchorNs = anchorNs;
            this.smoothedScore = score;
            this.lastChroma = chroma;
            this.consecutiveHits = 1;
            this.lastUpdatedNs = anchorNs;
            this.method = method == null ? "" : method;
        }

        double projectedSampleAt(long atNs) {
            return anchorSample + ((atNs - anchorNs) * (double) Matcher.RATE) / 1_000_000_000.0;
        }
    }

    enum LocalExplainKind {
        UNEXPLAINED_EXTERNAL,
        EXPLAINED_CURRENT_POSITION,
        EXPLAINED_CURRENT_SEEK
    }

    static final class LocalExplainResult {
        final LocalExplainKind kind;
        final int seekSample;
        final double waveformScore;
        final double chromaCosine;

        LocalExplainResult(
            LocalExplainKind kind,
            int seekSample,
            double waveformScore,
            double chromaCosine
        ) {
            this.kind = kind;
            this.seekSample = seekSample;
            this.waveformScore = waveformScore;
            this.chromaCosine = chromaCosine;
        }
    }

    /** Compact precomputed 12-pitch-class L2-normalized chromagram at 20 fps (6 kHz input). */
    static final class ChromaIndex {
        final int numFrames;
        final float[] vectors; // numFrames * 12, L2-normalized per frame
        final float[] energy;  // numFrames, tonal band RMS proxy

        private static final float[] HANN_1024 = new float[CHROMA_FFT_SIZE];
        private static final int MIN_BIN = 13;  // ~76 Hz
        private static final int MAX_BIN = 440; // ~2578 Hz
        private static final int[] BIN_PC_LOW = new int[MAX_BIN + 1];
        private static final int[] BIN_PC_HIGH = new int[MAX_BIN + 1];
        private static final float[] BIN_W_LOW = new float[MAX_BIN + 1];
        private static final float[] BIN_W_HIGH = new float[MAX_BIN + 1];

        static {
            for (int i = 0; i < CHROMA_FFT_SIZE; i++) {
                HANN_1024[i] = (float) (0.5 * (1.0 - Math.cos(2.0 * Math.PI * i / CHROMA_FFT_SIZE)));
            }
            for (int b = MIN_BIN; b <= MAX_BIN; b++) {
                double hz = b * ((double) Matcher.RATE / CHROMA_FFT_SIZE);
                double midi = 69.0 + 12.0 * (Math.log(hz / 440.0) / Math.log(2.0));
                int mFloor = (int) Math.floor(midi);
                double frac = midi - mFloor;
                int pcLow = ((mFloor % 12) + 12) % 12;
                int pcHigh = (pcLow + 1) % 12;
                // Emphasize mid musical fundamentals (110 Hz..1.6 kHz).
                double bandWeight = (hz >= 110.0 && hz <= 1600.0) ? 1.0 : 0.65;
                BIN_PC_LOW[b] = pcLow;
                BIN_PC_HIGH[b] = pcHigh;
                BIN_W_LOW[b] = (float) ((1.0 - frac) * bandWeight);
                BIN_W_HIGH[b] = (float) (frac * bandWeight);
            }
        }

        private ChromaIndex(int numFrames, float[] vectors, float[] energy) {
            this.numFrames = numFrames;
            this.vectors = vectors;
            this.energy = energy;
        }

        static ChromaIndex build(float[] mono6k) {
            if (mono6k == null || mono6k.length < CHROMA_FFT_SIZE) {
                return new ChromaIndex(0, new float[0], new float[0]);
            }
            int frames = 1 + (mono6k.length - CHROMA_FFT_SIZE) / CHROMA_HOP_SAMPLES;
            float[] vec = new float[frames * CHROMA_BINS];
            float[] eng = new float[frames];
            double[] re = new double[CHROMA_FFT_SIZE];
            double[] im = new double[CHROMA_FFT_SIZE];
            float[] rawChroma = new float[CHROMA_BINS];

            for (int f = 0; f < frames; f++) {
                int start = f * CHROMA_HOP_SAMPLES;
                for (int i = 0; i < CHROMA_FFT_SIZE; i++) {
                    re[i] = mono6k[start + i] * HANN_1024[i];
                    im[i] = 0.0;
                }
                fft1024(re, im);

                Arrays.fill(rawChroma, 0.0f);
                double tonalEnergy = 0.0;
                for (int b = MIN_BIN; b <= MAX_BIN; b++) {
                    double p = re[b] * re[b] + im[b] * im[b];
                    if (p <= 1e-18) continue;
                    // Compressed amplitude sqrt(sqrt(p)) resists narrow resonance spikes from cheap speakers.
                    float amp = (float) Math.sqrt(Math.sqrt(p));
                    tonalEnergy += p;
                    rawChroma[BIN_PC_LOW[b]] += amp * BIN_W_LOW[b];
                    rawChroma[BIN_PC_HIGH[b]] += amp * BIN_W_HIGH[b];
                }
                double normSq = 0.0;
                for (int c = 0; c < CHROMA_BINS; c++) {
                    normSq += rawChroma[c] * rawChroma[c];
                }
                double invNorm = normSq > 1e-12 ? 1.0 / Math.sqrt(normSq) : 0.0;
                int base = f * CHROMA_BINS;
                for (int c = 0; c < CHROMA_BINS; c++) {
                    vec[base + c] = (float) (rawChroma[c] * invNorm);
                }
                eng[f] = (float) Math.sqrt(tonalEnergy / (MAX_BIN - MIN_BIN + 1));
            }
            return new ChromaIndex(frames, vec, eng);
        }

        double scoreAt(ChromaIndex query, int startSample) {
            if (query == null || query.numFrames <= 0 || numFrames < query.numFrames) return 0.0;
            int centerFrame = Math.round((float) startSample / CHROMA_HOP_SAMPLES);
            int lo = Math.max(0, centerFrame - 4);
            int hi = Math.min(numFrames - query.numFrames, centerFrame + 4);
            double best = 0.0;
            for (int f = lo; f <= hi; f++) {
                double s = cosineAtFrame(query, f, 1);
                if (s > best) best = s;
            }
            return best;
        }

        ChromaHit[] searchTopK(float[] query6k, int maxCandidates, double minCosine, int minSepSamples) {
            ChromaIndex q = build(query6k);
            return searchTopK(q, maxCandidates, minCosine, minSepSamples);
        }

        ChromaHit[] searchTopK(ChromaIndex q, int maxCandidates, double minCosine, int minSepSamples) {
            if (q == null || q.numFrames < 4 || numFrames < q.numFrames) {
                return new ChromaHit[0];
            }
            int limit = numFrames - q.numFrames;
            int coarseStride = q.numFrames >= 45 ? 2 : 1;
            double[] scores = new double[limit + 1];
            double bestScore = 0.0;

            for (int f = 0; f <= limit; f++) {
                double s = cosineAtFrame(q, f, coarseStride);
                scores[f] = s;
                if (s > bestScore) bestScore = s;
            }
            if (bestScore < minCosine * 0.85) {
                return new ChromaHit[0];
            }

            // Refine peak neighborhoods at full step=1 resolution when coarseStride > 1.
            if (coarseStride > 1) {
                double threshold = Math.max(minCosine * 0.88, bestScore - 0.14);
                for (int f = 0; f <= limit; f++) {
                    if (scores[f] >= threshold) {
                        scores[f] = cosineAtFrame(q, f, 1);
                    }
                }
            }

            List<Integer> peaks = new ArrayList<>();
            for (int f = 0; f <= limit; f++) {
                double cur = scores[f];
                if (cur < minCosine) continue;
                double left = f > 0 ? scores[f - 1] : 0.0;
                double right = f < limit ? scores[f + 1] : 0.0;
                if (cur >= left && cur >= right) {
                    peaks.add(Integer.valueOf(f));
                }
            }
            if (peaks.isEmpty()) return new ChromaHit[0];

            Collections.sort(peaks, (a, b) -> Double.compare(scores[b.intValue()], scores[a.intValue()]));
            int minSepFrames = Math.max(1, minSepSamples / CHROMA_HOP_SAMPLES);
            List<ChromaHit> chosen = new ArrayList<>();
            for (int idx = 0; idx < peaks.size() && chosen.size() < maxCandidates; idx++) {
                int f = peaks.get(idx).intValue();
                boolean tooClose = false;
                for (ChromaHit existing : chosen) {
                    int existingFrame = existing.startSample / CHROMA_HOP_SAMPLES;
                    if (Math.abs(existingFrame - f) < minSepFrames) {
                        tooClose = true;
                        break;
                    }
                }
                if (!tooClose) {
                    chosen.add(new ChromaHit(f * CHROMA_HOP_SAMPLES, scores[f], scores[f]));
                }
            }
            return chosen.toArray(new ChromaHit[0]);
        }

        private double cosineAtFrame(ChromaIndex q, int startFrame, int step) {
            double weightedSum = 0.0;
            double weightSum = 0.0;
            for (int qf = 0; qf < q.numFrames; qf += step) {
                float w = 0.25f + Math.min(2.0f, q.energy[qf] * 25.0f);
                int tOff = (startFrame + qf) * CHROMA_BINS;
                int qOff = qf * CHROMA_BINS;
                double dot = 0.0;
                for (int c = 0; c < CHROMA_BINS; c++) {
                    dot += (double) vectors[tOff + c] * q.vectors[qOff + c];
                }
                weightedSum += w * dot;
                weightSum += w;
            }
            return weightSum > 0.0 ? weightedSum / weightSum : 0.0;
        }
    }

    private final List<Hypothesis> pool = new ArrayList<>(MAX_HYPOTHESES);

    synchronized void reset() {
        pool.clear();
    }

    synchronized void recordPrimary(double sample, long atNs, double score, String method) {
        pruneLocked(atNs);
        upsertLocked(sample, atNs, score, 0.0, method);
    }

    /**
     * Searches for competing seek positions using both landmark matching and EQ/reverb-invariant
     * 12-bin Chroma peaks, then updates the multi-hypothesis pool and promotes any corroborated
     * seek destination out of speaker-echo hold.
     */
    synchronized Hypothesis evaluateSeekHypothesis(
        Matcher matcher,
        ChromaIndex chroma,
        float[] query6k,
        long queryAtNs,
        double expectedLastSample,
        boolean fast,
        boolean exhaustive
    ) {
        if (matcher == null || query6k == null || query6k.length < CHROMA_FFT_SIZE) return null;
        pruneLocked(queryAtNs);

        Matcher.Hit bestHit = exhaustive
            ? matcher.locate(query6k)
            : matcher.locateLandmarksOnly(query6k);
        double bestChroma = 0.0;

        // Probe freshest 3.0 s trailing slice first/alongside so sudden forward/backward seeks
        // are not drowned out by 5 s of pre-seek audio in the same window.
        int recentLen = 3 * Matcher.RATE;
        if (query6k.length >= recentLen + 1500) {
            int deltaOffset = query6k.length - recentLen;
            float[] recent = Arrays.copyOfRange(query6k, deltaOffset, query6k.length);
            Matcher.Hit recentHit = exhaustive
                ? matcher.locate(recent)
                : matcher.locateLandmarksOnly(recent);
            if (recentHit != null && recentHit.start >= deltaOffset && recentHit.score >= (fast ? 0.30 : 0.33)) {
                int adjStart = recentHit.start - deltaOffset;
                if (Math.abs(adjStart - expectedLastSample) > (500.0 * Matcher.RATE) / 1000.0) {
                    if (bestHit == null || recentHit.score > bestHit.score) {
                        bestHit = new Matcher.Hit(adjStart, recentHit.score, recentHit.method);
                    }
                }
            }
            if (chroma != null && chroma.numFrames > 0) {
                ChromaIndex rChroma = ChromaIndex.build(recent);
                ChromaHit[] rHits = chroma.searchTopK(rChroma, 3, 0.62, 4 * Matcher.RATE);
                for (ChromaHit ch : rHits) {
                    int adjStart = ch.startSample - deltaOffset;
                    if (adjStart >= 0 && Math.abs(adjStart - expectedLastSample) > (500.0 * Matcher.RATE) / 1000.0) {
                        int lo = Math.max(0, ch.startSample - 2 * Matcher.RATE);
                        int hi = ch.startSample + 2 * Matcher.RATE;
                        Matcher.Hit narrowed = matcher.trackRange(
                            recent, lo, hi, "chroma_seek", fast ? 0.24 : 0.27, 1.08);
                        if (narrowed != null && narrowed.start >= deltaOffset) {
                            double weighted = narrowed.score + 0.15 * ch.cosine;
                            double bestWeighted = bestHit == null ? -1.0 : (bestHit.score + 0.15 * bestChroma);
                            if (weighted > bestWeighted) {
                                bestHit = new Matcher.Hit(narrowed.start - deltaOffset, narrowed.score, "chroma_seek");
                                bestChroma = ch.cosine;
                            }
                        }
                    }
                }
            }
        }

        if (chroma != null && chroma.numFrames > 0) {
            ChromaIndex qChroma = ChromaIndex.build(query6k);
            ChromaHit[] cHits = chroma.searchTopK(qChroma, 4, 0.58, 4 * Matcher.RATE);
            for (ChromaHit ch : cHits) {
                if (bestHit == null || Math.abs(ch.startSample - expectedLastSample) > 500.0 * Matcher.RATE / 1000.0) {
                    int lo = Math.max(0, ch.startSample - (5 * Matcher.RATE) / 2);
                    int hi = ch.startSample + (5 * Matcher.RATE) / 2;
                    Matcher.Hit narrowed = matcher.trackRange(
                        query6k, lo, hi, "chroma_seek", fast ? 0.19 : 0.22, 1.08);
                    if (narrowed != null) {
                        double weighted = narrowed.score + 0.15 * ch.cosine;
                        double bestWeighted = bestHit == null ? -1.0 : (bestHit.score + 0.15 * bestChroma);
                        if (weighted > bestWeighted) {
                            bestHit = narrowed;
                            bestChroma = ch.cosine;
                        }
                    }
                }
            }
            if (bestHit != null && bestChroma == 0.0) {
                bestChroma = chroma.scoreAt(qChroma, bestHit.start);
            }
        }

        if (bestHit == null) return null;
        if (Math.abs(bestHit.start - expectedLastSample) <= (500.0 * Matcher.RATE) / 1000.0) {
            return null;
        }
        double minAccept = (bestChroma >= 0.72) ? (fast ? 0.22 : 0.24) : (fast ? 0.28 : 0.30);
        if (bestHit.score < minAccept) return null;

        Hypothesis hyp = upsertLocked(bestHit.start, queryAtNs, bestHit.score, bestChroma, bestHit.method);
        boolean twoHitConfirm = hyp.consecutiveHits >= 2 && hyp.smoothedScore >= (fast ? 0.25 : 0.27);
        boolean instantConsensus = bestHit.score >= (fast ? 0.34 : 0.38) && bestChroma >= 0.74;
        if (twoHitConfirm || instantConsensus) {
            return hyp;
        }
        return null;
    }

    /**
     * Zero-network check run before calling online Shazam:
     * downsamples residual/mic 16k audio to 6kHz and tests whether the current downloaded track
     * (either around the expected cursor OR at another seek offset) already explains the audio.
     */
    static LocalExplainResult evaluateLocalAudio(
        short[] mic16k,
        Matcher currentMatcher,
        ChromaIndex currentChroma,
        int expectedSample6k,
        boolean hasCurrentCursor
    ) {
        if (mic16k == null || mic16k.length < 3200 || currentMatcher == null) {
            return new LocalExplainResult(LocalExplainKind.UNEXPLAINED_EXTERNAL, -1, 0.0, 0.0);
        }
        float[] q6k = downsample16kTo6k(mic16k);
        if (q6k.length < 2 * Matcher.RATE) {
            return new LocalExplainResult(LocalExplainKind.UNEXPLAINED_EXTERNAL, -1, 0.0, 0.0);
        }
        ChromaIndex qChroma = currentChroma != null && currentChroma.numFrames > 0
            ? ChromaIndex.build(q6k)
            : null;

        // 1. Check around expected playback cursor first (echo or drifted current song).
        // Require solid waveform lock (or strong dual waveform+chroma agreement) so repeating
        // choruses or residual room bleed never indefinitely block Shazam identity checks.
        if (hasCurrentCursor && expectedSample6k >= 0) {
            double cScore = qChroma != null ? currentChroma.scoreAt(qChroma, expectedSample6k) : 0.0;
            Matcher.Hit nearHit = currentMatcher.trackWide(q6k, expectedSample6k, 3 * Matcher.RATE);
            double wScore = nearHit != null ? nearHit.score : 0.0;
            if (wScore >= 0.34 || (cScore >= 0.86 && wScore >= 0.26)) {
                return new LocalExplainResult(
                    LocalExplainKind.EXPLAINED_CURRENT_POSITION, expectedSample6k, wScore, cScore);
            }
        }

        // 2. Check anywhere inside current song (fast landmark lookup + chroma seek check).
        Matcher.Hit anywhereHit = currentMatcher.locateLandmarksOnly(q6k);
        if (anywhereHit != null && anywhereHit.score >= 0.30) {
            double cScore = qChroma != null ? currentChroma.scoreAt(qChroma, anywhereHit.start) : 0.0;
            if (hasCurrentCursor && Math.abs(anywhereHit.start - expectedSample6k) <= (2500 * Matcher.RATE) / 1000) {
                return new LocalExplainResult(
                    LocalExplainKind.EXPLAINED_CURRENT_POSITION, anywhereHit.start, anywhereHit.score, cScore);
            }
            if (anywhereHit.score >= 0.34 || (anywhereHit.score >= 0.28 && cScore >= 0.80)) {
                return new LocalExplainResult(
                    LocalExplainKind.EXPLAINED_CURRENT_SEEK, anywhereHit.start, anywhereHit.score, cScore);
            }
        }

        // 3. Check chroma top-2 peaks even if landmarks were partially masked by reverb/EQ.
        if (qChroma != null && currentChroma != null) {
            ChromaHit[] cHits = currentChroma.searchTopK(qChroma, 2, 0.78, 4 * Matcher.RATE);
            for (ChromaHit ch : cHits) {
                Matcher.Hit narrowed = currentMatcher.trackRange(
                    q6k,
                    Math.max(0, ch.startSample - 2 * Matcher.RATE),
                    ch.startSample + 2 * Matcher.RATE,
                    "local_chroma_check",
                    0.26,
                    1.08);
                if (narrowed != null && narrowed.score >= 0.30) {
                    boolean nearCur = hasCurrentCursor
                        && Math.abs(narrowed.start - expectedSample6k) <= (2500 * Matcher.RATE) / 1000;
                    return new LocalExplainResult(
                        nearCur ? LocalExplainKind.EXPLAINED_CURRENT_POSITION : LocalExplainKind.EXPLAINED_CURRENT_SEEK,
                        narrowed.start,
                        narrowed.score,
                        ch.cosine);
                }
            }
        }

        return new LocalExplainResult(LocalExplainKind.UNEXPLAINED_EXTERNAL, -1, 0.0, 0.0);
    }

    static float[] downsample16kTo6k(short[] pcm16k) {
        if (pcm16k == null || pcm16k.length < 16) return new float[0];
        float[] filt = new float[pcm16k.length];
        filt[0] = pcm16k[0] / 32768f;
        for (int i = 1; i + 1 < pcm16k.length; i++) {
            filt[i] = (0.25f * pcm16k[i - 1] + 0.50f * pcm16k[i] + 0.25f * pcm16k[i + 1]) / 32768f;
        }
        filt[pcm16k.length - 1] = pcm16k[pcm16k.length - 1] / 32768f;

        int outLen = (int) Math.floor((pcm16k.length - 1) * (6000.0 / 16000.0));
        if (outLen <= 0) return new float[0];
        float[] out = new float[outLen];
        double ratio = 16000.0 / 6000.0;
        for (int i = 0; i < outLen; i++) {
            double pos = i * ratio;
            int idx = (int) pos;
            float frac = (float) (pos - idx);
            float a = filt[idx];
            float b = filt[Math.min(filt.length - 1, idx + 1)];
            out[i] = a + frac * (b - a);
        }
        return out;
    }

    private void pruneLocked(long nowNs) {
        for (int i = pool.size() - 1; i >= 0; i--) {
            if (nowNs - pool.get(i).lastUpdatedNs > HYPOTHESIS_TTL_NS) {
                pool.remove(i);
            }
        }
    }

    private Hypothesis upsertLocked(
        double sample, long atNs, double score, double chroma, String method
    ) {
        double mergeTolSamples = (650.0 * Matcher.RATE) / 1000.0;
        Hypothesis bestMatch = null;
        double bestDist = Double.MAX_VALUE;
        for (Hypothesis h : pool) {
            double projected = h.projectedSampleAt(atNs);
            double dist = Math.abs(projected - sample);
            if (dist <= mergeTolSamples && dist < bestDist) {
                bestDist = dist;
                bestMatch = h;
            }
        }
        if (bestMatch != null) {
            bestMatch.anchorSample = sample;
            bestMatch.anchorNs = atNs;
            bestMatch.smoothedScore = 0.45 * bestMatch.smoothedScore + 0.55 * score;
            if (chroma > 0.0) bestMatch.lastChroma = chroma;
            bestMatch.consecutiveHits++;
            bestMatch.lastUpdatedNs = atNs;
            bestMatch.method = method == null ? "" : method;
            return bestMatch;
        }
        Hypothesis created = new Hypothesis(sample, atNs, score, chroma, method);
        if (pool.size() >= MAX_HYPOTHESES) {
            int worstIdx = 0;
            for (int i = 1; i < pool.size(); i++) {
                Hypothesis a = pool.get(i);
                Hypothesis b = pool.get(worstIdx);
                if (a.consecutiveHits < b.consecutiveHits
                    || (a.consecutiveHits == b.consecutiveHits && a.smoothedScore < b.smoothedScore)) {
                    worstIdx = i;
                }
            }
            pool.remove(worstIdx);
        }
        pool.add(created);
        return created;
    }

    private static void fft1024(double[] re, double[] im) {
        int n = CHROMA_FFT_SIZE;
        for (int i = 1, j = 0; i < n; i++) {
            int bit = n >> 1;
            for (; (j & bit) != 0; bit >>= 1) {
                j ^= bit;
            }
            j ^= bit;
            if (i < j) {
                double tr = re[i];
                double ti = im[i];
                re[i] = re[j];
                im[i] = im[j];
                re[j] = tr;
                im[j] = ti;
            }
        }
        for (int len = 2; len <= n; len <<= 1) {
            double ang = -2.0 * Math.PI / len;
            double wStepRe = Math.cos(ang);
            double wStepIm = Math.sin(ang);
            int half = len >> 1;
            for (int i = 0; i < n; i += len) {
                double wRe = 1.0;
                double wIm = 0.0;
                for (int j = 0; j < half; j++) {
                    int u = i + j;
                    int v = u + half;
                    double tRe = re[v] * wRe - im[v] * wIm;
                    double tIm = re[v] * wIm + im[v] * wRe;
                    re[v] = re[u] - tRe;
                    im[v] = im[u] - tIm;
                    re[u] += tRe;
                    im[u] += tIm;
                    double nextWRe = wRe * wStepRe - wIm * wStepIm;
                    wIm = wRe * wStepIm + wIm * wStepRe;
                    wRe = nextWRe;
                }
            }
        }
    }
}
