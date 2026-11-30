package org.songsync.mobile;

import java.io.IOException;
import java.util.Arrays;
import java.util.Random;

public final class MatcherTest {
    public static void main(String[] args) throws IOException {
        int rate = Matcher.RATE;
        Random random = new Random(4312);
        float[] track = new float[25 * rate];
        for (int i = 0; i < track.length; i++) track[i] = random.nextFloat() - 0.5f;

        Matcher matcher = new Matcher(track);
        int offset = 7 * rate + 83;
        float[] query = Arrays.copyOfRange(track, offset, offset + 6 * rate);
        for (int i = 0; i < query.length; i++) {
            query[i] = -0.2f * query[i] + 0.07f * (random.nextFloat() - 0.5f);
        }
        check(matcher.locate(query), offset);
        check(matcher.track(Arrays.copyOf(query, 3 * rate), offset - 149, Matcher.TRACK_RADIUS * 2), offset);
        check(matcher.trackHintedSections(query, offset + 2 * rate, 0, "hint"), offset);

        float[] unrelated = new float[6 * rate];
        for (int i = 0; i < unrelated.length; i++) unrelated[i] = random.nextFloat() - 0.5f;
        if (matcher.locate(unrelated) != null || matcher.locate(new float[6 * rate]) != null) {
            throw new AssertionError("Noise or silence was accepted.");
        }
        if (matcher.trackHintedSections(unrelated, offset, 0, "hint") != null) {
            throw new AssertionError("Unrelated audio aligned to a recognition hint.");
        }
        System.arraycopy(track, offset, track, 18 * rate, 6 * rate);
        if (matcher.locate(query) != null) throw new AssertionError("Ambiguous position was accepted.");

        testStrongNoiseMusicalTrack();
        testRepeatedSectionDisambiguation();
        testEditedExcerptFallback();
        testDownsamplerRejectsRumbleAndHiss();
        testFastRecoveryAndDynamicRange();
        testLowVolumeRepeatingGrooveRecovery();
        testPhonkRepetitiveLoopRecovery();
        testSignalQualityAndQuietLowVolumeV14();
        testVersionVerificationAndRepeatedChorusV15();
        testConcertTempoToleranceFallback();
        testLongTrackSegmentedCoarseFft();
        testLowVolumeRumbleAndDisambiguation();
        System.out.println("Android matching passed for noisy excerpts, drift, repeats, edited clips, filtering, low-volume SNR, v15 versions, and ambiguous audio.");
    }

