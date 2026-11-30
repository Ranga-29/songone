package org.songsync.mobile;

import java.util.Arrays;

/**
 * Audio alignment for one reference recording using spectral landmark indexing,
 * normalized FFT cross-correlation, and sub-excerpt fallback.
 */
final class Matcher {
    static final int RATE = 6000;
    static final int MAX_SAMPLES = 12 * 60 * RATE;
    static final int TRACK_RADIUS = RATE / 8;

    private static final int LM_FFT = 1024;
    private static final int LM_HOP = 256;
    private static final int LM_BINS = LM_FFT / 2;
    private static final int PEAK_TIME_RADIUS = 4;
    private static final int PEAK_FREQ_RADIUS = 5;
    private static final float PEAK_FLOOR_RATIO = (float) Math.pow(10.0, -55.0 / 20.0);
    private static final float FRAME_FLOOR_RATIO = (float) Math.pow(10.0, -24.0 / 20.0);
    private static final int MIN_DELTA = 1;
    private static final int MAX_DELTA = 64;
    private static final int FANOUT = 8;
    private static final int MIN_LANDMARK_VOTES = 10;
    private static final int MAX_LANDMARK_CANDIDATES = 8;

    private static final float[] HANN = new float[LM_FFT];
    private static final int[] LM_BITREV = new int[LM_FFT];
    private static final double[] LM_COS = new double[LM_FFT / 2];
    private static final double[] LM_SIN = new double[LM_FFT / 2];

    static {
        for (int i = 0; i < LM_FFT; i++) {
            HANN[i] = (float) (0.5 * (1.0 - Math.cos(2.0 * Math.PI * i / LM_FFT)));
            int rev = 0;
            int x = i;
            for (int bit = 0; bit < 10; bit++) {
                rev = (rev << 1) | (x & 1);
                x >>= 1;
            }
            LM_BITREV[i] = rev;
        }
        for (int k = 0; k < LM_FFT / 2; k++) {
            double angle = -2.0 * Math.PI * k / LM_FFT;
            LM_COS[k] = Math.cos(angle);
            LM_SIN[k] = Math.sin(angle);
        }
    }

    static final class Hit {
        final int start;
        final double score;
        final String method;

        Hit(int start, double score) {
            this(start, score, "");
        }

        Hit(int start, double score, String method) {
            this.start = start;
            this.score = score;
            this.method = method;
        }
    }

    static final class Profile {
        final int start;
        final double[] scores;

        Profile(int start, double[] scores) {
            this.start = start;
            this.scores = scores;
        }
    }

    private final float[] reference;
    private long indexedChecksum;
    private boolean indexed;
    private volatile boolean landmarksIndexed;
    private volatile boolean warmupStarted;
    private boolean coarseIndexed;
    private boolean coarseHpIndexed;
    private double[] refSum;
    private double[] refSquares;
    private double[] refCoarseSum;
    private double[] refCoarseSquares;
    private int refCoarseLen;
    private float[] refCoarse;
    private double[] refCoarseHpSum;
    private double[] refCoarseHpSquares;
    private float[] refCoarseHp;
    private volatile int[] tableHash;
    private int[] tableStart;
    private int[] tableCount;
    private int[] landmarkFrames;

    Matcher(float[] reference) {
        this.reference = reference != null ? reference : new float[0];
        ensureStats();
    }

    private static float[] downsample2x(float[] src, int phase) {
        int n = Math.max(0, (src.length - phase) / 2);
        float[] out = new float[n];
        for (int i = 0; i < n; i++) {
            int j = i * 2 + phase;
            float prev = j > 0 ? src[j - 1] : src[j];
            float next = j + 1 < src.length ? src[j + 1] : src[j];
            out[i] = 0.25f * prev + 0.5f * src[j] + 0.25f * next;
        }
        return out;
    }

    private long computeChecksum() {
        long hash = 0x9e3779b97f4a7c15L;
        for (float v : reference) {
            hash = hash * 31L + Float.floatToRawIntBits(v);
        }
        return hash;
    }

    private void ensureStats() {
        long checksum = computeChecksum();
        if (indexed && checksum == indexedChecksum) return;
        indexedChecksum = checksum;
        indexed = true;
        landmarksIndexed = false;
        coarseIndexed = false;
        coarseHpIndexed = false;

        int len = reference.length;
        refSum = new double[len + 1];
        refSquares = new double[len + 1];
        for (int i = 0; i < len; i++) {
            double s = reference[i];
            refSum[i + 1] = refSum[i] + s;
            refSquares[i + 1] = refSquares[i] + s * s;
        }
    }

    private void ensureIndex() {
        ensureStats();
    }

    private synchronized void ensureLandmarkIndex() {
        ensureStats();
        if (landmarksIndexed) return;
        buildLandmarkIndex();
        landmarksIndexed = true;
    }

    void warmupLandmarksAsync() {
        if (landmarksIndexed || warmupStarted) return;
        warmupStarted = true;
        Thread t = new Thread(this::ensureLandmarkIndex, "song-sync landmarks");
        t.setDaemon(true);
        t.setPriority(Math.max(Thread.MIN_PRIORITY, Thread.NORM_PRIORITY - 1));
        t.start();
    }

    private void ensureCoarseIndex() {
        ensureIndex();
        if (coarseIndexed) return;
        coarseIndexed = true;

        float[] coarse = downsample2x(reference, 0);
        refCoarseLen = coarse.length;
        refCoarseSum = new double[refCoarseLen + 1];
        refCoarseSquares = new double[refCoarseLen + 1];
        for (int i = 0; i < refCoarseLen; i++) {
            double s = coarse[i];
            refCoarseSum[i + 1] = refCoarseSum[i] + s;
            refCoarseSquares[i + 1] = refCoarseSquares[i] + s * s;
        }
        refCoarse = refCoarseLen > 0 ? coarse : null;
    }

    private void ensureCoarseHpIndex() {
        ensureIndex();
        if (coarseHpIndexed) return;
        coarseHpIndexed = true;

        float[] coarse = downsample2x(highPassRumble(reference), 0);
        int len = coarse.length;
        refCoarseHpSum = new double[len + 1];
        refCoarseHpSquares = new double[len + 1];
        for (int i = 0; i < len; i++) {
            double s = coarse[i];
            refCoarseHpSum[i + 1] = refCoarseHpSum[i] + s;
            refCoarseHpSquares[i + 1] = refCoarseHpSquares[i] + s * s;
        }
        refCoarseHp = len > 0 ? coarse : null;
    }

    private void buildLandmarkIndex() {
        long[] landmarks = extractLandmarks(reference);
        int count = landmarks.length;
        if (count == 0) {
            tableHash = null;
            tableStart = null;
            tableCount = null;
            landmarkFrames = null;
            return;
        }
        Arrays.sort(landmarks);
        int unique = 0;
        int prevHash = -1;
        for (int i = 0; i < count; i++) {
            int h = (int) (landmarks[i] >>> 20);
            if (i == 0 || h != prevHash) {
                unique++;
                prevHash = h;
            }
        }
        int cap = nextPow2(Math.max(16, unique * 2));
        int mask = cap - 1;
        tableHash = new int[cap];
        Arrays.fill(tableHash, -1);
        tableStart = new int[cap];
        tableCount = new int[cap];
        landmarkFrames = new int[count];
        int i = 0;
        while (i < count) {
            int h = (int) (landmarks[i] >>> 20);
            int start = i;
            while (i < count && (int) (landmarks[i] >>> 20) == h) {
                landmarkFrames[i] = (int) (landmarks[i] & 0xFFFFFL);
                i++;
            }
            int slot = mixHash(h) & mask;
            while (tableHash[slot] != -1) {
                slot = (slot + 1) & mask;
            }
            tableHash[slot] = h;
            tableStart[slot] = start;
            tableCount[slot] = i - start;
        }
    }

    private int lookupSlot(int hash) {
        if (tableHash == null) return -1;
        int mask = tableHash.length - 1;
        int slot = mixHash(hash) & mask;
        while (true) {
            int existing = tableHash[slot];
            if (existing == hash) return slot;
            if (existing == -1) return -1;
            slot = (slot + 1) & mask;
        }
    }

    private static int mixHash(int x) {
        x ^= x >>> 16;
        x *= 0x7feb352d;
        x ^= x >>> 15;
        x *= 0x846ca68b;
        x ^= x >>> 16;
        return x;
    }

