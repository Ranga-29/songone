package org.songsync.mobile;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URLEncoder;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Fetches and parses time-synced (.lrc) and plain lyrics from LRCLIB (no API key required)
 * and verifies track duration compatibility against studio metadata.
 */
final class LyricsService {
    private static final int RESPONSE_LIMIT = 512 * 1024;
    private static final String USER_AGENT = "song-sync/0.12 (https://github.com/song-sync)";
    private static final Pattern LRC_TAG = Pattern.compile("\\[([^\\]]+)\\]");
    private static final Pattern LRC_TIME = Pattern.compile(
        "^(?:(\\d+):)?(\\d{1,3}):(\\d{2})(?:[.:](\\d{1,3}))?$"
    );
    private static final Pattern INLINE_WORD_TIME = Pattern.compile("<((?:\\d+:)?\\d{1,3}:\\d{2}(?:[.:]\\d{1,3})?)>");
    private static final Set<String> ENGLISH_STOPWORDS = new HashSet<>(Arrays.asList(
        "the", "and", "you", "i", "to", "a", "of", "in", "is", "it", "my", "me", "we",
        "on", "for", "love", "not", "that", "this", "be", "all", "so", "with", "your",
        "but", "just", "are", "do", "what", "when", "if", "have", "she", "he", "they",
        "was", "were", "will", "can", "cant", "dont", "im", "youre", "from", "like", "know"
    ));
    private static final Pattern SOURCE_CREDIT = Pattern.compile(
        "\\s*\\(from\\s+[\"“]([^\"”]+)[\"”]\\)\\s*$", Pattern.CASE_INSENSITIVE
    );
    private static final Pattern EDITION_SUFFIX = Pattern.compile(
        "\\s*(?:\\([^)]*(?:remaster(?:ed)?|version|mix|edit|mono|stereo|feat\\.?|ft\\.?|with\\s+[^)]+|explicit|clean|deluxe|bonus\\s+track|from\\s+the\\s+vault|\\b\\d{4}\\b)[^)]*\\)"
            + "|\\[[^\\]]*(?:remaster(?:ed)?|version|mix|edit|audio|video|explicit|clean|deluxe|\\b\\d{4}\\b)[^\\]]*\\]"
            + "|-\\s*(?:(?:\\d{4}\\s+)?remaster(?:ed)?(?:\\s+\\d{4})?|(?:single|album|mono|stereo|original|soundtrack|radio)\\s*(?:version|mix|edit)?|mono|stereo|\\d{4}))\\s*$",
        Pattern.CASE_INSENSITIVE
    );
    private static final Pattern ALTERNATE_LRC_VERSION = Pattern.compile(
        "\\b(?:live|acoustic|remix|cover|karaoke|instrumental|sped\\s+up|slowed|reverb|nightcore|parody|tribute)\\b",
        Pattern.CASE_INSENSITIVE
    );
    private static final Pattern CLEAN_LRC_TAG = Pattern.compile(
        "\\b(?:clean(?:\\s+(?:version|edit))?|radio\\s+(?:edit|version)|censored|edited\\s+version)\\b",
        Pattern.CASE_INSENSITIVE
    );
    private static final Pattern EXPLICIT_LRC_TAG = Pattern.compile(
        "\\b(?:explicit|dirty|uncensored|nsfw)\\b",
        Pattern.CASE_INSENSITIVE
    );
    private static final Pattern PROFANITY_RE = Pattern.compile(
        "\\b(?:fuck(?:er|ers|ing|ed|s)?|motherfuck(?:er|ers|ing)?|shit(?:ty|ting|s)?|"
            + "bitch(?:es|ing|y)?|asshole(?:s)?|bastard(?:s)?|bullshit|"
            + "dick(?:head|s)?|cock(?:sucker|s)?|pussy|cunt(?:s)?|"
            + "slut(?:s)?|whore(?:s)?|nigg(?:a|as|er|ers)|fag(?:got|gots|s)?|"
            + "goddamn|damn(?:ed)?)\\b",
        Pattern.CASE_INSENSITIVE
    );
    private static final Set<String> ARTIST_NOISE_WORDS = new HashSet<>(Arrays.asList(
        "the", "and", "for", "feat", "with", "los", "las", "del", "van", "von", "der", "official", "music"
    ));
    private static final Pattern FILE_EXT = Pattern.compile(
        "\\.(?:mp3|m4a|m4b|aac|flac|wav|wave|ogg|oga|opus|wma|mp4|webm)$",
        Pattern.CASE_INSENSITIVE
    );
    private static final Pattern TRACK_PREFIX = Pattern.compile("^\\d{1,3}[\\s._-]+");
    private static final Pattern FEAT_SPLIT = Pattern.compile(
        "\\s*(?:,|&|\\bfeat\\.?\\b|\\bft\\.?\\b|\\bwith\\b)\\s*",
        Pattern.CASE_INSENSITIVE
    );

    static final class Line {
        static final class Word {
            final int timeMs;
            final int endMs;
            final int startChar;
            final int endChar;

            Word(int timeMs, int startChar, int endChar) {
                this(timeMs, -1, startChar, endChar);
            }

            Word(int timeMs, int endMs, int startChar, int endChar) {
                this.endMs = endMs;
                this.timeMs = timeMs;
                this.startChar = startChar;
                this.endChar = endChar;
            }
        }

        final int timeMs;
        final int endTimeMs;
        final String text;
        final List<Word> words;

        Line(int timeMs, String text) {
            this(timeMs, -1, text, Collections.<Word>emptyList());
        }

        Line(int timeMs, String text, List<Word> words) {
            this(timeMs, -1, text, words);
        }

        Line(int timeMs, int endTimeMs, String text, List<Word> words) {
            this.timeMs = timeMs;
            this.endTimeMs = endTimeMs;
            this.text = text;
            this.words = words == null ? Collections.<Word>emptyList() : Collections.unmodifiableList(words);
        }

        Line withEndTimeMs(int explicitEndMs) {
            return explicitEndMs > timeMs ? new Line(timeMs, explicitEndMs, text, words) : this;
        }
    }

    static final class WordSpan {
        final int activeStart;
        final int activeEnd;

        WordSpan(int activeStart, int activeEnd) {
            this.activeStart = activeStart;
            this.activeEnd = activeEnd;
        }
    }

    static final class Translation {
        final String sourceLanguage;
        final List<String> syncedLines;
        final String plainText;
        final List<String> plainTranslatedLines;

        Translation(String sourceLanguage, List<String> syncedLines, String plainText) {
            this(sourceLanguage, syncedLines, plainText, Collections.<String>emptyList());
        }

        Translation(
            String sourceLanguage,
            List<String> syncedLines,
            String plainText,
            List<String> plainTranslatedLines
        ) {
            this.sourceLanguage = sourceLanguage == null ? "" : sourceLanguage;
            this.syncedLines = syncedLines == null ? Collections.<String>emptyList() : Collections.unmodifiableList(syncedLines);
            this.plainText = plainText == null ? "" : plainText;
            this.plainTranslatedLines = plainTranslatedLines == null
                ? Collections.<String>emptyList() : Collections.unmodifiableList(plainTranslatedLines);
        }
    }

    static final class Candidate {
        final String title;
        final String artist;
        final int durationSec;
        final boolean instrumental;
        final String plainLyrics;
        final String syncedLyrics;
        final String albumName;

        Candidate(
            String title,
            String artist,
            int durationSec,
            boolean instrumental,
            String plainLyrics,
            String syncedLyrics
        ) {
            this(title, artist, durationSec, instrumental, plainLyrics, syncedLyrics, "");
        }

        Candidate(
            String title,
            String artist,
            int durationSec,
            boolean instrumental,
            String plainLyrics,
            String syncedLyrics,
            String albumName
        ) {
            this.title = title == null ? "" : title.trim();
            this.artist = artist == null ? "" : artist.trim();
            this.durationSec = Math.max(0, durationSec);
            this.instrumental = instrumental;
            this.plainLyrics = plainLyrics == null ? "" : plainLyrics.trim();
            this.syncedLyrics = syncedLyrics == null ? "" : syncedLyrics.trim();
            this.albumName = albumName == null ? "" : albumName.trim();
        }

        boolean hasAnyLyrics() {
            return instrumental || !syncedLyrics.isEmpty() || !plainLyrics.isEmpty();
        }
    }

    static final class FetchResult {
        final Lyrics lyrics;
        final boolean scriptMismatch;

