package org.songsync.mobile;

import java.util.Arrays;

/**
 * Built-in speaker sync helpers: chirp loopback calibration, played-audio circular buffer,
 * tight-window Wiener acoustic echo canceller, passive startup echo probe, and echo shift guard.
 */
final class SpeakerSync {

    static boolean isBuiltInSpeakerLabel(String label) {
        return "built_in_speaker".equals(label) || "built_in_earpiece".equals(label);
    }

    /**
     * Decide whether to hold playback steady on speaker echo when external tracking missed.
     * Calibrated built-in speakers overlap in AEC's lag window with time-aligned external sound,
     * so holding on strong raw or residual lock keeps synced playback from stuttering/pausing.
     */
    static boolean shouldHoldSpeakerResidual(
        boolean aecActive, double erleDb, double residualPeakScore, double rawPeakScore, int misses
    ) {
        if (!aecActive || erleDb < 2.0) return false;
        return residualPeakScore >= 0.16 || rawPeakScore >= 0.25;
    }

    /**
     * Align an upgraded HQ audio track against the initial fast-downloaded track (at Matcher.RATE)
     * so encoder priming differences (typically 0-60 ms) never cause a sync bump on hot-swap.
     * Returns positive/negative shift in seconds-scaled samples (hqIndex - fastIndex) at Matcher.RATE,
     * or 0 if signals already align within 1 ms or cannot be matched reliably.
     */
    static int findAlignmentOffsetSamples(float[] fastRef, float[] hqRef) {
        int[] outLag = new int[1];
        double corr = measureAlignment(fastRef, hqRef, outLag);
        return corr >= 0.45 ? outLag[0] : 0;
    }

    /**
     * Measure normalized correlation between fastRef and hqRef at the best shift lag within +/-180ms.
     * Used before committing an HQ hot-swap so a different language/version cannot replace the recording.
     */
    static double measureAlignment(float[] fastRef, float[] hqRef, int[] outLagSamples) {
        if (outLagSamples != null && outLagSamples.length > 0) outLagSamples[0] = 0;
        if (fastRef == null || hqRef == null) return 0.0;
        int winLen = Math.min(3 * Matcher.RATE, Math.min(fastRef.length, hqRef.length) / 2);
        int maxLag = (180 * Matcher.RATE) / 1000;
        if (winLen < Matcher.RATE || fastRef.length < winLen + maxLag * 2 || hqRef.length < winLen + maxLag * 2) {
            return 0.0;
        }
        int anchor = Math.max(maxLag, Math.min(fastRef.length - winLen - maxLag, fastRef.length / 3));
        double fastEnergy = 0.0;
        for (int i = 0; i < winLen; i++) {
            double v = fastRef[anchor + i];
            fastEnergy += v * v;
        }
        if (fastEnergy < 1e-4) {
            anchor = Math.max(maxLag, Math.min(fastRef.length - winLen - maxLag, fastRef.length / 2));
            fastEnergy = 0.0;
            for (int i = 0; i < winLen; i++) {
                double v = fastRef[anchor + i];
                fastEnergy += v * v;
            }
            if (fastEnergy < 1e-4) return 0.0;
        }
        int bestLag = 0;
        double bestCorr = -1.0;
        double zeroCorr = 0.0;
        for (int lag = -maxLag; lag <= maxLag; lag++) {
            int hqStart = anchor + lag;
            if (hqStart < 0 || hqStart + winLen > hqRef.length) continue;
            double dot = 0.0;
            double hqEnergy = 0.0;
            for (int i = 0; i < winLen; i++) {
                double f = fastRef[anchor + i];
                double h = hqRef[hqStart + i];
                dot += f * h;
                hqEnergy += h * h;
            }
            double denom = Math.sqrt(fastEnergy * hqEnergy);
            double corr = denom > 1e-8 ? dot / denom : 0.0;
            if (lag == 0) zeroCorr = corr;
            if (corr > bestCorr) {
                bestCorr = corr;
                bestLag = lag;
            }
        }
        if (outLagSamples != null && outLagSamples.length > 0 && bestCorr >= 0.45 && Math.abs(bestLag) > 3 && bestCorr > zeroCorr + 0.02) {
            outLagSamples[0] = bestLag;
        }
        return bestCorr;
    }