    private static long[] extractLandmarks(float[] samples) {
        if (samples.length < LM_FFT) return new long[0];
        int numFrames = (samples.length - LM_FFT) / LM_HOP + 1;
        float[][] mag = new float[numFrames][LM_BINS];
        float[] re = new float[LM_FFT];
        float[] im = new float[LM_FFT];
        float maxMag = 0;
        for (int t = 0; t < numFrames; t++) {
            int base = t * LM_HOP;
            for (int i = 0; i < LM_FFT; i++) {
                re[LM_BITREV[i]] = samples[base + i] * HANN[i];
            }
            Arrays.fill(im, 0f);
            fft1024PrePermuted(re, im);
            float[] row = mag[t];
            for (int b = 1; b < LM_BINS; b++) {
                float m = (float) Math.sqrt(re[b] * re[b] + im[b] * im[b]);
                row[b] = m;
                if (m > maxMag) maxMag = m;
            }
        }
        if (maxMag < 1e-7f) return new long[0];

        float[] frameMaxes = new float[numFrames];
        for (int t = 0; t < numFrames; t++) {
            float fm = 0;
            float[] cur = mag[t];
            for (int b = 1; b < LM_BINS; b++) {
                if (cur[b] > fm) fm = cur[b];
            }
            frameMaxes[t] = fm;
        }
        float[] sortedMaxes = frameMaxes.clone();
        Arrays.sort(sortedMaxes);
        float p95 = sortedMaxes[(int) Math.min(numFrames - 1, Math.floor(0.95 * (numFrames - 1)))];
        float robustMax = numFrames > 4 ? Math.max(maxMag * 0.25f, Math.min(maxMag, p95 * 2.0f)) : maxMag;
        float globalThreshold = robustMax * PEAK_FLOOR_RATIO;
        int[] peakFrames = new int[Math.max(64, numFrames * 2)];
        int[] peakBins = new int[peakFrames.length];
        int peakCount = 0;
        for (int t = 0; t < numFrames; t++) {
            int tMin = Math.max(0, t - PEAK_TIME_RADIUS);
            int tMax = Math.min(numFrames - 1, t + PEAK_TIME_RADIUS);
            float[] current = mag[t];
            float frameMax = frameMaxes[t];
            float threshold = Math.max(globalThreshold, frameMax * FRAME_FLOOR_RATIO);
            for (int b = 1; b < LM_BINS; b++) {
                float val = current[b];
                if (val < threshold) continue;
                // O(1) immediate-neighbor guard matching exact tie-breaking before scanning 9x11 window.
                if (b > 1 && current[b - 1] >= val) continue;
                if (b + 1 < LM_BINS && current[b + 1] > val) continue;
                if (t > 0 && mag[t - 1][b] >= val) continue;
                if (t + 1 < numFrames && mag[t + 1][b] > val) continue;
                int bMin = Math.max(1, b - PEAK_FREQ_RADIUS);
                int bMax = Math.min(LM_BINS - 1, b + PEAK_FREQ_RADIUS);
                boolean isPeak = true;
                for (int nt = tMin; nt <= tMax && isPeak; nt++) {
                    float[] row = mag[nt];
                    for (int nb = bMin; nb <= bMax; nb++) {
                        if (nt == t && nb == b) continue;
                        float other = row[nb];
                        if (other > val || (other == val && (nt < t || (nt == t && nb < b)))) {
                            isPeak = false;
                            break;
                        }
                    }
                }
                if (isPeak) {
                    if (peakCount == peakFrames.length) {
                        peakFrames = Arrays.copyOf(peakFrames, peakCount * 2);
                        peakBins = Arrays.copyOf(peakBins, peakCount * 2);
                    }
                    peakFrames[peakCount] = t;
                    peakBins[peakCount] = b;
                    peakCount++;
                }
            }
        }

        long[] landmarks = new long[Math.max(64, peakCount * 4)];
        int lmCount = 0;
        for (int i = 0; i < peakCount; i++) {
            int t1 = peakFrames[i];
            int f1 = peakBins[i];
            int pairs = 0;
            for (int j = i + 1; j < peakCount; j++) {
                int delta = peakFrames[j] - t1;
                if (delta < MIN_DELTA) continue;
                if (delta > MAX_DELTA) break;
                int f2 = peakBins[j];
                int hash = (f1 << 16) | (f2 << 7) | delta;
                if (lmCount == landmarks.length) {
                    landmarks = Arrays.copyOf(landmarks, lmCount * 2);
                }
                landmarks[lmCount++] = ((long) hash << 20) | (t1 & 0xFFFFFL);
                if (++pairs == FANOUT) break;
            }
        }
        return Arrays.copyOf(landmarks, lmCount);
    }

    static final class SignalQuality {
        final double rms;
        final double dbfs;
        final double noiseFloorRms;
        final double snrDb;
        final double crestFactor;
        final boolean usable;
        final boolean isSilence;

        SignalQuality(
            double rms,
            double dbfs,
            double noiseFloorRms,
            double snrDb,
            double crestFactor,
            boolean usable,
            boolean isSilence
        ) {
            this.rms = rms;
            this.dbfs = dbfs;
            this.noiseFloorRms = noiseFloorRms;
            this.snrDb = snrDb;
            this.crestFactor = crestFactor;
            this.usable = usable;
            this.isSilence = isSilence;
        }

        double normalizedScore() {
            if (!usable) return 0.0;
            double snrPart = Math.min(1.0, Math.max(0.0, snrDb / 18.0));
            double crestPart = Math.min(1.0, Math.max(0.0, (crestFactor - 1.5) / 6.0));
            return Math.round((0.7 * snrPart + 0.3 * crestPart) * 1000.0) / 1000.0;
        }
    }

    static SignalQuality evaluateSignal(float[] samples, int sampleRate) {
        if (samples == null || samples.length == 0) {
            return new SignalQuality(0.0, -180.0, 0.0, 0.0, 0.0, false, true);
        }
        double mean = 0.0;
        for (float v : samples) mean += v;
        mean /= samples.length;
        double sumSq = 0.0;
        double peak = 0.0;
        for (float v : samples) {
            double c = v - mean;
            sumSq += c * c;
            double abs = Math.abs(c);
            if (abs > peak) peak = abs;
        }
        double rms = Math.sqrt(sumSq / samples.length);
        double dbfs = 20.0 * Math.log10(Math.max(rms, 1e-9));
        if (rms < 3e-5) {
            return new SignalQuality(rms, dbfs, rms, 0.0, 0.0, false, true);
        }
        double crest = rms > 0.0 ? peak / rms : 0.0;
        int blockSize = Math.max(64, Math.min(samples.length, (int) Math.round(0.05 * Math.max(sampleRate, 1000))));
        int blocks = samples.length / blockSize;
        double noiseFloor = rms * 0.5;
        double snrDb = 6.0;
        if (blocks >= 4) {
            double[] blockRms = new double[blocks];
            for (int b = 0; b < blocks; b++) {
                int start = b * blockSize;
                double bSq = 0.0;
                for (int i = 0; i < blockSize; i++) {
                    double c = samples[start + i] - mean;
                    bSq += c * c;
                }
                blockRms[b] = Math.sqrt(bSq / blockSize);
            }
            Arrays.sort(blockRms);
            noiseFloor = blockRms[Math.max(0, (int) Math.floor(0.15 * (blocks - 1)))];
            double sigHigh = blockRms[Math.min(blocks - 1, (int) Math.floor(0.90 * (blocks - 1)))];
            snrDb = 20.0 * Math.log10(Math.max(sigHigh, 1e-9) / Math.max(noiseFloor, 1e-9));
        }
        boolean usable = rms >= 3e-5 && (snrDb >= 3.5 || crest >= 3.0);
        return new SignalQuality(rms, dbfs, noiseFloor, snrDb, crest, usable, false);
    }

    Hit locateLandmarksOnly(float[] query) {
        if (query == null) return null;
        ensureLandmarkIndex();
        if (reference.length < query.length) return null;
        float[] centered = query.clone();
        double energy = center(centered);
        return energy >= 1e-7 ? locateByLandmarks(centered, energy) : null;
    }

    Hit locate(float[] query) {
        if (query == null) return null;
        ensureLandmarkIndex();
        int limit = reference.length - query.length;
        if (limit < 0) return null;

        float[] centered = query.clone();
        double energy = center(centered);
        if (energy < 1e-9) return null;

        // Tier 1: Spectral landmark candidates + local FFT refinement.
        Hit landmarkHit = locateByLandmarks(centered, energy);
        if (landmarkHit != null) return landmarkHit;

        // Tier 2: Coarse whole-track FFT cross-correlation + full-rate local refinement.
        double[] coarseScores0 = correlateCoarsePhase(query, 0);
        double[] coarseScores1 = null;
        Hit coarseHit = null;
        double maxCoarse0 = 0.0;
        if (coarseScores0 != null) {
            for (double s : coarseScores0) {
                if (s > maxCoarse0) maxCoarse0 = s;
            }
            if (maxCoarse0 >= 0.095) {
                coarseScores1 = correlateCoarsePhase(query, 1);
                coarseHit = evaluateCoarseScores(
                    coarseScores0, coarseScores1, query.length, 0.22, 1.20, "fft");
            }
        }
        if (coarseHit != null) {
            Hit refined = alignLocal(centered, energy, coarseHit.start, RATE / 2, "fft");
            if (refined != null && refined.score >= 0.25) return refined;
        }

        // Tier 3: Sub-excerpt fallback (4 quarter slices) when noise or cuts interrupt the clip.
        if (query.length >= 6 * RATE && maxCoarse0 >= 0.12) {
            Hit excerptHit = locateBySubExcerpts(query);
            if (excerptHit != null) return excerptHit;
        }

        // Tier 4: Low-volume / low-SNR distinct-peak FFT fallback (reuse coarse scores from Tier 2).
        if (coarseScores0 != null && maxCoarse0 >= 0.095) {
            Hit lowVolCoarse = evaluateCoarseScores(
                coarseScores0, coarseScores1, query.length, 0.125, 1.28, "fft_lowvol");
            if (lowVolCoarse != null) {
                Hit refinedLow = alignLocal(centered, energy, lowVolCoarse.start, RATE / 2, "fft_lowvol");
                if (refinedLow != null && refinedLow.score >= 0.135) return refinedLow;
            }
        }

        // Tier 4b: Rumble-filtered whole-track coarse FFT fallback for ultra-quiet / low-rumble mic captures.
        double[] hpScores0 = correlateCoarsePhaseFiltered(query, 0);
        if (hpScores0 != null) {
            double maxHp0 = 0.0;
            for (double s : hpScores0) {
                if (s > maxHp0) maxHp0 = s;
            }
            if (maxHp0 >= 0.095) {
                double[] hpScores1 = correlateCoarsePhaseFiltered(query, 1);
                Hit hpCoarse = evaluateCoarseScores(
                    hpScores0, hpScores1, query.length, 0.125, 1.28, "fft_lowvol_hp");
                if (hpCoarse != null) {
                    Hit refinedHp = alignLocalFiltered(query, hpCoarse.start, RATE / 2, "fft_lowvol_hp");
                    if (refinedHp != null && refinedHp.score >= 0.135) return refinedHp;
                }
            }
        }
        return null;
    }

