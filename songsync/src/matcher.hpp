#pragma once
#include <cstdint>
#include <string>
#include <vector>

namespace songsync {

class Matcher {
public:
    static constexpr int RATE = 6000;
    static constexpr int MAX_SAMPLES = 12 * 60 * RATE;
    static constexpr int TRACK_RADIUS = RATE / 8;

    struct Hit {
        int start = 0;
        double score = 0.0;
        std::string method;
    };

    struct Profile {
        int start = 0;
        std::vector<double> scores;
    };

    struct SignalQuality {
        double rms = 0.0;
        double dbfs = -180.0;
        double noise_floor_rms = 0.0;
        double snr_db = 0.0;
        double crest_factor = 0.0;
        bool usable = false;
        bool is_silence = true;

        double normalized_score() const;
    };

    struct VersionVerdict {
        bool compatible = false;
        std::string status;
        std::string reason;
        int offset_sample = 0;
        double score = 0.0;
        double consistency_ms = 0.0;
        bool ambiguous_position = false;
    };

    explicit Matcher(std::vector<float> reference);

    const std::vector<float>& reference() const { return reference_; }
    void warmup_landmarks_async();

    static SignalQuality evaluate_signal(const float* samples, size_t len, int sample_rate);
    static void fft(std::vector<float>& re, std::vector<float>& im, bool inverse);
    static int next_pow2(int value);

    bool locate_landmarks_only(const std::vector<float>& query, Hit& out);
    bool locate(const std::vector<float>& query, Hit& out);
    bool track(const std::vector<float>& query, int expected, int radius, Hit& out);
    bool track_wide(const std::vector<float>& query, int expected, int radius, Hit& out);
    bool track_near(const std::vector<float>& query, int expected, int radius, Hit& out, double min_score = 0.24);
    bool track_range(const std::vector<float>& query, int min_sample, int max_sample, const std::string& method,
                     Hit& out, double min_score = 0.30, double min_ratio = 1.15);

    std::vector<Hit> locate_candidates(const std::vector<float>& query, int max_candidates, bool allow_coarse_fallback = true);
    bool disambiguate_candidates(const std::vector<float>& next_query, const std::vector<Hit>& prior,
                                 int delta_samples, int tol_samples, Hit& out);

    bool locate_with_concert_tempo_tolerance(const std::vector<float>& query, int expected_sample, Hit& out);
    bool track_tempo_warped_range(const std::vector<float>& query, int min_sample, int max_sample,
                                  const std::string& method, double min_score, Hit& out);
    bool locate_best_effort(const std::vector<float>& query, int expected_hint_sample, Hit& out);
    VersionVerdict verify_candidate_audio(const std::vector<float>& mic6k, double shazam_offset_sec, const std::string& version_kind);

private:
    static constexpr int LM_FFT = 1024;
    static constexpr int LM_HOP = 256;
    static constexpr int LM_BINS = LM_FFT / 2;
    static constexpr int PEAK_TIME_RADIUS = 4;
    static constexpr int PEAK_FREQ_RADIUS = 5;
    static constexpr float PEAK_FLOOR_RATIO = 0.0017782794f; // 10^(-55/20)
    static constexpr float FRAME_FLOOR_RATIO = 0.063095734f; // 10^(-24/20)
    static constexpr int MIN_DELTA = 1;
    static constexpr int MAX_DELTA = 64;
    static constexpr int FANOUT = 8;
    static constexpr int MIN_LANDMARK_VOTES = 10;
    static constexpr int MAX_LANDMARK_CANDIDATES = 8;

    std::vector<float> reference_;
    bool indexed_ = false;
    bool landmarks_indexed_ = false;
    bool coarse_indexed_ = false;

    std::vector<double> ref_sum_;
    std::vector<double> ref_squares_;
    std::vector<double> ref_coarse_sum_;
    std::vector<double> ref_coarse_squares_;
    std::vector<float> ref_coarse_;

    std::vector<int32_t> table_hash_;
    std::vector<int32_t> table_start_;
    std::vector<int32_t> table_count_;
    std::vector<int32_t> landmark_frames_;

    void ensure_stats();
    void ensure_landmark_index();
    void ensure_coarse_index();
    void build_landmark_index();
    int lookup_slot(int32_t hash) const;

    static std::vector<uint64_t> extract_landmarks(const std::vector<float>& samples);
    static std::vector<float> downsample_2x(const std::vector<float>& src, int phase);
    static std::vector<float> high_pass_rumble(const std::vector<float>& src);
    static std::vector<float> resample_linear(const std::vector<float>& src, double speed_ratio);
    static double center(std::vector<float>& samples);
    static double score(double dot, double energy, double sum, double squares, int count);

    bool locate_by_landmarks(const std::vector<float>& centered_query, double energy, Hit& out);
    bool locate_by_sub_excerpts(const std::vector<float>& raw_query, Hit& out);
    bool align_local(const std::vector<float>& centered_query, double energy, int expected, int radius,
                     const std::string& method, Hit& out);
    std::vector<double> correlate_coarse_phase(const std::vector<float>& raw_query, int phase);
    bool evaluate_coarse_scores(const std::vector<double>& scores0, const std::vector<double>& scores1,
                                int query_len, double min_score, double min_ratio, const std::string& method, Hit& out);
    bool correlate_coarse(const std::vector<float>& raw_query, double min_score, double min_ratio,
                          const std::string& method, bool check_odd_on_miss, Hit& out);
    std::vector<double> correlate_range(const std::vector<float>& centered_query, double energy, int low, int high);
    std::vector<double> correlate_range_filtered(const std::vector<float>& raw_query, int low, int high);

    bool pick_track_peak(const std::vector<double>& scores, int low, int high, double min_score, int sep_samples,
                         double ratio_low, double mid_cap, double ratio_mid, const std::string& method, Hit& out);
    bool pick_near_peak(const std::vector<double>& scores, int low, int expected, double min_score,
                        const std::string& method, Hit& out);
    bool align_range_best(const std::vector<float>& centered_query, double energy, int low, int high,
                          const std::string& method, double min_score, double min_ratio, Hit& out);
    bool align_range_best_filtered(const std::vector<float>& raw_query, int low, int high,
                                   const std::string& method, double min_score, double min_ratio, Hit& out);
    static void insert_candidate(std::vector<Hit>& found, int max_candidates, const Hit& item, int min_sep);
};

} // namespace songsync