    static boolean isLikelySpeakerEchoShift(
        double shiftFromLastMs, int advanceMs, boolean speakerLatencyKnown
    ) {
        if (speakerLatencyKnown) {
            if (Math.abs(shiftFromLastMs) <= 20.0) {
                return Math.abs(shiftFromLastMs - advanceMs) <= 25.0;
            }
            return shiftFromLastMs >= advanceMs - 100.0 && shiftFromLastMs <= advanceMs + 25.0;
        }
        return shiftFromLastMs >= advanceMs - 280.0 && shiftFromLastMs <= advanceMs + 25.0;
    }

    static final class ChirpPattern {
        static final class CalibrationHit {
            final double offsetMs;
            final double score;

            CalibrationHit(double offsetMs, double score) {
                this.offsetMs = offsetMs;
                this.score = score;
            }
        }

        static float[] generate(int sampleRate) {
            int total = (int) Math.round(0.36 * sampleRate);
            int pulseLength = (int) Math.round(0.045 * sampleRate);
            float[] pattern = new float[total];
            if (total <= 0 || pulseLength <= 1) return pattern;
            double[] delays = {0.0, 0.11, 0.28};
            double[] f0s = {420.0, 1800.0, 600.0};
            double[] f1s = {2100.0, 650.0, 3000.0};
            double t1 = (double) (pulseLength - 1) / sampleRate;
            for (int c = 0; c < delays.length; c++) {
                int start = (int) Math.round(delays[c] * sampleRate);
                double f0 = f0s[c];
                double f1 = f1s[c];
                for (int i = 0; i < pulseLength && start + i < total; i++) {
                    double t = (double) i / sampleRate;
                    double phase = 2.0 * Math.PI * (f0 * t + 0.5 * (f1 - f0) * t * t / t1);
                    double env = 0.45 * 0.5 * (1.0 - Math.cos(2.0 * Math.PI * i / (pulseLength - 1)));
                    pattern[start + i] += (float) (env * Math.cos(phase));
                }
            }
            return pattern;
        }

