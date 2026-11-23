package org.songsync.mobile;

import android.media.audiofx.AcousticEchoCanceler;

import java.util.Arrays;

/**
 * Adaptive acoustic echo cancellation combining optional Android hardware AEC
 * on the capture AudioRecord session and a multi-partition block frequency-domain
 * NLMS filter (PBFDAF) capable of tracking ~120-170 ms room impulse tails.
 */
final class AdaptiveEchoCanceller {
    // Matches SpeakerSync.EchoBuffer.extractFromRing convention:
    // alignedPlayed has [0 .. postSamples-1] before mic[0] (causal speaker delay + room tail),
    // [postSamples .. postSamples+N-1] aligned to nominal lag 0, and preSamples after mic[N-1].
    static final int PRE_SAMPLES_6K = 180;   // ~30 ms negative lag margin @ 6 kHz
    static final int POST_SAMPLES_6K = 680;  // ~113 ms causal reverb tail margin @ 6 kHz
    static final int PRE_SAMPLES_16K = 480;  // ~30 ms negative lag margin @ 16 kHz
    static final int POST_SAMPLES_16K = 1800; // ~112.5 ms causal reverb tail margin @ 16 kHz

    private static final int BLOCK_6K = 256;
    private static final int PARTITIONS_6K = 4;  // 1024 taps (~171 ms)
    private static final int BLOCK_16K = 512;
    private static final int PARTITIONS_16K = 4; // 2048 taps (~128 ms)

    static final class Result {
        final boolean active;
        final float[] residual;
        final double erleDb;

        Result(boolean active, float[] residual, double erleDb) {
            this.active = active;
            this.residual = residual;
            this.erleDb = erleDb;
        }
    }

    static final class HardwareAecHandle {
        private final AcousticEchoCanceler aec;

        private HardwareAecHandle(AcousticEchoCanceler aec) {
            this.aec = aec;
        }

        static HardwareAecHandle attach(int audioSessionId) {
            if (audioSessionId <= 0) return null;
            try {
                if (!AcousticEchoCanceler.isAvailable()) return null;
                AcousticEchoCanceler effect = AcousticEchoCanceler.create(audioSessionId);
                if (effect == null) return null;
                int status = effect.setEnabled(true);
                if (status != AcousticEchoCanceler.SUCCESS && !effect.getEnabled()) {
                    effect.release();
                    return null;
                }
                return new HardwareAecHandle(effect);
            } catch (Throwable ignored) {
                return null;
            }
        }

        void release() {
            if (aec == null) return;
            try {
                aec.setEnabled(false);
            } catch (Throwable ignored) {
            }
            try {
                aec.release();
            } catch (Throwable ignored) {
            }
        }
    }

    private AdaptiveEchoCanceller() {
    }

    static Result cancel6k(float[] mic, float[] alignedPlayed, int preSamples, int postSamples) {
        return cancelPartitioned(mic, alignedPlayed, preSamples, postSamples, BLOCK_6K, PARTITIONS_6K);
    }

    static Result cancel16k(float[] mic, float[] alignedPlayed, int preSamples, int postSamples) {
        return cancelPartitioned(mic, alignedPlayed, preSamples, postSamples, BLOCK_16K, PARTITIONS_16K);
    }

    static short[] cancel16kPcm(short[] mic16, float[] alignedPlayed16, int preSamples, int postSamples) {
        if (mic16 == null || mic16.length == 0 || alignedPlayed16 == null) return mic16;
        float[] micFloat = new float[mic16.length];
        for (int i = 0; i < mic16.length; i++) {
            micFloat[i] = mic16[i] / 32768f;
        }
        Result res = cancel16k(micFloat, alignedPlayed16, preSamples, postSamples);
        if (!res.active) return mic16;
        short[] out = new short[mic16.length];
        for (int i = 0; i < mic16.length; i++) {
            int sample = Math.round(res.residual[i] * 32768f);
            out[i] = (short) Math.max(Short.MIN_VALUE, Math.min(Short.MAX_VALUE, sample));
        }
        return out;
    }

