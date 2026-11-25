#pragma once
#include <cstdint>
#include <string>
#include <vector>

namespace songsync {

struct LyricLine {
    int64_t time_ms = 0;
    std::string text;
    std::string reading;
};

struct LyricAlternative {
    std::string title;
    std::string artist;
    int duration_sec = 0;
    bool instrumental = false;
    std::vector<LyricLine> synced;
    std::vector<std::string> plain;
};

struct LyricsData {
    bool found = false;
    std::string source;
    std::string title;
    std::string artist;
    int duration_sec = 0;
    bool instrumental = false;
    std::vector<LyricLine> synced;
    std::vector<std::string> plain;
    std::vector<LyricAlternative> alternatives;
    int alt_index = 0;
    int auto_shift_ms = 0;
};

struct LyricCueState {
    int line_index = -1;
    double line_progress = 0.0;
    int word_active_start = 0;
    int word_active_end = 0;
};

class TamilReading {
public:
    static bool contains_tamil(const std::string& utf8);
    static std::string transliterate(const std::string& utf8);
};

class LyricsService {
public:
    static std::vector<LyricLine> parse_lrc(const std::string& lrc);
    static LyricsData fetch(const std::string& title, const std::string& artist, const std::string& album,
                            int duration_sec, const std::string& fallback_plain = "");
    static LyricCueState compute_cue(const std::vector<LyricLine>& lines, int64_t position_ms);
};

} // namespace songsync
