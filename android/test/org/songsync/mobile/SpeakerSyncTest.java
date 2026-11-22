package org.songsync.mobile;

import java.util.Arrays;
import java.util.Random;

public final class SpeakerSyncTest {
    public static void main(String[] args) {
        testChirpCalibration();
        testEchoBufferAndCanceller();
        testPassiveEchoProbe();
        testEchoShiftGuard();
        testEchoHoldGuardAndHqAlignment();
        testEchoCanceller16k();
        System.out.println("Speaker sync tests passed.");
    }

    private static void testChirpCalibration() {
        int rate = Matcher.RATE;
        float[] pattern = SpeakerSync.ChirpPattern.generate(rate);
        long micStartNs = 1_000_000_000_000L;
        long burst1PresNs = micStartNs + 450_000_000L;
        long burst2PresNs = micStartNs + 1_360_000_000L;
        float[] bgMusic = musicalTrack(17, 4, rate);

        int[] delaysMs = {67, 0, -15, 140};
        for (int expectedDelayMs : delaysMs) {
            float[] micClean = new float[4 * rate];
            float[] micWithBg = bgMusic.clone();
            int delaySamples = Math.round(expectedDelayMs * rate / 1000.0f);
            int b1Offset = Math.round((burst1PresNs - micStartNs) * rate / 1_000_000_000.0f) + delaySamples;
            int b2Offset = Math.round((burst2PresNs - micStartNs) * rate / 1_000_000_000.0f) + delaySamples;

            for (int i = 0; i < pattern.length; i++) {
                micClean[b1Offset + i] += 0.8f * pattern[i];
                micClean[b2Offset + i] += 0.8f * pattern[i];
                micWithBg[b1Offset + i] += 0.9f * pattern[i];
                micWithBg[b2Offset + i] += 0.9f * pattern[i];
            }

            SpeakerSync.ChirpPattern.CalibrationHit h1 = SpeakerSync.ChirpPattern.measureBurstDelayMs(
                micClean, pattern, micStartNs, burst1PresNs);
            SpeakerSync.ChirpPattern.CalibrationHit h2 = SpeakerSync.ChirpPattern.measureBurstDelayMs(
                micClean, pattern, micStartNs, burst2PresNs);
            Integer combined = SpeakerSync.ChirpPattern.combineTwoBursts(h1, h2);
            check(combined != null && Math.abs(combined - expectedDelayMs) <= 2,
                "Clean calibration failed for " + expectedDelayMs + " ms, got " + combined);

            SpeakerSync.ChirpPattern.CalibrationHit bg1 = SpeakerSync.ChirpPattern.measureBurstDelayMs(
                micWithBg, pattern, micStartNs, burst1PresNs);
            SpeakerSync.ChirpPattern.CalibrationHit bg2 = SpeakerSync.ChirpPattern.measureBurstDelayMs(
                micWithBg, pattern, micStartNs, burst2PresNs);
            Integer combinedBg = SpeakerSync.ChirpPattern.combineTwoBursts(bg1, bg2);
            check(combinedBg != null && Math.abs(combinedBg - expectedDelayMs) <= 2,
                "Background-music calibration failed for " + expectedDelayMs + " ms, got " + combinedBg);
        }

        // Silence and noise must be rejected.
        check(SpeakerSync.ChirpPattern.measureBurstDelayMs(
            new float[4 * rate], pattern, micStartNs, burst1PresNs) == null,
            "Silence must not match calibration chirp");
        Random rng = new Random(99);
        float[] noise = new float[4 * rate];
        for (int i = 0; i < noise.length; i++) noise[i] = 0.2f * (float) rng.nextGaussian();
        check(SpeakerSync.ChirpPattern.measureBurstDelayMs(
            noise, pattern, micStartNs, burst1PresNs) == null,
            "Noise must not match calibration chirp");

        // Mismatched bursts must not combine.
        SpeakerSync.ChirpPattern.CalibrationHit m1 = new SpeakerSync.ChirpPattern.CalibrationHit(67.0, 0.8);
        SpeakerSync.ChirpPattern.CalibrationHit m2 = new SpeakerSync.ChirpPattern.CalibrationHit(120.0, 0.8);
        check(SpeakerSync.ChirpPattern.combineTwoBursts(m1, m2) == null,
            "Mismatched bursts (> 15 ms apart) must be rejected");
    }

