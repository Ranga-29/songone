#pragma once
#include <functional>
#include <string>
#include <vector>

namespace songsync {

class Downloader {
public:
    static constexpr double MAX_FETCH_BUDGET_S = 40.0;
    static constexpr double FAST_FETCH_BUDGET_S = 20.0;

    struct FetchResult {
        bool ok = false;
        std::string video_url;
        std::string error;
    };

    struct SearchEntry {
        std::string id;
        std::string title;
        std::string channel;
        bool channel_is_verified = false;
        int duration_s = 0;
        bool was_live = false;
    };

    static std::string normalized(const std::string& text);
    static bool has_forbidden_alternate(const std::string& extra, const std::string& expected_text);
    static std::vector<std::string> rank_candidates(const std::vector<SearchEntry>& entries,
                                                    const std::string& title, const std::string& artist,
                                                    int expected_duration_s, bool clean_only);
    static std::string ensure_ytdlp(const std::string& bin_dir, std::string* status_msg = nullptr);
    static FetchResult fetch(const std::string& direct_video_url, const std::string& title, const std::string& artist,
                             const std::string& target_path, const std::string& bin_dir,
                             bool fast_mode, bool clean_mode, int expected_duration_s,
                             const std::function<bool()>& is_active);
};

} // namespace songsync
