#pragma once
#include <cstdint>
#include <map>
#include <string>
#include <vector>

namespace songsync {

class AdaptiveEchoCanceller {
public:
    static constexpr int DEFAULT_TAPS = 192;
    static constexpr double MU = 0.35;
    static constexpr double REG = 1e-4;
    static constexpr double MIN_REF_RMS = 5e-4;

    struct Result {
        std::vector<float> residual;
        bool active = false;
        double erle_db = 0.0;
    };

    explicit AdaptiveEchoCanceller(int taps = DEFAULT_TAPS);
    void reset();
    Result cancel(const std::vector<float>& mic_6k, const std::vector<float>& ref_6k);

private:
    int taps_;
    std::vector<double> weights_;
    std::vector<double> ref_hist_;
};

class DeviceCalibration {
public:
    struct Profile {
        std::string key;
        double offset_ms = 0.0;
        int sample_count = 0;
        bool usable = false;
        std::vector<double> recent_ms;

        bool record_measurement(double residual_ms, bool trusted, double score, double id_conf, bool sig_usable);
        int effective_offset_ms() const;
    };

    Profile& get_or_create(const std::string& device_label, int sample_rate, bool low_latency, const std::string& audio_mode);
    const Profile* find(const std::string& device_label, int sample_rate, bool low_latency, const std::string& audio_mode) const;
    void load_json(const std::string& raw);
    std::string to_json() const;

private:
    std::map<std::string, Profile> profiles_;
    static std::string make_key(const std::string& device_label, int sample_rate, bool low_latency, const std::string& audio_mode);
};

class SelfPlaybackGuard {
public:
    static bool is_self_echo(double candidate_ms, double playing_ms, double tolerance_ms = 420.0);
};

class SpeakerSync {
public:
    static double measure_alignment(const std::vector<float>& a, const std::vector<float>& b, int& out_lag_samples);
    static double measure_echo_probe(const std::vector<float>& mic_6k, const std::vector<float>& playback_ref_6k,
                                     int& out_offset_ms, double min_corr = 0.22);
};

} // namespace songsync