    private static void testLowVolumeRumbleAndDisambiguation() {
        int rate = Matcher.RATE;
        float[] track = musicalTrack(521, 40, rate);
        Matcher matcher = new Matcher(track);

        // 8s clip at 18s scaled to -52 dBFS (0.0025) + 4x louder 65 Hz / 110 Hz room rumble + noise.
        int offset = 18 * rate;
        float[] rumbleQuery = new float[8 * rate];
        Random rng = new Random(8801);
        for (int i = 0; i < rumbleQuery.length; i++) {
            double t = (double) i / rate;
            double rumble = 0.008 * Math.sin(2.0 * Math.PI * 65.0 * t)
                + 0.006 * Math.sin(2.0 * Math.PI * 110.0 * t);
            double noise = 0.0012 * (rng.nextFloat() - 0.5f);
            rumbleQuery[i] = (float) (0.0025 * track[offset + i] + rumble + noise);
        }

        Matcher.Hit rangeHit = matcher.trackRange(rumbleQuery, 12 * rate, 24 * rate, "hint_lowvol", 0.14, 1.22);
        checkNear(rangeHit, offset, 4);

        // Continuous tracking slice (last 3s of the low-volume rumble clip) at 23s.
        float[] trackSlice = Arrays.copyOfRange(rumbleQuery, 5 * rate, 8 * rate);
        Matcher.Hit trackHit = matcher.track(trackSlice, 23 * rate, Matcher.TRACK_RADIUS);
        checkNear(trackHit, 23 * rate, 4);

        Matcher.Hit wideHit = matcher.trackWide(rumbleQuery, offset + rate, 2 * rate);
        checkNear(wideHit, offset, 4);

        // Low-volume disambiguation must confirm an fft_lowvol candidate across 2s progression.
        float[] nextQuery = new float[8 * rate];
        int nextOffset = offset + 2 * rate;
        for (int i = 0; i < nextQuery.length; i++) {
            double t = (double) i / rate;
            double rumble = 0.008 * Math.sin(2.0 * Math.PI * 65.0 * t)
                + 0.006 * Math.sin(2.0 * Math.PI * 110.0 * t);
            nextQuery[i] = (float) (0.0025 * track[nextOffset + i] + rumble + 0.0010 * (rng.nextFloat() - 0.5f));
        }
        Matcher.Hit[] lowVolCands = new Matcher.Hit[]{new Matcher.Hit(offset, 0.18, "fft_lowvol")};
        Matcher.Hit disambig = matcher.disambiguateCandidates(nextQuery, lowVolCands, 2 * rate, (250 * rate) / 1000);
        checkNear(disambig, nextOffset, 4);

        // Unrelated track with identical rumble must still be rejected.
        float[] unrelated = musicalTrack(997, 10, rate);
        float[] wrongQuery = new float[8 * rate];
        for (int i = 0; i < wrongQuery.length; i++) {
            double t = (double) i / rate;
            double rumble = 0.008 * Math.sin(2.0 * Math.PI * 65.0 * t)
                + 0.006 * Math.sin(2.0 * Math.PI * 110.0 * t);
            wrongQuery[i] = (float) (0.0025 * unrelated[i] + rumble);
        }
        if (matcher.trackRange(wrongQuery, 12 * rate, 24 * rate, "hint_lowvol", 0.14, 1.22) != null) {
            throw new AssertionError("Unrelated rumble track matched hint_lowvol.");
        }
        if (matcher.trackWide(wrongQuery, offset, 2 * rate) != null) {
            throw new AssertionError("Unrelated rumble track matched trackWide.");
        }
        float[] wrongSlice = Arrays.copyOfRange(wrongQuery, 5 * rate, 8 * rate);
        if (matcher.track(wrongSlice, 23 * rate, Matcher.TRACK_RADIUS) != null) {
            throw new AssertionError("Unrelated rumble track matched track.");
        }
    }

    private static void testConcertTempoToleranceFallback() {
        int rate = Matcher.RATE;
        float[] studio = musicalTrack(99, 28, rate);
        Matcher matcher = new Matcher(studio);
        // Simulate a 4s live concert excerpt played ~3% faster at +12s in the track.
        int startSample = 12 * rate;
        int liveLen = 4 * rate;
        float[] fastConcert = new float[liveLen];
        for (int i = 0; i < liveLen; i++) {
            double srcPos = startSample + i * 1.03;
            int idx = Math.min(studio.length - 2, (int) Math.floor(srcPos));
            double frac = srcPos - idx;
            fastConcert[i] = (float) (studio[idx] + (studio[idx + 1] - studio[idx]) * frac);
        }
        Matcher.Hit hit = matcher.locateWithConcertTempoTolerance(fastConcert, startSample);
        if (hit == null || Math.abs(hit.start - startSample) > rate / 2) {
            throw new AssertionError("Concert tempo fallback failed on +3% live clip, got "
                + (hit == null ? null : hit.start));
        }

        // Also simulate a subtle +1.5% analog tape/remaster drift inside a local Chroma window.
        float[] tapeDrift = new float[liveLen];
        for (int i = 0; i < liveLen; i++) {
            double srcPos = startSample + i * 1.015;
            int idx = Math.min(studio.length - 2, (int) Math.floor(srcPos));
            double frac = srcPos - idx;
            tapeDrift[i] = (float) (studio[idx] + (studio[idx + 1] - studio[idx]) * frac);
        }
        Matcher.Hit localDriftHit = matcher.trackTempoWarpedRange(
            tapeDrift, startSample - 3 * rate, startSample + 3 * rate, "chroma_tempo", 0.21);
        if (localDriftHit == null || Math.abs(localDriftHit.start - startSample) > rate / 2) {
            throw new AssertionError("Local tempo-warped fallback failed on +1.5% analog drift, got "
                + (localDriftHit == null ? null : localDriftHit.start));
        }
    }