    private static void testEchoBufferAndCanceller() {
        int rate = Matcher.RATE;
        float[] track = musicalTrack(51, 28, rate);
        Matcher matcher = new Matcher(track);

        // Multi-tap chassis/room impulse response at 6 kHz (+8 dB louder than external source).
        int[] tapSamples = {0, 24, 66, 138, 246}; // 0ms, 4ms, 11ms, 23ms, 41ms
        float[] tapGains = {2.35f, 1.32f, -0.73f, 0.53f, -0.29f};

        // Pure-echo check: EchoCanceller ERLE without near-end double-talk must exceed 12 dB.
        int extStart = 15 * rate;
        int micLen = 4 * rate; // 4 seconds
        int lagSamples = (67 * rate) / 1000;
        long baseNs = 5_000_000_000_000L;
        long lagNs = 67_000_000L;

        SpeakerSync.EchoBuffer echoBuffer = new SpeakerSync.EchoBuffer();
        int bufStartSong = 8 * rate;
        int bufLen = 14 * rate; // 8s..22s
        int blockSamples = rate / 50; // 20 ms blocks
        for (int pos = 0; pos < bufLen; pos += blockSamples) {
            int count = Math.min(blockSamples, bufLen - pos);
            for (int i = 0; i < count; i++) {
                echoBuffer.write(track[bufStartSong + pos + i]);
            }
            long blockEndPresNs = baseNs + Math.round((pos + count) * 1_000_000_000.0 / rate);
            echoBuffer.markBlock(blockEndPresNs);
        }

        long micEndNs = baseNs + Math.round(((extStart - lagSamples + micLen) - bufStartSong) * 1_000_000_000.0 / rate) + lagNs;
        float[] echoOnly = new float[micLen];
        float[] micA = new float[micLen];
        for (int i = 0; i < micLen; i++) {
            double echo = 0.0;
            for (int t = 0; t < tapSamples.length; t++) {
                echo += tapGains[t] * track[extStart - lagSamples + i - tapSamples[t]];
            }
            echoOnly[i] = (float) echo;
            micA[i] = track[extStart + i] + echoOnly[i];
        }
        float[] alignedA = echoBuffer.extractAligned(
            micEndNs, micLen, lagNs,
            SpeakerSync.EchoCanceller.PRE_SAMPLES, SpeakerSync.EchoCanceller.POST_SAMPLES);
        check(alignedA != null, "EchoBuffer.extractAligned returned null");
        SpeakerSync.EchoCanceller.Result resPure = SpeakerSync.EchoCanceller.cancel(echoOnly, alignedA);
        check(resPure.active && resPure.erleDb > 12.0,
            "Expected pure-echo ERLE > 12 dB, got " + resPure.erleDb);

        // Case A: +8 dB speaker echo lagging at -67 ms relative to external 15s position.
        // With an +8 dB echo mixed with external audio, total mic/residual drop is capped near 8.6 dB.
        SpeakerSync.EchoCanceller.Result resA = SpeakerSync.EchoCanceller.cancel(micA, alignedA);
        check(resA.active, "EchoCanceller must activate for Case A");
        check(resA.erleDb > 7.5, "Expected mix ERLE > 7.5 dB for Case A, got " + resA.erleDb);
        Matcher.Hit hitA = matcher.track(resA.residual, extStart - 60, Matcher.TRACK_RADIUS * 2);
        check(hitA != null && Math.abs(hitA.start - extStart) <= 2,
            "Case A should recover external offset " + extStart + ", got " + (hitA == null ? null : hitA.start));

        // Case B: Manual Earlier (+75 ms) where speaker plays 75 ms ahead of external song (+8 dB louder).
        int advSamples = (75 * rate) / 1000;
        long micEndNsB = baseNs + Math.round(((extStart + advSamples + micLen) - bufStartSong) * 1_000_000_000.0 / rate) + lagNs;
        float[] micB = new float[micLen];
        for (int i = 0; i < micLen; i++) {
            double echo = 0.0;
            for (int t = 0; t < tapSamples.length; t++) {
                echo += tapGains[t] * track[extStart + advSamples + i - tapSamples[t]];
            }
            micB[i] = track[extStart + i] + (float) echo;
        }
        float[] alignedB = echoBuffer.extractAligned(
            micEndNsB, micLen, lagNs,
            SpeakerSync.EchoCanceller.PRE_SAMPLES, SpeakerSync.EchoCanceller.POST_SAMPLES);
        SpeakerSync.EchoCanceller.Result resB = SpeakerSync.EchoCanceller.cancel(micB, alignedB);
        check(resB.active && resB.erleDb > 7.5,
            "Expected mix ERLE > 7.5 dB for Case B, got " + resB.erleDb);
        Matcher.Hit hitB = matcher.track(resB.residual, extStart - 50, Matcher.TRACK_RADIUS * 2);
        check(hitB != null && Math.abs(hitB.start - extStart) <= 2,
            "Case B should recover external offset " + extStart + ", got " + (hitB == null ? null : hitB.start));

        // Case C: External source sought +4000 ms (11s -> 15s) while speaker still plays 11s..17s (+8 dB louder).
        int seekMicLen = 6 * rate;
        int oldStart = 11 * rate;
        long micEndNsC = baseNs + Math.round(((oldStart + seekMicLen) - bufStartSong) * 1_000_000_000.0 / rate) + lagNs;
        float[] micC = new float[seekMicLen];
        for (int i = 0; i < seekMicLen; i++) {
            double echo = 0.0;
            for (int t = 0; t < tapSamples.length; t++) {
                echo += tapGains[t] * track[oldStart + i - tapSamples[t]];
            }
            micC[i] = track[extStart + i] + (float) echo;
        }
        float[] alignedC = echoBuffer.extractAligned(
            micEndNsC, seekMicLen, lagNs,
            SpeakerSync.EchoCanceller.PRE_SAMPLES, SpeakerSync.EchoCanceller.POST_SAMPLES);
        check(alignedC != null, "alignedC returned null");
        SpeakerSync.EchoCanceller.Result resC = SpeakerSync.EchoCanceller.cancel(micC, alignedC);
        check(resC.active, "EchoCanceller must activate for Case C");
        check(resC.erleDb > 7.5, "Expected mix ERLE > 7.5 dB for Case C, got " + resC.erleDb);
        Matcher.Hit hitC = matcher.locate(resC.residual);
        check(hitC != null && Math.abs(hitC.start - extStart) <= 2,
            "Case C should locate new sought offset " + extStart + ", got " + (hitC == null ? null : hitC.start));
    }