        static CalibrationHit measureBurstDelayMs(
            float[] downsampledMic,
            float[] downsampledPattern,
            long micStartNs,
            long expectedPresentationNs
        ) {
            if (downsampledMic == null || downsampledPattern == null
                || downsampledPattern.length == 0
                || downsampledMic.length < downsampledPattern.length) {
                return null;
            }
            float[] pat = downsampledPattern.clone();
            double patEnergy = center(pat);
            if (patEnergy < 1e-6) return null;

            long expectedSample = Math.round(
                (expectedPresentationNs - micStartNs) * (double) Matcher.RATE / 1_000_000_000.0);
            int preRadius = (100 * Matcher.RATE) / 1000;
            int postRadius = (500 * Matcher.RATE) / 1000;
            int m = pat.length;
            int minOffset = (int) Math.max(0L, expectedSample - preRadius);
            int maxOffset = (int) Math.min((long) downsampledMic.length - m, expectedSample + postRadius);
            if (minOffset > maxOffset) return null;

            int range = maxOffset - minOffset;
            int segLen = range + m;
            int fftSize = Matcher.nextPow2(segLen);
            float[] re = new float[fftSize];
            float[] im = new float[fftSize];
            float[] qr = new float[fftSize];
            float[] qi = new float[fftSize];
            System.arraycopy(downsampledMic, minOffset, re, 0, segLen);
            System.arraycopy(pat, 0, qr, 0, m);

            double[] prefixSum = new double[segLen + 1];
            double[] prefixSq = new double[segLen + 1];
            for (int i = 0; i < segLen; i++) {
                double s = re[i];
                prefixSum[i + 1] = prefixSum[i] + s;
                prefixSq[i + 1] = prefixSq[i] + s * s;
            }

            Matcher.fft(re, im, false);
            Matcher.fft(qr, qi, false);
            for (int i = 0; i < fftSize; i++) {
                float a = re[i];
                float b = im[i];
                re[i] = a * qr[i] + b * qi[i];
                im[i] = b * qr[i] - a * qi[i];
            }
            Matcher.fft(re, im, true);

            double[] scores = new double[range + 1];
            int bestRel = 0;
            for (int rel = 0; rel <= range; rel++) {
                double sum = prefixSum[rel + m] - prefixSum[rel];
                double sq = prefixSq[rel + m] - prefixSq[rel];
                double variance = sq - sum * sum / m;
                double denom = patEnergy * variance;
                double sc = (variance > 1e-6 && denom > 1e-10)
                    ? Math.min(1.0, Math.abs(re[rel] / fftSize) / Math.sqrt(denom))
                    : 0.0;
                scores[rel] = sc;
                if (sc > scores[bestRel]) bestRel = rel;
            }

            double bestScore = scores[bestRel];
            if (bestScore < 0.30) return null;

            int guard = (20 * Matcher.RATE) / 1000;
            double runnerUp = 0.0;
            for (int rel = 0; rel <= range; rel++) {
                if (Math.abs(rel - bestRel) > guard) {
                    runnerUp = Math.max(runnerUp, scores[rel]);
                }
            }
            if (bestScore < 1.30 * runnerUp) return null;

            long bestSample = minOffset + (long) bestRel;
            double offsetMs = 1000.0 * (bestSample - expectedSample) / Matcher.RATE;
            return new CalibrationHit(offsetMs, bestScore);
        }

        static Integer combineTwoBursts(CalibrationHit first, CalibrationHit second) {
            if (first == null || second == null) return null;
            if (Math.abs(first.offsetMs - second.offsetMs) > 15.0) return null;
            int avg = (int) Math.round((first.offsetMs + second.offsetMs) * 0.5);
            if (avg < -100 || avg > 450) return null;
            return Integer.valueOf(avg);
        }

        private ChirpPattern() { }
    }

    static final class EchoBuffer {
        static final int RATE_16K = 16000;
        private final float[] circular = new float[12 * Matcher.RATE];
        private int next;
        private int filled;
        private long endPresentationNs;
        private final float[] circular16k = new float[12 * RATE_16K];
        private int next16k;
        private int filled16k;
        private long end16kPresentationNs;

        synchronized void write(float sample) {
            circular[next] = sample;
            next = (next + 1) % circular.length;
            if (filled < circular.length) filled++;
        }

        synchronized void write16k(float sample) {
            circular16k[next16k] = sample;
            next16k = (next16k + 1) % circular16k.length;
            if (filled16k < circular16k.length) filled16k++;
        }

        synchronized void markBlock(long blockEndPresentationNs) {
            this.endPresentationNs = blockEndPresentationNs;
        }

        synchronized void markBlock16k(long blockEndPresentationNs) {
            this.end16kPresentationNs = blockEndPresentationNs;
        }

        synchronized void reset() {
            next = 0;
            filled = 0;
            endPresentationNs = 0;
            next16k = 0;
            filled16k = 0;
            end16kPresentationNs = 0;
        }

        synchronized float[] extractAligned(
            long micEndNs, int micLength, long lagNs, int preSamples, int postSamples
        ) {
            return extractFromRing(
                circular, filled, next, endPresentationNs, Matcher.RATE,
                micEndNs, micLength, lagNs, preSamples, postSamples);
        }

        synchronized float[] extractAligned16k(
            long micEndNs, int micLength, long lagNs, int preSamples, int postSamples
        ) {
            return extractFromRing(
                circular16k, filled16k, next16k, end16kPresentationNs, RATE_16K,
                micEndNs, micLength, lagNs, preSamples, postSamples);
        }