    private static void testVersionVerificationAndRepeatedChorusV15() {
        int rate = Matcher.RATE;
        float[] studio = musicalTrack(107, 30, rate);
        float[] chorus = Arrays.copyOfRange(studio, 5 * rate, 10 * rate);
        // Make chorus repeat identically at 5s and 17s, while 10s..15s vs 22s..27s differ.
        System.arraycopy(chorus, 0, studio, 17 * rate, chorus.length);
        Matcher studioMatcher = new Matcher(studio);

        // 1. Repeated chorus at 5s and 17s: locateCandidates finds both instead of failing null,
        // and temporal continuity into 22s uniquely selects the 17s occurrence.
        float[] clipInChorus = Arrays.copyOfRange(studio, 17 * rate, 22 * rate);
        Matcher.Hit[] cands = studioMatcher.locateCandidates(clipInChorus, 6);
        if (cands.length < 2) {
            throw new AssertionError("Expected >= 2 repeated chorus candidates, got " + cands.length);
        }
        float[] shiftedQuery = Arrays.copyOfRange(studio, 19 * rate, 25 * rate);
        Matcher.Hit resolved = studioMatcher.disambiguateCandidates(
            shiftedQuery, cands, 2 * rate, (250 * rate) / 1000);
        checkNear(resolved, 19 * rate, 2);

        // 2. Extended intro version (+14s prepended silence/bumper) still verifies via multi-section & trackRange.
        float[] extended = new float[44 * rate];
        float[] intro = musicalTrack(211, 14, rate);
        System.arraycopy(intro, 0, extended, 0, 14 * rate);
        System.arraycopy(studio, 0, extended, 14 * rate, studio.length);
        Matcher extMatcher = new Matcher(extended);
        float[] micClip = Arrays.copyOfRange(studio, 6 * rate, 12 * rate);
        Matcher.VersionVerdict extVerdict = extMatcher.verifyCandidateAudio(micClip, 6.0, "extended_intro");
        if (!extVerdict.compatible) {
            throw new AssertionError("Extended intro version should verify compatibly: " + extVerdict.reason);
        }
        if (Math.abs(extVerdict.offsetSample - 20 * rate) > 4) {
            throw new AssertionError("Expected shifted offset at 20s, got " + extVerdict.offsetSample);
        }

        // 3. Movie-cut version (4s dialogue inserted inside micClip) must fail MISMATCH_SECTION.
        float[] cleanSong = musicalTrack(444, 30, rate);
        float[] micClean = Arrays.copyOfRange(cleanSong, 6 * rate, 12 * rate);
        float[] cutTrack = new float[40 * rate];
        System.arraycopy(cleanSong, 0, cutTrack, 0, 9 * rate);
        System.arraycopy(musicalTrack(333, 4, rate), 0, cutTrack, 9 * rate, 4 * rate);
        System.arraycopy(cleanSong, 9 * rate, cutTrack, 13 * rate, 18 * rate);
        Matcher cutMatcher = new Matcher(cutTrack);
        Matcher.VersionVerdict cutVerdict = cutMatcher.verifyCandidateAudio(micClean, Double.NaN, "movie_version");
        if (cutVerdict.compatible || !"MISMATCH_SECTION".equals(cutVerdict.status)) {
            throw new AssertionError("Cut/inserted section must be rejected as MISMATCH_SECTION, got "
                + cutVerdict.status + " reason=" + cutVerdict.reason
                + " off=" + cutVerdict.offsetSample + " score=" + cutVerdict.score
                + " consMs=" + cutVerdict.consistencyMs);
        }

        // 4. Slowed version (0.88x stretched playback) must be detected & rejected as MISMATCH_TEMPO.
        int slowLen = (int) Math.round(studio.length / 0.88);
        float[] slowed = new float[slowLen];
        for (int i = 0; i < slowLen; i++) {
            double p = i * 0.88;
            int idx = (int) Math.floor(p);
            double f = p - idx;
            slowed[i] = (float) (studio[Math.min(idx, studio.length - 1)] * (1.0 - f)
                + studio[Math.min(idx + 1, studio.length - 1)] * f);
        }
        Matcher slowMatcher = new Matcher(slowed);
        Matcher.VersionVerdict slowVerdict = slowMatcher.verifyCandidateAudio(micClip, Double.NaN, "unknown");
        if (slowVerdict.compatible || !"MISMATCH_TEMPO".equals(slowVerdict.status)) {
            throw new AssertionError("Slowed recording must reject as MISMATCH_TEMPO, got " + slowVerdict.status);
        }

        // 5. trackRange locates Shazam hint shifted by +14s bumper without full fail.
        Matcher.Hit rangeHit = extMatcher.trackRange(micClip, 0, 26 * rate, "hint_range");
        checkNear(rangeHit, 20 * rate, 2);

        // 6. Noisy/low-SNR mic clip must NOT falsely trigger MISMATCH_SECTION.
        float[] noisyMic = Arrays.copyOfRange(studio, 6 * rate, 12 * rate);
        Random noiseRng = new Random(99);
        for (int i = 0; i < noisyMic.length; i++) {
            float n = (float) (noiseRng.nextGaussian() * 0.14);
            // Slightly attenuate second half to mimic mic/room level dip without triggering false section cut.
            noisyMic[i] = (i > noisyMic.length / 2 ? 0.55f : 0.8f) * noisyMic[i] + n;
        }
        Matcher.VersionVerdict noisyVerdict = extMatcher.verifyCandidateAudio(noisyMic, Double.NaN, "studio");
        if (!noisyVerdict.compatible && "MISMATCH_SECTION".equals(noisyVerdict.status)) {
            throw new AssertionError("Noisy continuous mic must not false-reject as MISMATCH_SECTION");
        }
    }