    private Hit locateByLandmarks(float[] centeredQuery, double energy) {
        if (centeredQuery == null || tableHash == null) return null;
        long[] qLandmarks = extractLandmarks(centeredQuery);
        if (qLandmarks.length == 0) return null;

        int numRefFrames = Math.max(0, (reference.length - LM_FFT) / LM_HOP + 1);
        int bias = 8;
        int[] histogram = new int[numRefFrames + bias * 2];
        for (long lm : qLandmarks) {
            int hash = (int) (lm >>> 20);
            int qFrame = (int) (lm & 0xFFFFFL);
            int slot = lookupSlot(hash);
            if (slot < 0) continue;
            int start = tableStart[slot];
            int end = start + tableCount[slot];
            for (int k = start; k < end; k++) {
                int bin = (landmarkFrames[k] - qFrame) + bias;
                if (bin >= 1 && bin < histogram.length - 1) {
                    histogram[bin]++;
                }
            }
        }

        int limit = reference.length - centeredQuery.length;
        int[] candOffsets = new int[32];
        int[] candScores = new int[32];
        int candCount = 0;
        for (int b = 1; b < histogram.length - 1; b++) {
            int votes = histogram[b];
            if (votes == 0 || votes < histogram[b - 1] || votes < histogram[b + 1]) continue;
            int score = histogram[b - 1] + votes + histogram[b + 1];
            if (score < MIN_LANDMARK_VOTES) continue;
            int rawOffset = (b - bias) * LM_HOP;
            if (rawOffset < -RATE / 2 || rawOffset > limit + RATE / 2) continue;
            int offset = Math.max(0, Math.min(limit, rawOffset));
            if (candCount == candOffsets.length) {
                candOffsets = Arrays.copyOf(candOffsets, candCount * 2);
                candScores = Arrays.copyOf(candScores, candCount * 2);
            }
            candOffsets[candCount] = offset;
            candScores[candCount] = score;
            candCount++;
        }
        if (candCount == 0) return null;

        int[] selectedOffsets = new int[MAX_LANDMARK_CANDIDATES];
        int selectedCount = 0;
        boolean[] used = new boolean[candCount];
        while (selectedCount < MAX_LANDMARK_CANDIDATES) {
            int bestIdx = -1;
            for (int i = 0; i < candCount; i++) {
                if (!used[i] && (bestIdx < 0 || candScores[i] > candScores[bestIdx])) {
                    bestIdx = i;
                }
            }
            if (bestIdx < 0) break;
            used[bestIdx] = true;
            int offset = candOffsets[bestIdx];
            boolean distinct = true;
            for (int j = 0; j < selectedCount; j++) {
                if (Math.abs(offset - selectedOffsets[j]) <= RATE / 2) {
                    distinct = false;
                    break;
                }
            }
            if (distinct) selectedOffsets[selectedCount++] = offset;
        }

        Hit[] aligned = new Hit[selectedCount];
        int alignedCount = 0;
        Hit best = null;
        for (int i = 0; i < selectedCount; i++) {
            Hit hit = alignLocal(centeredQuery, energy, selectedOffsets[i], RATE / 2, "landmarks");
            if (hit != null) {
                aligned[alignedCount++] = hit;
                if (best == null || hit.score > best.score) best = hit;
            }
        }
        if (best == null || best.score < 0.22) return null;

        double runnerUp = 0;
        for (int i = 0; i < alignedCount; i++) {
            Hit other = aligned[i];
            if (Math.abs(other.start - best.start) > RATE / 3) {
                runnerUp = Math.max(runnerUp, other.score);
            }
        }
        return best.score >= 1.25 * runnerUp ? best : null;
    }

    private Hit locateBySubExcerpts(float[] rawQuery) {
        int size = rawQuery.length / 4;
        if (size < RATE) return null;
        int limit = reference.length - rawQuery.length;
        Hit previousHit = null;
        int previousImplied = 0;
        for (int start = rawQuery.length - size; start >= 0; start -= size) {
            float[] slice = Arrays.copyOfRange(rawQuery, start, start + size);
            Hit hit = correlateCoarse(slice, 0.35, 1.25, "excerpt", false);
            if (hit == null) {
                previousHit = null;
                continue;
            }
            int currentImplied = hit.start - start;
            if (previousHit != null && Math.abs(previousImplied - currentImplied) <= RATE / 40) {
                int clamped = Math.max(0, Math.min(limit, previousImplied));
                float[] fullCopy = rawQuery.clone();
                double fullEnergy = center(fullCopy);
                if (fullEnergy >= 1e-7) {
                    Hit refined = alignLocal(fullCopy, fullEnergy, clamped, RATE / 2, "excerpt");
                    if (refined != null && refined.score >= 0.22) return refined;
                }
                return new Hit(clamped, Math.min(previousHit.score, hit.score), "excerpt");
            }
            previousHit = hit;
            previousImplied = currentImplied;
        }
        return null;
    }

    private Hit alignLocal(float[] centeredQuery, double energy, int expected, int radius, String method) {
        if (centeredQuery == null) return null;
        int low = Math.max(0, expected - radius);
        int high = Math.min(reference.length - centeredQuery.length, expected + radius);
        if (low > high) return null;

        double[] scores = correlateRange(centeredQuery, energy, low, high);
        int bestRel = 0;
        for (int rel = 1; rel < scores.length; rel++) {
            if (scores[rel] > scores[bestRel]) bestRel = rel;
        }
        double bestScore = scores[bestRel];
        double competitor = 0;
        for (int rel = 0; rel < scores.length; rel++) {
            if (Math.abs(rel - bestRel) > RATE / 3) {
                competitor = Math.max(competitor, scores[rel]);
            }
        }
        return bestScore >= 1.20 * competitor ? new Hit(low + bestRel, bestScore, method) : null;
    }

    private Hit alignLocalFiltered(float[] rawQuery, int expected, int radius, String method) {
        if (rawQuery == null) return null;
        int low = Math.max(0, expected - radius);
        int high = Math.min(reference.length - rawQuery.length, expected + radius);
        if (low > high) return null;

        double[] scores = correlateRangeFiltered(rawQuery, low, high);
        if (scores == null || scores.length == 0) return null;
        int bestRel = 0;
        for (int rel = 1; rel < scores.length; rel++) {
            if (scores[rel] > scores[bestRel]) bestRel = rel;
        }
        double bestScore = scores[bestRel];
        double competitor = 0;
        for (int rel = 0; rel < scores.length; rel++) {
            if (Math.abs(rel - bestRel) > RATE / 3) {
                competitor = Math.max(competitor, scores[rel]);
            }
        }
        return bestScore >= 1.20 * competitor ? new Hit(low + bestRel, bestScore, method) : null;
    }

    private double[] correlateCoarsePhase(float[] rawQuery, int phase) {
        ensureCoarseIndex();
        return correlateCoarseBuffer(
            downsample2x(rawQuery, phase), refCoarse, refCoarseLen, refCoarseSum, refCoarseSquares);
    }

    private double[] correlateCoarsePhaseFiltered(float[] rawQuery, int phase) {
        ensureCoarseHpIndex();
        if (refCoarseHp == null) return null;
        return correlateCoarseBuffer(
            downsample2x(highPassRumble(rawQuery), phase),
            refCoarseHp,
            refCoarseHp.length,
            refCoarseHpSum,
            refCoarseHpSquares);
    }

    private static double[] correlateCoarseBuffer(
        float[] coarseQuery,
        float[] coarseRef,
        int coarseRefLen,
        double[] coarseRefSum,
        double[] coarseRefSquares
    ) {
        int count = coarseQuery.length;
        int limit = coarseRefLen - count;
        if (limit < 0 || count == 0 || coarseRef == null) return null;

        double energy = center(coarseQuery);
        if (energy < 1e-9) return null;

        // Overlap-save segmented FFT keeps transient working memory constant (~1 MB for 8s queries)
        // instead of multi-million-sample whole-track FFT arrays that saturate Android's 512 MB heap.
        int chunkSize = nextPow2(Math.max(65536, count * 2));
        float[] qr = new float[chunkSize];
        float[] qi = new float[chunkSize];
        System.arraycopy(coarseQuery, 0, qr, 0, count);
        fft(qr, qi, false);

        float[] pr = new float[chunkSize];
        float[] pi = new float[chunkSize];
        double[] scores = new double[limit + 1];
        int validPerChunk = chunkSize - count + 1;
        for (int blockStart = 0; blockStart <= limit; blockStart += validPerChunk) {
            int segLen = Math.min(chunkSize, coarseRefLen - blockStart);
            int validCount = Math.min(validPerChunk, limit + 1 - blockStart);
            System.arraycopy(coarseRef, blockStart, pr, 0, segLen);
            if (segLen < chunkSize) Arrays.fill(pr, segLen, chunkSize, 0f);
            Arrays.fill(pi, 0, chunkSize, 0f);
            fft(pr, pi, false);

            for (int i = 0; i < chunkSize; i++) {
                float a = pr[i];
                float b = pi[i];
                pr[i] = a * qr[i] + b * qi[i];
                pi[i] = b * qr[i] - a * qi[i];
            }
            fft(pr, pi, true);

            for (int rel = 0; rel < validCount; rel++) {
                int offset = blockStart + rel;
                double sum = coarseRefSum[offset + count] - coarseRefSum[offset];
                double squares = coarseRefSquares[offset + count] - coarseRefSquares[offset];
                scores[offset] = score(pr[rel] / chunkSize, energy, sum, squares, count);
            }
        }
        return scores;
    }