    private static void testPassiveEchoProbe() {
        int rate = Matcher.RATE;
        float[] track = musicalTrack(61, 26, rate);
        Matcher matcher = new Matcher(track);
        int offset = 12 * rate;
        int len = 3 * rate;
        int echoDelay = (67 * rate) / 1000;
        int rBefore = (320 * rate) / 1000;
        int rAfter = (120 * rate) / 1000;

        // Loud 1.8x speaker echo at -67 ms.
        float[] loudQuery = new float[len];
        // Quieter 0.55x speaker echo at -67 ms.
        float[] quietQuery = new float[len];
        float[] cleanQuery = Arrays.copyOfRange(track, offset, offset + len);
        for (int i = 0; i < len; i++) {
            loudQuery[i] = track[offset + i] + 1.8f * track[offset + i - echoDelay];
            quietQuery[i] = track[offset + i] + 0.55f * track[offset + i - echoDelay];
        }

        Matcher.Profile pLoud = matcher.correlationProfile(loudQuery, offset, rBefore, rAfter);
        SpeakerSync.PassiveEchoProbe.EchoPeak peakLoud = SpeakerSync.PassiveEchoProbe.detectEchoPeak(
            pLoud.scores, pLoud.start, offset, rate);
        check(peakLoud != null && Math.abs(peakLoud.lagMs - 67) <= 3,
            "Expected ~67 ms loud echo peak, got " + (peakLoud == null ? null : peakLoud.lagMs));

        Matcher.Profile pQuiet = matcher.correlationProfile(quietQuery, offset, rBefore, rAfter);
        SpeakerSync.PassiveEchoProbe.EchoPeak peakQuiet = SpeakerSync.PassiveEchoProbe.detectEchoPeak(
            pQuiet.scores, pQuiet.start, offset, rate);
        check(peakQuiet != null && Math.abs(peakQuiet.lagMs - 67) <= 3,
            "Expected ~67 ms quiet echo peak, got " + (peakQuiet == null ? null : peakQuiet.lagMs));

        Matcher.Profile pClean = matcher.correlationProfile(cleanQuery, offset, rBefore, rAfter);
        check(SpeakerSync.PassiveEchoProbe.detectEchoPeak(
            pClean.scores, pClean.start, offset, rate) == null,
            "Clean single-peak signal must not report a passive echo peak");

        // Verify elimination once offset moved echo to 0 ms.
        float[] verifiedQuery = new float[len];
        for (int i = 0; i < len; i++) {
            verifiedQuery[i] = track[offset + i] + 0.9f * track[offset + i];
        }
        Matcher.Profile pVerified = matcher.correlationProfile(verifiedQuery, offset, rBefore, rAfter);
        check(SpeakerSync.PassiveEchoProbe.verifyOffsetEliminatedEcho(
            pVerified.scores, pVerified.start, offset, 67, rate),
            "Verification should succeed when echo moved to 0 ms");

        // Reject if shifting playback did not move the -67 ms peak.
        check(!SpeakerSync.PassiveEchoProbe.verifyOffsetEliminatedEcho(
            pLoud.scores, pLoud.start, offset, 67, rate),
            "Verification must reject when -67 ms peak remained");
    }