    private static void testSignalQualityAndQuietLowVolumeV14() {
        int rate = Matcher.RATE;
        float[] track = musicalTrack(99, 28, rate);
        Matcher matcher = new Matcher(track);

        // Clean quiet music (0.01x amplitude, ~-46 dBFS) must remain usable and locatable cleanly.
        int offset = 9 * rate + 123;
        float[] quietQuery = Arrays.copyOfRange(track, offset, offset + 6 * rate);
        for (int i = 0; i < quietQuery.length; i++) quietQuery[i] *= 0.01f;
        Matcher.SignalQuality qQuiet = Matcher.evaluateSignal(quietQuery, rate);
        if (qQuiet.isSilence || !qQuiet.usable) {
            throw new AssertionError("Clean low-volume music must remain usable, got dbfs="
                + qQuiet.dbfs + " snr=" + qQuiet.snrDb);
        }
        checkNear(matcher.locate(quietQuery), offset, 2);

        // Very low volume (~-59 dBFS) with realistic ambient room noise (corr ~0.18-0.23) must lock and track.
        float[] veryLowVol = Arrays.copyOfRange(track, offset, offset + 8 * rate);
        Random lvRng = new Random(909);
        for (int i = 0; i < veryLowVol.length; i++) {
            veryLowVol[i] = 0.0012f * veryLowVol[i] + (float) (lvRng.nextGaussian() * 0.00055);
        }
        checkNear(matcher.locate(veryLowVol), offset, 3);
        checkNear(matcher.track(veryLowVol, offset + 60, Matcher.TRACK_RADIUS), offset, 3);

        // Flat broadband white noise must be marked unusable.
        Random rng = new Random(701);
        float[] white = new float[6 * rate];
        for (int i = 0; i < white.length; i++) white[i] = 0.02f * (rng.nextFloat() * 2f - 1f);
        Matcher.SignalQuality qNoise = Matcher.evaluateSignal(white, rate);
        if (qNoise.usable) {
            throw new AssertionError("Flat broadband noise must not pass signal usability check (snr="
                + qNoise.snrDb + ", crest=" + qNoise.crestFactor + ")");
        }

        // Complete silence must flag isSilence = true and usable = false.
        Matcher.SignalQuality qSilence = Matcher.evaluateSignal(new float[2 * rate], rate);
        if (!qSilence.isSilence || qSilence.usable) {
            throw new AssertionError("Digital silence must flag isSilence=true, usable=false");
        }
    }