    private Hit evaluateCoarseScores(
        double[] scores0, double[] scores1, int queryLen, double minScore, double minRatio, String method
    ) {
        if (scores0 == null) return null;
        int maxFull = Math.max(0, reference.length - queryLen);
        int best0 = 0;
        for (int k = 1; k < scores0.length; k++) {
            if (scores0[k] > scores0[best0]) best0 = k;
        }
        int bestFull = Math.min(maxFull, best0 * 2);
        double bestScore = scores0[best0];
        if (scores1 != null) {
            for (int k = 1; k < scores1.length; k++) {
                int full = 2 * k - 1;
                if (full <= maxFull && scores1[k] > bestScore) {
                    bestScore = scores1[k];
                    bestFull = full;
                }
            }
        }
        if (bestScore < minScore) return null;

        double competitor = 0;
        for (int k = 0; k < scores0.length; k++) {
            int full = k * 2;
            if (full <= maxFull && Math.abs(full - bestFull) > RATE / 3) {
                competitor = Math.max(competitor, scores0[k]);
            }
        }
        if (scores1 != null) {
            for (int k = 1; k < scores1.length; k++) {
                int full = 2 * k - 1;
                if (full <= maxFull && Math.abs(full - bestFull) > RATE / 3) {
                    competitor = Math.max(competitor, scores1[k]);
                }
            }
        }
        return bestScore >= minRatio * competitor ? new Hit(bestFull, bestScore, method) : null;
    }

    private Hit correlateCoarse(
        float[] rawQuery, double minScore, double minRatio, String method, boolean checkOddOnMiss
    ) {
        double[] scores0 = correlateCoarsePhase(rawQuery, 0);
        if (scores0 == null) return null;

        int best0 = 0;
        for (int k = 1; k < scores0.length; k++) {
            if (scores0[k] > scores0[best0]) best0 = k;
        }
        if (scores0[best0] < minScore && !checkOddOnMiss) return null;

        double[] scores1 = correlateCoarsePhase(rawQuery, 1);
        return evaluateCoarseScores(scores0, scores1, rawQuery.length, minScore, minRatio, method);
    }

    private double[] correlateRange(float[] centeredQuery, double energy, int low, int high) {
        int count = centeredQuery.length;
        int range = high - low;
        int segLen = range + count;
        int size = nextPow2(segLen);
        float[] re = new float[size];
        float[] im = new float[size];
        float[] qr = new float[size];
        float[] qi = new float[size];
        System.arraycopy(reference, low, re, 0, segLen);
        System.arraycopy(centeredQuery, 0, qr, 0, count);
        fft(re, im, false);
        fft(qr, qi, false);
        for (int i = 0; i < size; i++) {
            float a = re[i];
            float b = im[i];
            re[i] = a * qr[i] + b * qi[i];
            im[i] = b * qr[i] - a * qi[i];
        }
        fft(re, im, true);

        double[] scores = new double[range + 1];
        for (int rel = 0; rel <= range; rel++) {
            int offset = low + rel;
            double sum = refSum[offset + count] - refSum[offset];
            double squares = refSquares[offset + count] - refSquares[offset];
            scores[rel] = score(re[rel] / size, energy, sum, squares, count);
        }
        return scores;
    }

    private static float[] highPassRumble(float[] src) {
        if (src == null || src.length < 2) return src == null ? new float[0] : new float[src.length];
        float[] out = new float[src.length];
        final float alpha = 0.80f;
        // Two cascaded ~210 Hz 1st-order stages attenuate <120 Hz room rumble strongly.
        for (int pass = 0; pass < 2; pass++) {
            float[] in = pass == 0 ? src : out;
            float prevIn = in[0];
            float prevOut = 0f;
            out[0] = 0f;
            for (int i = 1; i < in.length; i++) {
                float cur = in[i];
                float y = alpha * (prevOut + cur - prevIn);
                out[i] = y;
                prevIn = cur;
                prevOut = y;
            }
        }
        return out;
    }

    private double[] correlateRangeFiltered(float[] rawQuery, int low, int high) {
        if (rawQuery == null) return null;
        int count = rawQuery.length;
        int range = high - low;
        if (range < 0 || count < 2 || low < 0 || high + count > reference.length) return null;
        float[] hpQuery = highPassRumble(rawQuery);
        double energy = center(hpQuery);
        if (energy < 1e-9) return null;
        float[] hpRef = highPassRumble(Arrays.copyOfRange(reference, low, high + count));
        int refLen = hpRef.length;
        double[] hpSum = new double[refLen + 1];
        double[] hpSq = new double[refLen + 1];
        for (int i = 0; i < refLen; i++) {
            double s = hpRef[i];
            hpSum[i + 1] = hpSum[i] + s;
            hpSq[i + 1] = hpSq[i] + s * s;
        }
        int size = nextPow2(refLen);
        float[] re = new float[size];
        float[] im = new float[size];
        float[] qr = new float[size];
        float[] qi = new float[size];
        System.arraycopy(hpRef, 0, re, 0, refLen);
        System.arraycopy(hpQuery, 0, qr, 0, count);
        fft(re, im, false);
        fft(qr, qi, false);
        for (int i = 0; i < size; i++) {
            float a = re[i];
            float b = im[i];
            re[i] = a * qr[i] + b * qi[i];
            im[i] = b * qr[i] - a * qi[i];
        }
        fft(re, im, true);
        double[] scores = new double[range + 1];
        for (int rel = 0; rel <= range; rel++) {
            double sum = hpSum[rel + count] - hpSum[rel];
            double squares = hpSq[rel + count] - hpSq[rel];
            scores[rel] = score(re[rel] / size, energy, sum, squares, count);
        }
        return scores;
    }

    private Hit pickTrackPeak(
        double[] scores, int low, int high, double minScore, int sepSamples, double ratioLow,
        double midCap, double ratioMid, String method
    ) {
        if (scores == null || scores.length == 0) return null;
        int bestRel = 0;
        for (int rel = 1; rel < scores.length; rel++) {
            if (scores[rel] > scores[bestRel]) bestRel = rel;
        }
        double bestScore = scores[bestRel];
        if (bestScore < minScore) return null;

        if (high - low > sepSamples * 2) {
            double competitor = 0;
            for (int rel = 0; rel < scores.length; rel++) {
                if (Math.abs(rel - bestRel) > sepSamples) {
                    competitor = Math.max(competitor, scores[rel]);
                }
            }
            if (bestScore < 0.24) {
                if (bestScore < ratioLow * competitor) return null;
            } else if (bestScore < midCap && bestScore < ratioMid * competitor) {
                return null;
            }
        } else if (bestScore < 0.24 && minScore >= 0.17) {
            return null;
        }
        return new Hit(low + bestRel, bestScore, method);
    }

    Hit track(float[] query, int expected, int radius) {
        ensureIndex();
        if (query == null || reference.length < query.length) return null;
        float[] centered = query.clone();
        double energy = center(centered);
        if (energy < 1e-9) return null;

        int low = Math.max(0, expected - radius);
        int high = Math.min(reference.length - query.length, expected + radius);
        if (low > high) return null;

        double[] scores = correlateRange(centered, energy, low, high);
        Hit hit = pickTrackPeak(scores, low, high, 0.17, RATE / 25, 1.55, 0.45, 1.15, "track");
        if (hit != null) return hit;

        double[] hpScores = correlateRangeFiltered(query, low, high);
        return pickTrackPeak(hpScores, low, high, 0.14, RATE / 25, 1.35, 0.22, 1.35, "track_lowvol");
    }

    /** Wide local normalized correlation over full 8s query to rescue missed checks cleanly. */
    Hit trackWide(float[] query, int expected, int radius) {
        ensureIndex();
        if (query == null || reference.length < query.length) return null;
        float[] centered = query.clone();
        double energy = center(centered);
        if (energy < 1e-9) return null;

        int low = Math.max(0, expected - radius);
        int high = Math.min(reference.length - query.length, expected + radius);
        if (low > high) return null;

        double[] scores = correlateRange(centered, energy, low, high);
        Hit hit = pickTrackPeak(scores, low, high, 0.18, RATE / 8, 1.50, 0.40, 1.12, "track_wide");
        if (hit != null) return hit;

        double[] hpScores = correlateRangeFiltered(query, low, high);
        return pickTrackPeak(hpScores, low, high, 0.14, RATE / 8, 1.35, 0.22, 1.35, "track_wide_lowvol");
    }

    /**
     * Disambiguates repetitive loop sections (such as Phonk/EDM drops) around a Shazam timestamp hint
     * by choosing the strong local correlation peak closest to expectedSample.
     */
    Hit trackNear(float[] query, int expected, int radius) {
        return trackNear(query, expected, radius, 0.24);
    }

