package org.songsync.mobile;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/** Unit tests for LRC parsing, metadata cleanup, candidate ranking, and sync checks. */
public final class LyricsServiceTest {
    public static void main(String[] args) {
        testParseLrcHandlesMultiTimestampsOffsetAndInstrumentalGaps();
        testActiveIndexBinarySearchTracksPlaybackPosition();
        testTitleArtistAndFilenameCleanupForOlderTracks();
        testPickBestCandidatePrefersSyncedAndMatchingDuration();
        testRejectsMismatchedLanguageAndScriptLyricsForTamilTracks();
        testDurationVerificationAndStatusLabels();
        testWordHighlightingAndForeignSubtitleDetection();
        testAlbumBonusAndScriptMismatchReporting();
        System.out.println("LyricsServiceTest: ok");
    }

    private static void testParseLrcHandlesMultiTimestampsOffsetAndInstrumentalGaps() {
        String lrc = ""
                + "[ar:Fleetwood Mac]\n"
                + "[ti:Dreams]\n"
                + "[offset:500]\n"
                + "[00:02.00][00:12.00]<00:02.00>Now here you go again\n"
                + "[00:15.00]\n"
                + "[00:22.00]Players only love you\n";
        List<LyricsService.Line> lines = LyricsService.parseLrc(lrc);
        // offset=500 shifts timestamps -500 ms: 1500, 11500, empty 14500->21500 (>=4s => ♪), 21500.
        assertEqual(4, lines.size(), "expected multi-timestamp expansion plus instrumental gap cue");
        assertEqual(1500, lines.get(0).timeMs, "first line timestamp with offset");
        assertEqual("Now here you go again", lines.get(0).text, "inline enhanced tag stripped");
        assertEqual(11500, lines.get(1).timeMs, "repeated chorus timestamp expanded and sorted");
        assertEqual("Now here you go again", lines.get(1).text, "repeated chorus text preserved");
        assertEqual("♪", lines.get(2).text, "gap cue inserted on empty line >= 4s before next line");
        assertEqual(14500, lines.get(2).timeMs, "gap cue timestamp");
        assertEqual(14500, lines.get(1).endTimeMs, "blank line preserves explicit end time on preceding vocal line");
        assertEqual(21500, lines.get(3).timeMs, "final line timestamp");

        // Blank closing timestamp < 4s after vocal end sets endTimeMs without inserting ♪.
        List<LyricsService.Line> closedVerse = LyricsService.parseLrc(
                "[01:03.39] Who will dance on the floor in the round\n"
                        + "[01:07.02] \n"
                        + "[01:09.95] People always told me\n");
        assertEqual(2, closedVerse.size(), "short blank closing line must not add placeholder row");
        assertEqual(67020, closedVerse.get(0).endTimeMs, "short blank closing line sets endTimeMs on verse-ending line");
    }

    private static void testActiveIndexBinarySearchTracksPlaybackPosition() {
        LyricsService.Lyrics lyrics = new LyricsService.Lyrics(
                "Dreams",
                "Fleetwood Mac",
                258,
                false,
                Arrays.asList(
                        new LyricsService.Line(1000, "Line one"),
                        new LyricsService.Line(5000, "Line two"),
                        new LyricsService.Line(10000, "Line three")
                ),
                "",
                "LRCLIB"
        );
        assertEqual(-1, lyrics.activeIndexAt(500), "before first line");
        assertEqual(0, lyrics.activeIndexAt(1000), "exact first line");
        assertEqual(0, lyrics.activeIndexAt(4999), "during first line");
        assertEqual(1, lyrics.activeIndexAt(5000), "exact second line");
        assertEqual(2, lyrics.activeIndexAt(25000), "after last line");
    }

    private static void testTitleArtistAndFilenameCleanupForOlderTracks() {
        assertEqual("Fly Me to the Moon",
                LyricsService.cleanTitle("Fly Me to the Moon (2008 Remastered) (From \"It Might As Well Be Swing\")"),
                "cleanTitle strips source credit and remaster suffix");
        assertEqual("Fly Me to the Moon",
                LyricsService.cleanTitle("Fly Me to the Moon - Single Version - 1964"),
                "cleanTitle strips chained edition suffixes");
        assertEqual("Etta James",
                LyricsService.cleanArtist("Etta James feat. Orchestra"),
                "cleanArtist keeps lead artist");
        String[] parsed = LyricsService.parseTitleArtistFromFilename("03 - Stevie Wonder - Superstition (Album Version).mp3");
        assertEqual("Superstition", parsed[0], "filename parser cleans title");
        assertEqual("Stevie Wonder", parsed[1], "filename parser extracts artist after track index");
    }