    private static void testPhonkRepetitiveLoopRecovery() {
        int rate = Matcher.RATE;
        // Build a Phonk-style track with an identical 4.5-second cowbell/bass bar repeated 3 times.
        float[] loop = musicalTrack(105, 5, rate);
        float[] track = new float[28 * rate];
        System.arraycopy(loop, 0, track, 2 * rate, 4 * rate);
        System.arraycopy(loop, 0, track, 11 * rate, 4 * rate);
        System.arraycopy(loop, 0, track, 20 * rate, 4 * rate);
        Matcher matcher = new Matcher(track);

        float[] query = Arrays.copyOfRange(track, 11 * rate, 15 * rate);
        // Strict locate still rejects identical multi-bar ambiguity.
        if (matcher.locate(query) != null) {
            throw new AssertionError("Strict locate must reject identical multi-bar loop ambiguity");
        }
        // Shazam hint disambiguates cleanly to the middle repetition at 11s within ±8s.
        Matcher.Hit nearSecond = matcher.trackNear(query, 13 * rate, 8 * rate);
        checkNear(nearSecond, 11 * rate, 4);
        // Best-effort loop lock recovers even without a hint so playback still starts.
        Matcher.Hit bestEffort = matcher.locateBestEffort(query);
        if (bestEffort == null || bestEffort.score < 0.34) {
            throw new AssertionError("locateBestEffort failed to lock repetitive Phonk bar");
        }
        // With a rough hint, locateBestEffort prefers the matching repetition (~20s) over identical earlier bars.
        Matcher.Hit hintedBar = matcher.locateBestEffort(query, 21 * rate);
        checkNear(hintedBar, 20 * rate, 4);
    }

    private static void testFastRecoveryAndDynamicRange() {
        int rate = Matcher.RATE;
        float[] track = musicalTrack(89, 28, rate);
        // Make first 10 seconds loud chorus (8x) and 12s..24s a quiet verse (-34 dB vs peak).
        for (int i = 0; i < 10 * rate; i++) track[i] *= 8.0f;
        for (int i = 12 * rate; i < 24 * rate; i++) track[i] *= 0.02f;
        Matcher matcher = new Matcher(track);

        // Early 4.5-second landmark lock inside the quiet verse must succeed fast.
        int quietOffset = 14 * rate + 210;
        float[] earlyQuery = Arrays.copyOfRange(track, quietOffset, quietOffset + (9 * rate) / 2);
        checkNear(matcher.locateLandmarksOnly(earlyQuery), quietOffset, 4);

        // trackWide must recover when expected position is 750 ms off and a +67 ms echo is present.
        int offset = 15 * rate;
        int len = 8 * rate;
        int echoDelay = (67 * rate) / 1000;
        float[] echoQuery = new float[len];
        for (int i = 0; i < len; i++) {
            echoQuery[i] = track[offset + i] + 0.55f * track[offset + i - echoDelay];
        }
        checkNear(matcher.trackWide(echoQuery, offset - (3 * rate) / 4, rate), offset, 4);

        // correlationProfile must return both the main 0 ms peak and the -67 ms echo peak.
        Matcher.Profile profile = matcher.correlationProfile(echoQuery, offset, rate / 4, rate / 8);
        if (profile == null || profile.scores.length < rate / 4) {
            throw new AssertionError("correlationProfile returned unexpected length");
        }
        int zeroIdx = offset - profile.start;
        int echoIdx = offset - echoDelay - profile.start;
        if (profile.scores[zeroIdx] < 0.7 || profile.scores[echoIdx] < 0.35) {
            throw new AssertionError("correlationProfile missed main or echo peak: "
                + profile.scores[zeroIdx] + " / " + profile.scores[echoIdx]);
        }
    }

