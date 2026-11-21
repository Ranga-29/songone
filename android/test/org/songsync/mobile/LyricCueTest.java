package org.songsync.mobile;

import java.util.List;

public final class LyricCueTest {
    public static void main(String[] args) {
        List<LyricsService.Line> lines = LyricsService.parseLrc(
            "[offset:200]\n[00:02.00][00:12.00]<00:02.50>சரவெடி <00:03.50>ஆயிரம்<00:07.50>\n[00:20.00]அடுத்த வரி");
        LyricCue cue = new LyricCue(lines.get(0), lines.get(1).timeMs);
        require(cue.wordTimed && cue.segments.size() == 2);
        require(cue.at(1900).fraction(1900) == 0);
        require(cue.at(2800).fraction(2800) == 0.5f);
        require(cue.at(5300).fraction(5300) == 0.5f);
        require(cue.at(9000).fraction(9000) == 1);
        require(cue.at(2700).first == 0); // Seek back from the second word.
        require(new LyricCue(lines.get(1), 19800).at(15300).fraction(15300) == 0.5f);
        LyricCue hold = new LyricCue(LyricsService.parseLrc("[00:01]<00:01>நீ<00:09>").get(0), -1);
        require(hold.wordTimed && hold.at(5000).fraction(5000) == 0.5f);
        // Short line before a long gap must finish at natural singing speed (~1.5s), not drag across 7s.
        LyricCue fallback = new LyricCue(new LyricsService.Line(1000, "One two"), 8000);
        require(!fallback.wordTimed && fallback.at(1600).fraction(1600) > 0
            && fallback.at(1600).fraction(1600) < 1 && fallback.at(2600).first > 0
            && fallback.at(2600).fraction(2600) == 1f);
        // Verse-ending line ("Who will dance on the floor in the round", 40 chars) finishes ~3.7s even before 7s pause.
        LyricCue verseEnd = new LyricCue(new LyricsService.Line(46900, "Who will dance on the floor in the round"), 53870);
        require(verseEnd.at(50650).first > 30 && verseEnd.at(50650).fraction(50650) == 1f);
        require("saravedi aayiram".equals(TamilReading.of("சரவெடி ஆயிரம்")));
        require(TamilReading.of("Already in Latin").isEmpty());
        System.out.println("Lyric sweep intervals, held words, seeks, repeated phrases, line timing and Tamil readings passed.");
    }

    private static void require(boolean ok) {
        if (!ok) throw new AssertionError("Unexpected lyric cue or reading");
    }
}