        private static float[] extractFromRing(
            float[] ring, int filledCount, int writePos, long ringEndNs, int sampleRate,
            long micEndNs, int micLength, long lagNs, int preSamples, int postSamples
        ) {
            if (ringEndNs == 0 || micLength <= 0) return null;
            int totalLen = micLength + preSamples + postSamples;
            if (totalLen > ring.length) return null;

            long tLastNs = micEndNs - lagNs
                + Math.round(preSamples * 1_000_000_000.0 / sampleRate);
            double endDeltaSamples = (ringEndNs - tLastNs) * (double) sampleRate / 1_000_000_000.0;
            int samplesBehindEnd = (int) Math.round(endDeltaSamples);
            if (samplesBehindEnd < -preSamples || samplesBehindEnd + totalLen > filledCount) {
                return null;
            }

            float[] out = new float[totalLen];
            for (int k = 0; k < totalLen; k++) {
                int age = samplesBehindEnd + (totalLen - 1 - k);
                if (age < 0) {
                    out[k] = 0f;
                } else {
                    int pos = (writePos - 1 - age) % ring.length;
                    if (pos < 0) pos += ring.length;
                    out[k] = ring[pos];
                }
            }
            return out;
        }
    }

    static final class EchoCanceller {
        static final int PRE_SAMPLES = 60;
        static final int POST_SAMPLES = 360;
        static final int FILTER_TAPS = PRE_SAMPLES + POST_SAMPLES + 1;
        static final int PRE_SAMPLES_16K = 96;
        static final int POST_SAMPLES_16K = 360;

        static final class Result {
            final float[] residual;
            final double erleDb;
            final boolean active;

            Result(float[] residual, double erleDb, boolean active) {
                this.residual = residual;
                this.erleDb = erleDb;
                this.active = active;
            }
        }

        static Result cancel(float[] mic, float[] alignedPlayed) {
            return cancelInternal(mic, alignedPlayed, PRE_SAMPLES, POST_SAMPLES);
        }

        static short[] cancel16k(short[] mic16, float[] alignedPlayed16) {
            if (mic16 == null || mic16.length == 0 || alignedPlayed16 == null) return mic16;
            float[] micFloat = new float[mic16.length];
            for (int i = 0; i < mic16.length; i++) {
                micFloat[i] = mic16[i] / 32768f;
            }
            Result res = cancelInternal(micFloat, alignedPlayed16, PRE_SAMPLES_16K, POST_SAMPLES_16K);
            if (!res.active || res.erleDb < 1.2) return mic16;
            short[] out = new short[mic16.length];
            for (int i = 0; i < mic16.length; i++) {
                long rounded = Math.round(res.residual[i] * 32768f);
                out[i] = (short) Math.max(-32768, Math.min(32767, rounded));
            }
            return out;
        }

