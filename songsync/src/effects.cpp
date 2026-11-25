#include "effects.hpp"
#include <algorithm>
#include <cmath>

namespace songsync {

namespace {
constexpr double PI = 3.14159265358979323846;
}

const char* audio_mode_label(AudioMode m) {
    switch (m) {
        case AudioMode::Normal: return "Normal";
        case AudioMode::BassFocus: return "Bass Focus";
        case AudioMode::TrebleFocus: return "Treble Focus";
        case AudioMode::VocalFocus: return "Vocals Only";
    }
    return "Normal";
}

const char* audio_mode_name(AudioMode m) {
    switch (m) {
        case AudioMode::Normal: return "NORMAL";
        case AudioMode::BassFocus: return "BASS_FOCUS";
        case AudioMode::TrebleFocus: return "TREBLE_FOCUS";
        case AudioMode::VocalFocus: return "VOCAL_FOCUS";
    }
    return "NORMAL";
}

AudioMode audio_mode_from_name(const std::string& name) {
    if (name == "BASS_FOCUS" || name == "BassFocus") return AudioMode::BassFocus;
    if (name == "TREBLE_FOCUS" || name == "TrebleFocus") return AudioMode::TrebleFocus;
    if (name == "VOCAL_FOCUS" || name == "VocalFocus") return AudioMode::VocalFocus;
    return AudioMode::Normal;
}

const char* channel_routing_label(ChannelRoutingMode m) {
    switch (m) {
        case ChannelRoutingMode::Stereo: return "Stereo (L/R)";
        case ChannelRoutingMode::LeftOnly: return "Left channel only";
        case ChannelRoutingMode::RightOnly: return "Right channel only";
        case ChannelRoutingMode::MonoLeft: return "Mono (Left -> Both)";
        case ChannelRoutingMode::MonoRight: return "Mono (Right -> Both)";
    }
    return "Stereo (L/R)";
}

const char* channel_routing_name(ChannelRoutingMode m) {
    switch (m) {
        case ChannelRoutingMode::Stereo: return "STEREO";
        case ChannelRoutingMode::LeftOnly: return "LEFT_ONLY";
        case ChannelRoutingMode::RightOnly: return "RIGHT_ONLY";
        case ChannelRoutingMode::MonoLeft: return "MONO_LEFT";
        case ChannelRoutingMode::MonoRight: return "MONO_RIGHT";
    }
    return "STEREO";
}

ChannelRoutingMode channel_routing_from_name(const std::string& name) {
    if (name == "LEFT_ONLY") return ChannelRoutingMode::LeftOnly;
    if (name == "RIGHT_ONLY") return ChannelRoutingMode::RightOnly;
    if (name == "MONO_LEFT") return ChannelRoutingMode::MonoLeft;
    if (name == "MONO_RIGHT") return ChannelRoutingMode::MonoRight;
    return ChannelRoutingMode::Stereo;
}

void apply_channel_routing(float* interleaved_stereo, int frames, ChannelRoutingMode mode) {
    if (!interleaved_stereo || frames <= 0 || mode == ChannelRoutingMode::Stereo) return;
    for (int f = 0; f < frames; ++f) {
        float l = interleaved_stereo[f * 2];
        float r = interleaved_stereo[f * 2 + 1];
        switch (mode) {
            case ChannelRoutingMode::LeftOnly: interleaved_stereo[f * 2 + 1] = 0.0f; break;
            case ChannelRoutingMode::RightOnly: interleaved_stereo[f * 2] = 0.0f; break;
            case ChannelRoutingMode::MonoLeft: interleaved_stereo[f * 2 + 1] = l; break;
            case ChannelRoutingMode::MonoRight: interleaved_stereo[f * 2] = r; break;
            case ChannelRoutingMode::Stereo: break;
        }
    }
}

FadeEnvelope::FadeEnvelope(int sample_rate, double fade_in_ms, double fade_out_ms) {
    int rate = std::max(8000, sample_rate);
    fade_in_samples_ = std::max(1, static_cast<int>(std::llround(rate * fade_in_ms / 1000.0)));
    fade_out_samples_ = std::max(1, static_cast<int>(std::llround(rate * fade_out_ms / 1000.0)));
    start_fade_in();
}

void FadeEnvelope::start_fade_in() {
    start_gain_ = gain_;
    target_gain_ = 1.0;
    total_samples_ = fade_in_samples_;
    remaining_samples_ = fade_in_samples_;
}

void FadeEnvelope::start_fade_out() {
    start_gain_ = gain_;
    target_gain_ = 0.0;
    total_samples_ = fade_out_samples_;
    remaining_samples_ = fade_out_samples_;
}

double FadeEnvelope::next_sample_gain() {
    if (remaining_samples_ <= 0) return gain_;
    int done = (total_samples_ - remaining_samples_) + 1;
    double progress = std::min(1.0, std::max(0.0, static_cast<double>(done) / total_samples_));
    double taper = 0.5 * (1.0 - std::cos(PI * progress));
    remaining_samples_--;
    gain_ = remaining_samples_ > 0 ? start_gain_ + (target_gain_ - start_gain_) * taper : target_gain_;
    return gain_;
}

BiquadShelfFilter::BiquadShelfFilter(AudioMode initial_mode, int sample_rate, int channels)
    : sample_rate_(std::max(8000, sample_rate)), channels_(std::max(1, channels)) {
    for (int s = 0; s < STAGES; ++s) {
        z1_[s].assign(channels_, 0.0);
        z2_[s].assign(channels_, 0.0);
    }
    env_alpha_ = 1.0 - std::exp(-1.0 / (0.020 * sample_rate_));
    set_mode(initial_mode);
}

void BiquadShelfFilter::set_identity(int stage) {
    b0_[stage] = 1.0; b1_[stage] = 0.0; b2_[stage] = 0.0; a1_[stage] = 0.0; a2_[stage] = 0.0;
}

void BiquadShelfFilter::set_low_pass(int stage, double fc, double q) {
    double w0 = 2.0 * PI * std::min(fc, sample_rate_ * 0.45) / sample_rate_;
    double cos_w0 = std::cos(w0);
    double alpha = std::sin(w0) / (2.0 * q);
    double a0 = 1.0 + alpha;
    double c0 = (1.0 - cos_w0) * 0.5;
    b0_[stage] = c0 / a0;
    b1_[stage] = (1.0 - cos_w0) / a0;
    b2_[stage] = c0 / a0;
    a1_[stage] = (-2.0 * cos_w0) / a0;
    a2_[stage] = (1.0 - alpha) / a0;
}

void BiquadShelfFilter::set_high_pass(int stage, double fc, double q) {
    double w0 = 2.0 * PI * std::min(fc, sample_rate_ * 0.45) / sample_rate_;
    double cos_w0 = std::cos(w0);
    double alpha = std::sin(w0) / (2.0 * q);
    double a0 = 1.0 + alpha;
    double c0 = (1.0 + cos_w0) * 0.5;
    b0_[stage] = c0 / a0;
    b1_[stage] = -(1.0 + cos_w0) / a0;
    b2_[stage] = c0 / a0;
    a1_[stage] = (-2.0 * cos_w0) / a0;
    a2_[stage] = (1.0 - alpha) / a0;
}

void BiquadShelfFilter::set_low_shelf(int stage, double fc, double gain_db, double slope) {
    double a_gain = std::pow(10.0, gain_db / 40.0);
    double w0 = 2.0 * PI * std::min(fc, sample_rate_ * 0.42) / sample_rate_;
    double cos_w0 = std::cos(w0);
    double sin_w0 = std::sin(w0);
    double alpha = sin_w0 / 2.0 * std::sqrt((a_gain + 1.0 / a_gain) * (1.0 / slope - 1.0) + 2.0);
    double two_sqrt_alpha = 2.0 * std::sqrt(a_gain) * alpha;
    double a0 = (a_gain + 1.0) + (a_gain - 1.0) * cos_w0 + two_sqrt_alpha;
    b0_[stage] = a_gain * ((a_gain + 1.0) - (a_gain - 1.0) * cos_w0 + two_sqrt_alpha) / a0;
    b1_[stage] = 2.0 * a_gain * ((a_gain - 1.0) - (a_gain + 1.0) * cos_w0) / a0;
    b2_[stage] = a_gain * ((a_gain + 1.0) - (a_gain - 1.0) * cos_w0 - two_sqrt_alpha) / a0;
    a1_[stage] = -2.0 * ((a_gain - 1.0) + (a_gain + 1.0) * cos_w0) / a0;
    a2_[stage] = ((a_gain + 1.0) + (a_gain - 1.0) * cos_w0 - two_sqrt_alpha) / a0;
}

void BiquadShelfFilter::set_high_shelf(int stage, double fc, double gain_db, double slope) {
    double a_gain = std::pow(10.0, gain_db / 40.0);
    double w0 = 2.0 * PI * std::min(fc, sample_rate_ * 0.42) / sample_rate_;
    double cos_w0 = std::cos(w0);
    double sin_w0 = std::sin(w0);
    double alpha = sin_w0 / 2.0 * std::sqrt((a_gain + 1.0 / a_gain) * (1.0 / slope - 1.0) + 2.0);
    double two_sqrt_alpha = 2.0 * std::sqrt(a_gain) * alpha;
    double a0 = (a_gain + 1.0) - (a_gain - 1.0) * cos_w0 + two_sqrt_alpha;
    b0_[stage] = a_gain * ((a_gain + 1.0) + (a_gain - 1.0) * cos_w0 + two_sqrt_alpha) / a0;
    b1_[stage] = -2.0 * a_gain * ((a_gain - 1.0) + (a_gain + 1.0) * cos_w0) / a0;
    b2_[stage] = a_gain * ((a_gain + 1.0) + (a_gain - 1.0) * cos_w0 - two_sqrt_alpha) / a0;
    a1_[stage] = 2.0 * ((a_gain - 1.0) - (a_gain + 1.0) * cos_w0) / a0;
    a2_[stage] = ((a_gain + 1.0) - (a_gain - 1.0) * cos_w0 - two_sqrt_alpha) / a0;
}

void BiquadShelfFilter::set_mode(AudioMode next) {
    std::lock_guard<std::mutex> lock(mu_);
    if (next == mode_ && b0_[0] != 0.0) return;
    mode_ = next;
    for (int s = 0; s < STAGES; ++s) {
        std::fill(z1_[s].begin(), z1_[s].end(), 0.0);
        std::fill(z2_[s].begin(), z2_[s].end(), 0.0);
    }
    mid_energy_ = 0.0;
    side_energy_ = 0.0;
    center_gain_ = 1.0;
    if (next == AudioMode::Normal) {
        for (int s = 0; s < STAGES; ++s) set_identity(s);
        headroom_ = 1.0;
    } else if (next == AudioMode::BassFocus) {
        set_low_pass(0, 240.0, 0.7071);
        set_low_pass(1, 280.0, 0.85);
        set_low_shelf(2, 110.0, 6.0, 0.85);
        headroom_ = 0.72;
    } else if (next == AudioMode::TrebleFocus) {
        set_high_pass(0, 2100.0, 0.7071);
        set_high_pass(1, 2300.0, 0.85);
        set_high_shelf(2, 3800.0, 5.5, 0.85);
        headroom_ = 0.82;
    } else {
        set_high_pass(0, 320.0, 0.7071);
        set_high_pass(1, 340.0, 0.85);
        set_low_pass(2, 3400.0, 0.7071);
        headroom_ = 1.35;
    }
}

AudioMode BiquadShelfFilter::mode() const {
    std::lock_guard<std::mutex> lock(mu_);
    return mode_;
}

double BiquadShelfFilter::soft_limit(double sample) {
    double a = std::abs(sample);
    if (a <= 29000.0) return sample;
    double excess = (a - 29000.0) / 3767.0;
    double limited = 29000.0 + 3767.0 * (excess / (1.0 + excess));
    return sample >= 0.0 ? limited : -limited;
}

double BiquadShelfFilter::run_stages(double x, int channel) {
    double y = x;
    for (int s = 0; s < STAGES; ++s) {
        double out = b0_[s] * y + z1_[s][channel];
        z1_[s][channel] = b1_[s] * y - a1_[s] * out + z2_[s][channel];
        z2_[s][channel] = b2_[s] * y - a2_[s] * out;
        y = out;
    }
    return soft_limit(y);
}

double BiquadShelfFilter::process_sample(double sample, int channel) {
    std::lock_guard<std::mutex> lock(mu_);
    if (mode_ == AudioMode::Normal || channel < 0 || channel >= channels_) return sample;
    return run_stages(sample * headroom_, channel);
}

void BiquadShelfFilter::process_stereo_frame(double left, double right, double& out_l, double& out_r) {
    std::lock_guard<std::mutex> lock(mu_);
    if (mode_ == AudioMode::Normal || channels_ < 2) {
        out_l = (mode_ == AudioMode::Normal) ? left : run_stages(left * headroom_, 0);
        out_r = (mode_ == AudioMode::Normal) ? right : (channels_ >= 2 ? run_stages(right * headroom_, 1) : out_l);
        return;
    }
    if (mode_ == AudioMode::VocalFocus) {
        double mid = 0.5 * (left + right);
        double side = 0.5 * (left - right);
        double band_mid = run_stages(mid * headroom_, 0);
        double band_side = run_stages(side * headroom_, 1);
        mid_energy_ += env_alpha_ * (band_mid * band_mid - mid_energy_);
        side_energy_ += env_alpha_ * (band_side * band_side - side_energy_);
        double target = (mid_energy_ + 1e-3) / (mid_energy_ + 1.8 * side_energy_ + 1e-3);
        double clamped = std::max(0.18, std::min(1.0, target));
        center_gain_ += env_alpha_ * (clamped - center_gain_);
        double vocal = soft_limit(band_mid * center_gain_);
        out_l = vocal;
        out_r = vocal;
        return;
    }
    out_l = run_stages(left * headroom_, 0);
    out_r = run_stages(right * headroom_, 1);
}

} // namespace songsync
