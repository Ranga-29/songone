package org.songsync.mobile;

/** Smooth raised-cosine fade automation and zero-lookahead Bass, Treble, and Vocal focus DSP. */
final class AudioEffects {
    enum AudioMode {
        NORMAL("Normal"),
        BASS_FOCUS("Bass Focus"),
        TREBLE_FOCUS("Treble Focus"),
        VOCAL_FOCUS("Vocals Only");

        final String label;

        AudioMode(String label) {
            this.label = label;
        }

        AudioMode next() {
            AudioMode[] vals = values();
            return vals[(ordinal() + 1) % vals.length];
        }
    }

    /** Equal-loudness raised-cosine envelope independent of playback SampleCursor timing. */
    static final class FadeEnvelope {
        private final int fadeInSamples;
        private final int fadeOutSamples;
        private double gain;
        private double startGain;
        private double targetGain = 1.0;
        private int totalSamples;
        private int remainingSamples;

        FadeEnvelope(int sampleRate) {
            this(sampleRate, 180.0, 120.0);
        }

        FadeEnvelope(int sampleRate, double fadeInMs, double fadeOutMs) {
            int rate = Math.max(8000, sampleRate);
            this.fadeInSamples = Math.max(1, (int) Math.round(rate * fadeInMs / 1000.0));
            this.fadeOutSamples = Math.max(1, (int) Math.round(rate * fadeOutMs / 1000.0));
            startFadeIn();
        }

        double currentGain() {
            return gain;
        }

        boolean isSettledSilent() {
            return targetGain <= 0.0 && remainingSamples == 0 && gain <= 1e-5;
        }

        void startFadeIn() {
            this.startGain = this.gain;
            this.targetGain = 1.0;
            this.totalSamples = this.fadeInSamples;
            this.remainingSamples = this.fadeInSamples;
        }

        void startFadeOut() {
            this.startGain = this.gain;
            this.targetGain = 0.0;
            this.totalSamples = this.fadeOutSamples;
            this.remainingSamples = this.fadeOutSamples;
        }

        double nextSampleGain() {
            if (remainingSamples <= 0) return gain;
            int done = (totalSamples - remainingSamples) + 1;
            double progress = Math.min(1.0, Math.max(0.0, (double) done / totalSamples));
            double taper = 0.5 * (1.0 - Math.cos(Math.PI * progress));
            remainingSamples--;
            gain = remainingSamples > 0 ? startGain + (targetGain - startGain) * taper : targetGain;
            return gain;
        }
    }

    /** Zero-lookahead cascaded biquad + Mid-Side isolation processor for Bass, Treble, and Vocals. */
    static final class BiquadShelfFilter {
        private static final int STAGES = 3;
        private final int sampleRate;
        private final int channels;
        private volatile AudioMode mode = AudioMode.NORMAL;
        private final double[] b0 = new double[STAGES];
        private final double[] b1 = new double[STAGES];
        private final double[] b2 = new double[STAGES];
        private final double[] a1 = new double[STAGES];
        private final double[] a2 = new double[STAGES];
        private final double[][] z1;
        private final double[][] z2;
        private double headroom = 1.0;
        private final double envAlpha;
        private double midEnergy;
        private double sideEnergy;
        private double centerGain = 1.0;

        BiquadShelfFilter(AudioMode initialMode, int sampleRate, int channels) {
            this.sampleRate = Math.max(8000, sampleRate);
            this.channels = Math.max(1, channels);
            this.z1 = new double[STAGES][this.channels];
            this.z2 = new double[STAGES][this.channels];
            this.envAlpha = 1.0 - Math.exp(-1.0 / (0.020 * this.sampleRate));
            setMode(initialMode == null ? AudioMode.NORMAL : initialMode);
        }

        private void setIdentity(int stage) {
            b0[stage] = 1.0;
            b1[stage] = 0.0;
            b2[stage] = 0.0;
            a1[stage] = 0.0;
            a2[stage] = 0.0;
        }

