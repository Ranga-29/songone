#include "recognition.hpp"
#include <algorithm>
#include <cmath>

namespace songsync {

std::string recognition_phase_label(RecognitionPhase phase) {
    switch (phase) {
        case RecognitionPhase::Listening: return "Listening…";
        case RecognitionPhase::Identifying: return "Identifying song…";
        case RecognitionPhase::CandidateFound: return "Found a candidate · confirming…";
        case RecognitionPhase::Verifying: return "Verifying match…";
        case RecognitionPhase::Confirmed: return "Song confirmed";
        case RecognitionPhase::Unsure: return "Signal unclear · listening longer…";
        case RecognitionPhase::Rechecking: return "Rechecking with fresh audio…";
        case RecognitionPhase::NoMatch: return "No song match found";
        case RecognitionPhase::Error: return "Recognition error";
    }
    return "Listening…";
}

bool RecognitionEvidence::agrees(const std::string& key1, double offset1_sec, int64_t clip_start1_ns,
                                 const std::string& key2, double offset2_sec, int64_t clip_start2_ns) {
    if (key1.empty() || key1 != key2) return false;
    if (std::isfinite(offset1_sec) && std::isfinite(offset2_sec) &&
        offset1_sec >= 0.0 && offset2_sec >= 0.0 && clip_start1_ns > 0 && clip_start2_ns > 0) {
        double observed_diff = offset2_sec - offset1_sec;
        double elapsed_diff = static_cast<double>(clip_start2_ns - clip_start1_ns) / 1'000'000'000.0;
        return std::abs(observed_diff - elapsed_diff) <= MAX_OFFSET_DRIFT_SEC;
    }
    return true;
}

namespace {
std::vector<int16_t> prepare_clip_impl(const std::vector<int16_t>& raw, double noise_floor_rms, bool high_pass_bass) {
    if (raw.empty()) return raw;
    std::vector<int16_t> filtered;
    const std::vector<int16_t>* src = &raw;
    if (high_pass_bass && raw.size() >= 64) {
        filtered.resize(raw.size());
        constexpr double b0 = 0.94335, b1 = -1.88671, b2 = 0.94335;
        constexpr double a1 = -1.88349, a2 = 0.88992;
        double x1 = raw[0], x2 = raw[0];
        double y1 = 0.0, y2 = 0.0;
        for (size_t i = 0; i < raw.size(); ++i) {
            double x0 = raw[i];
            double y0 = b0 * x0 + b1 * x1 + b2 * x2 - a1 * y1 - a2 * y2;
            x2 = x1;
            x1 = x0;
            y2 = y1;
            y1 = y0;
            filtered[i] = static_cast<int16_t>(std::max(-32767.0, std::min(32767.0, std::round(y0))));
        }
        src = &filtered;
    }
    double sum = 0.0;
    for (int16_t s : *src) sum += s;
    double mean = sum / static_cast<double>(src->size());
    double sum_sq = 0.0, peak = 0.0;
    for (int16_t s : *src) {
        double c = s - mean;
        sum_sq += c * c;
        peak = std::max(peak, std::abs(c));
    }
    double rms = std::sqrt(sum_sq / static_cast<double>(src->size()));
    double rms_norm = rms / 32768.0;
    bool has_noise = std::isfinite(noise_floor_rms) && noise_floor_rms > 0.0;
    bool low_snr = has_noise && rms_norm < 2.0 * noise_floor_rms;
    double max_gain = low_snr ? 12.0 : (peak < 500.0 ? 128.0 : (peak < 2000.0 ? 48.0 : 24.0));
    double gain = (rms > 2.5 && peak > 0.0 && peak < 14000.0)
        ? std::min(max_gain, 18000.0 / peak)
        : 1.0;
    if (!high_pass_bass && std::abs(mean) < 1.0 && gain <= 1.01) return *src;

    std::vector<int16_t> out(src->size());
    constexpr double knee = 26000.0;
    constexpr double headroom = 32767.0 - knee;
    for (size_t i = 0; i < src->size(); ++i) {
        double v = ((*src)[i] - mean) * gain;
        double av = std::abs(v);
        if (av > knee && headroom > 1.0) {
            double excess = (av - knee) / headroom;
            v = std::copysign(knee + headroom * std::tanh(excess), v);
        }
        out[i] = static_cast<int16_t>(std::max(-32767.0, std::min(32767.0, std::round(v))));
    }
    return out;
}
} // namespace

std::vector<int16_t> prepare_lookup_clip(const std::vector<int16_t>& raw, double noise_floor_rms) {
    return prepare_clip_impl(raw, noise_floor_rms, false);
}

std::vector<int16_t> prepare_concert_lookup_clip(const std::vector<int16_t>& raw, double noise_floor_rms) {
    return prepare_clip_impl(raw, noise_floor_rms, true);
}

std::vector<int16_t> prepare_smart_fast_lookup_clip(const std::vector<int16_t>& raw, double noise_floor_rms) {
    if (raw.size() < 64) return prepare_lookup_clip(raw, noise_floor_rms);
    double sum = 0.0;
    for (int16_t s : raw) sum += s;
    double mean = sum / static_cast<double>(raw.size());
    double sum_sq = 0.0, peak = 0.0, diff_sq = 0.0;
    for (size_t i = 0; i < raw.size(); ++i) {
        double c = raw[i] - mean;
        sum_sq += c * c;
        peak = std::max(peak, std::abs(c));
        if (i > 0) {
            double d = static_cast<double>(raw[i]) - raw[i - 1];
            diff_sq += d * d;
        }
    }
    double rms = std::sqrt(sum_sq / static_cast<double>(raw.size()));
    double diff_rms = std::sqrt(diff_sq / static_cast<double>(raw.size() - 1));
    bool heavy_sub_bass = peak > 6000.0 && rms > 500.0 && (diff_rms / rms) < 0.16;
    return heavy_sub_bass
        ? prepare_concert_lookup_clip(raw, noise_floor_rms)
        : prepare_lookup_clip(raw, noise_floor_rms);
}

} // namespace songsync