    Hit trackNear(float[] query, int expected, int radius, double minScore) {
        ensureIndex();
        if (query == null || reference.length < query.length) return null;
        float[] centered = query.clone();
        double energy = center(centered);
        if (energy < 1e-9) return null;

        int low = Math.max(0, expected - radius);
        int high = Math.min(reference.length - query.length, expected + radius);
        if (low > high) return null;

        double[] scores = correlateRange(centered, energy, low, high);
        Hit near = pickNearPeak(scores, low, expected, minScore, "track_near");
        if (near != null) return near;
        if (minScore <= 0.18) {
            double[] hpScores = correlateRangeFiltered(query, low, high);
            if (hpScores != null) {
                return pickNearPeak(hpScores, low, expected, Math.min(minScore, 0.14), "track_near_lowvol");
            }
        }
        return null;
    }

    private Hit pickNearPeak(double[] scores, int low, int expected, double minScore, String method) {
        int maxRel = 0;
        for (int rel = 1; rel < scores.length; rel++) {
            if (scores[rel] > scores[maxRel]) maxRel = rel;
        }
        double maxScore = scores[maxRel];
        if (maxScore < minScore) return null;

        double floor = Math.max(minScore, maxScore * 0.90);
        int minSep = Math.max(1, RATE / 8);
        int bestRel = maxRel;
        int bestDist = Math.abs((low + maxRel) - expected);
        for (int rel = 1; rel < scores.length - 1; rel++) {
            double s = scores[rel];
            if (s >= floor && s >= scores[rel - 1] && s >= scores[rel + 1]) {
                int dist = Math.abs((low + rel) - expected);
                if (dist + minSep / 4 < bestDist || (Math.abs(dist - bestDist) <= minSep && s > scores[bestRel])) {
                    bestDist = dist;
                    bestRel = rel;
                }
            }
        }
        return new Hit(low + bestRel, scores[bestRel], method);
    }

    static final class VersionVerdict {
        final boolean compatible;
        final String status;
        final String reason;
        final int offsetSample;
        final double score;
        final double consistencyMs;
        final boolean ambiguousPosition;

        VersionVerdict(
            boolean compatible,
            String status,
            String reason,
            int offsetSample,
            double score,
            double consistencyMs,
            boolean ambiguousPosition
        ) {
            this.compatible = compatible;
            this.status = status;
            this.reason = reason;
            this.offsetSample = offsetSample;
            this.score = score;
            this.consistencyMs = consistencyMs;
            this.ambiguousPosition = ambiguousPosition;
        }
    }

    /** Bounded range normalized correlation for tolerant intro/bumper locking around a rough hint. */
    Hit trackRange(float[] query, int minSample, int maxSample, String method) {
        return trackRange(query, minSample, maxSample, method, 0.30, 1.15);
    }

    Hit trackRange(
        float[] query, int minSample, int maxSample, String method, double minScore, double minRatio
    ) {
        ensureIndex();
        if (query == null) return null;
        int limit = reference.length - query.length;
        if (limit < 0 || query.length < RATE) return null;
        float[] centered = query.clone();
        double energy = center(centered);
        if (energy < 1e-9) return null;
        int low = Math.max(0, minSample);
        int high = Math.min(limit, maxSample);
        if (low > high) return null;
        Hit hit = alignRangeBest(centered, energy, low, high, method, minScore, minRatio);
        if (hit != null || minScore > 0.20) return hit;
        return alignRangeBestFiltered(query, low, high, method, Math.min(minScore, 0.14), minRatio);
    }

    private Hit alignRangeBestFiltered(
        float[] rawQuery,
        int low,
        int high,
        String method,
        double minScore,
        double minRatio
    ) {
        int stepSpan = 16 * RATE;
        Hit best = null;
        double secondBest = 0.0;
        int bestPos = -1;
        for (int start = low; start <= high; start += stepSpan) {
            int subHigh = Math.min(high, start + stepSpan);
            double[] scores = correlateRangeFiltered(rawQuery, start, subHigh);
            if (scores == null) continue;
            int localRel = 0;
            for (int r = 1; r < scores.length; r++) {
                if (scores[r] > scores[localRel]) localRel = r;
            }
            double sc = scores[localRel];
            int pos = start + localRel;
            for (int r = 0; r < scores.length; r++) {
                int p = start + r;
                if (Math.abs(p - pos) > RATE / 2 && scores[r] > secondBest) {
                    secondBest = scores[r];
                }
            }
            if (sc >= minScore && (best == null || sc > best.score)) {
                if (best != null && Math.abs(pos - bestPos) > RATE / 2) {
                    secondBest = Math.max(secondBest, best.score);
                }
                bestPos = pos;
                best = new Hit(pos, sc, method);
            }
        }
        if (best == null) return null;
        if (best.score < 0.42 && best.score < minRatio * secondBest) return null;
        return best;
    }

    private Hit alignRangeBest(
        float[] centeredQuery,
        double energy,
        int low,
        int high,
        String method,
        double minScore,
        double minRatio
    ) {
        int stepSpan = 16 * RATE;
        Hit best = null;
        double secondBest = 0.0;
        int bestPos = -1;
        for (int start = low; start <= high; start += stepSpan) {
            int subHigh = Math.min(high, start + stepSpan);
            double[] scores = correlateRange(centeredQuery, energy, start, subHigh);
            int localRel = 0;
            for (int r = 1; r < scores.length; r++) {
                if (scores[r] > scores[localRel]) localRel = r;
            }
            double sc = scores[localRel];
            int pos = start + localRel;
            for (int r = 0; r < scores.length; r++) {
                int p = start + r;
                if (Math.abs(p - pos) > RATE / 2 && scores[r] > secondBest) {
                    secondBest = scores[r];
                }
            }
            if (sc >= minScore && (best == null || sc > best.score)) {
                if (best != null && Math.abs(pos - bestPos) > RATE / 2) {
                    secondBest = Math.max(secondBest, best.score);
                }
                bestPos = pos;
                best = new Hit(pos, sc, method);
            }
        }
        if (best == null) return null;
        if (best.score < 0.42 && best.score < minRatio * secondBest) return null;
        return best;
    }

    /**
     * Collects distinct local alignment peaks across repeated choruses/sections rather than dropping ties.
     */
    Hit[] locateCandidates(float[] query, int maxCandidates) {
        return locateCandidates(query, maxCandidates, true);
    }

    Hit[] locateCandidates(float[] query, int maxCandidates, boolean allowCoarseFallback) {
        ensureLandmarkIndex();
        if (query == null) return new Hit[0];
        int limit = reference.length - query.length;
        if (limit < 0 || query.length < RATE) return new Hit[0];
        float[] centered = query.clone();
        double energy = center(centered);
        if (energy < 1e-7) return new Hit[0];

        Hit[] found = new Hit[Math.max(1, maxCandidates)];
        int foundCount = 0;
        int minSep = RATE / 2;

        if (tableHash != null) {
            long[] qLandmarks = extractLandmarks(centered);
            if (qLandmarks.length > 0) {
                int numRefFrames = Math.max(0, (reference.length - LM_FFT) / LM_HOP + 1);
                int bias = 8;
                int[] histogram = new int[numRefFrames + bias * 2];
                for (long lm : qLandmarks) {
                    int hash = (int) (lm >>> 20);
                    int qFrame = (int) (lm & 0xFFFFFL);
                    int slot = lookupSlot(hash);
                    if (slot < 0) continue;
                    int s = tableStart[slot];
                    int e = s + tableCount[slot];
                    for (int k = s; k < e; k++) {
                        int bin = (landmarkFrames[k] - qFrame) + bias;
                        if (bin >= 1 && bin < histogram.length - 1) histogram[bin]++;
                    }
                }
                int[] off = new int[maxCandidates * 2];
                int[] votes = new int[maxCandidates * 2];
                int count = 0;
                for (int b = 1; b < histogram.length - 1; b++) {
                    int v = histogram[b];
                    if (v < MIN_LANDMARK_VOTES || v < histogram[b - 1] || v < histogram[b + 1]) continue;
                    int score = histogram[b - 1] + v + histogram[b + 1];
                    int raw = Math.max(0, Math.min(limit, (b - bias) * LM_HOP));
                    boolean distinct = true;
                    for (int j = 0; j < count; j++) {
                        if (Math.abs(off[j] - raw) <= minSep) {
                            distinct = false;
                            if (score > votes[j]) {
                                off[j] = raw;
                                votes[j] = score;
                            }
                            break;
                        }
                    }
                    if (distinct && count < off.length) {
                        off[count] = raw;
                        votes[count] = score;
                        count++;
                    }
                }
                for (int i = 0; i < count; i++) {
                    int l = Math.max(0, off[i] - RATE / 2);
                    int h = Math.min(limit, off[i] + RATE / 2);
                    if (l > h) continue;
                    double[] local = correlateRange(centered, energy, l, h);
                    int bestRel = 0;
                    for (int r = 1; r < local.length; r++) {
                        if (local[r] > local[bestRel]) bestRel = r;
                    }
                    if (local[bestRel] >= 0.30) {
                        foundCount = insertCandidate(found, foundCount,
                            new Hit(l + bestRel, local[bestRel], "chorus_cand"), minSep);
                    }
                }
            }
        }
        if (foundCount == 0 && allowCoarseFallback) {
            double[] scores0 = correlateCoarsePhase(query, 0);
            if (scores0 != null) {
                int chunk = Math.max(1, (RATE * 10) / 2);
                for (int cStart = 0; cStart < scores0.length; cStart += chunk) {
                    int cEnd = Math.min(scores0.length, cStart + chunk);
                    int bestK = cStart;
                    for (int k = cStart + 1; k < cEnd; k++) {
                        if (scores0[k] > scores0[bestK]) bestK = k;
                    }
                    if (scores0[bestK] >= 0.30) {
                        int approx = Math.min(limit, bestK * 2);
                        int l = Math.max(0, approx - RATE / 2);
                        int h = Math.min(limit, approx + RATE / 2);
                        double[] local = correlateRange(centered, energy, l, h);
                        int bestRel = 0;
                        for (int r = 1; r < local.length; r++) {
                            if (local[r] > local[bestRel]) bestRel = r;
                        }
                        if (local[bestRel] >= 0.30) {
                            foundCount = insertCandidate(found, foundCount,
                                new Hit(l + bestRel, local[bestRel], "chorus_coarse"), minSep);
                        }
                    }
                }
            }
        }
        return Arrays.copyOf(found, foundCount);
    }