    /**
     * Multi-partition overlap-save frequency-domain NLMS filter with two-pass warm start.
     * Pass 1 learns room reflections across the clip; pass 2 replays from sample 0 while
     * still adapting gently for continuous distance/gain changes.
     */
    static Result cancelPartitioned(
        float[] mic,
        float[] alignedPlayed,
        int preSamples,
        int postSamples,
        int blockSize,
        int partitions
    ) {
        if (mic == null || alignedPlayed == null || mic.length < blockSize || blockSize < 64
            || (blockSize & (blockSize - 1)) != 0 || partitions < 1) {
            return new Result(false, mic, 0.0);
        }
        int requiredMin = mic.length + Math.max(0, postSamples);
        if (alignedPlayed.length < requiredMin) {
            return new Result(false, mic, 0.0);
        }

        int n = mic.length;
        double micPower = 0.0;
        double refPower = 0.0;
        for (int i = 0; i < n; i++) {
            double m = mic[i];
            micPower += m * m;
            int rIdx = postSamples + i;
            if (rIdx >= 0 && rIdx < alignedPlayed.length) {
                double r = alignedPlayed[rIdx];
                refPower += r * r;
            }
        }
        if (micPower < 1e-10 || refPower < 1e-10) {
            return new Result(false, mic, 0.0);
        }

        int fftSize = blockSize * 2;
        int freqBins = fftSize / 2 + 1;
        int negMargin = Math.min(Math.max(0, preSamples), blockSize / 2);
        int refShift = postSamples + negMargin;

        double[][] wRe = new double[partitions][freqBins];
        double[][] wIm = new double[partitions][freqBins];

        // Pass 1: warm-up across the whole window to learn the acoustic impulse response.
        float[] pass1 = runPbfdafPass(
            mic, alignedPlayed, refShift, blockSize, fftSize, partitions,
            wRe, wIm, 0.42f, true);
        // Pass 2: replay with converged multi-partition room filter and tracking step.
        float[] pass2 = runPbfdafPass(
            mic, alignedPlayed, refShift, blockSize, fftSize, partitions,
            wRe, wIm, 0.18f, false);

        double err1 = sumSq(pass1);
        double err2 = sumSq(pass2);
        float[] best = err2 <= err1 ? pass2 : pass1;
        double bestErr = Math.min(err1, err2);
        double erleDb = bestErr < 1e-12 ? 30.0 : 10.0 * Math.log10(micPower / bestErr);
        if (!Double.isFinite(erleDb) || erleDb < 0.35 || bestErr >= micPower * 0.96) {
            return new Result(false, mic, 0.0);
        }
        return new Result(true, best, erleDb);
    }

