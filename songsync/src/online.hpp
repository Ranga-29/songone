#pragma once
#include <cstdint>
#include <string>
#include <vector>

namespace songsync {

struct OnlineTrack {
    std::string title;
    std::string artist;
    std::string key;
    std::string video_url;
    std::string fallback_lyrics;
    std::string artwork_url;
    std::string album;
    std::string released;
    bool explicit_flag = false;

    std::string display_name() const {
        return artist.empty() ? title : (title + " · " + artist);
    }

    bool same_song(const OnlineTrack& other) const;
};

struct RecognitionResult {
    bool found = false;
    OnlineTrack track;
    int match_count = 0;
    double time_skew = 0.0;
    double freq_skew = 0.0;
    bool confident = false;
    double offset_seconds = -1.0;
};

struct SearchCandidate {
    OnlineTrack track;
    int duration_ms = 0;
    bool explicit_flag = false;
};

class OnlineService {
public:
    static bool is_confident_match(int sample_ms, int match_count, double time_skew, double freq_skew);
    static RecognitionResult recognize(const std::vector<int16_t>& samples_16k);
    static std::vector<SearchCandidate> search_tracks(const std::string& query, int limit = 12);
    static bool is_track_explicit_lookup(const std::string& title, const std::string& artist);
    static std::string canonical_video(const std::string& raw_url);
    static std::string strip_clean_brackets(const std::string& title);
};

} // namespace songsync