    private static int insertCandidate(Hit[] arr, int count, Hit item, int minSep) {
        for (int i = 0; i < count; i++) {
            if (Math.abs(arr[i].start - item.start) <= minSep) {
                if (item.score > arr[i].score) arr[i] = item;
                return count;
            }
        }
        if (count < arr.length) {
            arr[count++] = item;
        } else {
            int minIdx = 0;
            for (int i = 1; i < count; i++) {
                if (arr[i].score < arr[minIdx].score) minIdx = i;
            }
            if (item.score > arr[minIdx].score) arr[minIdx] = item;
        }
        return count;
    }

    Hit disambiguateCandidates(float[] nextQuery, Hit[] prior, int deltaSamples, int tolSamples) {
        if (prior == null || prior.length == 0 || nextQuery == null || nextQuery.length < RATE) return null;
        boolean lowVolPrior = false;
        for (Hit cand : prior) {
            if (cand != null && (cand.score < 0.28 || "fft_lowvol".equals(cand.method)
                || "loop_landmarks".equals(cand.method))) {
                lowVolPrior = true;
                break;
            }
        }
        double minDisambigScore = lowVolPrior ? 0.14 : 0.22;
        Hit best = null;
        double runner = 0.0;
        for (Hit cand : prior) {
            int expected = cand.start + deltaSamples;
            Hit h = trackRange(nextQuery, expected - tolSamples, expected + tolSamples,
                "chorus_disambig", minDisambigScore, 1.12);
            if (h != null) {
                if (best == null || h.score > best.score) {
                    if (best != null) runner = Math.max(runner, best.score);
                    best = h;
                } else {
                    runner = Math.max(runner, h.score);
                }
            }
        }
        if (best == null) return null;
        if (best.score >= 1.12 * runner || runner == 0.0) return best;
        return null;
    }

    /**
     * Live concert / analog tape / DJ tempo tolerance fallback: when playback runs slightly faster
     * or slower (+/-1.5..5%) than the downloaded master, probe warped slices near expected/whole-track
     * and map the match end-sample back to unwarped query length.
     */
    Hit locateWithConcertTempoTolerance(float[] query, int expectedSample) {
        ensureIndex();
        if (query == null || query.length < 3 * RATE || reference.length < 4 * RATE) return null;
        int sliceLen = Math.min(query.length, 4 * RATE);
        float[] slice = sliceLen == query.length
            ? query
            : Arrays.copyOfRange(query, query.length - sliceLen, query.length);
        Hit best = null;
        for (double liveTempo : new double[]{0.985, 1.015, 0.97, 1.03, 0.95, 1.05}) {
            float[] warped = resampleLinear(slice, 1.0 / liveTempo);
            if (warped.length < 2 * RATE || reference.length < warped.length) continue;
            Hit h = null;
            if (expectedSample >= 0) {
                int center = Math.max(0, Math.min(reference.length - warped.length,
                    expectedSample + (query.length - sliceLen)));
                h = trackRange(warped, center - 6 * RATE, center + 6 * RATE, "concert_tempo", 0.25, 1.12);
            }
            if (h == null) {
                Hit[] cands = locateCandidates(warped, 1, false);
                if (cands.length > 0 && cands[0].score >= 0.28) {
                    h = new Hit(cands[0].start, cands[0].score, "concert_tempo");
                }
            }
            if (h != null && (best == null || h.score > best.score)) {
                int endInRef = Math.min(reference.length, h.start + warped.length);
                int equivalentStart = Math.max(0, endInRef - query.length);
                best = new Hit(equivalentStart, h.score, "concert_tempo");
            }
        }
        return best;
    }

    Hit trackTempoWarpedRange(
        float[] query, int minSample, int maxSample, String method, double minScore
    ) {
        ensureIndex();
        if (query == null || query.length < 2 * RATE || reference.length < 3 * RATE) return null;
        int sliceLen = Math.min(query.length, 4 * RATE);
        float[] slice = sliceLen == query.length
            ? query
            : Arrays.copyOfRange(query, query.length - sliceLen, query.length);
        int adj = query.length - sliceLen;
        Hit best = null;
        for (double liveTempo : new double[]{0.985, 1.015, 0.97, 1.03}) {
            float[] warped = resampleLinear(slice, 1.0 / liveTempo);
            if (warped.length < 2 * RATE || reference.length < warped.length) continue;
            Hit h = trackRange(warped, minSample + adj - 2 * RATE, maxSample + adj + 2 * RATE,
                method, minScore, 1.10);
            if (h != null && (best == null || h.score > best.score)) {
                int endInRef = Math.min(reference.length, h.start + warped.length);
                int equivalentStart = Math.max(0, endInRef - query.length);
                best = new Hit(equivalentStart, h.score, method);
            }
        }
        return best;
    }

    private static float[] resampleLinear(float[] src, double speedRatio) {
        int outLen = (int) Math.round(src.length / speedRatio);
        if (outLen < RATE) return new float[0];
        float[] out = new float[outLen];
        for (int i = 0; i < outLen; i++) {
            double pos = i * speedRatio;
            int idx = (int) Math.floor(pos);
            double frac = pos - idx;
            float s0 = src[Math.min(idx, src.length - 1)];
            float s1 = src[Math.min(idx + 1, src.length - 1)];
            out[i] = (float) (s0 + (s1 - s0) * frac);
        }
        return out;
    }

    Hit trackHintedSections(float[] query, int expected, int earliest, String method) {
        int min = Math.max(earliest, expected - 5 * RATE);
        int max = expected + 5 * RATE;
        Hit candidate = trackRange(query, min, max, method + "_initial", 0.22, 1.22);
        if (candidate != null && candidate.score >= 0.32) return candidate;
        int half = query.length / 2;
        if (half < 2 * RATE) return null;
        int tolerance = RATE / 8;
        float[] firstSection = Arrays.copyOfRange(query, 0, half);
        Hit first = candidate == null
            ? trackRange(firstSection, min, max, method + "_section", 0.26, 1.26)
            : trackNear(firstSection, candidate.start, tolerance, 0.23);
        if (first == null) return null;
        Hit second = trackNear(Arrays.copyOfRange(query, half, query.length),
            first.start + half, tolerance, 0.25);
        if (second == null || Math.abs(second.start - first.start - half) > RATE / 20) return null;
        return new Hit(first.start, Math.min(first.score, second.score), method + "_sections");
    }

