#pragma once
#include <cstdint>
#include <string>
#include <vector>

namespace songsync {

class ChromaIndex {
public:
    struct Hit {
        int start_sample = 0;
        double cosine = 0.0;
    };

    int num_frames = 0;
    static ChromaIndex build(const std::vector<float>& pcm_6k);
    std::vector<Hit> search_top_k(const std::vector<float>& query_6k, int k, double min_cosine, int min_sep_samples) const;

private:
    static constexpr int FRAME = 1024;
    static constexpr int HOP = 512;
    std::vector<float> chroma_frames_; // num_frames * 12
    static std::vector<float> extract_chroma(const std::vector<float>& pcm_6k, int& out_frames);
};

class SongIdentityTracker {
public:
    static constexpr int64_t MIN_UNMATCHED_FOR_SWITCH_MS = 4000;

    void confirm(const std::string& key, int64_t now_ms);
    void on_local_match(int64_t now_ms);
    void reset();
    const std::string& confirmed_key() const { return confirmed_key_; }
    const std::string& candidate_key() const { return candidate_key_; }
    bool observe_candidate(const std::string& key, double confidence, int64_t now_ms, bool fast_mode);
    int64_t next_check_delay_ms(int64_t ms_since_real, bool audible_external, bool fast_mode, bool short_track) const;

private:
    std::string confirmed_key_;
    std::string candidate_key_;
    int candidate_hits_ = 0;
    int64_t confirmed_at_ms_ = 0;
    int64_t last_local_match_ms_ = 0;
};

} // namespace songsync