    private static float[] runPbfdafPass(
        float[] mic,
        float[] ref,
        int refShift,
        int blockSize,
        int fftSize,
        int partitions,
        double[][] wRe,
        double[][] wIm,
        float baseMu,
        boolean warmup
    ) {
        int n = mic.length;
        int freqBins = fftSize / 2 + 1;
        int numBlocks = (n + blockSize - 1) / blockSize;
        float[] residual = new float[n];

        double[][] xHistRe = new double[partitions][freqBins];
        double[][] xHistIm = new double[partitions][freqBins];
        double[] smoothXPower = new double[freqBins];
        double[] smoothEPower = new double[freqBins];
        Arrays.fill(smoothXPower, 1e-6);

        double[] tdRe = new double[fftSize];
        double[] tdIm = new double[fftSize];
        double[] yAccRe = new double[fftSize];
        double[] yAccIm = new double[fftSize];
        double[] eTdRe = new double[fftSize];
        double[] eTdIm = new double[fftSize];

        // Compute average per-sample reference energy for stable NLMS regularization.
        double refMeanSq = 0.0;
        for (int i = 0; i < ref.length; i++) {
            double v = ref[i];
            refMeanSq += v * v;
        }
        refMeanSq /= Math.max(1, ref.length);
        double reg = Math.max(1e-7, refMeanSq * blockSize * 0.04);

        for (int b = 0; b < numBlocks; b++) {
            int start = b * blockSize;
            int validLen = Math.min(blockSize, n - start);

            // Build overlap-save 2*B reference block aligned so second half equals nominal delay 0.
            for (int i = 0; i < fftSize; i++) {
                int idx = refShift + start + i - blockSize;
                tdRe[i] = (idx >= 0 && idx < ref.length) ? ref[idx] : 0.0;
                tdIm[i] = 0.0;
            }
            fftRealForward(tdRe, tdIm, fftSize);

            int slot = b % partitions;
            for (int f = 0; f < freqBins; f++) {
                xHistRe[slot][f] = tdRe[f];
                xHistIm[slot][f] = tdIm[f];
            }

            // Convolve all P partitions in frequency domain.
            Arrays.fill(yAccRe, 0.0);
            Arrays.fill(yAccIm, 0.0);
            for (int p = 0; p < partitions; p++) {
                int pSlot = (b - p + partitions * 1024) % partitions;
                if (b < p && warmup) continue;
                double[] xR = xHistRe[pSlot];
                double[] xI = xHistIm[pSlot];
                double[] wR = wRe[p];
                double[] wI = wIm[p];
                for (int f = 0; f < freqBins; f++) {
                    double xr = xR[f];
                    double xi = xI[f];
                    double wr = wR[f];
                    double wi = wI[f];
                    yAccRe[f] += xr * wr - xi * wi;
                    yAccIm[f] += xr * wi + xi * wr;
                }
            }
            mirrorHermitian(yAccRe, yAccIm, fftSize);
            fftComplex(yAccRe, yAccIm, true);

            double micBlk = 0.0;
            double errBlk = 0.0;
            Arrays.fill(eTdRe, 0.0);
            Arrays.fill(eTdIm, 0.0);
            for (int j = 0; j < validLen; j++) {
                double m = mic[start + j];
                double yHat = yAccRe[blockSize + j];
                double e = m - yHat;
                residual[start + j] = (float) e;
                eTdRe[blockSize + j] = e;
                micBlk += m * m;
                errBlk += e * e;
            }

            // Skip adaptive weight update if the block has negligible reference energy.
            double blockXTotal = 0.0;
            for (int f = 0; f < freqBins; f++) {
                double pSum = 0.0;
                for (int p = 0; p < partitions; p++) {
                    int pSlot = (b - p + partitions * 1024) % partitions;
                    double xr = xHistRe[pSlot][f];
                    double xi = xHistIm[pSlot][f];
                    pSum += xr * xr + xi * xi;
                }
                smoothXPower[f] = 0.65 * smoothXPower[f] + 0.35 * pSum;
                blockXTotal += pSum;
            }
            if (blockXTotal <= reg * 0.1) continue;

            // Residual-to-mic energy ratio acts as continuous double-talk dampening:
            // when an external foreground song enters loudly alongside speaker echo, shrink step size
            // slightly so external music doesn't pull weights far away from the true room response.
            double dtScale = micBlk > 1e-11 && errBlk > micBlk * 1.15 ? 0.35 : 1.0;

            fftRealForward(eTdRe, eTdIm, fftSize);
            for (int f = 0; f < freqBins; f++) {
                double eMag = eTdRe[f] * eTdRe[f] + eTdIm[f] * eTdIm[f];
                smoothEPower[f] = 0.70 * smoothEPower[f] + 0.30 * eMag;
            }

            for (int p = 0; p < partitions; p++) {
                int pSlot = (b - p + partitions * 1024) % partitions;
                if (b < p && warmup) continue;
                double[] xR = xHistRe[pSlot];
                double[] xI = xHistIm[pSlot];
                double[] wR = wRe[p];
                double[] wI = wIm[p];
                for (int f = 0; f < freqBins; f++) {
                    double er = eTdRe[f];
                    double ei = eTdIm[f];
                    double xr = xR[f];
                    double xi = xI[f];
                    double denom = smoothXPower[f] + reg + 0.12 * smoothEPower[f];
                    double step = (baseMu * dtScale) / denom;
                    // Gradient step: W += step * E * conj(X)
                    double gR = er * xr + ei * xi;
                    double gI = ei * xr - er * xi;
                    wR[f] += step * gR;
                    wI[f] += step * gI;
                }

                // Periodically enforce causal gradient constraint in time domain so taps [B..2B-1] stay 0.
                if ((b & 7) == 7 || b == numBlocks - 1) {
                    System.arraycopy(wR, 0, tdRe, 0, freqBins);
                    System.arraycopy(wI, 0, tdIm, 0, freqBins);
                    mirrorHermitian(tdRe, tdIm, fftSize);
                    fftComplex(tdRe, tdIm, true);
                    for (int k = blockSize; k < fftSize; k++) {
                        tdRe[k] = 0.0;
                    }
                    Arrays.fill(tdIm, 0.0);
                    fftRealForward(tdRe, tdIm, fftSize);
                    System.arraycopy(tdRe, 0, wR, 0, freqBins);
                    System.arraycopy(tdIm, 0, wI, 0, freqBins);
                }
            }
        }

        // Soft post-filter attenuation only on frames where residual echo correlates cleanly with output;
        // omit clipping so valid external music transients are never attenuated.
        return residual;
    }

    private static double sumSq(float[] a) {
        double sum = 0.0;
        for (float v : a) {
            sum += (double) v * v;
        }
        return sum;
    }

    private static void mirrorHermitian(double[] re, double[] im, int n) {
        im[0] = 0.0;
        int half = n / 2;
        im[half] = 0.0;
        for (int k = 1; k < half; k++) {
            re[n - k] = re[k];
            im[n - k] = -im[k];
        }
    }

    private static void fftRealForward(double[] re, double[] im, int n) {
        fftComplex(re, im, false);
    }

    private static void fftComplex(double[] re, double[] im, boolean inverse) {
        int n = re.length;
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
        double dir = inverse ? 2.0 * Math.PI : -2.0 * Math.PI;
        for (int len = 2; len <= n; len <<= 1) {
            double ang = dir / len;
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
        if (inverse) {
            double inv = 1.0 / n;
            for (int i = 0; i < n; i++) {
                re[i] *= inv;
                im[i] *= inv;
            }
        }
    }
}