        FetchResult(Lyrics lyrics, boolean scriptMismatch) {
            this.lyrics = lyrics;
            this.scriptMismatch = scriptMismatch;
        }
    }

    static final class Lyrics {
        final String title;
        final String artist;
        final int durationSec;
        final boolean instrumental;
        final List<Line> synced;
        final String plain;
        final String source;
        final List<Lyrics> alternates;
        final boolean acousticallyAligned;
        final int alignedShiftMs;
        final double alignedTempoScale;
        final double alignedConfidence;

        Lyrics(
            String title,
            String artist,
            int durationSec,
            boolean instrumental,
            List<Line> synced,
            String plain,
            String source
        ) {
            this(title, artist, durationSec, instrumental, synced, plain, source,
                Collections.<Lyrics>emptyList(), false, 0, 1.0, 0.0);
        }

        Lyrics(
            String title,
            String artist,
            int durationSec,
            boolean instrumental,
            List<Line> synced,
            String plain,
            String source,
            List<Lyrics> alternates
        ) {
            this(title, artist, durationSec, instrumental, synced, plain, source,
                alternates, false, 0, 1.0, 0.0);
        }

        Lyrics(
            String title,
            String artist,
            int durationSec,
            boolean instrumental,
            List<Line> synced,
            String plain,
            String source,
            List<Lyrics> alternates,
            boolean acousticallyAligned,
            int alignedShiftMs,
            double alignedTempoScale,
            double alignedConfidence
        ) {
            this.title = title == null ? "" : title;
            this.artist = artist == null ? "" : artist;
            this.durationSec = Math.max(0, durationSec);
            this.instrumental = instrumental;
            this.synced = synced == null ? Collections.emptyList() : Collections.unmodifiableList(synced);
            this.plain = plain == null ? "" : plain;
            this.source = source == null ? "" : source;
            this.alternates = alternates == null ? Collections.emptyList() : Collections.unmodifiableList(alternates);
            this.acousticallyAligned = acousticallyAligned;
            this.alignedShiftMs = alignedShiftMs;
            this.alignedTempoScale = alignedTempoScale > 0.0 ? alignedTempoScale : 1.0;
            this.alignedConfidence = alignedConfidence;
        }

        Lyrics withAlternates(List<Lyrics> list) {
            return new Lyrics(title, artist, durationSec, instrumental, synced, plain, source, list,
                acousticallyAligned, alignedShiftMs, alignedTempoScale, alignedConfidence);
        }

        Lyrics withAlignment(
            List<Line> alignedLines,
            int shiftMs,
            double tempoScale,
            double confidence,
            List<Lyrics> list
        ) {
            return new Lyrics(title, artist, durationSec, instrumental, alignedLines, plain, source,
                list == null ? alternates : list, true, shiftMs, tempoScale, confidence);
        }

        boolean hasSynced() {
            return !synced.isEmpty();
        }

        boolean hasWordTimings() {
            for (Line l : synced) {
                if (!l.words.isEmpty()) return true;
            }
            return false;
        }

        int activeIndexAt(int positionMs) {
            if (synced.isEmpty()) return -1;
            int low = 0;
            int high = synced.size() - 1;
            int best = -1;
            while (low <= high) {
                int mid = (low + high) >>> 1;
                if (synced.get(mid).timeMs <= positionMs) {
                    best = mid;
                    low = mid + 1;
                } else {
                    high = mid - 1;
                }
            }
            return best;
        }

        Boolean durationCheckMatches(int audioDurationMs) {
            if (durationSec <= 0 || audioDurationMs <= 0) return null;
            long diffSec = Math.abs(durationSec - Math.round(audioDurationMs / 1000.0));
            return Boolean.valueOf(diffSec <= 12);
        }

        String statusLabel(int audioDurationMs, boolean liveSyncActive) {
            if (instrumental) return "Lyrics · instrumental";
            if (hasSynced()) {
                if (acousticallyAligned) {
                    return liveSyncActive ? "Lyrics · acoustic sync" : "Lyrics · aligned";
                }
                Boolean match = durationCheckMatches(audioDurationMs);
                if (Boolean.FALSE.equals(match)) {
                    return "Lyrics · synced (track length differs)";
                }
                return liveSyncActive ? "Lyrics · live sync" : "Lyrics · synced";
            }
            if (!plain.isEmpty()) return "Lyrics · unsynced";
            return "No lyrics found";
        }

        private int cachedLine = -1;
        private LyricCue cachedCue;

        LyricCue cueAt(int index) {
            if (index < 0 || index >= synced.size()) return null;
            if (index != cachedLine) {
                Line line = synced.get(index);
                int nextStart = index + 1 < synced.size() ? synced.get(index + 1).timeMs : -1;
                int end = nextStart;
                if (line.endTimeMs > line.timeMs) {
                    end = nextStart > line.timeMs ? Math.min(nextStart, line.endTimeMs) : line.endTimeMs;
                }
                cachedCue = new LyricCue(line, end);
                cachedLine = index;
            }
            return cachedCue;
        }

        WordSpan wordHighlightAt(int lineIndex, int positionMs) {
            LyricCue cue = cueAt(lineIndex);
            LyricCue.Segment word = cue == null ? null : cue.at(positionMs);
            return word == null || positionMs < word.startMs ? new WordSpan(0, 0)
                : new WordSpan(word.first, word.limit);
        }

    }

    static List<Line> parseLrc(String lrcText) {
        if (lrcText == null || lrcText.trim().isEmpty()) return Collections.emptyList();
        String[] rawLines = lrcText.replace("\r\n", "\n").replace('\r', '\n').split("\n");
        int offsetMs = 0;
        List<Line> parsed = new ArrayList<>();
        for (String rawLine : rawLines) {
            String line = rawLine.trim();
            if (line.isEmpty()) continue;
            Matcher tagMatcher = LRC_TAG.matcher(line);
            List<Integer> timestamps = new ArrayList<>();
            int lastEnd = 0;
            while (tagMatcher.find()) {
                if (tagMatcher.start() > lastEnd
                    && !line.substring(lastEnd, tagMatcher.start()).trim().isEmpty()) {
                    break;
                }
                String tag = tagMatcher.group(1).trim();
                lastEnd = tagMatcher.end();
                String lower = tag.toLowerCase(Locale.ROOT);
                if (lower.startsWith("offset:")) {
                    try {
                        offsetMs = Integer.parseInt(tag.substring(7).trim());
                    } catch (NumberFormatException ignored) {
                    }
                    continue;
                }
                Integer timeMs = parseLrcTimestamp(tag);
                if (timeMs != null) {
                    timestamps.add(timeMs);
                }
            }
            if (timestamps.isEmpty()) continue;
            ParsedBody body = parseInlineWords(line.substring(lastEnd));
            for (Integer t : timestamps) {
                int rawTime = t.intValue();
                List<Line.Word> lineWords = Collections.emptyList();
                if (!body.words.isEmpty()) {
                    int shift = rawTime - timestamps.get(0);
                    lineWords = new ArrayList<>(body.words.size());
                    for (Line.Word word : body.words) {
                        lineWords.add(new Line.Word(Math.max(0, word.timeMs + shift),
                            word.endMs < 0 ? -1 : Math.max(0, word.endMs + shift), word.startChar, word.endChar));
                    }
                }
                parsed.add(new Line(rawTime, body.text, lineWords));
            }
        }
        if (offsetMs != 0 && !parsed.isEmpty()) {
            List<Line> shifted = new ArrayList<>(parsed.size());
            for (Line l : parsed) {
                List<Line.Word> shiftedWords = l.words;
                if (!l.words.isEmpty()) {
                    shiftedWords = new ArrayList<>(l.words.size());
                    for (Line.Word w : l.words) {
                        shiftedWords.add(new Line.Word(Math.max(0, w.timeMs - offsetMs),
                            w.endMs < 0 ? -1 : Math.max(0, w.endMs - offsetMs), w.startChar, w.endChar));
                    }
                }
                shifted.add(new Line(Math.max(0, l.timeMs - offsetMs), l.text, shiftedWords));
            }
            parsed = shifted;
        }
        Collections.sort(parsed, new Comparator<Line>() {
            @Override
            public int compare(Line a, Line b) {
                return Integer.compare(a.timeMs, b.timeMs);
            }
        });
        List<Line> cleaned = new ArrayList<>(parsed.size());
        for (int i = 0; i < parsed.size(); i++) {
            Line l = parsed.get(i);
            if (l.text.isEmpty()) {
                if (!cleaned.isEmpty() && !"♪".equals(cleaned.get(cleaned.size() - 1).text)) {
                    Line prev = cleaned.get(cleaned.size() - 1);
                    if (l.timeMs > prev.timeMs && prev.endTimeMs < 0) {
                        cleaned.set(cleaned.size() - 1, prev.withEndTimeMs(l.timeMs));
                    }
                    if (i + 1 < parsed.size() && parsed.get(i + 1).timeMs - l.timeMs >= 4000) {
                        cleaned.add(new Line(l.timeMs, "♪"));
                    }
                }
            } else {
                cleaned.add(l);
            }
        }
        return cleaned;
    }