        private void setLowPass(int stage, double fc, double q) {
            double w0 = 2.0 * Math.PI * Math.min(fc, sampleRate * 0.45) / sampleRate;
            double cosW0 = Math.cos(w0);
            double alpha = Math.sin(w0) / (2.0 * q);
            double a0 = 1.0 + alpha;
            double c0 = (1.0 - cosW0) * 0.5;
            b0[stage] = c0 / a0;
            b1[stage] = (1.0 - cosW0) / a0;
            b2[stage] = c0 / a0;
            a1[stage] = (-2.0 * cosW0) / a0;
            a2[stage] = (1.0 - alpha) / a0;
        }

        private void setHighPass(int stage, double fc, double q) {
            double w0 = 2.0 * Math.PI * Math.min(fc, sampleRate * 0.45) / sampleRate;
            double cosW0 = Math.cos(w0);
            double alpha = Math.sin(w0) / (2.0 * q);
            double a0 = 1.0 + alpha;
            double c0 = (1.0 + cosW0) * 0.5;
            b0[stage] = c0 / a0;
            b1[stage] = -(1.0 + cosW0) / a0;
            b2[stage] = c0 / a0;
            a1[stage] = (-2.0 * cosW0) / a0;
            a2[stage] = (1.0 - alpha) / a0;
        }

        private void setLowShelf(int stage, double fc, double gainDb, double slope) {
            double aGain = Math.pow(10.0, gainDb / 40.0);
            double w0 = 2.0 * Math.PI * Math.min(fc, sampleRate * 0.42) / sampleRate;
            double cosW0 = Math.cos(w0);
            double sinW0 = Math.sin(w0);
            double alpha = sinW0 / 2.0 * Math.sqrt((aGain + 1.0 / aGain) * (1.0 / slope - 1.0) + 2.0);
            double twoSqrtAlpha = 2.0 * Math.sqrt(aGain) * alpha;
            double a0 = (aGain + 1.0) + (aGain - 1.0) * cosW0 + twoSqrtAlpha;
            b0[stage] = aGain * ((aGain + 1.0) - (aGain - 1.0) * cosW0 + twoSqrtAlpha) / a0;
            b1[stage] = 2.0 * aGain * ((aGain - 1.0) - (aGain + 1.0) * cosW0) / a0;
            b2[stage] = aGain * ((aGain + 1.0) - (aGain - 1.0) * cosW0 - twoSqrtAlpha) / a0;
            a1[stage] = -2.0 * ((aGain - 1.0) + (aGain + 1.0) * cosW0) / a0;
            a2[stage] = ((aGain + 1.0) + (aGain - 1.0) * cosW0 - twoSqrtAlpha) / a0;
        }

        private void setHighShelf(int stage, double fc, double gainDb, double slope) {
            double aGain = Math.pow(10.0, gainDb / 40.0);
            double w0 = 2.0 * Math.PI * Math.min(fc, sampleRate * 0.42) / sampleRate;
            double cosW0 = Math.cos(w0);
            double sinW0 = Math.sin(w0);
            double alpha = sinW0 / 2.0 * Math.sqrt((aGain + 1.0 / aGain) * (1.0 / slope - 1.0) + 2.0);
            double twoSqrtAlpha = 2.0 * Math.sqrt(aGain) * alpha;
            double a0 = (aGain + 1.0) - (aGain - 1.0) * cosW0 + twoSqrtAlpha;
            b0[stage] = aGain * ((aGain + 1.0) + (aGain - 1.0) * cosW0 + twoSqrtAlpha) / a0;
            b1[stage] = -2.0 * aGain * ((aGain - 1.0) + (aGain + 1.0) * cosW0) / a0;
            b2[stage] = aGain * ((aGain + 1.0) + (aGain - 1.0) * cosW0 - twoSqrtAlpha) / a0;
            a1[stage] = 2.0 * ((aGain - 1.0) - (aGain + 1.0) * cosW0) / a0;
            a2[stage] = ((aGain + 1.0) - (aGain - 1.0) * cosW0 - twoSqrtAlpha) / a0;
        }