    private static void testEchoShiftGuard() {
        check(SpeakerSync.isLikelySpeakerEchoShift(0, 0, true), "Zero shift should hold when calibrated");
        check(SpeakerSync.isLikelySpeakerEchoShift(12, 0, true), "Small jitter should hold when calibrated");
        check(SpeakerSync.isLikelySpeakerEchoShift(-60, 0, true), "Reverb echo shift should be caught when calibrated");
        check(SpeakerSync.isLikelySpeakerEchoShift(75, 75, true), "Manual advance feedback should be caught");
        check(!SpeakerSync.isLikelySpeakerEchoShift(45, 0, true), "Positive external shift beyond 25ms should pass");
        check(!SpeakerSync.isLikelySpeakerEchoShift(5000, 0, true), "Forward seek must not be blocked");
        check(!SpeakerSync.isLikelySpeakerEchoShift(-5000, 0, true), "Backward seek must not be blocked");

        check(SpeakerSync.isLikelySpeakerEchoShift(-67, 0, false), "Uncalibrated speaker echo must be caught");
        check(SpeakerSync.isLikelySpeakerEchoShift(-220, 0, false), "Large uncalibrated speaker lag must be caught");
        check(SpeakerSync.isLikelySpeakerEchoShift(75, 75, false), "Manual advance echo must be caught when uncalibrated");
        check(!SpeakerSync.isLikelySpeakerEchoShift(1500, 0, false), "Genuine forward seek must pass uncalibrated");
        check(!SpeakerSync.isLikelySpeakerEchoShift(-1500, 0, false), "Genuine backward seek must pass uncalibrated");
    }

