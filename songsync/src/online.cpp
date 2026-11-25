#include "online.hpp"
#include "fingerprint.hpp"
#include "http_client.hpp"

#include <nlohmann/json.hpp>
#include <algorithm>
#include <cctype>
#include <chrono>
#include <cmath>
#include <random>
#include <regex>

namespace songsync {

namespace {
std::string random_uuid() {
    static std::mt19937_64 rng{std::random_device{}()};
    uint64_t a = rng(), b = rng();
    char buf[40];
    std::snprintf(buf, sizeof(buf), "%08x-%04x-%04x-%04x-%012llx",
                  static_cast<unsigned>(a >> 32),
                  static_cast<unsigned>((a >> 16) & 0xFFFF),
                  static_cast<unsigned>((a & 0x0FFF) | 0x4000),
                  static_cast<unsigned>(((b >> 48) & 0x3FFF) | 0x8000),
                  static_cast<unsigned long long>(b & 0xFFFFFFFFFFFFULL));
    return buf;
}

std::string to_lower(std::string s) {
    for (char& c : s) c = static_cast<char>(std::tolower(static_cast<unsigned char>(c)));
    return s;
}

std::string upgrade_artwork(const std::string& raw) {
    if (raw.empty()) return "";
    static const std::regex re(R"((.*/)\d+x\d+([^/]*)$)");
    std::smatch m;
    if (std::regex_match(raw, m, re)) {
        return m[1].str() + "600x600" + m[2].str();
    }
    return raw;
}
} // namespace

bool OnlineTrack::same_song(const OnlineTrack& other) const {
    if (!key.empty() && !other.key.empty()) return key == other.key;
    return to_lower(title) == to_lower(other.title) && to_lower(artist) == to_lower(other.artist);
}

bool OnlineService::is_confident_match(int sample_ms, int match_count, double time_skew, double freq_skew) {
    if (match_count < 1 || !std::isfinite(time_skew) || !std::isfinite(freq_skew)) return false;
    if (sample_ms < 3500 && match_count == 1 && time_skew == 0.0 && freq_skew == 0.0) return false;
    if (sample_ms < 4000) {
        return std::abs(time_skew) <= 0.010 && std::abs(freq_skew) <= 0.010;
    }
    return std::abs(time_skew) <= 0.025 && std::abs(freq_skew) <= 0.025;
}

std::string OnlineService::canonical_video(const std::string& raw_url) {
    if (raw_url.empty()) return "";
    static const std::regex re(R"((?:v=|youtu\.be/|shorts/)([A-Za-z0-9_-]{11}))");
    std::smatch m;
    if (std::regex_search(raw_url, m, re)) {
        return "https://www.youtube.com/watch?v=" + m[1].str();
    }
    return "";
}

std::string OnlineService::strip_clean_brackets(const std::string& title) {
    static const std::regex bracket_re(R"(\s*[\(\[][^)\]]*(?:feat\.|ft\.|with|remix|deluxe|version|edit|radio|live|remaster|explicit|clean)[^)\]]*[\)\]])",
                                        std::regex::icase);
    std::string out = std::regex_replace(title, bracket_re, "");
    while (!out.empty() && std::isspace(static_cast<unsigned char>(out.back()))) out.pop_back();
    return out;
}

RecognitionResult OnlineService::recognize(const std::vector<int16_t>& samples_16k) {
    RecognitionResult result;
    std::string fp = OnlineFingerprint::encode(samples_16k);
    if (fp.empty()) return result;

    int sample_ms = static_cast<int>(samples_16k.size()) * 1000 / OnlineFingerprint::RATE;
    auto now_ms = std::chrono::duration_cast<std::chrono::milliseconds>(
        std::chrono::system_clock::now().time_since_epoch()).count();

    nlohmann::json payload = {
        {"signature", {{"uri", fp}, {"samplems", sample_ms}}},
        {"timestamp", now_ms},
        {"timezone", "UTC"},
        {"context", nlohmann::json::object()},
        {"geolocation", nlohmann::json::object()}
    };

    std::string url = "https://amp.shazam.com/discovery/v5/en/US/android/-/tag/" + random_uuid() + "/" + random_uuid() +
                      "?sync=true&webv3=true&sampling=true&connected=&shazamapiversion=v3&sharehub=true&video=v3";
    auto res = http::post_json(url, payload.dump(), 7000, {
        {"User-Agent", "Dalvik/2.1.0 (Linux; U; Android 13; Pixel 7 Build/TQ3A.230901.001)"},
        {"X-Shazam-Platform", "ANDROID"},
        {"X-Shazam-AppVersion", "14.18.0"}
    });
    if (!res.ok()) return result;

    try {
        auto ans = nlohmann::json::parse(res.body);
        if (!ans.contains("track") || !ans["track"].is_object()) return result;
        const auto& tr = ans["track"];
        std::string title = tr.value("title", "");
        std::string artist = tr.value("subtitle", "");
        if (title.empty()) return result;

        int match_count = 0;
        double time_skew = 0.0, freq_skew = 0.0, offset_sec = -1.0;
        if (ans.contains("matches") && ans["matches"].is_array() && !ans["matches"].empty()) {
            match_count = static_cast<int>(ans["matches"].size());
            const auto& first = ans["matches"][0];
            time_skew = first.value("timeskew", 0.0);
            freq_skew = first.value("frequencyskew", 0.0);
            if (first.contains("offset") && first["offset"].is_number()) {
                offset_sec = first["offset"].get<double>();
            }
        }

        OnlineTrack parsed;
        parsed.title = title;
        parsed.artist = artist;
        parsed.key = tr.value("key", "");
        parsed.explicit_flag = tr.value("explicit", false);
        if (tr.contains("hub") && tr["hub"].is_object()) {
            parsed.explicit_flag = parsed.explicit_flag || tr["hub"].value("explicit", false);
        }
        if (tr.contains("images") && tr["images"].is_object()) {
            const auto& imgs = tr["images"];
            std::string art = imgs.value("coverarthq", "");
            if (art.empty()) art = imgs.value("coverart", "");
            parsed.artwork_url = upgrade_artwork(art);
        }
        if (tr.contains("sections") && tr["sections"].is_array()) {
            for (const auto& sec : tr["sections"]) {
                std::string stype = sec.value("type", "");
                if (stype == "VIDEO" && sec.contains("youtubeurl")) {
                    const auto& yt = sec["youtubeurl"];
                    if (yt.contains("actions") && yt["actions"].is_array()) {
                        for (const auto& act : yt["actions"]) {
                            std::string cv = canonical_video(act.value("uri", ""));
                            if (!cv.empty()) {
                                parsed.video_url = cv;
                                break;
                            }
                        }
                    }
                } else if (stype == "SONG" && sec.contains("metadata") && sec["metadata"].is_array()) {
                    for (const auto& md : sec["metadata"]) {
                        std::string md_t = md.value("title", "");
                        if (md_t == "Album" && parsed.album.empty()) parsed.album = md.value("text", "");
                        if (md_t == "Released" && parsed.released.empty()) parsed.released = md.value("text", "");
                    }
                } else if (stype == "LYRICS" && sec.contains("text") && sec["text"].is_array()) {
                    std::string lyr;
                    for (const auto& line : sec["text"]) {
                        if (line.is_string()) {
                            if (!lyr.empty()) lyr += '\n';
                            lyr += line.get<std::string>();
                        }
                    }
                    parsed.fallback_lyrics = std::move(lyr);
                }
            }
        }

        result.found = true;
        result.track = std::move(parsed);
        result.match_count = match_count;
        result.time_skew = time_skew;
        result.freq_skew = freq_skew;
        result.offset_seconds = offset_sec;
        result.confident = is_confident_match(sample_ms, match_count, time_skew, freq_skew);
    } catch (...) {}
    return result;
}

std::vector<SearchCandidate> OnlineService::search_tracks(const std::string& query, int limit) {
    std::vector<SearchCandidate> out;
    if (query.empty()) return out;
    std::string url = "https://itunes.apple.com/search?media=music&entity=song&limit=" +
                      std::to_string(std::max(1, std::min(25, limit))) + "&term=" + http::url_encode(query);
    auto res = http::get(url, 5000);
    if (res.ok()) {
        try {
            auto j = nlohmann::json::parse(res.body);
            if (j.contains("results") && j["results"].is_array()) {
                for (const auto& item : j["results"]) {
                    SearchCandidate c;
                    c.track.title = item.value("trackName", "");
                    c.track.artist = item.value("artistName", "");
                    c.track.album = item.value("collectionName", "");
                    c.track.key = "itunes:" + std::to_string(item.value("trackId", 0LL));
                    c.track.artwork_url = upgrade_artwork(item.value("artworkUrl100", ""));
                    c.track.released = item.value("releaseDate", "").substr(0, 4);
                    c.duration_ms = item.value("trackTimeMillis", 0);
                    c.explicit_flag = item.value("trackExplicitness", "") == "explicit";
                    c.track.explicit_flag = c.explicit_flag;
                    if (!c.track.title.empty()) out.push_back(std::move(c));
                }
            }
        } catch (...) {}
    }
    return out;
}

bool OnlineService::is_track_explicit_lookup(const std::string& title, const std::string& artist) {
    if (title.empty()) return false;
    std::string cleaned_title = strip_clean_brackets(title);
    std::string q = cleaned_title + (artist.empty() ? "" : (" " + artist));
    auto res = http::get("https://itunes.apple.com/search?media=music&entity=song&limit=5&term=" + http::url_encode(q), 2500);
    if (!res.ok()) return false;
    try {
        auto j = nlohmann::json::parse(res.body);
        if (j.contains("results") && j["results"].is_array()) {
            std::string low_t = to_lower(cleaned_title);
            for (const auto& item : j["results"]) {
                std::string t = to_lower(item.value("trackName", ""));
                if (t.find(low_t) != std::string::npos || low_t.find(t) != std::string::npos) {
                    if (item.value("trackExplicitness", "") == "explicit") return true;
                }
            }
        }
    } catch (...) {}
    return false;
}

} // namespace songsync