        private static Result cancelInternal(
            float[] mic, float[] alignedPlayed, int preSamples, int postSamples
        ) {
            int l = preSamples + postSamples + 1;
            if (mic == null || mic.length == 0 || alignedPlayed == null
                || alignedPlayed.length != mic.length + preSamples + postSamples) {
                return new Result(mic == null ? new float[0] : mic.clone(), 0.0, false);
            }
            int m = mic.length;
            int n = alignedPlayed.length;

            float[] mCentered = mic.clone();
            double micEnergy = center(mCentered);
            float[] uCentered = alignedPlayed.clone();
            double playedEnergy = center(uCentered);
            if (micEnergy < 1e-6 || playedEnergy < 1e-6) {
                return new Result(mic.clone(), 0.0, false);
            }

            int fftSize = Matcher.nextPow2(m + l + l);
            float[] uRe = new float[fftSize];
            float[] uIm = new float[fftSize];
            float[] mRe = new float[fftSize];
            float[] mIm = new float[fftSize];
            System.arraycopy(uCentered, 0, uRe, 0, n);
            System.arraycopy(mCentered, 0, mRe, 0, m);

            Matcher.fft(uRe, uIm, false);
            Matcher.fft(mRe, mIm, false);

            float[] autoRe = new float[fftSize];
            float[] autoIm = new float[fftSize];
            float[] crossRe = new float[fftSize];
            float[] crossIm = new float[fftSize];
            for (int i = 0; i < fftSize; i++) {
                float ur = uRe[i];
                float ui = uIm[i];
                float mr = mRe[i];
                float mi = mIm[i];
                autoRe[i] = ur * ur + ui * ui;
                autoIm[i] = 0f;
                crossRe[i] = ur * mr + ui * mi;
                crossIm[i] = ui * mr - ur * mi;
            }
            Matcher.fft(autoRe, autoIm, true);
            Matcher.fft(crossRe, crossIm, true);

            double[] rUu = new double[l];
            double[] rMu = new double[l];
            for (int d = 0; d < l; d++) {
                rUu[d] = autoRe[d] / fftSize;
                rMu[d] = crossRe[l - 1 - d] / fftSize;
            }
            rUu[0] = rUu[0] * 1.015 + 1e-7;

            double[] w = solveToeplitz(rUu, rMu, l);

            float[] wRe = new float[fftSize];
            float[] wIm = new float[fftSize];
            for (int d = 0; d < l; d++) {
                wRe[d] = (float) w[d];
            }
            Matcher.fft(wRe, wIm, false);

            float[] convRe = new float[fftSize];
            float[] convIm = new float[fftSize];
            for (int i = 0; i < fftSize; i++) {
                float ur = uRe[i];
                float ui = uIm[i];
                float wr = wRe[i];
                float wi = wIm[i];
                convRe[i] = ur * wr - ui * wi;
                convIm[i] = ur * wi + ui * wr;
            }
            Matcher.fft(convRe, convIm, true);

            float[] residual = new float[m];
            double resEnergy = 0.0;
            for (int i = 0; i < m; i++) {
                double pred = convRe[i + l - 1] / fftSize;
                double res = mCentered[i] - pred;
                residual[i] = (float) res;
                resEnergy += res * res;
            }
            if (!Double.isFinite(resEnergy) || resEnergy >= micEnergy * 1.02) {
                return new Result(mic.clone(), 0.0, false);
            }
            double erleDb = Math.max(0.0, 10.0 * Math.log10(micEnergy / Math.max(resEnergy, 1e-12)));
            return new Result(residual, erleDb, true);
        }

        private static double[] solveToeplitz(double[] r, double[] b, int n) {
            double[] x = new double[n];
            if (n <= 0 || r[0] <= 1e-12) return x;
            x[0] = b[0] / r[0];
            if (n == 1) return x;

            double[] y = new double[n];
            double[] nextY = new double[n];
            y[0] = -r[1] / r[0];
            if (!Double.isFinite(y[0]) || Math.abs(y[0]) >= 0.999) return x;

            for (int k = 1; k < n; k++) {
                double beta = r[0];
                double numX = b[k];
                for (int i = 0; i < k; i++) {
                    beta += r[i + 1] * y[i];
                    numX -= r[k - i] * x[i];
                }
                if (!Double.isFinite(beta) || beta <= 1e-12) break;
                double mu = numX / beta;
                if (!Double.isFinite(mu)) break;

                for (int i = 0; i < k; i++) {
                    x[i] += mu * y[k - 1 - i];
                }
                x[k] = mu;

                if (k + 1 < n) {
                    double numY = -r[k + 1];
                    for (int i = 0; i < k; i++) {
                        numY -= r[k - i] * y[i];
                    }
                    double alpha = numY / beta;
                    if (!Double.isFinite(alpha) || Math.abs(alpha) >= 0.999) break;
                    for (int i = 0; i < k; i++) {
                        nextY[i] = y[i] + alpha * y[k - 1 - i];
                    }
                    nextY[k] = alpha;
                    System.arraycopy(nextY, 0, y, 0, k + 1);
                }
            }
            return x;
        }