    /** Multi-section + tempo-mismatch verification of a candidate recording against captured mic audio. */
    VersionVerdict verifyCandidateAudio(float[] mic6k, double shazamOffsetSec, String versionKind) {
        if (mic6k == null || mic6k.length < 3 * RATE || reference.length < mic6k.length) {
            return new VersionVerdict(false, "UNVERIFIED", "insufficient_audio", 0, 0.0, Double.MAX_VALUE, false);
        }
        // Skip expensive whole-track coarse FFTs (> 2^20 samples) during pre-accept verification;
        // hinted time-domain tracking + spectral landmarks already catch version mismatches fast.
        boolean allowCoarseFallback = false;
        int half = mic6k.length / 2;
        if (half >= 2 * RATE) {
            float[] partA = Arrays.copyOfRange(mic6k, 0, half);
            float[] partB = Arrays.copyOfRange(mic6k, half, mic6k.length);
            Hit[] candsA;
            Hit[] candsB;
            if (Double.isFinite(shazamOffsetSec) && shazamOffsetSec >= 0.0) {
                int hintSample = (int) Math.round(shazamOffsetSec * RATE);
                Hit near = trackRange(mic6k, hintSample - 3 * RATE, hintSample + 3 * RATE,
                    "ver_hint", 0.40, 1.22);
                if (near != null) {
                    Hit first = trackNear(partA, near.start, RATE / 6, 0.30);
                    Hit second = trackNear(partB, near.start + half, RATE / 6, 0.30);
                    if (first != null && second != null
                        && Math.abs((second.start - first.start) - half) <= (60 * RATE) / 1000) {
                        return new VersionVerdict(true, "VERIFIED", "hinted_sections_aligned",
                            near.start, Math.min(first.score, second.score), 0.0, false);
                    }
                }
                Hit nearA = trackRange(partA, hintSample - 12 * RATE, hintSample + 40 * RATE, "ver_a", 0.20, 1.15);
                Hit nearB = trackRange(partB, hintSample + half - 12 * RATE, hintSample + half + 40 * RATE, "ver_b", 0.20, 1.15);
                int maxHintDiff = (140 * RATE) / 1000;
                if (nearA != null && nearB != null
                    && Math.abs((nearB.start - nearA.start) - half) <= maxHintDiff) {
                    candsA = new Hit[]{nearA};
                    candsB = new Hit[]{nearB};
                } else {
                    candsA = locateCandidates(partA, 6, allowCoarseFallback);
                    candsB = locateCandidates(partB, 6, allowCoarseFallback);
                    if (nearA != null) {
                        candsA = Arrays.copyOf(candsA, candsA.length + 1);
                        candsA[candsA.length - 1] = nearA;
                    }
                    if (nearB != null) {
                        candsB = Arrays.copyOf(candsB, candsB.length + 1);
                        candsB[candsB.length - 1] = nearB;
                    }
                }
            } else {
                candsA = locateCandidates(partA, 6, allowCoarseFallback);
                candsB = locateCandidates(partB, 6, allowCoarseFallback);
            }
            int maxDiffSamples = (140 * RATE) / 1000;
            Hit bestA = null;
            double bestScore = 0.0;
            double runnerScore = 0.0;
            double bestErrMs = Double.MAX_VALUE;
            int consistentCount = 0;
            for (Hit ha : candsA) {
                for (Hit hb : candsB) {
                    int diffSamples = Math.abs((hb.start - ha.start) - half);
                    if (diffSamples <= maxDiffSamples) {
                        double sc = Math.min(ha.score, hb.score);
                        if (sc >= 0.24) {
                            consistentCount++;
                            double errMs = 1000.0 * diffSamples / RATE;
                            if (sc > bestScore) {
                                runnerScore = Math.max(runnerScore, bestScore);
                                bestScore = sc;
                                bestA = ha;
                                bestErrMs = errMs;
                            } else {
                                runnerScore = Math.max(runnerScore, sc);
                            }
                        }
                    }
                }
            }
            if (bestA != null) {
                boolean ambig = consistentCount > 1 && bestScore < 1.18 * runnerScore;
                return new VersionVerdict(
                    true, "VERIFIED", "multi_section_aligned",
                    bestA.start, bestScore, bestErrMs, ambig);
            }
            if ((candsA.length > 0 && candsB.length > 0 && candsA[0].score >= 0.45 && candsB[0].score >= 0.45)
                || (candsA.length > 0 && candsA[0].score >= 0.58)
                || (candsB.length > 0 && candsB[0].score >= 0.58)) {
                return new VersionVerdict(
                    false, "MISMATCH_SECTION", "inconsistent_cut_or_inserted_section",
                    0, Math.max(candsA.length > 0 ? candsA[0].score : 0.0,
                        candsB.length > 0 ? candsB[0].score : 0.0), 9999.0, false);
            }
        }
        Hit directHit = null;
        if (Double.isFinite(shazamOffsetSec) && shazamOffsetSec >= 0.0) {
            int hint = (int) Math.round(shazamOffsetSec * RATE);
            directHit = trackRange(mic6k, hint - 12 * RATE, hint + 40 * RATE, "ver_full", 0.22, 1.15);
        }
        if (directHit == null) {
            if (allowCoarseFallback) {
                directHit = locate(mic6k);
            } else {
                Hit[] lmHits = locateCandidates(mic6k, 1, false);
                if (lmHits.length > 0) directHit = lmHits[0];
            }
        }
        if (directHit != null && directHit.score >= 0.34) {
            return new VersionVerdict(true, "VERIFIED", "single_section_aligned", directHit.start, directHit.score, 0.0, false);
        }
        // Probe for slowed/sped-up mismatch on a compact slice before accepting/rejecting.
        float[] probeSlice = Arrays.copyOfRange(mic6k, Math.max(0, mic6k.length - 4 * RATE), mic6k.length);
        for (double ratio : new double[]{0.88, 1.12}) {
            float[] warped = resampleLinear(probeSlice, ratio);
            if (warped.length >= 2 * RATE) {
                Hit[] wCands = locateCandidates(warped, 2, allowCoarseFallback);
                if (wCands.length > 0 && wCands[0].score >= 0.36) {
                    return new VersionVerdict(
                        false, "MISMATCH_TEMPO",
                        String.format(java.util.Locale.ROOT, "tempo_mismatch_%.2fx", ratio),
                        0, wCands[0].score, 9999.0, false);
                }
            }
        }
        return new VersionVerdict(false, "MISMATCH_AUDIO", "no_matching_audio_section", 0, 0.0, 9999.0, false);
    }

    /**
     * Best-effort initial lock when strict ambiguity rejection fails repeatedly on heavy-loop tracks
     * such as Phonk; selects the highest-scoring strong match without rejecting close repeating loops.
     */
    Hit locateBestEffort(float[] query) {
        return locateBestEffort(query, -1);
    }

    Hit locateBestEffort(float[] query, int expectedHintSample) {
        ensureLandmarkIndex();
        if (query == null) return null;
        int limit = reference.length - query.length;
        if (limit < 0) return null;
        float[] centered = query.clone();
        double energy = center(centered);
        if (energy < 1e-9) return null;

        boolean hasHint = expectedHintSample >= 0 && expectedHintSample <= limit + 24 * RATE;
        Hit best = null;
        if (tableHash != null) {
            long[] qLandmarks = extractLandmarks(centered);
            if (qLandmarks.length > 0) {
                int numRefFrames = Math.max(0, (reference.length - LM_FFT) / LM_HOP + 1);
                int bias = 8;
                int[] histogram = new int[numRefFrames + bias * 2];
                for (long lm : qLandmarks) {
                    int hash = (int) (lm >>> 20);
                    int qFrame = (int) (lm & 0xFFFFFL);
                    int slot = lookupSlot(hash);
                    if (slot < 0) continue;
                    int start = tableStart[slot];
                    int end = start + tableCount[slot];
                    for (int k = start; k < end; k++) {
                        int bin = (landmarkFrames[k] - qFrame) + bias;
                        if (bin >= 1 && bin < histogram.length - 1) histogram[bin]++;
                    }
                }
                int[] topOffsets = new int[8];
                int[] topVotes = new int[8];
                int topCount = 0;
                int minSep = RATE / 2;
                for (int b = 1; b < histogram.length - 1; b++) {
                    int v = histogram[b];
                    if (v < MIN_LANDMARK_VOTES || v < histogram[b - 1] || v < histogram[b + 1]) continue;
                    int score = histogram[b - 1] + v + histogram[b + 1];
                    int rawOffset = (b - bias) * LM_HOP;
                    if (rawOffset < -RATE / 2 || rawOffset > limit + RATE / 2) continue;
                    int clamped = Math.max(0, Math.min(limit, rawOffset));
                    int mergedIdx = -1;
                    for (int j = 0; j < topCount; j++) {
                        if (Math.abs(topOffsets[j] - clamped) <= minSep) {
                            mergedIdx = j;
                            break;
                        }
                    }
                    if (mergedIdx >= 0) {
                        if (score > topVotes[mergedIdx]) {
                            topOffsets[mergedIdx] = clamped;
                            topVotes[mergedIdx] = score;
                        }
                        continue;
                    }
                    int replace = -1;
                    if (topCount < topOffsets.length) {
                        replace = topCount++;
                    } else {
                        int minIdx = 0;
                        for (int j = 1; j < topCount; j++) {
                            if (topVotes[j] < topVotes[minIdx]) minIdx = j;
                        }
                        if (score > topVotes[minIdx]) replace = minIdx;
                    }
                    if (replace >= 0) {
                        topOffsets[replace] = clamped;
                        topVotes[replace] = score;
                    }
                }
                Hit[] candHits = new Hit[topCount];
                double topScore = 0.0;
                for (int i = 0; i < topCount; i++) {
                    int low = Math.max(0, topOffsets[i] - RATE / 2);
                    int high = Math.min(limit, topOffsets[i] + RATE / 2);
                    if (low > high) continue;
                    double[] local = correlateRange(centered, energy, low, high);
                    int bestRel = 0;
                    for (int rel = 1; rel < local.length; rel++) {
                        if (local[rel] > local[bestRel]) bestRel = rel;
                    }
                    if (local[bestRel] >= 0.22) {
                        candHits[i] = new Hit(low + bestRel, local[bestRel], "loop_landmarks");
                        if (local[bestRel] > topScore) topScore = local[bestRel];
                    }
                }
                double tieFloor = Math.max(0.22, topScore * 0.90);
                for (Hit ch : candHits) {
                    if (ch == null) continue;
                    if (hasHint && ch.score >= tieFloor) {
                        if (best == null || best.score < tieFloor
                            || Math.abs(ch.start - expectedHintSample) < Math.abs(best.start - expectedHintSample)) {
                            best = ch;
                        }
                    } else if (best == null || ch.score > best.score) {
                        best = ch;
                    }
                }
            }
        }
        if (best != null) return best;

        if (hasHint) {
            int clampedHint = Math.max(0, Math.min(limit, expectedHintSample));
            Hit hintedLow = trackNear(query, clampedHint, 28 * RATE, 0.17);
            if (hintedLow != null) return new Hit(hintedLow.start, hintedLow.score, "loop_hint");
        }

        Hit bestCoarse = locateBestEffortFromCoarse(
            query, centered, energy, limit, expectedHintSample, hasHint, false);
        if (bestCoarse != null) return bestCoarse;
        return locateBestEffortFromCoarse(
            query, centered, energy, limit, expectedHintSample, hasHint, true);
    }

