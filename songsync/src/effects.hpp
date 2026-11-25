#pragma once
#include <cstdint>
#include <mutex>
#include <string>
#include <vector>

namespace songsync {

enum class AudioMode {
    Normal,
    BassFocus,
    TrebleFocus,
    VocalFocus
};

const char* audio_mode_label(AudioMode m);
AudioMode audio_mode_from_name(const std::string& name);
const char* audio_mode_name(AudioMode m);

enum class ChannelRoutingMode {
    Stereo,
    LeftOnly,
    RightOnly,
    MonoLeft,
    MonoRight
};

const char* channel_routing_label(ChannelRoutingMode m);
ChannelRoutingMode channel_routing_from_name(const std::string& name);
const char* channel_routing_name(ChannelRoutingMode m);
void apply_channel_routing(float* interleaved_stereo, int frames, ChannelRoutingMode mode);

class FadeEnvelope {
public:
    FadeEnvelope(int sample_rate = 48000, double fade_in_ms = 180.0, double fade_out_ms = 120.0);

    double current_gain() const { return gain_; }
    bool is_settled_silent() const { return target_gain_ <= 0.0 && remaining_samples_ == 0 && gain_ <= 1e-5; }
    void start_fade_in();
    void start_fade_out();
    double next_sample_gain();

private:
    int fade_in_samples_ = 1;
    int fade_out_samples_ = 1;
    double gain_ = 0.0;
    double start_gain_ = 0.0;
    double target_gain_ = 1.0;
    int total_samples_ = 1;
    int remaining_samples_ = 0;
};

class BiquadShelfFilter {
public:
    BiquadShelfFilter(AudioMode initial_mode, int sample_rate, int channels);
    void set_mode(AudioMode next);
    AudioMode mode() const;
    double process_sample(double sample, int channel);
    void process_stereo_frame(double left, double right, double& out_l, double& out_r);

private:
    static constexpr int STAGES = 3;
    int sample_rate_;
    int channels_;
    AudioMode mode_ = AudioMode::Normal;
    double b0_[STAGES]{};
    double b1_[STAGES]{};
    double b2_[STAGES]{};
    double a1_[STAGES]{};
    double a2_[STAGES]{};
    std::vector<double> z1_[STAGES];
    std::vector<double> z2_[STAGES];
    double headroom_ = 1.0;
    double env_alpha_ = 0.0;
    double mid_energy_ = 0.0;
    double side_energy_ = 0.0;
    double center_gain_ = 1.0;
    mutable std::mutex mu_;

    void set_identity(int stage);
    void set_low_pass(int stage, double fc, double q);
    void set_high_pass(int stage, double fc, double q);
    void set_low_shelf(int stage, double fc, double gain_db, double slope);
    void set_high_shelf(int stage, double fc, double gain_db, double slope);
    double run_stages(double x, int channel);
    static double soft_limit(double sample);
};

} // namespace songsync
