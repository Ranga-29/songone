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
        LyricCue lineOnly = new LyricCue(lines.get(2), 25000);
        require(!lineOnly.wordTimed && lineOnly.segments.isEmpty() && lineOnly.at(20500) == null);
        LyricCue hold = new LyricCue(LyricsService.parseLrc("[00:01]<00:01>நீ<00:09>").get(0), -1);
        require(hold.wordTimed && hold.at(5000).fraction(5000) == 0.5f);
        // Line-timed lyrics without explicit word timestamps should not synthesize word segments.
        LyricCue fallback = new LyricCue(new LyricsService.Line(1000, "One two"), 8000);
        require(!fallback.wordTimed && fallback.segments.isEmpty() && fallback.at(1600) == null);
        require("saravedi aayiram".equals(TamilReading.of("சரவெடி ஆயிரம்")));
        require(TamilReading.of("Already in Latin").isEmpty());
        System.out.println("Lyric sweep intervals, held words, seeks, repeated phrases, line timing and Tamil readings passed.");
    }

    private static void require(boolean ok) {
        if (!ok) throw new AssertionError("Unexpected lyric cue or reading");
    }
}