    private static void testPickBestCandidatePrefersSyncedAndMatchingDuration() {
        LyricsService.Candidate liveMismatch = new LyricsService.Candidate(
                "Dreams (Live)", "Fleetwood Mac", 420, false,
                "Plain lyrics", "[00:10.00]Live intro"
        );
        LyricsService.Candidate studioPlainOnly = new LyricsService.Candidate(
                "Dreams", "Fleetwood Mac", 258, false,
                "Now here you go again", ""
        );
        LyricsService.Candidate studioSynced = new LyricsService.Candidate(
                "Dreams", "Fleetwood Mac", 257, false,
                "Now here you go again", "[00:15.00]Now here you go again"
        );
        LyricsService.Candidate best = LyricsService.pickBestCandidate(
                Arrays.asList(liveMismatch, studioPlainOnly, studioSynced),
                "Dreams (2004 Remaster)", "Fleetwood Mac", 258
        );
        assertTrue(best == studioSynced, "expected studio synced candidate with matching duration");
    }

    private static void testRejectsMismatchedLanguageAndScriptLyricsForTamilTracks() {
        LyricsService.Candidate bogusArabic = new LyricsService.Candidate(
                "Kaavaalaa Ya", "Some Arabic Singer", 210, false,
                "كلمات أغنية عربية طويلة لا علاقة لها بالأغنية",
                "[00:05.00]كلمات أغنية عربية طويلة جداً هنا"
        );
        LyricsService.Candidate validTamil = new LyricsService.Candidate(
                "Kaavaalaa", "Anirudh Ravichander", 190, false,
                "காவாலா தமிழ் பாடல் வரிகள் இங்கே",
                "[00:04.00]காவாலா தமிழ் பாடல் வரிகள் இங்கே"
        );
        LyricsService.Candidate onlyArabicHit = LyricsService.pickBestCandidate(
                Collections.singletonList(bogusArabic),
                "Kaavaalaa", "Anirudh Ravichander, Shilpa Rao", 190
        );
        assertTrue(onlyArabicHit == null, "unrelated Arabic lyrics must be rejected for Tamil track");

        LyricsService.Candidate chosen = LyricsService.pickBestCandidate(
                Arrays.asList(bogusArabic, validTamil),
                "Kaavaalaa", "Anirudh Ravichander, Shilpa Rao", 190
        );
        assertTrue(chosen == validTamil, "matching Tamil lyrics candidate must win");

        LyricsService.Candidate arRahmanMatch = new LyricsService.Candidate(
                "Munbe Vaa", "AR Rahman", 358, false,
                "முன்பே வா என் அன்பே வா",
                "[00:12.00]முன்பே வா என் அன்பே வா"
        );
        LyricsService.Candidate pickedInitials = LyricsService.pickBestCandidate(
                Collections.singletonList(arRahmanMatch),
                "Munbe Vaa (From \"Sillunu Oru Kaadhal\")", "A. R. Rahman", 358,
                "முன்பே வா"
        );
        assertTrue(pickedInitials == arRahmanMatch, "merged initials artist + Tamil script match should pass");

        // Hosanna test: Hindi remake (Ekk Deewana Tha in Devanagari) vs Tamil original (Vinnaithaandi Varuvaayaa).
        LyricsService.Candidate hindiHosanna = new LyricsService.Candidate(
                "Hosanna", "A.R. Rahman", 331, false,
                "दिल होते जो मेरे सीने में दो",
                "[00:05.97]दिल होते जो मेरे सीने में दो\n[00:17.20]दूसरा दिल भी मैं तुम्हें देता",
                "Vinnaithandi Varuvaya"
        );
        LyricsService.Candidate tamilHosanna = new LyricsService.Candidate(
                "Hosanna", "A.R. Rahman, Vijay Prakash, Blaaze", 331, false,
                "என் இதயம் உடைத்தாய் நொருங்கவே",
                "[00:06.70]என் இதயம்\n[00:11.95]உடைத்தாய் நொருங்கவே",
                "Vinnaithaandi Varuvaayaa"
        );
        LyricsService.Candidate pickedHosanna = LyricsService.pickBestCandidate(
                Arrays.asList(hindiHosanna, tamilHosanna),
                "Hosanna (From \"Vinnathaandi Varuvaayaa\")", "A.R. Rahman", 331, ""
        );
        assertTrue(pickedHosanna == tamilHosanna, "Tamil original lyrics must beat Devanagari remake for Vinnaithaandi Varuvaayaa");
    }