    private static void testLowVolumeRepeatingGrooveRecovery() {
        int rate = Matcher.RATE;
        // Build a track with a semi-repeating 6-second groove (0.5x repeat inside a 52s hint window)
        // plus unique background texture, captured at very low mic level (-62 dBFS, ~0.18-0.21 corr).
        float[] groove = musicalTrack(117, 8, rate);
        float[] track = new float[64 * rate];
        float[] unique = musicalTrack(223, 64, rate);
        for (int i = 0; i < track.length; i++) track[i] = 0.7f * unique[i];
        System.arraycopy(groove, 0, track, 14 * rate, 6 * rate);
        for (int i = 0; i < 6 * rate; i++) track[20 * rate + i] += 0.65f * groove[i];
        Matcher matcher = new Matcher(track);

        int offset = 14 * rate;
        float[] clean = Arrays.copyOfRange(track, offset, offset + 8 * rate);
        double cleanRms = Math.sqrt(variance(clean));
        double targetSig = Math.pow(10.0, -62.0 / 20.0);
        double gain = targetSig / Math.max(cleanRms, 1e-9);
        double noiseScale = gain * cleanRms * Math.pow(10.0, 12.0 / 20.0);
        Random rng = new Random(809);
        float[] quietQuery = new float[8 * rate];
        for (int i = 0; i < quietQuery.length; i++) {
            quietQuery[i] = (float) (clean[i] * gain + rng.nextGaussian() * noiseScale);
        }
        checkNear(matcher.trackNear(quietQuery, offset + 4 * rate, 28 * rate, 0.17), offset, 4);
        checkNear(matcher.locateBestEffort(quietQuery, offset + 4 * rate), offset, 4);
        checkNear(matcher.locateBestEffort(quietQuery, -1), offset, 4);

        // An unrelated song at the same low volume must still be rejected.
        float[] unrelatedSong = musicalTrack(991, 10, rate);
        float[] wrongQuery = Arrays.copyOfRange(unrelatedSong, 0, 8 * rate);
        if (matcher.locateBestEffort(wrongQuery, offset) != null) {
            throw new AssertionError("Unrelated track matched low-volume best-effort fallback.");
        }
    }

    private static void testStrongNoiseMusicalTrack() {
        int rate = Matcher.RATE;
        float[] track = musicalTrack(77, 28, rate);
        Matcher matcher = new Matcher(track);
        int offset = 9 * rate + 57;
        float[] clean = Arrays.copyOfRange(track, offset, offset + 6 * rate);
        // Add heavy noise with SNR < -10 dB (-11 dB -> noise RMS ~3.55x signal RMS).
        double sigVar = variance(clean);
        Random rng = new Random(901);
        float[] noise = new float[clean.length];
        for (int i = 0; i < noise.length; i++) noise[i] = (float) rng.nextGaussian();
        double noiseScale = Math.sqrt(sigVar * Math.pow(10.0, 11.0 / 10.0) / variance(noise));
        float[] noisy = new float[clean.length];
        for (int i = 0; i < clean.length; i++) {
            noisy[i] = (float) (clean[i] + noise[i] * noiseScale);
        }
        checkNear(matcher.locate(noisy), offset, 4);
    }

    private static void testRepeatedSectionDisambiguation() {
        int rate = Matcher.RATE;
        float[] track = musicalTrack(19, 30, rate);
        // Copy 6-second chorus from 3s..9s to 18s..24s.
        System.arraycopy(track, 3 * rate, track, 18 * rate, 6 * rate);
        Matcher matcher = new Matcher(track);

        // 8-second query starting at 3s extends 2s past the repeated chorus.
        float[] query8s = Arrays.copyOfRange(track, 3 * rate, 11 * rate);
        checkNear(matcher.locate(query8s), 3 * rate, 2);

        // 6-second query starting at 4.5s extends 1.5s past the repeated chorus.
        int offset6s = (int) (4.5 * rate);
        float[] query6s = Arrays.copyOfRange(track, offset6s, offset6s + 6 * rate);
        checkNear(matcher.locate(query6s), offset6s, 2);
    }

    private static void testEditedExcerptFallback() {
        int rate = Matcher.RATE;
        float[] track = musicalTrack(31, 28, rate);
        float[] other = musicalTrack(53, 10, rate);
        Matcher matcher = new Matcher(track);

        int offset = 8 * rate + 41;
        float[] query = Arrays.copyOfRange(track, offset, offset + 6 * rate);
        // Replace the first half with louder unrelated audio so full-clip matching fails and
        // sub-excerpt alignment (Tier 3) must recover the offset from the second half.
        for (int i = 0; i < 3 * rate; i++) {
            query[i] = 3.5f * other[i];
        }
        checkNear(matcher.locate(query), offset, 4);
    }