        private EchoCanceller() { }
    }

    static final class PassiveEchoProbe {
        static final class EchoPeak {
            final int lagMs;
            final double score;
            final double zeroScore;

            EchoPeak(int lagMs, double score, double zeroScore) {
                this.lagMs = lagMs;
                this.score = score;
                this.zeroScore = zeroScore;
            }
        }

        static EchoPeak detectEchoPeak(double[] scores, int startSample, int expectedSample, int rate) {
            if (scores == null || scores.length < 3 || rate <= 0) return null;
            int zeroIdx = expectedSample - startSample;
            if (zeroIdx < 0 || zeroIdx >= scores.length) return null;

            int minIdx = Math.max(1, zeroIdx - (300 * rate) / 1000);
            int maxIdx = Math.min(scores.length - 2, zeroIdx - (18 * rate) / 1000);
            if (minIdx > maxIdx) return null;

            int zeroRadius = (12 * rate) / 1000;
            int zLow = Math.max(0, zeroIdx - zeroRadius);
            int zHigh = Math.min(scores.length - 1, zeroIdx + zeroRadius);
            double zeroScore = 0.0;
            for (int j = zLow; j <= zHigh; j++) {
                if (scores[j] > zeroScore) zeroScore = scores[j];
            }

            int bestIdx = -1;
            double bestScore = 0.22;
            for (int i = minIdx; i <= maxIdx; i++) {
                double val = scores[i];
                if (val >= bestScore && val >= scores[i - 1] && val >= scores[i + 1]) {
                    if (bestIdx < 0 || val > scores[bestIdx]) {
                        bestIdx = i;
                        bestScore = val;
                    }
                }
            }
            if (bestIdx < 0) return null;

            double valley = scores[bestIdx];
            for (int j = bestIdx + 1; j < zeroIdx; j++) {
                if (scores[j] < valley) valley = scores[j];
            }
            if (!(scores[bestIdx] > zeroScore
                || (scores[bestIdx] >= 0.40 * zeroScore && valley <= 0.85 * scores[bestIdx]))) {
                return null;
            }

            int lagMs = (int) Math.round(1000.0 * (zeroIdx - bestIdx) / rate);
            return new EchoPeak(lagMs, scores[bestIdx], zeroScore);
        }

        static boolean verifyOffsetEliminatedEcho(
            double[] scores, int startSample, int expectedSample, int testedLagMs, int rate
        ) {
            if (scores == null || scores.length == 0 || rate <= 0) return false;
            int zeroIdx = expectedSample - startSample;
            int zeroRadius = (18 * rate) / 1000;
            int zLow = Math.max(0, zeroIdx - zeroRadius);
            int zHigh = Math.min(scores.length - 1, zeroIdx + zeroRadius);
            double peakNearZero = 0.0;
            for (int j = zLow; j <= zHigh; j++) {
                if (scores[j] > peakNearZero) peakNearZero = scores[j];
            }
            if (peakNearZero < 0.25) return false;

            int oldEchoIdx = zeroIdx - (testedLagMs * rate) / 1000;
            int oldRadius = (8 * rate) / 1000;
            int oLow = Math.max(0, oldEchoIdx - oldRadius);
            int oHigh = Math.min(scores.length - 1, oldEchoIdx + oldRadius);
            double oldEchoPeak = 0.0;
            for (int j = oLow; j <= oHigh; j++) {
                if (scores[j] > oldEchoPeak) oldEchoPeak = scores[j];
            }
            return oldEchoPeak < 0.22 || peakNearZero >= 1.15 * oldEchoPeak;
        }

        private PassiveEchoProbe() { }
    }

    private static double center(float[] samples) {
        double mean = 0.0;
        for (float sample : samples) mean += sample;
        mean /= samples.length;
        double energy = 0.0;
        for (int i = 0; i < samples.length; i++) {
            samples[i] -= mean;
            energy += (double) samples[i] * samples[i];
        }
        return energy;
    }

    private SpeakerSync() { }
}
