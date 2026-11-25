#include "lyrics.hpp"
#include "http_client.hpp"
#include <nlohmann/json.hpp>

#include <algorithm>
#include <cctype>
#include <regex>
#include <sstream>

namespace songsync {
namespace {

std::vector<uint32_t> utf8_to_codepoints(const std::string& s) {
    std::vector<uint32_t> cps;
    for (size_t i = 0; i < s.size();) {
        uint8_t c = static_cast<uint8_t>(s[i]);
        uint32_t cp = 0;
        if (c < 0x80) { cp = c; i += 1; }
        else if ((c & 0xE0) == 0xC0 && i + 1 < s.size()) {
            cp = ((c & 0x1F) << 6) | (static_cast<uint8_t>(s[i + 1]) & 0x3F); i += 2;
        } else if ((c & 0xF0) == 0xE0 && i + 2 < s.size()) {
            cp = ((c & 0x0F) << 12) | ((static_cast<uint8_t>(s[i + 1]) & 0x3F) << 6) | (static_cast<uint8_t>(s[i + 2]) & 0x3F); i += 3;
        } else if ((c & 0xF8) == 0xF0 && i + 3 < s.size()) {
            cp = ((c & 0x07) << 18) | ((static_cast<uint8_t>(s[i + 1]) & 0x3F) << 12) | ((static_cast<uint8_t>(s[i + 2]) & 0x3F) << 6) | (static_cast<uint8_t>(s[i + 3]) & 0x3F); i += 4;
        } else { i += 1; continue; }
        cps.push_back(cp);
    }
    return cps;
}

const char* tamil_vowel(uint32_t cp) {
    switch (cp) {
        case 0x0B85: return "a";   case 0x0B86: return "aa";
        case 0x0B87: return "i";   case 0x0B88: return "ee";
        case 0x0B89: return "u";   case 0x0B8A: return "oo";
        case 0x0B8E: return "e";   case 0x0B8F: return "ae";
        case 0x0B90: return "ai";  case 0x0B92: return "o";
        case 0x0B93: return "oo";  case 0x0B94: return "au";
        default: return nullptr;
    }
}

const char* tamil_consonant(uint32_t cp) {
    switch (cp) {
        case 0x0B95: return "k";  case 0x0B99: return "ng";
        case 0x0B9A: return "ch"; case 0x0B9C: return "j";
        case 0x0B9E: return "nj"; case 0x0B9F: return "t";
        case 0x0BA3: return "n";  case 0x0BA4: return "th";
        case 0x0BA8: return "n";  case 0x0BA9: return "n";
        case 0x0BAA: return "p";  case 0x0BAE: return "m";
        case 0x0BAF: return "y";  case 0x0BB0: return "r";
        case 0x0BB1: return "r";  case 0x0BB2: return "l";
        case 0x0BB3: return "l";  case 0x0BB4: return "zh";
        case 0x0BB5: return "v";  case 0x0BB6: return "sh";
        case 0x0BB7: return "sh"; case 0x0BB8: return "s";
        case 0x0BB9: return "h";  default: return nullptr;
    }
}

const char* tamil_sign(uint32_t cp) {
    switch (cp) {
        case 0x0BBE: return "aa"; case 0x0BBF: return "i";
        case 0x0BC0: return "ee"; case 0x0BC1: return "u";
        case 0x0BC2: return "oo"; case 0x0BC6: return "e";
        case 0x0BC7: return "ae"; case 0x0BC8: return "ai";
        case 0x0BCA: return "o";  case 0x0BCB: return "oo";
        case 0x0BCC: return "au"; case 0x0BCD: return ""; // pulli
        default: return nullptr;
    }
}

std::vector<std::string> split_plain_lines(const std::string& raw) {
    std::vector<std::string> out;
    std::istringstream iss(raw);
    std::string line;
    while (std::getline(iss, line)) {
        while (!line.empty() && (line.back() == '\r' || line.back() == ' ')) line.pop_back();
        if (!line.empty()) out.push_back(line);
    }
    return out;
}
} // namespace

bool TamilReading::contains_tamil(const std::string& utf8) {
    for (uint32_t cp : utf8_to_codepoints(utf8)) {
        if (cp >= 0x0B80 && cp <= 0x0BFF) return true;
    }
    return false;
}

std::string TamilReading::transliterate(const std::string& utf8) {
    if (!contains_tamil(utf8)) return "";
    auto cps = utf8_to_codepoints(utf8);
    std::string out;
    for (size_t i = 0; i < cps.size(); ++i) {
        uint32_t cp = cps[i];
        if (const char* v = tamil_vowel(cp)) {
            out += v;
        } else if (const char* c = tamil_consonant(cp)) {
            out += c;
            if (i + 1 < cps.size()) {
                if (const char* s = tamil_sign(cps[i + 1])) {
                    out += s;
                    ++i;
                    continue;
                }
            }
            out += "a";
        } else if (cp == 0x0B83) {
            out += "h";
        } else if (cp < 0x80) {
            out.push_back(static_cast<char>(cp));
        }
    }
    return out;
}

std::vector<LyricLine> LyricsService::parse_lrc(const std::string& lrc) {
    std::vector<LyricLine> out;
    if (lrc.empty()) return out;
    static const std::regex ts_re(R"(\[(\d{1,3}):(\d{2})(?:[.:](\d{1,3}))?\])");
    std::istringstream iss(lrc);
    std::string line;
    while (std::getline(iss, line)) {
        while (!line.empty() && line.back() == '\r') line.pop_back();
        std::vector<int64_t> times;
        std::string::const_iterator search_start = line.cbegin();
        std::smatch m;
        while (std::regex_search(search_start, line.cend(), m, ts_re)) {
            int64_t mins = std::stoll(m[1].str());
            int64_t secs = std::stoll(m[2].str());
            int64_t ms = 0;
            if (m[3].matched) {
                std::string frac = m[3].str();
                if (frac.size() == 1) ms = std::stoll(frac) * 100;
                else if (frac.size() == 2) ms = std::stoll(frac) * 10;
                else ms = std::stoll(frac.substr(0, 3));
            }
            times.push_back((mins * 60 + secs) * 1000 + ms);
            search_start = m.suffix().first;
        }
        std::string text(search_start, line.cend());
        while (!text.empty() && std::isspace(static_cast<unsigned char>(text.front()))) text.erase(text.begin());
        while (!text.empty() && std::isspace(static_cast<unsigned char>(text.back()))) text.pop_back();
        if (times.empty() || text.empty()) continue;
        std::string reading = TamilReading::transliterate(text);
        for (int64_t t : times) {
            out.push_back({t, text, reading});
        }
    }
    std::sort(out.begin(), out.end(), [](const LyricLine& a, const LyricLine& b) { return a.time_ms < b.time_ms; });
    return out;
}

LyricsData LyricsService::fetch(const std::string& title, const std::string& artist, const std::string& album,
                                int duration_sec, const std::string& fallback_plain) {
    LyricsData data;
    if (title.empty()) return data;

    std::string q = title + (artist.empty() ? "" : (" " + artist));
    std::string url = "https://lrclib.net/api/search?q=" + http::url_encode(q);
    auto res = http::get(url, 5000);
    if (res.ok()) {
        try {
            auto arr = nlohmann::json::parse(res.body);
            if (arr.is_array()) {
                for (const auto& item : arr) {
                    LyricAlternative alt;
                    alt.title = item.value("trackName", "");
                    alt.artist = item.value("artistName", "");
                    alt.duration_sec = static_cast<int>(item.value("duration", 0.0));
                    alt.instrumental = item.value("instrumental", false);
                    if (item.contains("syncedLyrics") && item["syncedLyrics"].is_string()) {
                        alt.synced = parse_lrc(item["syncedLyrics"].get<std::string>());
                    }
                    if (item.contains("plainLyrics") && item["plainLyrics"].is_string()) {
                        alt.plain = split_plain_lines(item["plainLyrics"].get<std::string>());
                    }
                    if (!alt.synced.empty() || !alt.plain.empty() || alt.instrumental) {
                        data.alternatives.push_back(std::move(alt));
                    }
                    if (data.alternatives.size() >= 6) break;
                }
            }
        } catch (...) {}
    }

    if (!data.alternatives.empty()) {
        int best_idx = 0;
        if (duration_sec > 0) {
            int best_diff = 999999;
            for (size_t i = 0; i < data.alternatives.size(); ++i) {
                int bonus = data.alternatives[i].synced.empty() ? 500 : 0;
                int diff = std::abs(data.alternatives[i].duration_sec - duration_sec) + bonus;
                if (diff < best_diff) {
                    best_diff = diff;
                    best_idx = static_cast<int>(i);
                }
            }
        } else {
            for (size_t i = 0; i < data.alternatives.size(); ++i) {
                if (!data.alternatives[i].synced.empty()) {
                    best_idx = static_cast<int>(i);
                    break;
                }
            }
        }
        const auto& chosen = data.alternatives[best_idx];
        data.found = true;
        data.source = "lrclib";
        data.title = chosen.title;
        data.artist = chosen.artist;
        data.duration_sec = chosen.duration_sec;
        data.instrumental = chosen.instrumental;
        data.synced = chosen.synced;
        data.plain = chosen.plain;
        data.alt_index = best_idx;
        return data;
    }

    if (!fallback_plain.empty()) {
        data.found = true;
        data.source = "shazam";
        data.title = title;
        data.artist = artist;
        data.plain = split_plain_lines(fallback_plain);
    }
    return data;
}

LyricCueState LyricsService::compute_cue(const std::vector<LyricLine>& lines, int64_t position_ms) {
    LyricCueState st;
    if (lines.empty()) return st;
    int idx = -1;
    for (int i = 0; i < static_cast<int>(lines.size()); ++i) {
        if (lines[i].time_ms <= position_ms) idx = i;
        else break;
    }
    if (idx < 0) return st;
    st.line_index = idx;
    int64_t start_ms = lines[idx].time_ms;
    int64_t end_ms = (idx + 1 < static_cast<int>(lines.size())) ? lines[idx + 1].time_ms : (start_ms + 4000);
    int64_t span = std::max<int64_t>(400, end_ms - start_ms);
    st.line_progress = std::max(0.0, std::min(1.0, static_cast<double>(position_ms - start_ms) / static_cast<double>(span)));
    int n_chars = static_cast<int>(lines[idx].text.size());
    st.word_active_start = 0;
    st.word_active_end = std::max(0, std::min(n_chars, static_cast<int>(std::llround(st.line_progress * n_chars))));
    return st;
}

} // namespace songsync