    private static void testAlbumBonusAndScriptMismatchReporting() {
        LyricsService.Candidate wrongAlbum = new LyricsService.Candidate(
                "One", "U2", 276, false,
                "Is it getting better", "[00:12.00]Is it getting better", "Live Collection"
        );
        LyricsService.Candidate exactAlbum = new LyricsService.Candidate(
                "One", "U2", 276, false,
                "Is it getting better", "[00:12.00]Is it getting better", "Achtung Baby"
        );
        LyricsService.Candidate winner = LyricsService.pickBestCandidate(
                Arrays.asList(wrongAlbum, exactAlbum),
                "One", "U2", "Achtung Baby", 276, ""
        );
        assertTrue(winner == exactAlbum, "albumName tie-breaker bonus (+6) must pick matching album recording");

        LyricsService.Candidate mismatchOnly = new LyricsService.Candidate(
                "Kaavaalaa", "Anirudh Ravichander", 190, false,
                "كلمات أغنية عربية طويلة لا علاقة لها بالأغنية العربية",
                "[00:05.00]كلمات أغنية عربية طويلة جداً"
        );
        assertTrue(
                LyricsService.hadOnlyScriptMismatch(
                        Collections.singletonList(mismatchOnly),
                        "Kaavaalaa", "Anirudh Ravichander", "காவாலா"),
                "candidates rejected strictly by script compatibility must flag scriptMismatch"
        );
        assertTrue(
                LyricsService.rankCandidates(
                        Collections.singletonList(mismatchOnly),
                        "Kaavaalaa", "Anirudh Ravichander", "", 190, "காவாலா").isEmpty(),
                "script-incompatible lyrics must not be returned"
        );
    }

    private static void testDurationVerificationAndStatusLabels() {
        LyricsService.Lyrics synced = LyricsService.toLyrics(
                new LyricsService.Candidate(
                        "Dreams", "Fleetwood Mac", 258, false,
                        "Now here you go again", "[00:15.00]Now here you go again"
                ),
                "LRCLIB"
        );
        assertTrue(synced.hasSynced(), "synced candidate has parsed LRC lines");
        assertEqual(Boolean.TRUE, synced.durationCheckMatches(260_000), "within 12s tolerance matches");
        assertEqual(Boolean.FALSE, synced.durationCheckMatches(340_000), "large live/edit duration diff flags mismatch");
        assertTrue("Lyrics · live sync".equals(synced.statusLabel(260_000, true)),
                "status label confirms live sync when duration matches");
        assertTrue("Lyrics · synced (track length differs)".equals(synced.statusLabel(340_000, true)),
                "status label warns when studio track duration differs");
        LyricsService.Lyrics empty = new LyricsService.Lyrics(
                "Unknown", "Artist", 0, false, Collections.<LyricsService.Line>emptyList(), "", ""
        );
        assertEqual("No lyrics found", empty.statusLabel(0, false), "empty status label");
    }