    private static void testEchoHoldGuardAndHqAlignment() {
        // Strong speaker raw lock or residual keeps calibrated speaker playback steady instead of stuttering.
        check(!SpeakerSync.shouldHoldSpeakerResidual(false, 10.0, 0.05, 0.60, 0),
            "Should not hold when AEC is inactive");
        check(!SpeakerSync.shouldHoldSpeakerResidual(true, 5.0, 0.10, 0.18, 2),
            "Weak residual and weak raw peak must not hold");
        check(SpeakerSync.shouldHoldSpeakerResidual(true, 10.0, 0.05, 0.60, 0),
            "Strong calibrated speaker raw lock must hold smoothly");
        check(SpeakerSync.shouldHoldSpeakerResidual(true, 6.0, 0.24, 0.50, 1),
            "Genuine external residual peak should hold during brief jitter");

        // Fast vs HQ stream priming alignment should detect exact sample shift within ±2 samples (<0.4 ms).
        int rate = Matcher.RATE;
        float[] fast = musicalTrack(77, 16, rate);
        int shiftSamples = 210; // +35 ms HQ encoder priming offset
        float[] hqShifted = new float[fast.length];
        System.arraycopy(fast, 0, hqShifted, shiftSamples, fast.length - shiftSamples);
        int detected = SpeakerSync.findAlignmentOffsetSamples(fast, hqShifted);
        check(Math.abs(detected - shiftSamples) <= 2,
            "Expected HQ alignment offset ~" + shiftSamples + " samples, got " + detected);
        check(SpeakerSync.findAlignmentOffsetSamples(fast, fast) == 0,
            "Identical aligned streams should report 0 sample offset");
    }

    private static void testEchoCanceller16k() {
        int rate16k = SpeakerSync.EchoBuffer.RATE_16K;
        float[] spk = musicalTrack(101, 7, rate16k);
        float[] ext = musicalTrack(202, 7, rate16k);
        SpeakerSync.EchoBuffer echoBuf = new SpeakerSync.EchoBuffer();
        long startNs = 5_000_000_000L;
        for (float s : spk) {
            echoBuf.write16k(s);
        }
        long endPresNs = startNs + (long) spk.length * 1_000_000_000L / rate16k;
        echoBuf.markBlock16k(endPresNs);

        int micLen = 4 * rate16k;
        long lagNs = 35_000_000L;
        long micEndNs = endPresNs + lagNs - 40_000_000L;
        int lagSamples = (int) Math.round(lagNs * rate16k / 1_000_000_000.0);
        int micEndSpkSample = spk.length - (int) Math.round(40_000_000.0 * rate16k / 1_000_000_000.0);
        int micStartSpkSample = micEndSpkSample - micLen;

        short[] mic16 = new short[micLen];
        double rawErrEnergy = 0.0;
        for (int i = 0; i < micLen; i++) {
            float echo = 0.85f * spk[micStartSpkSample + i - 16];
            float target = 0.25f * ext[i];
            float mix = echo + target;
            mic16[i] = (short) Math.max(-32768, Math.min(32767, Math.round(mix * 32768f)));
            double rawDiff = (mic16[i] / 32768.0) - target;
            rawErrEnergy += rawDiff * rawDiff;
        }
        float[] aligned = echoBuf.extractAligned16k(
            micEndNs, micLen, lagNs - (lagSamples > 0 ? 0L : 0L),
            SpeakerSync.EchoCanceller.PRE_SAMPLES_16K, SpeakerSync.EchoCanceller.POST_SAMPLES_16K);
        check(aligned != null, "16 kHz echo slice should extract cleanly");
        short[] cleaned = SpeakerSync.EchoCanceller.cancel16k(mic16, aligned);
        double cleanErrEnergy = 0.0;
        for (int i = 0; i < micLen; i++) {
            double cleanDiff = (cleaned[i] / 32768.0) - 0.25 * ext[i];
            cleanErrEnergy += cleanDiff * cleanDiff;
        }
        check(cleanErrEnergy < rawErrEnergy * 0.25,
            "16 kHz echo cancellation should substantially suppress loud self-echo");
    }

    private static float[] musicalTrack(long seed, int seconds, int rate) {
        Random rng = new Random(seed);
        float[] track = new float[seconds * rate];
        int pulses = seconds * 16;
        for (int p = 0; p < pulses; p++) {
            int start = rng.nextInt(track.length - rate / 2);
            int length = (int) ((0.08 + rng.nextDouble() * 0.28) * rate);
            double freq = 260.0 + rng.nextDouble() * 1400.0;
            double amp = 0.05 + rng.nextDouble() * 0.15;
            for (int i = 0; i < length; i++) {
                double env = 0.5 * (1.0 - Math.cos(2.0 * Math.PI * i / length));
                track[start + i] += (float) (amp * env * Math.sin(2.0 * Math.PI * freq * i / rate));
            }
        }
        return track;
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