    private Hit locateBestEffortFromCoarse(
        float[] query,
        float[] centered,
        double energy,
        int limit,
        int expectedHintSample,
        boolean hasHint,
        boolean filtered
    ) {
        double[] scores0 = filtered
            ? correlateCoarsePhaseFiltered(query, 0)
            : correlateCoarsePhase(query, 0);
        if (scores0 == null) return null;
        double maxCoarse0 = 0.0;
        for (int k = 0; k < scores0.length; k++) {
            if (scores0[k] > maxCoarse0) maxCoarse0 = scores0[k];
        }
        if (maxCoarse0 < 0.115) return null;
        double[] scores1 = filtered
            ? correlateCoarsePhaseFiltered(query, 1)
            : correlateCoarsePhase(query, 1);
        double maxCoarse = maxCoarse0;
        if (scores1 != null) {
            for (int k = 1; k < scores1.length; k++) {
                if (scores1[k] > maxCoarse) maxCoarse = scores1[k];
            }
        }
        if (maxCoarse < 0.145) return null;

        double coarseFloor = Math.max(0.145, maxCoarse * 0.85);
        int[] peakPos = new int[4];
        double[] peakVal = new double[4];
        int peakCount = 0;
        int minSep = RATE / 2;
        for (int pass = 0; pass < 2; pass++) {
            double[] arr = pass == 0 ? scores0 : scores1;
            if (arr == null) continue;
            for (int k = pass; k < arr.length; k++) {
                double val = arr[k];
                if (val < coarseFloor) continue;
                int full = Math.min(limit, pass == 0 ? k * 2 : 2 * k - 1);
                int merged = -1;
                for (int j = 0; j < peakCount; j++) {
                    if (Math.abs(peakPos[j] - full) <= minSep) {
                        merged = j;
                        break;
                    }
                }
                if (merged >= 0) {
                    if (val > peakVal[merged]) {
                        peakPos[merged] = full;
                        peakVal[merged] = val;
                    }
                    continue;
                }
                if (peakCount < peakPos.length) {
                    peakPos[peakCount] = full;
                    peakVal[peakCount++] = val;
                } else {
                    int minIdx = 0;
                    for (int j = 1; j < peakCount; j++) {
                        if (peakVal[j] < peakVal[minIdx]) minIdx = j;
                    }
                    if (val > peakVal[minIdx]) {
                        peakPos[minIdx] = full;
                        peakVal[minIdx] = val;
                    }
                }
            }
        }

        Hit[] refined = new Hit[peakCount];
        double topFull = 0.0;
        for (int i = 0; i < peakCount; i++) {
            int low = Math.max(0, peakPos[i] - RATE / 2);
            int high = Math.min(limit, peakPos[i] + RATE / 2);
            double[] local = filtered
                ? correlateRangeFiltered(query, low, high)
                : correlateRange(centered, energy, low, high);
            if (local == null || local.length == 0) continue;
            int bestRel = 0;
            for (int rel = 1; rel < local.length; rel++) {
                if (local[rel] > local[bestRel]) bestRel = rel;
            }
            if (local[bestRel] >= 0.17) {
                refined[i] = new Hit(low + bestRel, local[bestRel], filtered ? "loop_fft_hp" : "loop_fft");
                if (local[bestRel] > topFull) topFull = local[bestRel];
            }
        }
        double tieFullFloor = Math.max(0.17, topFull * 0.90);
        Hit bestFull = null;
        for (Hit h : refined) {
            if (h == null) continue;
            if (hasHint && h.score >= tieFullFloor) {
                if (bestFull == null || bestFull.score < tieFullFloor
                    || Math.abs(h.start - expectedHintSample) < Math.abs(bestFull.start - expectedHintSample)) {
                    bestFull = h;
                }
            } else if (bestFull == null || h.score > bestFull.score) {
                bestFull = h;
            }
        }
        return bestFull;
    }

    Profile correlationProfile(float[] query, int expected, int radiusBefore, int radiusAfter) {
        ensureIndex();
        if (query == null || reference.length < query.length) return null;
        float[] centered = query.clone();
        double energy = center(centered);
        if (energy < 1e-9) return null;

        int low = Math.max(0, expected - radiusBefore);
        int high = Math.min(reference.length - query.length, expected + radiusAfter);
        if (low > high) return null;

        return new Profile(low, correlateRange(centered, energy, low, high));
    }

    static int nextPow2(int value) {
        return Integer.highestOneBit(Math.max(2, value) - 1) << 1;
    }

    private static double center(float[] samples) {
        double mean = 0;
        for (float sample : samples) mean += sample;
        mean /= samples.length;
        double energy = 0;
        for (int i = 0; i < samples.length; i++) {
            samples[i] -= mean;
            energy += (double) samples[i] * samples[i];
        }
        return energy;
    }

    private static double score(double dot, double energy, double sum, double squares, int count) {
        double variance = squares - sum * sum / count;
        return variance > 1e-7 ? Math.min(1.0, Math.abs(dot) / Math.sqrt(energy * variance)) : 0;
    }

    private static void fft1024PrePermuted(float[] re, float[] im) {
        for (int len = 2; len <= LM_FFT; len <<= 1) {
            int half = len >> 1;
            int step = LM_FFT / len;
            for (int start = 0; start < LM_FFT; start += len) {
                for (int k = 0; k < half; k++) {
                    int i = start + k;
                    int j = i + half;
                    int tw = k * step;
                    double wRe = LM_COS[tw];
                    double wIm = LM_SIN[tw];
                    float x = (float) (re[j] * wRe - im[j] * wIm);
                    float y = (float) (re[j] * wIm + im[j] * wRe);
                    re[j] = re[i] - x;
                    im[j] = im[i] - y;
                    re[i] += x;
                    im[i] += y;
                }
            }
        }
    }

    private static final class FftPlan {
        final int n;
        final int[] bitrev;
        final double[] cos;
        final double[] sin;

        FftPlan(int n) {
            this.n = n;
            this.bitrev = new int[n];
            int bits = Integer.numberOfTrailingZeros(n);
            for (int i = 0; i < n; i++) {
                int rev = 0;
                int x = i;
                for (int b = 0; b < bits; b++) {
                    rev = (rev << 1) | (x & 1);
                    x >>= 1;
                }
                bitrev[i] = rev;
            }
            int half = n >> 1;
            this.cos = new double[half];
            this.sin = new double[half];
            for (int k = 0; k < half; k++) {
                double ang = -2.0 * Math.PI * k / n;
                cos[k] = Math.cos(ang);
                sin[k] = Math.sin(ang);
            }
        }
    }

    private static final FftPlan[] FFT_PLANS = new FftPlan[21];

    private static FftPlan fftPlanFor(int n) {
        if (n < 2 || (n & (n - 1)) != 0) return null;
        int shift = Integer.numberOfTrailingZeros(n);
        if (shift >= FFT_PLANS.length) return null;
        FftPlan existing = FFT_PLANS[shift];
        if (existing != null) return existing;
        synchronized (FFT_PLANS) {
            if (FFT_PLANS[shift] == null) {
                FFT_PLANS[shift] = new FftPlan(n);
            }
            return FFT_PLANS[shift];
        }
    }

    static void fft(float[] re, float[] im, boolean inverse) {
        int n = re.length;
        FftPlan plan = fftPlanFor(n);
        if (plan != null) {
            int[] bitrev = plan.bitrev;
            for (int i = 0; i < n; i++) {
                int j = bitrev[i];
                if (i < j) {
                    float t = re[i];
                    re[i] = re[j];
                    re[j] = t;
                    t = im[i];
                    im[i] = im[j];
                    im[j] = t;
                }
            }
            double[] cos = plan.cos;
            double[] sin = plan.sin;
            for (int len = 2; len <= n; len <<= 1) {
                int half = len >> 1;
                int step = n / len;
                if (inverse) {
                    for (int start = 0; start < n; start += len) {
                        for (int k = 0; k < half; k++) {
                            int i = start + k;
                            int j = i + half;
                            int tw = k * step;
                            double wRe = cos[tw];
                            double wIm = -sin[tw];
                            float x = (float) (re[j] * wRe - im[j] * wIm);
                            float y = (float) (re[j] * wIm + im[j] * wRe);
                            re[j] = re[i] - x;
                            im[j] = im[i] - y;
                            re[i] += x;
                            im[i] += y;
                        }
                    }
                } else {
                    for (int start = 0; start < n; start += len) {
                        for (int k = 0; k < half; k++) {
                            int i = start + k;
                            int j = i + half;
                            int tw = k * step;
                            double wRe = cos[tw];
                            double wIm = sin[tw];
                            float x = (float) (re[j] * wRe - im[j] * wIm);
                            float y = (float) (re[j] * wIm + im[j] * wRe);
                            re[j] = re[i] - x;
                            im[j] = im[i] - y;
                            re[i] += x;
                            im[i] += y;
                        }
                    }
                }
            }
            return;
        }
        for (int i = 1, j = 0; i < n; i++) {
            int bit = n >> 1;
            while ((j & bit) != 0) {
                j ^= bit;
                bit >>= 1;
            }
            j ^= bit;
            if (i < j) {
                float t = re[i];
                re[i] = re[j];
                re[j] = t;
                t = im[i];
                im[i] = im[j];
                im[j] = t;
            }
        }
        for (int len = 2; len <= n; len <<= 1) {
            int half = len / 2;
            double angle = (inverse ? 2 : -2) * Math.PI / len;
            double unitRe = Math.cos(angle);
            double unitIm = Math.sin(angle);
            for (int start = 0; start < n; start += len) {
                double wRe = 1;
                double wIm = 0;
                for (int i = start; i < start + half; i++) {
                    int j = i + half;
                    float x = (float) (re[j] * wRe - im[j] * wIm);
                    float y = (float) (re[j] * wIm + im[j] * wRe);
                    re[j] = re[i] - x;
                    im[j] = im[i] - y;
                    re[i] += x;
                    im[i] += y;
                    double nextRe = wRe * unitRe - wIm * unitIm;
                    wIm = wRe * unitIm + wIm * unitRe;
                    wRe = nextRe;
                }
            }
        }
    }
}