    private static void testDownsamplerRejectsRumbleAndHiss() throws IOException {
        int inputRate = 48000;
        float[] trackIn = musicalTrack(41, 25, inputRate);
        float[] ref = downsampleAll(trackIn, inputRate);
        Matcher matcher = new Matcher(ref);

        int offsetIn = 8 * inputRate;
        int lenIn = 8 * inputRate;
        float[] corruptedIn = Arrays.copyOfRange(trackIn, offsetIn, offsetIn + lenIn);
        double sigRms = Math.sqrt(variance(corruptedIn));
        for (int i = 0; i < lenIn; i++) {
            double t = (double) i / inputRate;
            double rumble = Math.sin(2 * Math.PI * 65.0 * t) + Math.sin(2 * Math.PI * 105.0 * t);
            double hiss = Math.sin(2 * Math.PI * 3400.0 * t) + Math.sin(2 * Math.PI * 4200.0 * t)
                + Math.sin(2 * Math.PI * 5600.0 * t);
            corruptedIn[i] += (float) (sigRms * 3.0 * (rumble + hiss));
        }

        float[] query = downsampleAll(corruptedIn, inputRate);
        checkNear(matcher.locate(query), 8 * Matcher.RATE, 2);
    }

    private static void testLongTrackSegmentedCoarseFft() {
        int rate = Matcher.RATE;
        Random rng = new Random(777);
        // 120s track (720,000 full / 360,000 coarse) spans ~9 overlap-save 65,536-sample blocks.
        float[] track = new float[120 * rate];
        for (int i = 0; i < track.length; i++) track[i] = rng.nextFloat() - 0.5f;
        Matcher matcher = new Matcher(track);

        // Odd sample offset in a late block exercises multi-block boundaries and Tier 2/Tier 4 coarse FFT.
        int offset = 95 * rate + 123;
        float[] noisyQuery = Arrays.copyOfRange(track, offset, offset + 8 * rate);
        for (int i = 0; i < noisyQuery.length; i++) {
            noisyQuery[i] = 0.05f * noisyQuery[i] + 0.025f * (rng.nextFloat() - 0.5f);
        }
        checkNear(matcher.locate(noisyQuery), offset, 1);

        // Ultra-low-SNR query forces Tier 4 (fft_lowvol) reuse of the already-computed coarse scores.
        float[] lowSnrQuery = Arrays.copyOfRange(track, 60 * rate + 17, 68 * rate + 17);
        for (int i = 0; i < lowSnrQuery.length; i++) {
            lowSnrQuery[i] = 0.03f * lowSnrQuery[i] + 0.08f * (rng.nextFloat() - 0.5f);
        }
        checkNear(matcher.locate(lowSnrQuery), 60 * rate + 17, 2);

        // Low-volume sync with room rumble: ~-65 dBFS music + <120 Hz rumble should lock via fft_lowvol_hp.
        float[] quietMusic = new float[8 * rate];
        for (int i = 0; i < quietMusic.length; i++) {
            double t = (double) i / rate;
            double rumble = 0.008 * Math.sin(2.0 * Math.PI * 55.0 * t)
                + 0.005 * Math.sin(2.0 * Math.PI * 88.0 * t);
            quietMusic[i] = (float) (0.0008 * track[36 * rate + i] + rumble);
        }
        checkNear(matcher.locate(quietMusic), 36 * rate, 60);
    }

    private static float[] downsampleAll(float[] input, int inputRate) throws IOException {
        float[] out = new float[(int) ((long) input.length * Matcher.RATE / inputRate + 16)];
        int[] count = {0};
        AudioInput.Downsampler downsampler = new AudioInput.Downsampler(inputRate);
        AudioInput.Sink sink = sample -> out[count[0]++] = sample;
        for (float s : input) downsampler.feed(s, sink);
        return Arrays.copyOf(out, count[0]);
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

    private static double variance(float[] samples) {
        double mean = 0;
        for (float s : samples) mean += s;
        mean /= samples.length;
        double var = 0;
        for (float s : samples) {
            double d = s - mean;
            var += d * d;
        }
        return var / samples.length;
    }

    private static void check(Matcher.Hit hit, int offset) {
        if (hit == null || hit.start != offset) {
            throw new AssertionError("Expected " + offset + ", got " + (hit == null ? null : hit.start));
        }
    }

    private static void checkNear(Matcher.Hit hit, int offset, int tolerance) {
        if (hit == null || Math.abs(hit.start - offset) > tolerance) {
            throw new AssertionError("Expected " + offset + " (+/- " + tolerance + "), got "
                + (hit == null ? null : hit.start));
        }
    }
}