        synchronized void setMode(AudioMode next) {
            AudioMode resolved = next == null ? AudioMode.NORMAL : next;
            if (resolved == this.mode && b0[0] != 0.0) return;
            this.mode = resolved;
            for (int s = 0; s < STAGES; s++) {
                for (int c = 0; c < channels; c++) {
                    z1[s][c] = 0.0;
                    z2[s][c] = 0.0;
                }
            }
            midEnergy = 0.0;
            sideEnergy = 0.0;
            centerGain = 1.0;

            if (resolved == AudioMode.NORMAL) {
                for (int s = 0; s < STAGES; s++) setIdentity(s);
                headroom = 1.0;
            } else if (resolved == AudioMode.BASS_FOCUS) {
                // -24 dB/oct low-pass above ~250 Hz + warm +6 dB sub/punch shelf below 110 Hz.
                setLowPass(0, 240.0, 0.7071);
                setLowPass(1, 280.0, 0.85);
                setLowShelf(2, 110.0, 6.0, 0.85);
                headroom = 0.72;
            } else if (resolved == AudioMode.TREBLE_FOCUS) {
                // -24 dB/oct high-pass below ~2.2 kHz + +5.5 dB air/presence shelf above 3.8 kHz.
                setHighPass(0, 2100.0, 0.7071);
                setHighPass(1, 2300.0, 0.85);
                setHighShelf(2, 3800.0, 5.5, 0.85);
                headroom = 0.82;
            } else {
                // VOCAL_FOCUS: -24 dB/oct sub/bass cut (<330 Hz) + -12 dB/oct cymbal cut (>3.4 kHz).
                setHighPass(0, 320.0, 0.7071);
                setHighPass(1, 340.0, 0.85);
                setLowPass(2, 3400.0, 0.7071);
                headroom = 1.35;
            }
        }

        AudioMode mode() {
            return mode;
        }

        private double runStages(double x, int channel) {
            double y = x;
            for (int s = 0; s < STAGES; s++) {
                double out = b0[s] * y + z1[s][channel];
                z1[s][channel] = b1[s] * y - a1[s] * out + z2[s][channel];
                z2[s][channel] = b2[s] * y - a2[s] * out;
                y = out;
            }
            return softLimit(y);
        }

        private static double softLimit(double sample) {
            double abs = Math.abs(sample);
            if (abs <= 29000.0) return sample;
            double excess = (abs - 29000.0) / 3767.0;
            double limited = 29000.0 + 3767.0 * (excess / (1.0 + excess));
            return sample >= 0.0 ? limited : -limited;
        }

        synchronized double processSample(double sample, int channel) {
            if (mode == AudioMode.NORMAL || channel < 0 || channel >= channels) return sample;
            return runStages(sample * headroom, channel);
        }

        synchronized void processStereoFrame(double left, double right, double[] outPair) {
            if (mode == AudioMode.NORMAL || channels < 2) {
                outPair[0] = processSample(left, 0);
                outPair[1] = channels >= 2 ? processSample(right, 1) : outPair[0];
                return;
            }
            if (mode == AudioMode.VOCAL_FOCUS) {
                double mid = 0.5 * (left + right);
                double side = 0.5 * (left - right);
                // Band-limit both Mid and Side to the vocal formant range (320-3400 Hz) so out-of-band
                // bass/cymbals never bias vocal gating, while panned instruments cancel and duck smoothly.
                double bandMid = runStages(mid * headroom, 0);
                double bandSide = runStages(side * headroom, 1);
                midEnergy += envAlpha * (bandMid * bandMid - midEnergy);
                sideEnergy += envAlpha * (bandSide * bandSide - sideEnergy);
                double target = (midEnergy + 1e-3) / (midEnergy + 1.8 * sideEnergy + 1e-3);
                double clamped = Math.max(0.18, Math.min(1.0, target));
                centerGain += envAlpha * (clamped - centerGain);
                double vocal = softLimit(bandMid * centerGain);
                outPair[0] = vocal;
                outPair[1] = vocal;
                return;
            }
            outPair[0] = runStages(left * headroom, 0);
            outPair[1] = runStages(right * headroom, 1);
        }
    }

    private AudioEffects() { }
}