    private static Integer parseLrcTimestamp(String tag) {
        Matcher m = LRC_TIME.matcher(tag);
        if (!m.matches()) return null;
        try {
            int hours = m.group(1) != null ? Integer.parseInt(m.group(1)) : 0;
            int minutes = Integer.parseInt(m.group(2));
            int seconds = Integer.parseInt(m.group(3));
            String frac = m.group(4);
            int millis = 0;
            if (frac != null) {
                if (frac.length() == 1) millis = Integer.parseInt(frac) * 100;
                else if (frac.length() == 2) millis = Integer.parseInt(frac) * 10;
                else millis = Integer.parseInt(frac);
            }
            return Integer.valueOf(((hours * 60 + minutes) * 60 + seconds) * 1000 + millis);
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    static String cleanTitle(String raw) {
        if (raw == null) return "";
        String s = FILE_EXT.matcher(raw.trim()).replaceAll("");
        s = SOURCE_CREDIT.matcher(s).replaceAll("").trim();
        while (true) {
            String next = EDITION_SUFFIX.matcher(s).replaceAll("").trim();
            if (next.equals(s) || next.isEmpty()) break;
            s = next;
        }
        return s;
    }

    static String cleanArtist(String raw) {
        if (raw == null) return "";
        String trimmed = raw.trim();
        String[] parts = FEAT_SPLIT.split(trimmed, 2);
        return parts.length > 0 && !parts[0].trim().isEmpty() ? parts[0].trim() : trimmed;
    }

    static String[] parseTitleArtistFromFilename(String displayName) {
        if (displayName == null) return new String[]{"", ""};
        String base = FILE_EXT.matcher(displayName.trim()).replaceAll("");
        base = TRACK_PREFIX.matcher(base).replaceFirst("").trim();
        int sep = base.indexOf(" - ");
        if (sep > 0 && sep + 3 < base.length()) {
            String left = base.substring(0, sep).trim();
            String right = base.substring(sep + 3).trim();
            return new String[]{cleanTitle(right), cleanArtist(left)};
        }
        return new String[]{cleanTitle(base), ""};
    }

    static Candidate pickBestCandidate(
        List<Candidate> candidates, String queryTitle, String queryArtist, int durationSec
    ) {
        return pickBestCandidate(candidates, queryTitle, queryArtist, "", durationSec, "");
    }

    static Candidate pickBestCandidate(
        List<Candidate> candidates,
        String queryTitle,
        String queryArtist,
        int durationSec,
        String queryContext
    ) {
        return pickBestCandidate(candidates, queryTitle, queryArtist, "", durationSec, queryContext);
    }

    static Candidate pickBestCandidate(
        List<Candidate> candidates,
        String queryTitle,
        String queryArtist,
        String queryAlbum,
        int durationSec,
        String queryContext
    ) {
        List<Candidate> ranked = rankCandidates(
            candidates, queryTitle, queryArtist, queryAlbum, durationSec, queryContext);
        return ranked.isEmpty() ? null : ranked.get(0);
    }

    static List<Candidate> rankCandidates(
        List<Candidate> candidates,
        String queryTitle,
        String queryArtist,
        int durationSec,
        String queryContext
    ) {
        return rankCandidates(candidates, queryTitle, queryArtist, "", durationSec, queryContext);
    }

    static List<Candidate> rankCandidates(
        List<Candidate> candidates,
        String queryTitle,
        String queryArtist,
        String queryAlbum,
        int durationSec,
        String queryContext
    ) {
        return rankCandidates(candidates, queryTitle, queryArtist, queryAlbum, durationSec, queryContext, false);
    }

    static List<Candidate> rankCandidates(
        List<Candidate> candidates,
        String queryTitle,
        String queryArtist,
        String queryAlbum,
        int durationSec,
        String queryContext,
        boolean cleanMode
    ) {
        if (candidates == null || candidates.isEmpty()) return Collections.emptyList();
        String normTitle = normalize(cleanTitle(queryTitle));
        String normArtist = normalize(cleanArtist(queryArtist));
        String normAlbum = normalize(cleanTitle(queryAlbum == null ? "" : queryAlbum));
        String mergedArtist = mergeInitials(normArtist);
        String mergedCandidateHint = queryTitle + " " + queryArtist + " " + (queryContext == null ? "" : queryContext);
        int queryScripts = detectQueryScripts(mergedCandidateHint, queryAlbum, queryContext);
        int titleWordCount = meaningfulWords(normTitle);
        final List<Candidate> passed = new ArrayList<>();
        final List<Integer> scores = new ArrayList<>();
        for (Candidate c : candidates) {
            if (!c.hasAnyLyrics()) continue;
            String cTitle = normalize(cleanTitle(c.title));
            String cArtist = normalize(c.artist);
            String cMergedArtist = mergeInitials(cArtist);

            boolean exactTitle = !normTitle.isEmpty() && cTitle.equals(normTitle);
            boolean boundarySubTitle = !normTitle.isEmpty() && normTitle.length() >= 4 && cTitle.length() >= 4
                && ((" " + cTitle + " ").contains(" " + normTitle + " ")
                    || (" " + normTitle + " ").contains(" " + cTitle + " "));
            int titleHits = countWordMatches(normTitle, cTitle);
            boolean strongOverlap = titleWordCount > 0 && titleHits > 0
                && (titleWordCount == 1
                    ? titleHits == 1
                    : titleHits * 5 >= titleWordCount * 3);
            boolean titleMatch = exactTitle || boundarySubTitle || strongOverlap;
            if (!normTitle.isEmpty() && !titleMatch) continue;

            boolean artistMatch = true;
            if (!normArtist.isEmpty()) {
                boolean exactArtist = cArtist.equals(normArtist) || cMergedArtist.equals(mergedArtist);
                boolean subArtist = normArtist.length() >= 4 && cArtist.length() >= 4
                    && ((" " + cArtist + " ").contains(" " + normArtist + " ")
                        || (" " + normArtist + " ").contains(" " + cArtist + " "));
                boolean tokenArtist = hasSignificantArtistMatch(normArtist, cArtist)
                    || hasSignificantArtistMatch(mergedArtist, cMergedArtist);
                artistMatch = exactArtist || subArtist || tokenArtist;
                boolean strongDurationExactTitle = exactTitle && durationSec > 0 && c.durationSec > 0
                    && Math.abs(c.durationSec - durationSec) <= 3;
                if (!artistMatch && !strongDurationExactTitle) {
                    continue;
                }
            }

            if (!isScriptCompatible(queryScripts, c, exactTitle && artistMatch)) {
                continue;
            }

            int score = 0;
            if (!c.syncedLyrics.isEmpty()) score += 20;
            else if (!c.plainLyrics.isEmpty()) score += 6;
            if (exactTitle) score += 22;
            else if (boundarySubTitle) score += 9;
            else if (strongOverlap) score += 7;

            if (!normArtist.isEmpty() && artistMatch) {
                score += 14;
            }
            if (!normAlbum.isEmpty() && !c.albumName.isEmpty()) {
                String cAlbum = normalize(cleanTitle(c.albumName));
                if (!cAlbum.isEmpty() && (cAlbum.equals(normAlbum)
                    || (normAlbum.length() >= 4 && cAlbum.length() >= 4
                        && ((" " + cAlbum + " ").contains(" " + normAlbum + " ")
                            || (" " + normAlbum + " ").contains(" " + cAlbum + " "))))) {
                    score += 20;
                }
            }
            int candScripts = detectNonLatinScripts(c.syncedLyrics.isEmpty() ? c.plainLyrics : c.syncedLyrics);
            if ((queryScripts & SCRIPT_TAMIL) != 0) {
                if ((candScripts & SCRIPT_TAMIL) != 0) {
                    score += 35;
                } else if ((candScripts & SCRIPT_DEVANAGARI) != 0) {
                    score -= 60;
                }
            } else if ((queryScripts & SCRIPT_DEVANAGARI) != 0) {
                if ((candScripts & SCRIPT_DEVANAGARI) != 0) {
                    score += 35;
                } else if ((candScripts & SCRIPT_TAMIL) != 0) {
                    score -= 60;
                }
            }
            if (!ALTERNATE_LRC_VERSION.matcher(queryTitle).find()
                && ALTERNATE_LRC_VERSION.matcher(c.title).find()) {
                score -= 22;
            }
            if (cleanMode) {
                if (CLEAN_LRC_TAG.matcher(c.title).find() || CLEAN_LRC_TAG.matcher(c.albumName).find()) {
                    score += 14;
                }
                if (EXPLICIT_LRC_TAG.matcher(c.title).find()) {
                    score -= 18;
                }
                String lyricSample = !c.syncedLyrics.isEmpty() ? c.syncedLyrics : c.plainLyrics;
                if (containsProfanity(lyricSample)) {
                    score -= 10;
                } else if (!lyricSample.isEmpty()) {
                    score += 4;
                }
            }
            if (durationSec > 0 && c.durationSec > 0) {
                int diff = Math.abs(c.durationSec - durationSec);
                if (diff <= 4) score += 14;
                else if (diff <= 10) score += 6;
                else if (diff > 25) score -= 18;
            }
            if (!c.syncedLyrics.isEmpty() && c.durationSec > 0) {
                List<Line> parsedSynced = parseLrc(c.syncedLyrics);
                if (parsedSynced.isEmpty()) {
                    score -= 16;
                } else {
                    int lastLineMs = parsedSynced.get(parsedSynced.size() - 1).timeMs;
                    if (lastLineMs > c.durationSec * 1000 + 15_000) {
                        score -= 20;
                    } else if (c.durationSec >= 90 && parsedSynced.size() >= 4
                        && lastLineMs < c.durationSec * 720L) {
                        // Penalize truncated LRCs that stop well before the song ends (e.g., 145s out of 233s).
                        score -= 26;
                    }
                }
            }
            if (score >= 14) {
                passed.add(c);
                scores.add(Integer.valueOf(score));
            }
        }
        if (passed.isEmpty()) return Collections.emptyList();
        List<Integer> order = new ArrayList<>(passed.size());
        for (int i = 0; i < passed.size(); i++) order.add(Integer.valueOf(i));
        Collections.sort(order, new Comparator<Integer>() {
            @Override
            public int compare(Integer a, Integer b) {
                return Integer.compare(scores.get(b).intValue(), scores.get(a).intValue());
            }
        });
        List<Candidate> ranked = new ArrayList<>(passed.size());
        for (Integer idx : order) ranked.add(passed.get(idx.intValue()));
        return ranked;
    }

    static boolean hadOnlyScriptMismatch(
        List<Candidate> candidates, String queryTitle, String queryArtist, String queryContext
    ) {
        if (candidates == null || candidates.isEmpty()) return false;
        String normTitle = normalize(cleanTitle(queryTitle));
        String normArtist = normalize(cleanArtist(queryArtist));
        String mergedArtist = mergeInitials(normArtist);
        String mergedCandidateHint = queryTitle + " " + queryArtist + " " + (queryContext == null ? "" : queryContext);
        int queryScripts = detectQueryScripts(mergedCandidateHint, queryContext);
        int titleWordCount = meaningfulWords(normTitle);
        boolean rejectedByScript = false;
        for (Candidate c : candidates) {
            if (!c.hasAnyLyrics()) continue;
            String cTitle = normalize(cleanTitle(c.title));
            String cArtist = normalize(c.artist);
            String cMergedArtist = mergeInitials(cArtist);
            boolean exactTitle = !normTitle.isEmpty() && cTitle.equals(normTitle);
            boolean boundarySubTitle = !normTitle.isEmpty() && normTitle.length() >= 4 && cTitle.length() >= 4
                && ((" " + cTitle + " ").contains(" " + normTitle + " ")
                    || (" " + normTitle + " ").contains(" " + cTitle + " "));
            int titleHits = countWordMatches(normTitle, cTitle);
            boolean strongOverlap = titleWordCount > 0 && titleHits > 0
                && (titleWordCount == 1 ? titleHits == 1 : titleHits * 5 >= titleWordCount * 3);
            boolean titleMatch = exactTitle || boundarySubTitle || strongOverlap;
            if (!normTitle.isEmpty() && !titleMatch) continue;
            boolean artistMatch = true;
            if (!normArtist.isEmpty()) {
                boolean exactArtist = cArtist.equals(normArtist) || cMergedArtist.equals(mergedArtist);
                boolean subArtist = normArtist.length() >= 4 && cArtist.length() >= 4
                    && ((" " + cArtist + " ").contains(" " + normArtist + " ")
                        || (" " + normArtist + " ").contains(" " + cArtist + " "));
                boolean tokenArtist = hasSignificantArtistMatch(normArtist, cArtist)
                    || hasSignificantArtistMatch(mergedArtist, cMergedArtist);
                artistMatch = exactArtist || subArtist || tokenArtist;
                if (!artistMatch) continue;
            }
            if (!isScriptCompatible(queryScripts, c, exactTitle && artistMatch)) {
                rejectedByScript = true;
            } else {
                return false;
            }
        }
        return rejectedByScript;
    }

    /**
     * Compute verified studio-vs-downloaded intro/trim shift in milliseconds
     * so synced LRCLIB lines align with playback on extended MV / trimmed audio.
     */
    static int computeIntroShiftMs(
        double shazamNowMs,
        double audioNowMs,
        int audioDurMs,
        int lrcDurSec,
        double elapsedSinceShazamMs,
        boolean hasPreVerifiedShift,
        int preVerifiedShiftMs
    ) {
        if (!Double.isFinite(shazamNowMs) || !Double.isFinite(audioNowMs)) {
            return (hasPreVerifiedShift && Math.abs(preVerifiedShiftMs) >= 5000) ? preVerifiedShiftMs : 0;
        }
        int shiftMs = (int) Math.round(shazamNowMs - audioNowMs);
        // Reject < 5s shifts caused by Shazam matches[0].offset jitter or short negative extrapolation bias.
        if (Math.abs(shiftMs) < 5000 || Math.abs(shiftMs) > 90_000) return 0;
        boolean preVerifiedMatch = hasPreVerifiedShift
            && Math.abs(preVerifiedShiftMs) >= 5000
            && Math.abs(shiftMs - preVerifiedShiftMs) <= 1800;
        if (lrcDurSec > 0 && audioDurMs > 0) {
            int lrcDurMs = lrcDurSec * 1000;
            int rawDiffMs = Math.abs(audioDurMs - lrcDurMs);
            int shiftedDiffMs = Math.abs((audioDurMs + shiftMs) - lrcDurMs);
            if (rawDiffMs <= 4000) {
                return preVerifiedMatch ? shiftMs : 0;
            }
            if (shiftedDiffMs <= 4500
                || (shiftedDiffMs + 2000 < rawDiffMs && shiftedDiffMs * 2 <= rawDiffMs)) {
                return shiftMs;
            }
            return 0;
        }
        if (preVerifiedMatch) {
            return shiftMs;
        }
        if (elapsedSinceShazamMs >= 0.0 && elapsedSinceShazamMs <= 45_000.0 && Math.abs(shiftMs) <= 12_000) {
            return shiftMs;
        }
        return 0;
    }

    static Lyrics toLyrics(Candidate candidate, String source) {
        if (candidate == null || !candidate.hasAnyLyrics()) return null;
        List<Line> lines = parseLrc(candidate.syncedLyrics);
        return new Lyrics(
            candidate.title,
            candidate.artist,
            candidate.durationSec,
            candidate.instrumental,
            lines,
            candidate.plainLyrics,
            source
        );
    }

    static Lyrics fetch(
        String rawTitle,
        String rawArtist,
        int durationSec,
        String fallbackPlain,
        BooleanSupplier active
    ) {
        return fetchDetailed(rawTitle, rawArtist, "", durationSec, fallbackPlain, active).lyrics;
    }

    static Lyrics fetch(
        String rawTitle,
        String rawArtist,
        String rawAlbum,
        int durationSec,
        String fallbackPlain,
        BooleanSupplier active
    ) {
        return fetchDetailed(rawTitle, rawArtist, rawAlbum, durationSec, fallbackPlain, active).lyrics;
    }

    static boolean containsProfanity(String text) {
        return text != null && !text.isEmpty() && PROFANITY_RE.matcher(text).find();
    }

    static String censorProfanity(String text) {
        if (text == null || text.isEmpty()) return text;
        Matcher m = PROFANITY_RE.matcher(text);
        if (!m.find()) return text;
        StringBuilder sb = new StringBuilder(text.length());
        int last = 0;
        do {
            sb.append(text, last, m.start());
            String word = m.group();
            // Keep first character and preserve exact character length so word highlight indices stay valid.
            sb.append(word.charAt(0));
            for (int i = 1; i < word.length(); i++) {
                sb.append('*');
            }
            last = m.end();
        } while (m.find());
        sb.append(text, last, text.length());
        return sb.toString();
    }

    static Lyrics censorLyrics(Lyrics lyrics) {
        if (lyrics == null) return null;
        List<Line> cleanSynced = lyrics.synced;
        if (!lyrics.synced.isEmpty()) {
            cleanSynced = new ArrayList<>(lyrics.synced.size());
            for (Line l : lyrics.synced) {
                String masked = censorProfanity(l.text);
                cleanSynced.add(masked.equals(l.text) ? l : new Line(l.timeMs, l.endTimeMs, masked, l.words));
            }
        }
        String cleanPlain = censorProfanity(lyrics.plain);
        List<Lyrics> cleanAlts = lyrics.alternates;
        if (!lyrics.alternates.isEmpty()) {
            cleanAlts = new ArrayList<>(lyrics.alternates.size());
            for (Lyrics alt : lyrics.alternates) {
                cleanAlts.add(alt == lyrics ? null : censorLyricsSingle(alt));
            }
        }
        Lyrics result = new Lyrics(
            lyrics.title, lyrics.artist, lyrics.durationSec, lyrics.instrumental,
            cleanSynced, cleanPlain, lyrics.source, Collections.<Lyrics>emptyList(),
            lyrics.acousticallyAligned, lyrics.alignedShiftMs, lyrics.alignedTempoScale, lyrics.alignedConfidence);
        if (!cleanAlts.isEmpty()) {
            List<Lyrics> finalized = new ArrayList<>(cleanAlts.size());
            for (Lyrics a : cleanAlts) finalized.add(a == null ? result : a);
            return result.withAlternates(finalized);
        }
        return result;
    }

    private static Lyrics censorLyricsSingle(Lyrics lyrics) {
        if (lyrics == null) return null;
        List<Line> cleanSynced = lyrics.synced;
        if (!lyrics.synced.isEmpty()) {
            cleanSynced = new ArrayList<>(lyrics.synced.size());
            for (Line l : lyrics.synced) {
                String masked = censorProfanity(l.text);
                cleanSynced.add(masked.equals(l.text) ? l : new Line(l.timeMs, l.endTimeMs, masked, l.words));
            }
        }
        return new Lyrics(
            lyrics.title, lyrics.artist, lyrics.durationSec, lyrics.instrumental,
            cleanSynced, censorProfanity(lyrics.plain), lyrics.source, lyrics.alternates,
            lyrics.acousticallyAligned, lyrics.alignedShiftMs, lyrics.alignedTempoScale, lyrics.alignedConfidence);
    }

    static FetchResult fetchDetailed(
        String rawTitle,
        String rawArtist,
        String rawAlbum,
        int durationSec,
        String fallbackPlain,
        BooleanSupplier active
    ) {
        return fetchDetailed(rawTitle, rawArtist, rawAlbum, durationSec, fallbackPlain, active, false);
    }

    static FetchResult fetchDetailed(
        String rawTitle,
        String rawArtist,
        String rawAlbum,
        int durationSec,
        String fallbackPlain,
        BooleanSupplier active,
        boolean cleanMode
    ) {
        FetchResult raw = fetchDetailedRaw(
            rawTitle, rawArtist, rawAlbum, durationSec, fallbackPlain, active, cleanMode);
        if (cleanMode && raw.lyrics != null) {
            return new FetchResult(censorLyrics(raw.lyrics), raw.scriptMismatch);
        }
        return raw;
    }

    private static FetchResult fetchDetailedRaw(
        String rawTitle,
        String rawArtist,
        String rawAlbum,
        int durationSec,
        String fallbackPlain,
        BooleanSupplier active,
        boolean cleanMode
    ) {
        String title = cleanTitle(rawTitle);
        String artist = cleanArtist(rawArtist);
        String album = rawAlbum == null ? "" : rawAlbum.trim();
        String movieContext = extractMovieContext(rawTitle);
        if (album.isEmpty() && !movieContext.isEmpty()) {
            album = movieContext;
        }
        boolean scriptMismatch = false;
        if (active.getAsBoolean() && !title.isEmpty()) {
            try {
                Candidate plainFallback = null;
                if (!artist.isEmpty()) {
                    Candidate rawExact = requestGet(title, artist, durationSec);
                    List<Candidate> exactList = rawExact == null
                        ? Collections.<Candidate>emptyList()
                        : Collections.singletonList(rawExact);
                    Candidate exact = pickBestCandidate(
                        exactList, rawTitle, artist, album, durationSec, fallbackPlain);
                    if (exact == null && hadOnlyScriptMismatch(exactList, rawTitle, artist, fallbackPlain)) {
                        scriptMismatch = true;
                    }
                    boolean exactDurationGood = durationSec <= 0
                        || (exact != null && exact.durationSec > 0 && Math.abs(exact.durationSec - durationSec) <= 4);
                    if (exact != null && exactDurationGood && (!exact.syncedLyrics.isEmpty() || exact.instrumental)) {
                        if (exact.instrumental) {
                            return new FetchResult(toLyrics(exact, "lrclib"), false);
                        }
                        List<Candidate> pool = new ArrayList<>();
                        pool.add(exact);
                        try {
                            List<Candidate> byFields = requestSearch(
                                "track_name=" + enc(title) + "&artist_name=" + enc(artist));
                            pool.addAll(byFields);
                        } catch (IOException | JSONException ignored) {
                        }
                        if (!album.isEmpty() || !movieContext.isEmpty()) {
                            String searchAlbum = album.isEmpty() ? movieContext : album;
                            try {
                                List<Candidate> byMovie = requestSearch("q=" + enc(title + " " + searchAlbum));
                                pool.addAll(byMovie);
                            } catch (IOException | JSONException ignored) {
                            }
                        }
                        List<Candidate> rankedPool = rankCandidates(
                            pool, rawTitle, artist, album, durationSec, fallbackPlain, cleanMode);
                        Candidate primary = rankedPool.isEmpty() ? exact : rankedPool.get(0);
                        return new FetchResult(buildLyricsWithAlternates(primary, rankedPool), false);
                    }
                    if (exact != null && exact.hasAnyLyrics()) {
                        plainFallback = exact;
                    }
                    List<Candidate> byFields = requestSearch(
                        "track_name=" + enc(title) + "&artist_name=" + enc(artist));
                    List<Candidate> rankedFields = rankCandidates(
                        byFields, rawTitle, artist, album, durationSec, fallbackPlain, cleanMode);
                    if (rankedFields.isEmpty() && hadOnlyScriptMismatch(byFields, rawTitle, artist, fallbackPlain)) {
                        scriptMismatch = true;
                    }
                    Candidate best = rankedFields.isEmpty() ? null : rankedFields.get(0);
                    if (best != null && (!best.syncedLyrics.isEmpty() || best.instrumental)) {
                        return new FetchResult(buildLyricsWithAlternates(best, rankedFields), false);
                    }
                    if (plainFallback == null && best != null && best.hasAnyLyrics()) {
                        plainFallback = best;
                    }
                }
                if (active.getAsBoolean()) {
                    String q = artist.isEmpty() ? title : (title + " " + artist);
                    if (!album.isEmpty() && !q.toLowerCase(Locale.ROOT).contains(album.toLowerCase(Locale.ROOT))) {
                        q += " " + album;
                    }
                    List<Candidate> byQuery = requestSearch("q=" + enc(q));
                    List<Candidate> rankedQuery = rankCandidates(
                        byQuery, rawTitle, artist, album, durationSec, fallbackPlain, cleanMode);
                    if (rankedQuery.isEmpty() && hadOnlyScriptMismatch(byQuery, title, artist, fallbackPlain)) {
                        scriptMismatch = true;
                    }
                    Candidate best = rankedQuery.isEmpty() ? null : rankedQuery.get(0);
                    if (best != null && (!best.syncedLyrics.isEmpty() || best.instrumental)) {
                        return new FetchResult(buildLyricsWithAlternates(best, rankedQuery), false);
                    }
                    if (plainFallback == null && best != null) {
                        plainFallback = best;
                    }
                }
                String shortTitle = title.replaceAll("\\s*[(\\[][^)\\]]*[)\\]]", "").trim();
                if (active.getAsBoolean() && !shortTitle.isEmpty() && !shortTitle.equals(title)) {
                    String qShort = artist.isEmpty() ? shortTitle : (shortTitle + " " + artist);
                    List<Candidate> byShort = requestSearch("q=" + enc(qShort));
                    List<Candidate> rankedShort = rankCandidates(
                        byShort, shortTitle, artist, album, durationSec, fallbackPlain, cleanMode);
                    if (rankedShort.isEmpty() && hadOnlyScriptMismatch(byShort, shortTitle, artist, fallbackPlain)) {
                        scriptMismatch = true;
                    }
                    Candidate bestShort = rankedShort.isEmpty() ? null : rankedShort.get(0);
                    if (bestShort != null && (!bestShort.syncedLyrics.isEmpty() || bestShort.instrumental)) {
                        return new FetchResult(buildLyricsWithAlternates(bestShort, rankedShort), false);
                    }
                    if (plainFallback == null && bestShort != null) {
                        plainFallback = bestShort;
                    }
                }
                if (plainFallback != null) {
                    return new FetchResult(toLyrics(plainFallback, "lrclib"), false);
                }
            } catch (IOException | JSONException ignored) {
                // Fall back to Shazam lyrics if available.
            }
        }
        if (fallbackPlain != null && !fallbackPlain.trim().isEmpty()) {
            return new FetchResult(new Lyrics(
                title, artist, durationSec, false, Collections.<Line>emptyList(),
                fallbackPlain.trim(), "shazam"
            ), false);
        }
        return new FetchResult(null, scriptMismatch);
    }

    static Lyrics buildLyricsWithAlternates(Candidate primary, List<Candidate> ranked) {
        Lyrics base = toLyrics(primary, "lrclib");
        if (base == null || ranked == null || ranked.size() <= 1) return base;
        List<Lyrics> alternates = new ArrayList<>();
        alternates.add(base);
        Set<String> seenSignatures = new HashSet<>();
        int primaryFirstMs = base.synced.isEmpty() ? -1 : (base.synced.get(0).timeMs / 400);
        seenSignatures.add(base.durationSec + ":" + primaryFirstMs + ":" + base.synced.size());
        for (int i = 1; i < ranked.size() && alternates.size() < 5; i++) {
            Candidate cand = ranked.get(i);
            if (cand.syncedLyrics.isEmpty()) continue;
            Lyrics parsed = toLyrics(cand, "lrclib");
            if (parsed == null || parsed.synced.isEmpty()) continue;
            String sig = parsed.durationSec + ":" + (parsed.synced.get(0).timeMs / 400) + ":" + parsed.synced.size();
            if (seenSignatures.add(sig)) {
                alternates.add(parsed);
            }
        }
        return alternates.size() <= 1 ? base : base.withAlternates(alternates);
    }

    private static Candidate requestGet(String title, String artist, int durationSec)
        throws IOException, JSONException {
        String url = "https://lrclib.net/api/get?track_name=" + enc(title)
            + "&artist_name=" + enc(artist);
        if (durationSec > 0) {
            url += "&duration=" + durationSec;
        }
        String body = httpGet(URI.create(url));
        if (body == null) return null;
        return parseCandidate(new JSONObject(body));
    }

    private static List<Candidate> requestSearch(String query) throws IOException, JSONException {
        String body = httpGet(URI.create("https://lrclib.net/api/search?" + query));
        if (body == null) return Collections.emptyList();
        JSONArray array = new JSONArray(body);
        List<Candidate> out = new ArrayList<>(array.length());
        for (int i = 0; i < array.length(); i++) {
            JSONObject obj = array.optJSONObject(i);
            if (obj != null) out.add(parseCandidate(obj));
        }
        return out;
    }

    private static Candidate parseCandidate(JSONObject obj) {
        return new Candidate(
            obj.optString("trackName"),
            obj.optString("artistName"),
            (int) Math.round(obj.optDouble("duration", 0.0)),
            obj.optBoolean("instrumental", false),
            obj.isNull("plainLyrics") ? "" : obj.optString("plainLyrics"),
            obj.isNull("syncedLyrics") ? "" : obj.optString("syncedLyrics"),
            obj.isNull("albumName") ? "" : obj.optString("albumName")
        );
    }

    private static String httpGet(URI uri) throws IOException {
        HttpURLConnection connection = (HttpURLConnection) uri.toURL().openConnection();
        connection.setConnectTimeout(5000);
        connection.setReadTimeout(7000);
        connection.setInstanceFollowRedirects(true);
        connection.setRequestProperty("User-Agent", USER_AGENT);
        try {
            int code = connection.getResponseCode();
            if (code == HttpURLConnection.HTTP_NOT_FOUND) return null;
            if (code != HttpURLConnection.HTTP_OK) {
                throw new IOException("LRCLIB HTTP " + code);
            }
            ByteArrayOutputStream result = new ByteArrayOutputStream();
            try (InputStream input = connection.getInputStream()) {
                byte[] buffer = new byte[8192];
                int count;
                while ((count = input.read(buffer)) != -1) {
                    if (result.size() + count > RESPONSE_LIMIT) break;
                    result.write(buffer, 0, count);
                }
            }
            return result.toString("UTF-8");
        } finally {
            connection.disconnect();
        }
    }

    private static String enc(String value) throws IOException {
        return URLEncoder.encode(value, "UTF-8");
    }

    private static String normalize(String text) {
        if (text == null) return "";
        String lower = text.toLowerCase(Locale.ROOT).replace("'", "").replace("’", "");
        StringBuilder sb = new StringBuilder(lower.length());
        boolean space = true;
        for (int i = 0; i < lower.length(); i++) {
            char ch = lower.charAt(i);
            if (Character.isLetterOrDigit(ch)) {
                sb.append(ch);
                space = false;
            } else if (!space) {
                sb.append(' ');
                space = true;
            }
        }
        return sb.toString().trim();
    }

    private static int meaningfulWords(String s) {
        if (s == null || s.isEmpty()) return 0;
        int count = 0;
        for (String w : s.split(" ")) {
            if (!w.isEmpty()) count++;
        }
        return count;
    }

    private static int countWordMatches(String query, String candidate) {
        if (query == null || query.isEmpty() || candidate == null || candidate.isEmpty()) return 0;
        String[] qa = query.split(" ");
        String[] ca = candidate.split(" ");
        int hits = 0;
        for (String x : qa) {
            if (x.length() < 2) continue;
            for (String y : ca) {
                if (x.equals(y)) {
                    hits++;
                    break;
                }
            }
        }
        return hits;
    }

    private static boolean hasSignificantArtistMatch(String queryArtist, String candArtist) {
        if (queryArtist.isEmpty() || candArtist.isEmpty()) return false;
        String[] qa = queryArtist.split(" ");
        String[] ca = candArtist.split(" ");
        for (String x : qa) {
            if (x.length() < 3 || ARTIST_NOISE_WORDS.contains(x)) continue;
            for (String y : ca) {
                if (x.equals(y)) return true;
            }
        }
        return false;
    }

    private static String mergeInitials(String name) {
        if (name == null || name.isEmpty()) return "";
        String[] parts = name.split(" ");
        StringBuilder out = new StringBuilder(name.length());
        int i = 0;
        while (i < parts.length) {
            if (parts[i].length() == 1 && i + 1 < parts.length && parts[i + 1].length() == 1) {
                StringBuilder run = new StringBuilder(parts[i]);
                while (i + 1 < parts.length && parts[i + 1].length() == 1) {
                    i++;
                    run.append(parts[i]);
                }
                if (out.length() > 0) out.append(' ');
                out.append(run);
            } else {
                if (out.length() > 0) out.append(' ');
                out.append(parts[i]);
            }
            i++;
        }
        return out.toString();
    }

    private static final int SCRIPT_ARABIC = 1;
    private static final int SCRIPT_TAMIL = 1 << 1;
    private static final int SCRIPT_DEVANAGARI = 1 << 2;
    private static final int SCRIPT_CYRILLIC = 1 << 3;
    private static final int SCRIPT_CJK = 1 << 4;
    private static final int SCRIPT_HANGUL = 1 << 5;
    private static final int SCRIPT_THAI = 1 << 6;
    private static final int SCRIPT_HEBREW = 1 << 7;
    private static final int SCRIPT_TELUGU = 1 << 8;
    private static final int SCRIPT_MALAYALAM = 1 << 9;
    private static final int SCRIPT_KANNADA = 1 << 10;
    private static final int SCRIPT_INDIC_OTHER = 1 << 11;

    private static final Pattern TAMIL_MARKERS = Pattern.compile(
        "(?i)\\b(?:tamil|vinnaithaandi|vinnathaandi|varuvaayaa|varuvaya|paiya|thangamey|aathi|dude|oorum\\s+blood|sai\\s+abhyankkar|paal\\s+dabba|yuvan|anirudh|blaaze|vijay\\s+prakash|haricharan|tanvi\\s+shah|naan|un|kanne|vaathi|rowdy|kutty|vennilave)\\b");
    private static final Pattern HINDI_MARKERS = Pattern.compile(
        "(?i)\\b(?:hindi|bollywood|ekk\\s+deewana\\s+tha|arijit|pritam|shreya\\s+ghoshal|badshah|vishal-shekhar|neha\\s+kakkar|jubin|atif)\\b");
    private static final Pattern FROM_MOVIE = Pattern.compile(
        "(?i)\\b(?:from|in|soundtrack\\s+from)\\s+[\"']?([^\"'()]+)[\"']?");

    static String extractMovieContext(String rawTitle) {
        if (rawTitle == null || rawTitle.isEmpty()) return "";
        java.util.regex.Matcher m = FROM_MOVIE.matcher(rawTitle);
        if (m.find()) {
            return m.group(1).trim();
        }
        return "";
    }

    static int detectQueryScripts(String... texts) {
        int mask = 0;
        for (String t : texts) {
            if (t == null || t.isEmpty()) continue;
            mask |= detectNonLatinScripts(t);
            if (TAMIL_MARKERS.matcher(t).find()) mask |= SCRIPT_TAMIL;
            if (HINDI_MARKERS.matcher(t).find()) mask |= SCRIPT_DEVANAGARI;
        }
        return mask;
    }

    private static int scriptBit(int cp) {
        if ((cp >= 0x0600 && cp <= 0x06FF) || (cp >= 0x0750 && cp <= 0x077F)
            || (cp >= 0x08A0 && cp <= 0x08FF) || (cp >= 0xFB50 && cp <= 0xFDFF)
            || (cp >= 0xFE70 && cp <= 0xFEFF)) {
            return SCRIPT_ARABIC;
        }
        if (cp >= 0x0B80 && cp <= 0x0BFF) return SCRIPT_TAMIL;
        if (cp >= 0x0900 && cp <= 0x097F) return SCRIPT_DEVANAGARI;
        if (cp >= 0x0C00 && cp <= 0x0C7F) return SCRIPT_TELUGU;
        if (cp >= 0x0C80 && cp <= 0x0CFF) return SCRIPT_KANNADA;
        if (cp >= 0x0D00 && cp <= 0x0DFF) return SCRIPT_MALAYALAM;
        if (cp >= 0x0980 && cp <= 0x0B7F) return SCRIPT_INDIC_OTHER;
        if (cp >= 0x0400 && cp <= 0x052F) return SCRIPT_CYRILLIC;
        if ((cp >= 0x4E00 && cp <= 0x9FFF) || (cp >= 0x3040 && cp <= 0x30FF)) {
            return SCRIPT_CJK;
        }
        if ((cp >= 0xAC00 && cp <= 0xD7AF) || (cp >= 0x1100 && cp <= 0x11FF)) {
            return SCRIPT_HANGUL;
        }
        if (cp >= 0x0E00 && cp <= 0x0E7F) return SCRIPT_THAI;
        if (cp >= 0x0590 && cp <= 0x05FF) return SCRIPT_HEBREW;
        return 0;
    }

    private static int detectNonLatinScripts(String text) {
        if (text == null || text.isEmpty()) return 0;
        int mask = 0;
        for (int i = 0; i < text.length(); ) {
            int cp = text.codePointAt(i);
            i += Character.charCount(cp);
            mask |= scriptBit(cp);
        }
        return mask;
    }

    private static boolean isScriptCompatible(
        int queryScripts, Candidate candidate, boolean strongExactMetaMatch
    ) {
        String sample = candidate.syncedLyrics.isEmpty() ? candidate.plainLyrics : candidate.syncedLyrics;
        if (sample.isEmpty()) sample = candidate.title + " " + candidate.artist;
        int totalLetters = 0;
        int candMask = 0;
        int foreignCount = 0;
        int limit = Math.min(sample.length(), 1500);
        for (int i = 0; i < limit; ) {
            int cp = sample.codePointAt(i);
            i += Character.charCount(cp);
            if (!Character.isLetter(cp)) continue;
            totalLetters++;
            int bit = scriptBit(cp);
            if (bit != 0) {
                candMask |= bit;
                if ((queryScripts & bit) == 0) {
                    foreignCount++;
                }
            }
        }
        if (candMask == 0 || totalLetters == 0) return true;
        // If query explicitly had non-Latin script or language marker (e.g. Tamil), reject completely different scripts (e.g. Arabic or Hindi).
        if (queryScripts != 0 && (queryScripts & candMask) == 0 && foreignCount >= 8) {
            return false;
        }
        if ((queryScripts & SCRIPT_TAMIL) != 0 && (candMask & SCRIPT_DEVANAGARI) != 0 && foreignCount >= 8) {
            return false;
        }
        if ((queryScripts & SCRIPT_DEVANAGARI) != 0 && (candMask & SCRIPT_TAMIL) != 0 && foreignCount >= 8) {
            return false;
        }
        // If candidate lyrics are heavily written in Arabic/Cyrillic/CJK/etc. while query had none
        // of that script (e.g. transliterated Tamil track), only keep if title+artist both matched exactly.
        int foreignMask = candMask & ~queryScripts;
        int strictScripts = SCRIPT_ARABIC | SCRIPT_CYRILLIC | SCRIPT_CJK
            | SCRIPT_HANGUL | SCRIPT_THAI | SCRIPT_HEBREW;
        if ((foreignMask & strictScripts) != 0 && foreignCount >= 8 && foreignCount * 4 >= totalLetters) {
            return strongExactMetaMatch;
        }
        return true;
    }

    private static final class ParsedBody {
        final String text;
        final List<Line.Word> words;

        ParsedBody(String text, List<Line.Word> words) {
            this.text = text;
            this.words = words;
        }
    }

    private static ParsedBody parseInlineWords(String rawBody) {
        if (rawBody == null || rawBody.isEmpty()) {
            return new ParsedBody("", Collections.<Line.Word>emptyList());
        }
        Matcher m = INLINE_WORD_TIME.matcher(rawBody);
        StringBuilder sb = new StringBuilder(rawBody.length());
        List<Line.Word> rawWords = new ArrayList<>();
        int cursor = 0;
        Integer activeTagMs = null;
        int activeStart = 0;
        while (m.find()) {
            String segment = rawBody.substring(cursor, m.start());
            if (!segment.isEmpty()) {
                sb.append(segment);
            }
            Integer parsedMs = parseLrcTimestamp(m.group(1));
            if (activeTagMs != null && sb.length() > activeStart) {
                rawWords.add(new Line.Word(activeTagMs, parsedMs == null ? -1 : parsedMs, activeStart, sb.length()));
            }
            activeTagMs = parsedMs;
            activeStart = sb.length();
            cursor = m.end();
        }
        if (cursor < rawBody.length()) {
            sb.append(rawBody.substring(cursor));
        }
        if (activeTagMs != null && sb.length() > activeStart) {
            rawWords.add(new Line.Word(activeTagMs.intValue(), activeStart, sb.length()));
        }
        String rawJoined = sb.toString();
        int leadingTrim = 0;
        while (leadingTrim < rawJoined.length() && Character.isWhitespace(rawJoined.charAt(leadingTrim))) {
            leadingTrim++;
        }
        int trailingEnd = rawJoined.length();
        while (trailingEnd > leadingTrim && Character.isWhitespace(rawJoined.charAt(trailingEnd - 1))) {
            trailingEnd--;
        }
        String text = rawJoined.substring(leadingTrim, trailingEnd);
        if (rawWords.isEmpty() || (rawWords.size() == 1 && rawWords.get(0).endMs < 0 && rawWords.get(0).startChar == 0)) {
            return new ParsedBody(text, Collections.<Line.Word>emptyList());
        }
        List<Line.Word> adjusted = new ArrayList<>(rawWords.size());
        for (Line.Word w : rawWords) {
            int s = w.startChar - leadingTrim;
            int e = w.endChar - leadingTrim;
            while (s < e && s >= 0 && s < text.length() && Character.isWhitespace(text.charAt(s))) s++;
            while (e > s && e - 1 < text.length() && Character.isWhitespace(text.charAt(e - 1))) e--;
            s = Math.max(0, Math.min(text.length(), s));
            e = Math.max(s, Math.min(text.length(), e));
            if (!adjusted.isEmpty() && w.timeMs < adjusted.get(adjusted.size() - 1).timeMs)
                return new ParsedBody(text, Collections.<Line.Word>emptyList());
            if (e > s) {
                adjusted.add(new Line.Word(w.timeMs, w.endMs, s, e));
            }
        }
        return new ParsedBody(text, adjusted);
    }

    static boolean shouldOfferEnglishSubtitles(Lyrics lyrics) {
        if (lyrics == null || lyrics.instrumental) return false;
        StringBuilder sample = new StringBuilder();
        if (lyrics.hasSynced()) {
            for (int i = 0; i < lyrics.synced.size() && sample.length() < 1200; i++) {
                String t = lyrics.synced.get(i).text;
                if (!"♪".equals(t) && !t.isEmpty()) {
                    if (sample.length() > 0) sample.append(' ');
                    sample.append(t);
                }
            }
        } else if (!lyrics.plain.isEmpty()) {
            sample.append(lyrics.plain, 0, Math.min(lyrics.plain.length(), 1200));
        }
        String text = sample.toString();
        if (text.isEmpty()) return false;
        if (detectNonLatinScripts(text) != 0) return true;
        int diacritics = 0;
        for (int i = 0; i < text.length(); i++) {
            char ch = text.charAt(i);
            if (ch > 127 && Character.isLetter(ch)) diacritics++;
        }
        if (diacritics >= 3) return true;
        String[] words = normalize(text).split(" ");
        int totalWords = 0;
        int stopHits = 0;
        for (String w : words) {
            if (w.isEmpty()) continue;
            totalWords++;
            if (ENGLISH_STOPWORDS.contains(w)) stopHits++;
        }
        return totalWords >= 8 && (stopHits * 100) < (totalWords * 9);
    }

    static Translation translateToEnglish(Lyrics lyrics, BooleanSupplier keepRunning) throws IOException {
        if (!shouldOfferEnglishSubtitles(lyrics)) return null;
        if (lyrics.hasSynced()) {
            List<String> origLines = new ArrayList<>(lyrics.synced.size());
            for (Line line : lyrics.synced) {
                origLines.add(line.text);
            }
            AlignedTranslation res = translateAlignedLines(origLines, keepRunning);
            if (res == null) return null;
            return new Translation(res.sourceLanguage, res.translatedLines, "");
        }
        String[] rawPlain = lyrics.plain.replace("\r\n", "\n").replace('\r', '\n').split("\n", -1);
        List<String> plainList = Arrays.asList(rawPlain);
        AlignedTranslation res = translateAlignedLines(plainList, keepRunning);
        if (res == null) return null;
        StringBuilder joined = new StringBuilder();
        for (int i = 0; i < res.translatedLines.size(); i++) {
            if (i > 0) joined.append('\n');
            joined.append(res.translatedLines.get(i));
        }
        String translatedPlain = joined.toString().trim();
        if (translatedPlain.isEmpty()) return null;
        return new Translation(res.sourceLanguage, Collections.<String>emptyList(), translatedPlain, res.translatedLines);
    }

    private static final class AlignedTranslation {
        final String sourceLanguage;
        final List<String> translatedLines;

        AlignedTranslation(String sourceLanguage, List<String> translatedLines) {
            this.sourceLanguage = sourceLanguage;
            this.translatedLines = translatedLines;
        }
    }

    private static AlignedTranslation translateAlignedLines(List<String> lines, BooleanSupplier keepRunning)
        throws IOException {
        List<String> translated = new ArrayList<>(lines.size());
        for (int i = 0; i < lines.size(); i++) translated.add("");
        String detectedLang = "";
        int idx = 0;
        while (idx < lines.size()) {
            if (keepRunning != null && !keepRunning.getAsBoolean()) return null;
            List<Integer> batchIndices = new ArrayList<>();
            StringBuilder batchText = new StringBuilder();
            while (idx < lines.size()) {
                String lineText = lines.get(idx).replace('\n', ' ').trim();
                if (lineText.isEmpty() || "♪".equals(lineText)) {
                    idx++;
                    continue;
                }
                int addedLen = lineText.length() + (batchText.length() > 0 ? 1 : 0);
                if (batchText.length() > 0 && batchText.length() + addedLen > 820) {
                    break;
                }
                if (batchText.length() > 0) batchText.append('\n');
                batchText.append(lineText);
                batchIndices.add(idx);
                idx++;
            }
            if (batchIndices.isEmpty()) break;
            TranslatedChunk chunk = translateChunk(batchText.toString());
            if (chunk == null) return null;
            if (detectedLang.isEmpty() && !chunk.sourceLang.isEmpty()) {
                detectedLang = chunk.sourceLang;
            }
            String[] parts = chunk.translated.split("\n", -1);
            if (parts.length == batchIndices.size()) {
                for (int k = 0; k < batchIndices.size(); k++) {
                    translated.set(batchIndices.get(k), parts[k].trim());
                }
            } else {
                for (int pos = 0; pos < batchIndices.size(); pos++) {
                    if (keepRunning != null && !keepRunning.getAsBoolean()) return null;
                    int targetIdx = batchIndices.get(pos);
                    TranslatedChunk single = translateChunk(lines.get(targetIdx).replace('\n', ' ').trim());
                    if (single != null) {
                        if (detectedLang.isEmpty() && !single.sourceLang.isEmpty()) {
                            detectedLang = single.sourceLang;
                        }
                        translated.set(targetIdx, single.translated.replace('\n', ' ').trim());
                    }
                }
            }
        }
        if ("en".equalsIgnoreCase(detectedLang)) return null;
        int differing = 0;
        for (int i = 0; i < lines.size(); i++) {
            String orig = lines.get(i).trim();
            String tr = translated.get(i).trim();
            if (!orig.isEmpty() && !"♪".equals(orig) && !tr.isEmpty() && !orig.equalsIgnoreCase(tr)) {
                differing++;
            }
        }
        if (differing == 0) return null;
        return new AlignedTranslation(detectedLang, translated);
    }

    private static final class TranslatedChunk {
        final String sourceLang;
        final String translated;

        TranslatedChunk(String sourceLang, String translated) {
            this.sourceLang = sourceLang;
            this.translated = translated;
        }
    }

    private static TranslatedChunk translateChunk(String text) throws IOException {
        if (text == null || text.trim().isEmpty()) return new TranslatedChunk("", "");
        URI uri = URI.create(
            "https://translate.googleapis.com/translate_a/single?client=gtx&sl=auto&tl=en&dt=t&q=" + enc(text)
        );
        String body = httpGet(uri);
        if (body == null || body.isEmpty()) return null;
        try {
            JSONArray root = new JSONArray(body);
            JSONArray segments = root.optJSONArray(0);
            if (segments == null) return null;
            StringBuilder out = new StringBuilder();
            for (int i = 0; i < segments.length(); i++) {
                JSONArray seg = segments.optJSONArray(i);
                if (seg != null && !seg.isNull(0)) {
                    out.append(seg.optString(0));
                }
            }
            String src = root.length() > 2 && !root.isNull(2) ? root.optString(2, "") : "";
            return new TranslatedChunk(src, out.toString());
        } catch (JSONException ignored) {
            return null;
        }
    }

    private LyricsService() { }
}