    private static void testWordHighlightingAndForeignSubtitleDetection() {
        List<LyricsService.Line> wordTimed = LyricsService.parseLrc(
                "[00:01.00]<00:01.00>Now <00:01.50>here <00:02.00>you <00:02.50>go\n"
                        + "[00:04.00]Players only love you\n"
        );
        assertEqual(2, wordTimed.size(), "expected two lines");
        LyricsService.Lyrics wordLyrics = new LyricsService.Lyrics(
                "Dreams", "Fleetwood Mac", 258, false, wordTimed, "", "LRCLIB"
        );
        LyricsService.WordSpan w1 = wordLyrics.wordHighlightAt(0, 1550);
        assertEqual("here", wordTimed.get(0).text.substring(w1.activeStart, w1.activeEnd),
                "enhanced word timestamp highlights exact word");
        LyricsService.WordSpan wLineStart = wordLyrics.wordHighlightAt(1, 4000);
        assertTrue(wLineStart.activeStart == 0 && wLineStart.activeEnd == 0,
                "line-timed LRC without word timestamps does not highlight individual words");
        LyricsService.WordSpan wLineLate = wordLyrics.wordHighlightAt(1, 5600);
        assertTrue(wLineLate.activeStart == 0 && wLineLate.activeEnd == 0,
                "line-timed LRC without word timestamps keeps highlight empty");

        LyricsService.Lyrics english = new LyricsService.Lyrics(
                "Dreams", "Fleetwood Mac", 258, false,
                LyricsService.parseLrc("[00:01.00]Now here you go again and I know what you mean when you say it to me"),
                "", "LRCLIB"
        );
        assertTrue(!LyricsService.shouldOfferEnglishSubtitles(english),
                "English lyrics should not offer English translation toggle");

        LyricsService.Lyrics spanish = new LyricsService.Lyrics(
                "Despacito", "Luis Fonsi", 228, false,
                LyricsService.parseLrc("[00:01.00]Sí sabes que ya llevo un rato mirándote tengo que bailar contigo hoy"),
                "", "LRCLIB"
        );
        assertTrue(LyricsService.shouldOfferEnglishSubtitles(spanish),
                "Spanish lyrics should offer English subtitles");

        LyricsService.Lyrics tamil = new LyricsService.Lyrics(
                "Kaavaalaa", "Anirudh", 190, false,
                LyricsService.parseLrc("[00:01.00]காவாலா தமிழ் பாடல் வரிகள் இங்கே"),
                "", "LRCLIB"
        );
        assertTrue(LyricsService.shouldOfferEnglishSubtitles(tamil),
                "Tamil non-Latin lyrics should offer English subtitles");

        LyricsService.Candidate wrongBandWithThe = new LyricsService.Candidate(
                "Stay", "The Score", 210, false,
                "Wrong song lyrics", "[00:05.00]Wrong song lyrics"
        );
        assertTrue(LyricsService.pickBestCandidate(
                Collections.singletonList(wrongBandWithThe), "Stay", "The Kid LAROI", 141) == null,
                "Generic word 'The' must not match an unrelated artist");

        LyricsService.Candidate remixVer = new LyricsService.Candidate(
                "Starboy (Remix)", "The Weeknd", 230, false,
                "Remix", "[00:05.00]Remix lyrics"
        );
        LyricsService.Candidate studioVer = new LyricsService.Candidate(
                "Starboy", "The Weeknd", 230, false,
                "Studio", "[00:05.00]Studio lyrics"
        );
        assertTrue(LyricsService.pickBestCandidate(
                Arrays.asList(remixVer, studioVer), "Starboy", "The Weeknd", 230) == studioVer,
                "Studio LRC must beat alternate Remix LRC at same duration");

        LyricsService.Candidate offsetA = new LyricsService.Candidate(
                "Kalasala Kalasala", "S.S. Thaman", 252, false,
                "Line one", "[00:10.40]Line one\n[00:15.00]Line two"
        );
        LyricsService.Candidate offsetADup = new LyricsService.Candidate(
                "Kalasala Kalasala", "S.S. Thaman", 252, false,
                "Line one", "[00:10.45]Line one\n[00:15.05]Line two"
        );
        LyricsService.Candidate offsetB = new LyricsService.Candidate(
                "Kalasala Kalasala", "S.S. Thaman", 252, false,
                "Line one", "[00:04.31]Line one\n[00:09.00]Line two"
        );
        List<LyricsService.Candidate> rankedAlts = LyricsService.rankCandidates(
                Arrays.asList(offsetA, offsetADup, offsetB), "Kalasala Kalasala", "S.S. Thaman", 252, "");
        assertEqual(3, rankedAlts.size(), "All matching synced alternates should be ranked");
        LyricsService.Lyrics withAlts = LyricsService.buildLyricsWithAlternates(rankedAlts.get(0), rankedAlts);
        assertEqual(2, withAlts.alternates.size(), "Duplicate timing should collapse while distinct offset alternate stays");
        assertEqual(10400, withAlts.alternates.get(0).synced.get(0).timeMs, "Primary start time preserved");
        assertEqual(4310, withAlts.alternates.get(1).synced.get(0).timeMs, "Alternate start time preserved");

        // Music-video intro alignment: 261.3s downloaded video vs 236s studio LRC (+25s intro gap).
        assertEqual(-24920,
                LyricsService.computeIntroShiftMs(43000.0, 67920.0, 261271, 236, 43000.0, false, 0),
                "Music video intro shift must align audio timeline back to studio lyrics timeline");
        // Pre-verified shift agreement handles intro + outro trim even when total lengths look similar.
        assertEqual(-8500,
                LyricsService.computeIntroShiftMs(50000.0, 58500.0, 220000, 220, 49000.0, true, -8400),
                "Pre-verified acoustic shift should align lyrics when durations look close");
        // Reject Shazam offset jitter (<5s) on studio-matched tracks (e.g. Loser +3869ms on 223s vs 223s).
        assertEqual(0,
                LyricsService.computeIntroShiftMs(63764.0, 59895.0, 223167, 223, 65508.0, true, 3831),
                "Noisy <5s Shazam offset jitter on studio-matched track must not shift lyrics");
        // Reject <5s Shazam offset jitter even when pre-verified on outro-trimmed YouTube video (Oh Baby Girl).
        assertEqual(0,
                LyricsService.computeIntroShiftMs(72012.0, 70290.0, 194421, 226, 68805.0, true, 4584),
                "Noisy <5s Shazam offset jitter that does not resolve -31.6s duration diff must not shift lyrics");
        // Reject large stale Shazam seek when durations already match without pre-verifier confirmation.
        assertEqual(0,
                LyricsService.computeIntroShiftMs(40000.0, 65000.0, 236000, 236, 120000.0, false, 0),
                "Large unexplained shift when track duration already matches LRC must be rejected");
        // Corrupt LRCLIB entry (reported duration 168s while timestamps run to 212s) loses to clean 236s studio LRC.
        LyricsService.Candidate corruptMeta = new LyricsService.Candidate(
                "Everybody's Gonna Love Somebody", "Alfie Templeman", 168, false,
                "Sweet nostalgia", "[00:24.54]Sweet nostalgia\n[03:32.39]Last line"
        );
        LyricsService.Candidate cleanStudio = new LyricsService.Candidate(
                "Everybody's Gonna Love Somebody", "Alfie Templeman", 236, false,
                "Sweet nostalgia", "[00:24.57]Sweet nostalgia\n[03:32.39]Last line"
        );
        assertTrue(LyricsService.pickBestCandidate(
                Arrays.asList(corruptMeta, cleanStudio),
                "Everybody's Gonna Love Somebody", "Alfie Templeman", 236, "") == cleanStudio,
                "Clean studio LRC must beat corrupted short-duration metadata LRC");

        // Truncated LRC (claims 233s duration but stops at 144s) must lose to complete 228s LRC.
        LyricsService.Candidate truncated = new LyricsService.Candidate(
                "Beauty And A Beat", "Justin Bieber", 233, false,
                "Show you off",
                "[00:15.00]Line 1\n[00:45.00]Line 2\n[01:15.00]Line 3\n[02:24.00]Halfway stop"
        );
        LyricsService.Candidate complete = new LyricsService.Candidate(
                "Beauty And A Beat", "Justin Bieber", 228, false,
                "Show you off",
                "[00:15.00]Line 1\n[01:00.00]Line 2\n[02:00.00]Line 3\n[03:40.00]Full ending"
        );
        assertTrue(LyricsService.pickBestCandidate(
                Arrays.asList(truncated, complete),
                "Beauty And A Beat", "Justin Bieber", 240, "") == complete,
                "Complete full-song LRC must beat truncated half-song LRC");

        // Clean mode prefers clean LRC candidate and preserves string length when masking profanity.
        LyricsService.Candidate explicitLrc = new LyricsService.Candidate(
                "Sample Track (Explicit)", "Sample Artist", 200, false,
                "Yeah fuck that noise", "[00:10.00]Yeah fuck that noise"
        );
        LyricsService.Candidate cleanLrc = new LyricsService.Candidate(
                "Sample Track (Clean Version)", "Sample Artist", 200, false,
                "Yeah forget that noise", "[00:10.00]Yeah forget that noise"
        );
        List<LyricsService.Candidate> cleanRanked = LyricsService.rankCandidates(
                Arrays.asList(explicitLrc, cleanLrc),
                "Sample Track", "Sample Artist", "", 200, "", true);
        assertTrue(!cleanRanked.isEmpty() && cleanRanked.get(0) == cleanLrc,
                "Clean mode must rank clean LRC above explicit LRC");
        assertTrue(LyricsService.containsProfanity("Wait what the fuck"),
                "containsProfanity must detect explicit language");
        assertEqual("Wait what the f***",
                LyricsService.censorProfanity("Wait what the fuck"),
                "censorProfanity must preserve exact length for word highlight spans");
    }

    private static void assertTrue(boolean cond, String message) {
        if (!cond) {
            throw new AssertionError(message);
        }
    }

    private static void assertEqual(Object expected, Object actual, String message) {
        if (expected == null ? actual != null : !expected.equals(actual)) {
            throw new AssertionError(message + ": expected=" + expected + " actual=" + actual);
        }
    }
}
