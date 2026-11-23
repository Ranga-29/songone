package org.songsync.mobile;

import java.util.ArrayList;
import java.util.List;

/** A vocal line, with measured word intervals when the lyrics supply them. */
final class LyricCue {
    static final class Segment {
        final int first, limit, startMs, endMs;

        Segment(int first, int limit, int startMs, int endMs) {
            this.first = first;
            this.limit = limit;
            this.startMs = startMs;
            this.endMs = Math.max(startMs + 1, endMs);
        }

        float fraction(double positionMs) {
            return (float) Math.max(0, Math.min(1, (positionMs - startMs) / (endMs - startMs)));
        }
    }

    final List<Segment> segments = new ArrayList<>();
    final String text;
    final boolean wordTimed;

    LyricCue(LyricsService.Line line, int nextLineMs) {
        text = line.text;
        wordTimed = !line.words.isEmpty();
        if (wordTimed) {
            LyricsService.Line.Word first = line.words.get(0);
            if (first.startChar > 0 && first.timeMs > line.timeMs)
                segments.add(new Segment(0, first.startChar, line.timeMs, first.timeMs));
            for (int i = 0; i < line.words.size(); i++) {
                LyricsService.Line.Word word = line.words.get(i);
                int boundary = i + 1 < line.words.size() ? line.words.get(i + 1).timeMs : nextLineMs;
                int end = word.endMs > word.timeMs ? word.endMs : boundary;
                if (end <= word.timeMs || (word.endMs < 0 && end - word.timeMs > 8500))
                    end = word.timeMs + 2400;
                if (boundary > word.timeMs) end = Math.min(end, boundary);
                segments.add(new Segment(word.startChar, word.endChar, word.timeMs, end));
            }
        }
    }

    Segment at(double positionMs) {
        if (segments.isEmpty()) return null;
        int lo = 0, hi = segments.size() - 1;
        while (lo < hi) {
            int mid = (lo + hi + 1) >>> 1;
            if (segments.get(mid).startMs <= positionMs) lo = mid;
            else hi = mid - 1;
        }
        return segments.get(lo);
    }
}
