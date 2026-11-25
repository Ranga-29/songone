#include "echo_cancel.hpp"
#include "matcher.hpp"
#include <nlohmann/json.hpp>
#include <algorithm>
#include <cmath>

namespace songsync {

AdaptiveEchoCanceller::AdaptiveEchoCanceller(int taps)
    : taps_(std::max(32, taps)), weights_(taps_, 0.0), ref_hist_(taps_, 0.0) {}

void AdaptiveEchoCanceller::reset() {
    std::fill(weights_.begin(), weights_.end(), 0.0);
    std::fill(ref_hist_.begin(), ref_hist_.end(), 0.0);
}

AdaptiveEchoCanceller::Result AdaptiveEchoCanceller::cancel(const std::vector<float>& mic_6k, const std::vector<float>& ref_6k) {
    Result res;
    size_t n = std::min(mic_6k.size(), ref_6k.size());
    if (n == 0) {
        res.residual = mic_6k;
        return res;
    }
    double ref_sq = 0.0;
    for (size_t i = 0; i < n; ++i) ref_sq += static_cast<double>(ref_6k[i]) * ref_6k[i];
    if (std::sqrt(ref_sq / static_cast<double>(n)) < MIN_REF_RMS) {
        res.residual = mic_6k;
        return res;
    }
    res.residual.resize(n);
    double mic_pow = 0.0, res_pow = 0.0;
    for (size_t i = 0; i < n; ++i) {
        for (int k = taps_ - 1; k > 0; --k) ref_hist_[k] = ref_hist_[k - 1];
        ref_hist_[0] = ref_6k[i];
        double est = 0.0, norm = REG;
        for (int k = 0; k < taps_; ++k) {
            est += weights_[k] * ref_hist_[k];
            norm += ref_hist_[k] * ref_hist_[k];
        }
        double err = static_cast<double>(mic_6k[i]) - est;
        double step = MU * err / norm;
        for (int k = 0; k < taps_; ++k) {
            weights_[k] = std::max(-2.0, std::min(2.0, weights_[k] + step * ref_hist_[k]));
        }
        res.residual[i] = static_cast<float>(err);
        mic_pow += static_cast<double>(mic_6k[i]) * mic_6k[i];
        res_pow += err * err;
    }
    if (mic_pow > 1e-9 && res_pow < mic_pow) {
        res.erle_db = 10.0 * std::log10(mic_pow / std::max(res_pow, 1e-12));
        res.active = res.erle_db >= 1.0;
    }
    return res;
}

bool DeviceCalibration::Profile::record_measurement(double residual_ms, bool trusted, double score, double id_conf, bool sig_usable) {
    if (!trusted || !sig_usable || score < 0.30 || id_conf < 0.7 || std::abs(residual_ms) > 400.0) return false;
    if (recent_ms.size() >= 12) recent_ms.erase(recent_ms.begin());
    recent_ms.push_back(residual_ms);
    if (recent_ms.size() >= 3) {
        std::vector<double> sorted = recent_ms;
        std::sort(sorted.begin(), sorted.end());
        offset_ms = sorted[sorted.size() / 2];
        sample_count = static_cast<int>(recent_ms.size());
        usable = true;
    } else {
        offset_ms = residual_ms;
        sample_count = static_cast<int>(recent_ms.size());
    }
    return true;
}

int DeviceCalibration::Profile::effective_offset_ms() const {
    return usable ? static_cast<int>(std::llround(offset_ms)) : 0;
}

std::string DeviceCalibration::make_key(const std::string& device_label, int sample_rate, bool low_latency, const std::string& audio_mode) {
    return device_label + "|" + std::to_string(sample_rate) + "|" + (low_latency ? "ll" : "std") + "|" + audio_mode;
}

DeviceCalibration::Profile& DeviceCalibration::get_or_create(const std::string& device_label, int sample_rate, bool low_latency, const std::string& audio_mode) {
    std::string k = make_key(device_label, sample_rate, low_latency, audio_mode);
    auto& p = profiles_[k];
    p.key = k;
    return p;
}

const DeviceCalibration::Profile* DeviceCalibration::find(const std::string& device_label, int sample_rate, bool low_latency, const std::string& audio_mode) const {
    auto it = profiles_.find(make_key(device_label, sample_rate, low_latency, audio_mode));
    return it != profiles_.end() ? &it->second : nullptr;
}

void DeviceCalibration::load_json(const std::string& raw) {
    if (raw.empty()) return;
    try {
        auto j = nlohmann::json::parse(raw);
        if (!j.is_object()) return;
        profiles_.clear();
        for (auto& [k, v] : j.items()) {
            Profile p;
            p.key = k;
            p.offset_ms = v.value("offset_ms", 0.0);
            p.sample_count = v.value("sample_count", 0);
            p.usable = v.value("usable", false);
            if (v.contains("recent_ms") && v["recent_ms"].is_array()) {
                for (const auto& r : v["recent_ms"]) p.recent_ms.push_back(r.get<double>());
            }
            profiles_[k] = std::move(p);
        }
    } catch (...) {}
}

std::string DeviceCalibration::to_json() const {
    nlohmann::json j = nlohmann::json::object();
    for (const auto& [k, p] : profiles_) {
        j[k] = {
            {"offset_ms", p.offset_ms},
            {"sample_count", p.sample_count},
            {"usable", p.usable},
            {"recent_ms", p.recent_ms}
        };
    }
    return j.dump();
}

bool SelfPlaybackGuard::is_self_echo(double candidate_ms, double playing_ms, double tolerance_ms) {
    return std::isfinite(candidate_ms) && std::isfinite(playing_ms) && std::abs(candidate_ms - playing_ms) <= tolerance_ms;
}

double SpeakerSync::measure_alignment(const std::vector<float>& a, const std::vector<float>& b, int& out_lag_samples) {
    out_lag_samples = 0;
    int len = static_cast<int>(std::min(a.size(), b.size()));
    int win = std::min(len, 12 * Matcher::RATE);
    if (win < Matcher::RATE) return 0.0;
    int start = std::max(0, (len - win) / 2);
    int max_lag = Matcher::RATE / 2;
    double best_corr = 0.0;
    int best_lag = 0;
    for (int lag = -max_lag; lag <= max_lag; lag += 4) {
        double dot = 0.0, ea = 0.0, eb = 0.0;
        for (int i = start + max_lag; i < start + win - max_lag; ++i) {
            int j = i + lag;
            if (j < 0 || j >= static_cast<int>(b.size())) continue;
            dot += static_cast<double>(a[i]) * b[j];
            ea += static_cast<double>(a[i]) * a[i];
            eb += static_cast<double>(b[j]) * b[j];
        }
        double denom = std::sqrt(ea * eb);
        double c = denom > 1e-9 ? std::abs(dot) / denom : 0.0;
        if (c > best_corr) {
            best_corr = c;
            best_lag = lag;
        }
    }
    out_lag_samples = best_lag;
    return best_corr;
}

double SpeakerSync::measure_echo_probe(const std::vector<float>& mic_6k, const std::vector<float>& playback_ref_6k,
                                       int& out_offset_ms, double min_corr) {
    out_offset_ms = 0;
    int len = static_cast<int>(std::min(mic_6k.size(), playback_ref_6k.size()));
    if (len < Matcher::RATE) return 0.0;
    int max_lag = Matcher::RATE / 4; // +/- 250ms
    double best_corr = 0.0;
    int best_lag = 0;
    for (int lag = -max_lag; lag <= max_lag; lag += 2) {
        double dot = 0.0, em = 0.0, er = 0.0;
        for (int i = max_lag; i < len - max_lag; ++i) {
            int j = i - lag;
            if (j < 0 || j >= static_cast<int>(playback_ref_6k.size())) continue;
            dot += static_cast<double>(mic_6k[i]) * playback_ref_6k[j];
            em += static_cast<double>(mic_6k[i]) * mic_6k[i];
            er += static_cast<double>(playback_ref_6k[j]) * playback_ref_6k[j];
        }
        double denom = std::sqrt(em * er);
        double c = denom > 1e-9 ? std::abs(dot) / denom : 0.0;
        if (c > best_corr) {
            best_corr = c;
            best_lag = lag;
        }
    }
    if (best_corr >= min_corr) {
        out_offset_ms = static_cast<int>(std::llround(best_lag * 1000.0 / Matcher::RATE));
    }
    return best_corr;
}

} // namespace songsync
