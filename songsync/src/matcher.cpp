#include "matcher.hpp"

#include <algorithm>
#include <cmath>
#include <cstring>
#include <mutex>
#include <thread>

namespace songsync {

namespace {
constexpr double PI = 3.14159265358979323846;

struct LmTables {
    float hann[1024]{};
    int bitrev[1024]{};
    double cos_t[512]{};
    double sin_t[512]{};

    LmTables() {
        for (int i = 0; i < 1024; ++i) {
            hann[i] = static_cast<float>(0.5 * (1.0 - std::cos(2.0 * PI * i / 1024.0)));
            int rev = 0;
            int x = i;
            for (int bit = 0; bit < 10; ++bit) {
                rev = (rev << 1) | (x & 1);
                x >>= 1;
            }
            bitrev[i] = rev;
        }
        for (int k = 0; k < 512; ++k) {
            double ang = -2.0 * PI * k / 1024.0;
            cos_t[k] = std::cos(ang);
            sin_t[k] = std::sin(ang);
        }
    }
};

const LmTables& lm_tables() {
    static const LmTables t;
    return t;
}

void fft1024_prepermuted(float* re, float* im) {
    const auto& t = lm_tables();
    for (int len = 2; len <= 1024; len <<= 1) {
        int half = len >> 1;
        int step = 1024 / len;
        for (int start = 0; start < 1024; start += len) {
            for (int k = 0; k < half; ++k) {
                int i = start + k;
                int j = i + half;
                int tw = k * step;
                double wRe = t.cos_t[tw];
                double wIm = t.sin_t[tw];
                float x = static_cast<float>(re[j] * wRe - im[j] * wIm);
                float y = static_cast<float>(re[j] * wIm + im[j] * wRe);
                re[j] = re[i] - x;
                im[j] = im[i] - y;
                re[i] += x;
                im[i] += y;
            }
        }
    }
}

struct FftPlan {
    int n = 0;
    std::vector<int> bitrev;
    std::vector<double> cos_t;
    std::vector<double> sin_t;
};

const FftPlan* get_fft_plan(int n) {
    if (n < 2 || (n & (n - 1)) != 0) return nullptr;
    int shift = 0;
    while ((1 << shift) < n) ++shift;
    if (shift >= 21) return nullptr;
    static std::mutex mu;
    static FftPlan plans[21];
    std::lock_guard<std::mutex> lock(mu);
    if (plans[shift].n != n) {
        FftPlan p;
        p.n = n;
        p.bitrev.resize(n);
        for (int i = 0; i < n; ++i) {
            int rev = 0;
            int x = i;
            for (int b = 0; b < shift; ++b) {
                rev = (rev << 1) | (x & 1);
                x >>= 1;
            }
            p.bitrev[i] = rev;
        }
        int half = n >> 1;
        p.cos_t.resize(half);
        p.sin_t.resize(half);
        for (int k = 0; k < half; ++k) {
            double ang = -2.0 * PI * k / n;
            p.cos_t[k] = std::cos(ang);
            p.sin_t[k] = std::sin(ang);
        }
        plans[shift] = std::move(p);
    }
    return &plans[shift];
}
} // namespace

double Matcher::SignalQuality::normalized_score() const {
    if (!usable) return 0.0;
    double snr_part = std::min(1.0, std::max(0.0, snr_db / 18.0));
    double crest_part = std::min(1.0, std::max(0.0, (crest_factor - 1.5) / 6.0));
    return std::round((0.7 * snr_part + 0.3 * crest_part) * 1000.0) / 1000.0;
}

Matcher::Matcher(std::vector<float> reference) : reference_(std::move(reference)) {
    ensure_stats();
}

int Matcher::next_pow2(int value) {
    int v = std::max(2, value) - 1;
    int p = 1;
    while (p <= v) p <<= 1;
    return p;
}

void Matcher::fft(std::vector<float>& re, std::vector<float>& im, bool inverse) {
    int n = static_cast<int>(re.size());
    if (n < 2) return;
    if (const FftPlan* plan = get_fft_plan(n)) {
        for (int i = 0; i < n; ++i) {
            int j = plan->bitrev[i];
            if (i < j) {
                std::swap(re[i], re[j]);
                std::swap(im[i], im[j]);
            }
        }
        for (int len = 2; len <= n; len <<= 1) {
            int half = len >> 1;
            int step = n / len;
            for (int start = 0; start < n; start += len) {
                for (int k = 0; k < half; ++k) {
                    int i = start + k;
                    int j = i + half;
                    int tw = k * step;
                    double wRe = plan->cos_t[tw];
                    double wIm = inverse ? -plan->sin_t[tw] : plan->sin_t[tw];
                    float x = static_cast<float>(re[j] * wRe - im[j] * wIm);
                    float y = static_cast<float>(re[j] * wIm + im[j] * wRe);
                    re[j] = re[i] - x;
                    im[j] = im[i] - y;
                    re[i] += x;
                    im[i] += y;
                }
            }
        }
        return;
    }

    for (int i = 1, j = 0; i < n; ++i) {
        int bit = n >> 1;
        while ((j & bit) != 0) {
            j ^= bit;
            bit >>= 1;
        }
        j ^= bit;
        if (i < j) {
            std::swap(re[i], re[j]);
            std::swap(im[i], im[j]);
        }
    }
    for (int len = 2; len <= n; len <<= 1) {
        int half = len / 2;
        double angle = (inverse ? 2.0 : -2.0) * PI / len;
        double unitRe = std::cos(angle);
        double unitIm = std::sin(angle);
        for (int start = 0; start < n; start += len) {
            double wRe = 1.0, wIm = 0.0;
            for (int i = start; i < start + half; ++i) {
                int j = i + half;
                float x = static_cast<float>(re[j] * wRe - im[j] * wIm);
                float y = static_cast<float>(re[j] * wIm + im[j] * wRe);
                re[j] = re[i] - x;
                im[j] = im[i] - y;
                re[i] += x;
                im[i] += y;
                double nextRe = wRe * unitRe - wIm * unitIm;
                wIm = wRe * unitIm + wIm * unitRe;
                wRe = nextRe;
            }
        }
    }
}

void Matcher::ensure_stats() {
    if (indexed_) return;
    indexed_ = true;
    int len = static_cast<int>(reference_.size());
    ref_sum_.assign(len + 1, 0.0);
    ref_squares_.assign(len + 1, 0.0);
    for (int i = 0; i < len; ++i) {
        double s = reference_[i];
        ref_sum_[i + 1] = ref_sum_[i] + s;
        ref_squares_[i + 1] = ref_squares_[i] + s * s;
    }
}

void Matcher::ensure_landmark_index() {
    ensure_stats();
    if (landmarks_indexed_) return;
    build_landmark_index();
    landmarks_indexed_ = true;
}

void Matcher::warmup_landmarks_async() {
    if (landmarks_indexed_) return;
    ensure_landmark_index();
}

void Matcher::ensure_coarse_index() {
    ensure_stats();
    if (coarse_indexed_) return;
    coarse_indexed_ = true;
    ref_coarse_ = downsample_2x(reference_, 0);
    int n = static_cast<int>(ref_coarse_.size());
    ref_coarse_sum_.assign(n + 1, 0.0);
    ref_coarse_squares_.assign(n + 1, 0.0);
    for (int i = 0; i < n; ++i) {
        double s = ref_coarse_[i];
        ref_coarse_sum_[i + 1] = ref_coarse_sum_[i] + s;
        ref_coarse_squares_[i + 1] = ref_coarse_squares_[i] + s * s;
    }
}

std::vector<float> Matcher::downsample_2x(const std::vector<float>& src, int phase) {
    int n = std::max(0, (static_cast<int>(src.size()) - phase) / 2);
    std::vector<float> out(n);
    for (int i = 0; i < n; ++i) {
        int j = i * 2 + phase;
        float prev = j > 0 ? src[j - 1] : src[j];
        float next = (j + 1 < static_cast<int>(src.size())) ? src[j + 1] : src[j];
        out[i] = 0.25f * prev + 0.5f * src[j] + 0.25f * next;
    }
    return out;
}

std::vector<float> Matcher::high_pass_rumble(const std::vector<float>& src) {
    std::vector<float> out(src.size(), 0.0f);
    if (src.size() < 2) return out;
    constexpr float alpha = 0.80f;
    for (int pass = 0; pass < 2; ++pass) {
        const std::vector<float>& in = (pass == 0) ? src : out;
        float prev_in = in[0];
        float prev_out = 0.0f;
        out[0] = 0.0f;
        for (size_t i = 1; i < in.size(); ++i) {
            float cur = in[i];
            float y = alpha * (prev_out + cur - prev_in);
            out[i] = y;
            prev_in = cur;
            prev_out = y;
        }
    }
    return out;
}

std::vector<float> Matcher::resample_linear(const std::vector<float>& src, double speed_ratio) {
    int out_len = static_cast<int>(std::llround(src.size() / speed_ratio));
    if (out_len < RATE || src.empty()) return {};
    std::vector<float> out(out_len);
    int max_idx = static_cast<int>(src.size()) - 1;
    for (int i = 0; i < out_len; ++i) {
        double pos = i * speed_ratio;
        int idx = static_cast<int>(std::floor(pos));
        double frac = pos - idx;
        float s0 = src[std::min(idx, max_idx)];
        float s1 = src[std::min(idx + 1, max_idx)];
        out[i] = static_cast<float>(s0 + (s1 - s0) * frac);
    }
    return out;
}

double Matcher::center(std::vector<float>& samples) {
    if (samples.empty()) return 0.0;
    double mean = 0.0;
    for (float s : samples) mean += s;
    mean /= static_cast<double>(samples.size());
    double energy = 0.0;
    for (float& s : samples) {
        s = static_cast<float>(s - mean);
        energy += static_cast<double>(s) * s;
    }
    return energy;
}

double Matcher::score(double dot, double energy, double sum, double squares, int count) {
    double variance = squares - sum * sum / count;
    return variance > 1e-7 ? std::min(1.0, std::abs(dot) / std::sqrt(energy * variance)) : 0.0;
}

std::vector<uint64_t> Matcher::extract_landmarks(const std::vector<float>& samples) {
    int len = static_cast<int>(samples.size());
    if (len < LM_FFT) return {};
    int num_frames = (len - LM_FFT) / LM_HOP + 1;
    const auto& tbl = lm_tables();
    std::vector<float> mag(static_cast<size_t>(num_frames) * LM_BINS, 0.0f);
    float re[LM_FFT]{};
    float im[LM_FFT]{};
    float max_mag = 0.0f;

    for (int t = 0; t < num_frames; ++t) {
        int base = t * LM_HOP;
        for (int i = 0; i < LM_FFT; ++i) {
            re[i] = samples[base + tbl.bitrev[i]] * tbl.hann[tbl.bitrev[i]];
        }
        std::memset(im, 0, sizeof(im));
        fft1024_prepermuted(re, im);
        float* row = &mag[static_cast<size_t>(t) * LM_BINS];
        for (int b = 1; b < LM_BINS; ++b) {
            float m = std::sqrt(re[b] * re[b] + im[b] * im[b]);
            row[b] = m;
            if (m > max_mag) max_mag = m;
        }
    }
    if (max_mag < 1e-7f) return {};

    std::vector<float> frame_maxes(num_frames, 0.0f);
    for (int t = 0; t < num_frames; ++t) {
        const float* cur = &mag[static_cast<size_t>(t) * LM_BINS];
        float fm = 0.0f;
        for (int b = 1; b < LM_BINS; ++b) {
            if (cur[b] > fm) fm = cur[b];
        }
        frame_maxes[t] = fm;
    }
    std::vector<float> sorted = frame_maxes;
    std::sort(sorted.begin(), sorted.end());
    float p95 = sorted[static_cast<size_t>(std::min(num_frames - 1, static_cast<int>(std::floor(0.95 * (num_frames - 1)))))];
    float robust_max = num_frames > 4 ? std::max(max_mag * 0.25f, std::min(max_mag, p95 * 2.0f)) : max_mag;
    float global_threshold = robust_max * PEAK_FLOOR_RATIO;

    std::vector<int> peak_frames;
    std::vector<int> peak_bins;
    peak_frames.reserve(static_cast<size_t>(num_frames) * 2);
    peak_bins.reserve(static_cast<size_t>(num_frames) * 2);

    for (int t = 0; t < num_frames; ++t) {
        int t_min = std::max(0, t - PEAK_TIME_RADIUS);
        int t_max = std::min(num_frames - 1, t + PEAK_TIME_RADIUS);
        const float* current = &mag[static_cast<size_t>(t) * LM_BINS];
        float threshold = std::max(global_threshold, frame_maxes[t] * FRAME_FLOOR_RATIO);
        for (int b = 1; b < LM_BINS; ++b) {
            float val = current[b];
            if (val < threshold) continue;
            if (b > 1 && current[b - 1] >= val) continue;
            if (b + 1 < LM_BINS && current[b + 1] > val) continue;
            if (t > 0 && mag[static_cast<size_t>(t - 1) * LM_BINS + b] >= val) continue;
            if (t + 1 < num_frames && mag[static_cast<size_t>(t + 1) * LM_BINS + b] > val) continue;

            int b_min = std::max(1, b - PEAK_FREQ_RADIUS);
            int b_max = std::min(LM_BINS - 1, b + PEAK_FREQ_RADIUS);
            bool is_peak = true;
            for (int nt = t_min; nt <= t_max && is_peak; ++nt) {
                const float* row = &mag[static_cast<size_t>(nt) * LM_BINS];
                for (int nb = b_min; nb <= b_max; ++nb) {
                    if (nt == t && nb == b) continue;
                    float other = row[nb];
                    if (other > val || (other == val && (nt < t || (nt == t && nb < b)))) {
                        is_peak = false;
                        break;
                    }
                }
            }
            if (is_peak) {
                peak_frames.push_back(t);
                peak_bins.push_back(b);
            }
        }
    }

    std::vector<uint64_t> landmarks;
    landmarks.reserve(peak_frames.size() * 4);
    for (size_t i = 0; i < peak_frames.size(); ++i) {
        int t1 = peak_frames[i];
        int f1 = peak_bins[i];
        int pairs = 0;
        for (size_t j = i + 1; j < peak_frames.size(); ++j) {
            int delta = peak_frames[j] - t1;
            if (delta < MIN_DELTA) continue;
            if (delta > MAX_DELTA) break;
            int f2 = peak_bins[j];
            int32_t hash = (f1 << 16) | (f2 << 7) | delta;
            landmarks.push_back((static_cast<uint64_t>(static_cast<uint32_t>(hash)) << 20) | static_cast<uint64_t>(t1 & 0xFFFFF));
            if (++pairs == FANOUT) break;
        }
    }
    return landmarks;
}

void Matcher::build_landmark_index() {
    auto landmarks = extract_landmarks(reference_);
    if (landmarks.empty()) {
        table_hash_.clear();
        table_start_.clear();
        table_count_.clear();
        landmark_frames_.clear();
        return;
    }
    std::sort(landmarks.begin(), landmarks.end());
    int unique = 1;
    for (size_t i = 1; i < landmarks.size(); ++i) {
        if ((landmarks[i] >> 20) != (landmarks[i - 1] >> 20)) ++unique;
    }
    int size = next_pow2(unique * 2);
    int mask = size - 1;
    table_hash_.assign(size, -1);
    table_start_.assign(size, 0);
    table_count_.assign(size, 0);
    landmark_frames_.resize(landmarks.size());

    size_t pos = 0;
    while (pos < landmarks.size()) {
        int32_t hash = static_cast<int32_t>(landmarks[pos] >> 20);
        size_t end = pos;
        while (end < landmarks.size() && static_cast<int32_t>(landmarks[end] >> 20) == hash) {
            landmark_frames_[end] = static_cast<int32_t>(landmarks[end] & 0xFFFFF);
            ++end;
        }
        int slot = static_cast<int>((static_cast<uint32_t>(hash) * 0x9e3779b1U) & static_cast<uint32_t>(mask));
        while (table_hash_[slot] != -1) {
            slot = (slot + 1) & mask;
        }
        table_hash_[slot] = hash;
        table_start_[slot] = static_cast<int32_t>(pos);
        table_count_[slot] = static_cast<int32_t>(end - pos);
        pos = end;
    }
}

int Matcher::lookup_slot(int32_t hash) const {
    if (table_hash_.empty()) return -1;
    int mask = static_cast<int>(table_hash_.size()) - 1;
    int slot = static_cast<int>((static_cast<uint32_t>(hash) * 0x9e3779b1U) & static_cast<uint32_t>(mask));
    while (true) {
        int32_t cur = table_hash_[slot];
        if (cur == hash) return slot;
        if (cur == -1) return -1;
        slot = (slot + 1) & mask;
    }
}

Matcher::SignalQuality Matcher::evaluate_signal(const float* samples, size_t len, int sample_rate) {
    SignalQuality q;
    if (!samples || len == 0) return q;
    double mean = 0.0;
    for (size_t i = 0; i < len; ++i) mean += samples[i];
    mean /= static_cast<double>(len);
    double sum_sq = 0.0, peak = 0.0;
    for (size_t i = 0; i < len; ++i) {
        double c = samples[i] - mean;
        sum_sq += c * c;
        double a = std::abs(c);
        if (a > peak) peak = a;
    }
    double rms = std::sqrt(sum_sq / static_cast<double>(len));
    double dbfs = 20.0 * std::log10(std::max(rms, 1e-9));
    if (rms < 3e-5) {
        q.rms = rms;
        q.dbfs = dbfs;
        q.noise_floor_rms = rms;
        q.is_silence = true;
        return q;
    }
    double crest = rms > 0.0 ? peak / rms : 0.0;
    int block_size = std::max(64, std::min(static_cast<int>(len), static_cast<int>(std::llround(0.05 * std::max(sample_rate, 1000)))));
    int blocks = static_cast<int>(len) / block_size;
    double noise_floor = rms * 0.5;
    double snr_db = 6.0;
    if (blocks >= 4) {
        std::vector<double> block_rms(blocks);
        for (int b = 0; b < blocks; ++b) {
            int start = b * block_size;
            double b_sq = 0.0;
            for (int i = 0; i < block_size; ++i) {
                double c = samples[start + i] - mean;
                b_sq += c * c;
            }
            block_rms[b] = std::sqrt(b_sq / block_size);
        }
        std::sort(block_rms.begin(), block_rms.end());
        noise_floor = block_rms[std::max(0, static_cast<int>(std::floor(0.15 * (blocks - 1))))];
        double sig_high = block_rms[std::min(blocks - 1, static_cast<int>(std::floor(0.90 * (blocks - 1))))];
        snr_db = 20.0 * std::log10(std::max(sig_high, 1e-9) / std::max(noise_floor, 1e-9));
    }
    q.rms = rms;
    q.dbfs = dbfs;
    q.noise_floor_rms = noise_floor;
    q.snr_db = snr_db;
    q.crest_factor = crest;
    q.usable = rms >= 3e-5 && (snr_db >= 3.5 || crest >= 3.0);
    q.is_silence = false;
    return q;
}

bool Matcher::locate_landmarks_only(const std::vector<float>& query, Hit& out) {
    ensure_landmark_index();
    if (reference_.size() < query.size()) return false;
    std::vector<float> centered = query;
    double energy = center(centered);
    return energy >= 1e-7 && locate_by_landmarks(centered, energy, out);
}

bool Matcher::locate(const std::vector<float>& query, Hit& out) {
    ensure_landmark_index();
    int limit = static_cast<int>(reference_.size()) - static_cast<int>(query.size());
    if (limit < 0) return false;
    std::vector<float> centered = query;
    double energy = center(centered);
    if (energy < 1e-7) return false;

    if (locate_by_landmarks(centered, energy, out)) return true;

    auto coarse0 = correlate_coarse_phase(query, 0);
    std::vector<double> coarse1;
    Hit coarse_hit;
    bool has_coarse_hit = false;
    double max_coarse0 = 0.0;
    if (!coarse0.empty()) {
        for (double s : coarse0) max_coarse0 = std::max(max_coarse0, s);
        if (max_coarse0 >= 0.095) {
            coarse1 = correlate_coarse_phase(query, 1);
            has_coarse_hit = evaluate_coarse_scores(coarse0, coarse1, static_cast<int>(query.size()), 0.22, 1.20, "fft", coarse_hit);
        }
    }
    if (has_coarse_hit) {
        Hit refined;
        if (align_local(centered, energy, coarse_hit.start, RATE / 2, "fft", refined) && refined.score >= 0.25) {
            out = refined;
            return true;
        }
    }

    if (static_cast<int>(query.size()) >= 6 * RATE && max_coarse0 >= 0.12) {
        if (locate_by_sub_excerpts(query, out)) return true;
    }

    if (!coarse0.empty() && max_coarse0 >= 0.095) {
        Hit low_vol;
        if (evaluate_coarse_scores(coarse0, coarse1, static_cast<int>(query.size()), 0.125, 1.28, "fft_lowvol", low_vol)) {
            Hit refined_low;
            if (align_local(centered, energy, low_vol.start, RATE / 2, "fft_lowvol", refined_low) && refined_low.score >= 0.135) {
                out = refined_low;
                return true;
            }
        }
    }
    return false;
}

bool Matcher::locate_by_landmarks(const std::vector<float>& centered_query, double energy, Hit& out) {
    if (table_hash_.empty()) return false;
    auto q_landmarks = extract_landmarks(centered_query);
    if (q_landmarks.empty()) return false;

    int num_ref_frames = std::max(0, (static_cast<int>(reference_.size()) - LM_FFT) / LM_HOP + 1);
    int bias = 8;
    std::vector<int> histogram(num_ref_frames + bias * 2, 0);
    for (uint64_t lm : q_landmarks) {
        int32_t hash = static_cast<int32_t>(lm >> 20);
        int q_frame = static_cast<int>(lm & 0xFFFFF);
        int slot = lookup_slot(hash);
        if (slot < 0) continue;
        int start = table_start_[slot];
        int end = start + table_count_[slot];
        for (int k = start; k < end; ++k) {
            int bin = (landmark_frames_[k] - q_frame) + bias;
            if (bin >= 1 && bin < static_cast<int>(histogram.size()) - 1) {
                histogram[bin]++;
            }
        }
    }

    int limit = static_cast<int>(reference_.size()) - static_cast<int>(centered_query.size());
    std::vector<int> cand_offsets;
    std::vector<int> cand_scores;
    for (int b = 1; b < static_cast<int>(histogram.size()) - 1; ++b) {
        int votes = histogram[b];
        if (votes == 0 || votes < histogram[b - 1] || votes < histogram[b + 1]) continue;
        int score_v = histogram[b - 1] + votes + histogram[b + 1];
        if (score_v < MIN_LANDMARK_VOTES) continue;
        int raw_offset = (b - bias) * LM_HOP;
        if (raw_offset < -RATE / 2 || raw_offset > limit + RATE / 2) continue;
        int offset = std::max(0, std::min(limit, raw_offset));
        cand_offsets.push_back(offset);
        cand_scores.push_back(score_v);
    }
    if (cand_offsets.empty()) return false;

    std::vector<int> selected_offsets;
    std::vector<bool> used(cand_offsets.size(), false);
    while (static_cast<int>(selected_offsets.size()) < MAX_LANDMARK_CANDIDATES) {
        int best_idx = -1;
        for (size_t i = 0; i < cand_offsets.size(); ++i) {
            if (!used[i] && (best_idx < 0 || cand_scores[i] > cand_scores[best_idx])) {
                best_idx = static_cast<int>(i);
            }
        }
        if (best_idx < 0) break;
        used[best_idx] = true;
        int offset = cand_offsets[best_idx];
        bool distinct = true;
        for (int prev : selected_offsets) {
            if (std::abs(offset - prev) <= RATE / 2) {
                distinct = false;
                break;
            }
        }
        if (distinct) selected_offsets.push_back(offset);
    }

    std::vector<Hit> aligned;
    Hit best;
    bool has_best = false;
    for (int off : selected_offsets) {
        Hit h;
        if (align_local(centered_query, energy, off, RATE / 2, "landmarks", h)) {
            aligned.push_back(h);
            if (!has_best || h.score > best.score) {
                best = h;
                has_best = true;
            }
        }
    }
    if (!has_best || best.score < 0.22) return false;

    double runner_up = 0.0;
    for (const auto& other : aligned) {
        if (std::abs(other.start - best.start) > RATE / 3) {
            runner_up = std::max(runner_up, other.score);
        }
    }
    if (best.score >= 1.25 * runner_up) {
        out = best;
        return true;
    }
    return false;
}

bool Matcher::locate_by_sub_excerpts(const std::vector<float>& raw_query, Hit& out) {
    int q_len = static_cast<int>(raw_query.size());
    int size = q_len / 4;
    if (size < RATE) return false;
    int limit = static_cast<int>(reference_.size()) - q_len;
    bool has_prev = false;
    Hit prev_hit;
    int prev_implied = 0;
    for (int start = q_len - size; start >= 0; start -= size) {
        std::vector<float> slice(raw_query.begin() + start, raw_query.begin() + start + size);
        Hit hit;
        if (!correlate_coarse(slice, 0.35, 1.25, "excerpt", false, hit)) {
            has_prev = false;
            continue;
        }
        int cur_implied = hit.start - start;
        if (has_prev && std::abs(prev_implied - cur_implied) <= RATE / 40) {
            int clamped = std::max(0, std::min(limit, prev_implied));
            std::vector<float> full_copy = raw_query;
            double full_energy = center(full_copy);
            if (full_energy >= 1e-7) {
                Hit refined;
                if (align_local(full_copy, full_energy, clamped, RATE / 2, "excerpt", refined) && refined.score >= 0.22) {
                    out = refined;
                    return true;
                }
            }
            out = {clamped, std::min(prev_hit.score, hit.score), "excerpt"};
            return true;
        }
        prev_hit = hit;
        prev_implied = cur_implied;
        has_prev = true;
    }
    return false;
}

bool Matcher::align_local(const std::vector<float>& centered_query, double energy, int expected, int radius,
                          const std::string& method, Hit& out) {
    int limit = static_cast<int>(reference_.size()) - static_cast<int>(centered_query.size());
    int low = std::max(0, expected - radius);
    int high = std::min(limit, expected + radius);
    if (low > high) return false;
    auto scores = correlate_range(centered_query, energy, low, high);
    int best_rel = 0;
    for (int r = 1; r < static_cast<int>(scores.size()); ++r) {
        if (scores[r] > scores[best_rel]) best_rel = r;
    }
    double best_score = scores[best_rel];
    double competitor = 0.0;
    for (int r = 0; r < static_cast<int>(scores.size()); ++r) {
        if (std::abs(r - best_rel) > RATE / 3) {
            competitor = std::max(competitor, scores[r]);
        }
    }
    if (best_score >= 1.20 * competitor) {
        out = {low + best_rel, best_score, method};
        return true;
    }
    return false;
}

std::vector<double> Matcher::correlate_coarse_phase(const std::vector<float>& raw_query, int phase) {
    ensure_coarse_index();
    auto coarse_query = downsample_2x(raw_query, phase);
    int count = static_cast<int>(coarse_query.size());
    int ref_len = static_cast<int>(ref_coarse_.size());
    int limit = ref_len - count;
    if (limit < 0 || count == 0 || ref_coarse_.empty()) return {};

    double energy = center(coarse_query);
    if (energy < 1e-7) return {};

    int chunk_size = next_pow2(std::max(65536, count * 2));
    std::vector<float> qr(chunk_size, 0.0f), qi(chunk_size, 0.0f);
    std::copy(coarse_query.begin(), coarse_query.end(), qr.begin());
    fft(qr, qi, false);

    std::vector<float> pr(chunk_size, 0.0f), pi(chunk_size, 0.0f);
    std::vector<double> scores(limit + 1, 0.0);
    int valid_per_chunk = chunk_size - count + 1;
    for (int block_start = 0; block_start <= limit; block_start += valid_per_chunk) {
        int seg_len = std::min(chunk_size, ref_len - block_start);
        int valid_count = std::min(valid_per_chunk, limit + 1 - block_start);
        std::copy_n(ref_coarse_.begin() + block_start, seg_len, pr.begin());
        if (seg_len < chunk_size) std::fill(pr.begin() + seg_len, pr.end(), 0.0f);
        std::fill(pi.begin(), pi.end(), 0.0f);
        fft(pr, pi, false);
        for (int i = 0; i < chunk_size; ++i) {
            float a = pr[i], b = pi[i];
            pr[i] = a * qr[i] + b * qi[i];
            pi[i] = b * qr[i] - a * qi[i];
        }
        fft(pr, pi, true);
        for (int rel = 0; rel < valid_count; ++rel) {
            int offset = block_start + rel;
            double sum = ref_coarse_sum_[offset + count] - ref_coarse_sum_[offset];
            double sq = ref_coarse_squares_[offset + count] - ref_coarse_squares_[offset];
            scores[offset] = score(pr[rel] / chunk_size, energy, sum, sq, count);
        }
    }
    return scores;
}

bool Matcher::evaluate_coarse_scores(const std::vector<double>& scores0, const std::vector<double>& scores1,
                                     int query_len, double min_score, double min_ratio,
                                     const std::string& method, Hit& out) {
    if (scores0.empty()) return false;
    int max_full = std::max(0, static_cast<int>(reference_.size()) - query_len);
    int best0 = 0;
    for (int k = 1; k < static_cast<int>(scores0.size()); ++k) {
        if (scores0[k] > scores0[best0]) best0 = k;
    }
    int best_full = std::min(max_full, best0 * 2);
    double best_score = scores0[best0];
    for (int k = 1; k < static_cast<int>(scores1.size()); ++k) {
        int full = 2 * k - 1;
        if (full <= max_full && scores1[k] > best_score) {
            best_score = scores1[k];
            best_full = full;
        }
    }
    if (best_score < min_score) return false;

    double competitor = 0.0;
    for (int k = 0; k < static_cast<int>(scores0.size()); ++k) {
        int full = k * 2;
        if (full <= max_full && std::abs(full - best_full) > RATE / 3) {
            competitor = std::max(competitor, scores0[k]);
        }
    }
    for (int k = 1; k < static_cast<int>(scores1.size()); ++k) {
        int full = 2 * k - 1;
        if (full <= max_full && std::abs(full - best_full) > RATE / 3) {
            competitor = std::max(competitor, scores1[k]);
        }
    }
    if (best_score >= min_ratio * competitor) {
        out = {best_full, best_score, method};
        return true;
    }
    return false;
}

bool Matcher::correlate_coarse(const std::vector<float>& raw_query, double min_score, double min_ratio,
                               const std::string& method, bool check_odd_on_miss, Hit& out) {
    auto scores0 = correlate_coarse_phase(raw_query, 0);
    if (scores0.empty()) return false;
    int best0 = 0;
    for (int k = 1; k < static_cast<int>(scores0.size()); ++k) {
        if (scores0[k] > scores0[best0]) best0 = k;
    }
    if (scores0[best0] < min_score && !check_odd_on_miss) return false;
    auto scores1 = correlate_coarse_phase(raw_query, 1);
    return evaluate_coarse_scores(scores0, scores1, static_cast<int>(raw_query.size()), min_score, min_ratio, method, out);
}

std::vector<double> Matcher::correlate_range(const std::vector<float>& centered_query, double energy, int low, int high) {
    int count = static_cast<int>(centered_query.size());
    int range = high - low;
    int seg_len = range + count;
    int size = next_pow2(seg_len);
    std::vector<float> re(size, 0.0f), im(size, 0.0f), qr(size, 0.0f), qi(size, 0.0f);
    std::copy_n(reference_.begin() + low, seg_len, re.begin());
    std::copy_n(centered_query.begin(), count, qr.begin());
    fft(re, im, false);
    fft(qr, qi, false);
    for (int i = 0; i < size; ++i) {
        float a = re[i], b = im[i];
        re[i] = a * qr[i] + b * qi[i];
        im[i] = b * qr[i] - a * qi[i];
    }
    fft(re, im, true);

    std::vector<double> scores(range + 1);
    for (int rel = 0; rel <= range; ++rel) {
        int offset = low + rel;
        double sum = ref_sum_[offset + count] - ref_sum_[offset];
        double sq = ref_squares_[offset + count] - ref_squares_[offset];
        scores[rel] = score(re[rel] / size, energy, sum, sq, count);
    }
    return scores;
}

std::vector<double> Matcher::correlate_range_filtered(const std::vector<float>& raw_query, int low, int high) {
    int count = static_cast<int>(raw_query.size());
    int range = high - low;
    if (range < 0 || count < 2 || low < 0 || high + count > static_cast<int>(reference_.size())) return {};
    auto hp_query = high_pass_rumble(raw_query);
    double energy = center(hp_query);
    if (energy < 1e-7) return {};
    std::vector<float> ref_slice(reference_.begin() + low, reference_.begin() + high + count);
    auto hp_ref = high_pass_rumble(ref_slice);
    int ref_len = static_cast<int>(hp_ref.size());
    std::vector<double> hp_sum(ref_len + 1, 0.0), hp_sq(ref_len + 1, 0.0);
    for (int i = 0; i < ref_len; ++i) {
        double s = hp_ref[i];
        hp_sum[i + 1] = hp_sum[i] + s;
        hp_sq[i + 1] = hp_sq[i] + s * s;
    }
    int size = next_pow2(ref_len);
    std::vector<float> re(size, 0.0f), im(size, 0.0f), qr(size, 0.0f), qi(size, 0.0f);
    std::copy_n(hp_ref.begin(), ref_len, re.begin());
    std::copy_n(hp_query.begin(), count, qr.begin());
    fft(re, im, false);
    fft(qr, qi, false);
    for (int i = 0; i < size; ++i) {
        float a = re[i], b = im[i];
        re[i] = a * qr[i] + b * qi[i];
        im[i] = b * qr[i] - a * qi[i];
    }
    fft(re, im, true);
    std::vector<double> scores(range + 1);
    for (int rel = 0; rel <= range; ++rel) {
        double sum = hp_sum[rel + count] - hp_sum[rel];
        double sq = hp_sq[rel + count] - hp_sq[rel];
        scores[rel] = score(re[rel] / size, energy, sum, sq, count);
    }
    return scores;
}

bool Matcher::pick_track_peak(const std::vector<double>& scores, int low, int high, double min_score, int sep_samples,
                              double ratio_low, double mid_cap, double ratio_mid, const std::string& method, Hit& out) {
    if (scores.empty()) return false;
    int best_rel = 0;
    for (int rel = 1; rel < static_cast<int>(scores.size()); ++rel) {
        if (scores[rel] > scores[best_rel]) best_rel = rel;
    }
    double best_score = scores[best_rel];
    if (best_score < min_score) return false;
    if (high - low > sep_samples * 2) {
        double competitor = 0.0;
        for (int rel = 0; rel < static_cast<int>(scores.size()); ++rel) {
            if (std::abs(rel - best_rel) > sep_samples) {
                competitor = std::max(competitor, scores[rel]);
            }
        }
        if (best_score < 0.24) {
            if (best_score < ratio_low * competitor) return false;
        } else if (best_score < mid_cap && best_score < ratio_mid * competitor) {
            return false;
        }
    } else if (best_score < 0.24 && min_score >= 0.17) {
        return false;
    }
    out = {low + best_rel, best_score, method};
    return true;
}

bool Matcher::track(const std::vector<float>& query, int expected, int radius, Hit& out) {
    ensure_stats();
    if (reference_.size() < query.size()) return false;
    std::vector<float> centered = query;
    double energy = center(centered);
    if (energy < 1e-7) return false;
    int low = std::max(0, expected - radius);
    int high = std::min(static_cast<int>(reference_.size()) - static_cast<int>(query.size()), expected + radius);
    if (low > high) return false;

    auto scores = correlate_range(centered, energy, low, high);
    if (pick_track_peak(scores, low, high, 0.17, RATE / 25, 1.55, 0.45, 1.15, "track", out)) return true;
    auto hp_scores = correlate_range_filtered(query, low, high);
    return pick_track_peak(hp_scores, low, high, 0.14, RATE / 25, 1.35, 0.22, 1.35, "track_lowvol", out);
}

bool Matcher::track_wide(const std::vector<float>& query, int expected, int radius, Hit& out) {
    ensure_stats();
    if (reference_.size() < query.size()) return false;
    std::vector<float> centered = query;
    double energy = center(centered);
    if (energy < 1e-7) return false;
    int low = std::max(0, expected - radius);
    int high = std::min(static_cast<int>(reference_.size()) - static_cast<int>(query.size()), expected + radius);
    if (low > high) return false;

    auto scores = correlate_range(centered, energy, low, high);
    if (pick_track_peak(scores, low, high, 0.18, RATE / 8, 1.50, 0.40, 1.12, "track_wide", out)) return true;
    auto hp_scores = correlate_range_filtered(query, low, high);
    return pick_track_peak(hp_scores, low, high, 0.14, RATE / 8, 1.35, 0.22, 1.35, "track_wide_lowvol", out);
}

bool Matcher::pick_near_peak(const std::vector<double>& scores, int low, int expected, double min_score,
                             const std::string& method, Hit& out) {
    if (scores.empty()) return false;
    int max_rel = 0;
    for (int rel = 1; rel < static_cast<int>(scores.size()); ++rel) {
        if (scores[rel] > scores[max_rel]) max_rel = rel;
    }
    double max_score = scores[max_rel];
    if (max_score < min_score) return false;
    double floor = std::max(min_score, max_score * 0.90);
    int min_sep = std::max(1, RATE / 8);
    int best_rel = max_rel;
    int best_dist = std::abs((low + max_rel) - expected);
    for (int rel = 1; rel < static_cast<int>(scores.size()) - 1; ++rel) {
        double s = scores[rel];
        if (s >= floor && s >= scores[rel - 1] && s >= scores[rel + 1]) {
            int dist = std::abs((low + rel) - expected);
            if (dist + min_sep / 4 < best_dist || (std::abs(dist - best_dist) <= min_sep && s > scores[best_rel])) {
                best_dist = dist;
                best_rel = rel;
            }
        }
    }
    out = {low + best_rel, scores[best_rel], method};
    return true;
}

bool Matcher::track_near(const std::vector<float>& query, int expected, int radius, Hit& out, double min_score) {
    ensure_stats();
    if (reference_.size() < query.size()) return false;
    std::vector<float> centered = query;
    double energy = center(centered);
    if (energy < 1e-7) return false;
    int low = std::max(0, expected - radius);
    int high = std::min(static_cast<int>(reference_.size()) - static_cast<int>(query.size()), expected + radius);
    if (low > high) return false;

    auto scores = correlate_range(centered, energy, low, high);
    if (pick_near_peak(scores, low, expected, min_score, "track_near", out)) return true;
    if (min_score <= 0.18) {
        auto hp_scores = correlate_range_filtered(query, low, high);
        if (!hp_scores.empty()) {
            return pick_near_peak(hp_scores, low, expected, std::min(min_score, 0.14), "track_near_lowvol", out);
        }
    }
    return false;
}

bool Matcher::track_range(const std::vector<float>& query, int min_sample, int max_sample, const std::string& method,
                          Hit& out, double min_score, double min_ratio) {
    ensure_stats();
    int limit = static_cast<int>(reference_.size()) - static_cast<int>(query.size());
    if (limit < 0 || static_cast<int>(query.size()) < RATE) return false;
    std::vector<float> centered = query;
    double energy = center(centered);
    if (energy < 1e-7) return false;
    int low = std::max(0, min_sample);
    int high = std::min(limit, max_sample);
    if (low > high) return false;
    if (align_range_best(centered, energy, low, high, method, min_score, min_ratio, out)) return true;
    if (min_score > 0.20) return false;
    return align_range_best_filtered(query, low, high, method, std::min(min_score, 0.14), min_ratio, out);
}

bool Matcher::align_range_best(const std::vector<float>& centered_query, double energy, int low, int high,
                               const std::string& method, double min_score, double min_ratio, Hit& out) {
    int step_span = 16 * RATE;
    Hit best;
    bool has_best = false;
    double second_best = 0.0;
    int best_pos = -1;
    for (int start = low; start <= high; start += step_span) {
        int sub_high = std::min(high, start + step_span);
        auto scores = correlate_range(centered_query, energy, start, sub_high);
        int local_rel = 0;
        for (int r = 1; r < static_cast<int>(scores.size()); ++r) {
            if (scores[r] > scores[local_rel]) local_rel = r;
        }
        double sc = scores[local_rel];
        int pos = start + local_rel;
        for (int r = 0; r < static_cast<int>(scores.size()); ++r) {
            int p = start + r;
            if (std::abs(p - pos) > RATE / 2 && scores[r] > second_best) {
                second_best = scores[r];
            }
        }
        if (sc >= min_score && (!has_best || sc > best.score)) {
            if (has_best && std::abs(pos - best_pos) > RATE / 2) {
                second_best = std::max(second_best, best.score);
            }
            best_pos = pos;
            best = {pos, sc, method};
            has_best = true;
        }
    }
    if (!has_best) return false;
    if (best.score < 0.42 && best.score < min_ratio * second_best) return false;
    out = best;
    return true;
}

bool Matcher::align_range_best_filtered(const std::vector<float>& raw_query, int low, int high,
                                        const std::string& method, double min_score, double min_ratio, Hit& out) {
    int step_span = 16 * RATE;
    Hit best;
    bool has_best = false;
    double second_best = 0.0;
    int best_pos = -1;
    for (int start = low; start <= high; start += step_span) {
        int sub_high = std::min(high, start + step_span);
        auto scores = correlate_range_filtered(raw_query, start, sub_high);
        if (scores.empty()) continue;
        int local_rel = 0;
        for (int r = 1; r < static_cast<int>(scores.size()); ++r) {
            if (scores[r] > scores[local_rel]) local_rel = r;
        }
        double sc = scores[local_rel];
        int pos = start + local_rel;
        for (int r = 0; r < static_cast<int>(scores.size()); ++r) {
            int p = start + r;
            if (std::abs(p - pos) > RATE / 2 && scores[r] > second_best) {
                second_best = scores[r];
            }
        }
        if (sc >= min_score && (!has_best || sc > best.score)) {
            if (has_best && std::abs(pos - best_pos) > RATE / 2) {
                second_best = std::max(second_best, best.score);
            }
            best_pos = pos;
            best = {pos, sc, method};
            has_best = true;
        }
    }
    if (!has_best) return false;
    if (best.score < 0.42 && best.score < min_ratio * second_best) return false;
    out = best;
    return true;
}

void Matcher::insert_candidate(std::vector<Hit>& found, int max_candidates, const Hit& item, int min_sep) {
    for (auto& cur : found) {
        if (std::abs(cur.start - item.start) <= min_sep) {
            if (item.score > cur.score) cur = item;
            return;
        }
    }
    if (static_cast<int>(found.size()) < max_candidates) {
        found.push_back(item);
    } else {
        size_t min_idx = 0;
        for (size_t i = 1; i < found.size(); ++i) {
            if (found[i].score < found[min_idx].score) min_idx = i;
        }
        if (item.score > found[min_idx].score) found[min_idx] = item;
    }
}

std::vector<Matcher::Hit> Matcher::locate_candidates(const std::vector<float>& query, int max_candidates, bool allow_coarse_fallback) {
    ensure_landmark_index();
    int limit = static_cast<int>(reference_.size()) - static_cast<int>(query.size());
    if (limit < 0 || static_cast<int>(query.size()) < RATE) return {};
    std::vector<float> centered = query;
    double energy = center(centered);
    if (energy < 1e-7) return {};

    std::vector<Hit> found;
    int min_sep = RATE / 2;

    if (!table_hash_.empty()) {
        auto q_lm = extract_landmarks(centered);
        if (!q_lm.empty()) {
            int num_ref_frames = std::max(0, (static_cast<int>(reference_.size()) - LM_FFT) / LM_HOP + 1);
            int bias = 8;
            std::vector<int> histogram(num_ref_frames + bias * 2, 0);
            for (uint64_t lm : q_lm) {
                int32_t hash = static_cast<int32_t>(lm >> 20);
                int q_frame = static_cast<int>(lm & 0xFFFFF);
                int slot = lookup_slot(hash);
                if (slot < 0) continue;
                int s = table_start_[slot];
                int e = s + table_count_[slot];
                for (int k = s; k < e; ++k) {
                    int bin = (landmark_frames_[k] - q_frame) + bias;
                    if (bin >= 1 && bin < static_cast<int>(histogram.size()) - 1) histogram[bin]++;
                }
            }
            std::vector<int> off, votes;
            for (int b = 1; b < static_cast<int>(histogram.size()) - 1; ++b) {
                int v = histogram[b];
                if (v < MIN_LANDMARK_VOTES || v < histogram[b - 1] || v < histogram[b + 1]) continue;
                int sc = histogram[b - 1] + v + histogram[b + 1];
                int raw = std::max(0, std::min(limit, (b - bias) * LM_HOP));
                bool distinct = true;
                for (size_t j = 0; j < off.size(); ++j) {
                    if (std::abs(off[j] - raw) <= min_sep) {
                        distinct = false;
                        if (sc > votes[j]) {
                            off[j] = raw;
                            votes[j] = sc;
                        }
                        break;
                    }
                }
                if (distinct && static_cast<int>(off.size()) < max_candidates * 2) {
                    off.push_back(raw);
                    votes.push_back(sc);
                }
            }
            for (int o : off) {
                int l = std::max(0, o - RATE / 2);
                int h = std::min(limit, o + RATE / 2);
                if (l > h) continue;
                auto local = correlate_range(centered, energy, l, h);
                int best_rel = 0;
                for (int r = 1; r < static_cast<int>(local.size()); ++r) {
                    if (local[r] > local[best_rel]) best_rel = r;
                }
                if (local[best_rel] >= 0.30) {
                    insert_candidate(found, max_candidates, {l + best_rel, local[best_rel], "chorus_cand"}, min_sep);
                }
            }
        }
    }
    if (found.empty() && allow_coarse_fallback) {
        auto scores0 = correlate_coarse_phase(query, 0);
        if (!scores0.empty()) {
            int chunk = std::max(1, (RATE * 10) / 2);
            for (int c_start = 0; c_start < static_cast<int>(scores0.size()); c_start += chunk) {
                int c_end = std::min(static_cast<int>(scores0.size()), c_start + chunk);
                int best_k = c_start;
                for (int k = c_start + 1; k < c_end; ++k) {
                    if (scores0[k] > scores0[best_k]) best_k = k;
                }
                if (scores0[best_k] >= 0.30) {
                    int approx = std::min(limit, best_k * 2);
                    int l = std::max(0, approx - RATE / 2);
                    int h = std::min(limit, approx + RATE / 2);
                    auto local = correlate_range(centered, energy, l, h);
                    int best_rel = 0;
                    for (int r = 1; r < static_cast<int>(local.size()); ++r) {
                        if (local[r] > local[best_rel]) best_rel = r;
                    }
                    if (local[best_rel] >= 0.30) {
                        insert_candidate(found, max_candidates, {l + best_rel, local[best_rel], "chorus_coarse"}, min_sep);
                    }
                }
            }
        }
    }
    return found;
}

bool Matcher::disambiguate_candidates(const std::vector<float>& next_query, const std::vector<Hit>& prior,
                                      int delta_samples, int tol_samples, Hit& out) {
    if (prior.empty() || static_cast<int>(next_query.size()) < RATE) return false;
    bool low_vol_prior = false;
    for (const auto& cand : prior) {
        if (cand.score < 0.28 || cand.method == "fft_lowvol" || cand.method == "loop_landmarks") {
            low_vol_prior = true;
            break;
        }
    }
    double min_disambig = low_vol_prior ? 0.14 : 0.22;
    Hit best;
    bool has_best = false;
    double runner = 0.0;
    for (const auto& cand : prior) {
        int expected = cand.start + delta_samples;
        Hit h;
        if (track_range(next_query, expected - tol_samples, expected + tol_samples, "chorus_disambig", h, min_disambig, 1.12)) {
            if (!has_best || h.score > best.score) {
                if (has_best) runner = std::max(runner, best.score);
                best = h;
                has_best = true;
            } else {
                runner = std::max(runner, h.score);
            }
        }
    }
    if (!has_best) return false;
    if (best.score >= 1.12 * runner || runner == 0.0) {
        out = best;
        return true;
    }
    return false;
}

bool Matcher::locate_with_concert_tempo_tolerance(const std::vector<float>& query, int expected_sample, Hit& out) {
    ensure_stats();
    if (static_cast<int>(query.size()) < 3 * RATE || static_cast<int>(reference_.size()) < 4 * RATE) return false;
    int q_len = static_cast<int>(query.size());
    int slice_len = std::min(q_len, 4 * RATE);
    std::vector<float> slice(query.end() - slice_len, query.end());
    Hit best;
    bool has_best = false;
    for (double live_tempo : {0.985, 1.015, 0.97, 1.03, 0.95, 1.05}) {
        auto warped = resample_linear(slice, 1.0 / live_tempo);
        if (static_cast<int>(warped.size()) < 2 * RATE || reference_.size() < warped.size()) continue;
        Hit h;
        bool found = false;
        if (expected_sample >= 0) {
            int center_s = std::max(0, std::min(static_cast<int>(reference_.size()) - static_cast<int>(warped.size()),
                                                expected_sample + (q_len - slice_len)));
            found = track_range(warped, center_s - 6 * RATE, center_s + 6 * RATE, "concert_tempo", h, 0.25, 1.12);
        }
        if (!found) {
            auto cands = locate_candidates(warped, 1, false);
            if (!cands.empty() && cands[0].score >= 0.28) {
                h = {cands[0].start, cands[0].score, "concert_tempo"};
                found = true;
            }
        }
        if (found && (!has_best || h.score > best.score)) {
            int end_in_ref = std::min(static_cast<int>(reference_.size()), h.start + static_cast<int>(warped.size()));
            int eq_start = std::max(0, end_in_ref - q_len);
            best = {eq_start, h.score, "concert_tempo"};
            has_best = true;
        }
    }
    if (has_best) {
        out = best;
        return true;
    }
    return false;
}

bool Matcher::track_tempo_warped_range(const std::vector<float>& query, int min_sample, int max_sample,
                                       const std::string& method, double min_score, Hit& out) {
    ensure_stats();
    if (static_cast<int>(query.size()) < 2 * RATE || static_cast<int>(reference_.size()) < 3 * RATE) return false;
    int q_len = static_cast<int>(query.size());
    int slice_len = std::min(q_len, 4 * RATE);
    std::vector<float> slice(query.end() - slice_len, query.end());
    int adj = q_len - slice_len;
    Hit best;
    bool has_best = false;
    for (double live_tempo : {0.985, 1.015, 0.97, 1.03}) {
        auto warped = resample_linear(slice, 1.0 / live_tempo);
        if (static_cast<int>(warped.size()) < 2 * RATE || reference_.size() < warped.size()) continue;
        Hit h;
        if (track_range(warped, min_sample + adj - 2 * RATE, max_sample + adj + 2 * RATE, method, h, min_score, 1.10)) {
            if (!has_best || h.score > best.score) {
                int end_in_ref = std::min(static_cast<int>(reference_.size()), h.start + static_cast<int>(warped.size()));
                best = {std::max(0, end_in_ref - q_len), h.score, method};
                has_best = true;
            }
        }
    }
    if (has_best) {
        out = best;
        return true;
    }
    return false;
}

bool Matcher::locate_best_effort(const std::vector<float>& query, int expected_hint_sample, Hit& out) {
    ensure_landmark_index();
    int limit = static_cast<int>(reference_.size()) - static_cast<int>(query.size());
    if (limit < 0) return false;
    std::vector<float> centered = query;
    double energy = center(centered);
    if (energy < 1e-7) return false;

    bool has_hint = expected_hint_sample >= 0 && expected_hint_sample <= limit + 24 * RATE;
    if (!table_hash_.empty()) {
        auto q_lm = extract_landmarks(centered);
        if (!q_lm.empty()) {
            int num_ref_frames = std::max(0, (static_cast<int>(reference_.size()) - LM_FFT) / LM_HOP + 1);
            int bias = 8;
            std::vector<int> histogram(num_ref_frames + bias * 2, 0);
            for (uint64_t lm : q_lm) {
                int32_t hash = static_cast<int32_t>(lm >> 20);
                int q_frame = static_cast<int>(lm & 0xFFFFF);
                int slot = lookup_slot(hash);
                if (slot < 0) continue;
                int start = table_start_[slot];
                int end = start + table_count_[slot];
                for (int k = start; k < end; ++k) {
                    int bin = (landmark_frames_[k] - q_frame) + bias;
                    if (bin >= 1 && bin < static_cast<int>(histogram.size()) - 1) histogram[bin]++;
                }
            }
            int top_offsets[8]{};
            int top_votes[8]{};
            int top_count = 0;
            int min_sep = RATE / 2;
            for (int b = 1; b < static_cast<int>(histogram.size()) - 1; ++b) {
                int v = histogram[b];
                if (v < MIN_LANDMARK_VOTES || v < histogram[b - 1] || v < histogram[b + 1]) continue;
                int sc = histogram[b - 1] + v + histogram[b + 1];
                int raw = (b - bias) * LM_HOP;
                if (raw < -RATE / 2 || raw > limit + RATE / 2) continue;
                int clamped = std::max(0, std::min(limit, raw));
                int merged = -1;
                for (int j = 0; j < top_count; ++j) {
                    if (std::abs(top_offsets[j] - clamped) <= min_sep) {
                        merged = j;
                        break;
                    }
                }
                if (merged >= 0) {
                    if (sc > top_votes[merged]) {
                        top_offsets[merged] = clamped;
                        top_votes[merged] = sc;
                    }
                    continue;
                }
                int replace = -1;
                if (top_count < 8) {
                    replace = top_count++;
                } else {
                    int min_idx = 0;
                    for (int j = 1; j < top_count; ++j) {
                        if (top_votes[j] < top_votes[min_idx]) min_idx = j;
                    }
                    if (sc > top_votes[min_idx]) replace = min_idx;
                }
                if (replace >= 0) {
                    top_offsets[replace] = clamped;
                    top_votes[replace] = sc;
                }
            }
            std::vector<Hit> cand_hits;
            double top_score = 0.0;
            for (int i = 0; i < top_count; ++i) {
                int low = std::max(0, top_offsets[i] - RATE / 2);
                int high = std::min(limit, top_offsets[i] + RATE / 2);
                if (low > high) continue;
                auto local = correlate_range(centered, energy, low, high);
                int best_rel = 0;
                for (int r = 1; r < static_cast<int>(local.size()); ++r) {
                    if (local[r] > local[best_rel]) best_rel = r;
                }
                if (local[best_rel] >= 0.22) {
                    cand_hits.push_back({low + best_rel, local[best_rel], "loop_landmarks"});
                    top_score = std::max(top_score, local[best_rel]);
                }
            }
            double tie_floor = std::max(0.22, top_score * 0.90);
            Hit best;
            bool has_best = false;
            for (const auto& ch : cand_hits) {
                if (has_hint && ch.score >= tie_floor) {
                    if (!has_best || best.score < tie_floor ||
                        std::abs(ch.start - expected_hint_sample) < std::abs(best.start - expected_hint_sample)) {
                        best = ch;
                        has_best = true;
                    }
                } else if (!has_best || ch.score > best.score) {
                    best = ch;
                    has_best = true;
                }
            }
            if (has_best) {
                out = best;
                return true;
            }
        }
    }

    if (has_hint) {
        int clamped_hint = std::max(0, std::min(limit, expected_hint_sample));
        Hit hinted;
        if (track_near(query, clamped_hint, 28 * RATE, hinted, 0.17)) {
            out = {hinted.start, hinted.score, "loop_hint"};
            return true;
        }
    }

    auto scores0 = correlate_coarse_phase(query, 0);
    if (scores0.empty()) return false;
    double max_c0 = 0.0;
    for (double v : scores0) max_c0 = std::max(max_c0, v);
    if (max_c0 < 0.115) return false;
    auto scores1 = correlate_coarse_phase(query, 1);
    double max_c = max_c0;
    for (size_t k = 1; k < scores1.size(); ++k) max_c = std::max(max_c, scores1[k]);
    if (max_c < 0.145) return false;

    double coarse_floor = std::max(0.145, max_c * 0.85);
    int peak_pos[4]{};
    double peak_val[4]{};
    int peak_count = 0;
    int min_sep = RATE / 2;
    for (int pass = 0; pass < 2; ++pass) {
        const auto& arr = (pass == 0) ? scores0 : scores1;
        for (size_t k = pass; k < arr.size(); ++k) {
            double val = arr[k];
            if (val < coarse_floor) continue;
            int full = std::min(limit, pass == 0 ? static_cast<int>(k) * 2 : 2 * static_cast<int>(k) - 1);
            int merged = -1;
            for (int j = 0; j < peak_count; ++j) {
                if (std::abs(peak_pos[j] - full) <= min_sep) {
                    merged = j;
                    break;
                }
            }
            if (merged >= 0) {
                if (val > peak_val[merged]) {
                    peak_pos[merged] = full;
                    peak_val[merged] = val;
                }
                continue;
            }
            if (peak_count < 4) {
                peak_pos[peak_count] = full;
                peak_val[peak_count++] = val;
            } else {
                int min_idx = 0;
                for (int j = 1; j < peak_count; ++j) {
                    if (peak_val[j] < peak_val[min_idx]) min_idx = j;
                }
                if (val > peak_val[min_idx]) {
                    peak_pos[min_idx] = full;
                    peak_val[min_idx] = val;
                }
            }
        }
    }

    std::vector<Hit> refined;
    double top_full = 0.0;
    for (int i = 0; i < peak_count; ++i) {
        int low = std::max(0, peak_pos[i] - RATE / 2);
        int high = std::min(limit, peak_pos[i] + RATE / 2);
        auto local = correlate_range(centered, energy, low, high);
        int best_rel = 0;
        for (int r = 1; r < static_cast<int>(local.size()); ++r) {
            if (local[r] > local[best_rel]) best_rel = r;
        }
        if (local[best_rel] >= 0.17) {
            refined.push_back({low + best_rel, local[best_rel], "loop_fft"});
            top_full = std::max(top_full, local[best_rel]);
        }
    }
    double tie_full_floor = std::max(0.17, top_full * 0.90);
    Hit best_full;
    bool has_full = false;
    for (const auto& h : refined) {
        if (has_hint && h.score >= tie_full_floor) {
            if (!has_full || best_full.score < tie_full_floor ||
                std::abs(h.start - expected_hint_sample) < std::abs(best_full.start - expected_hint_sample)) {
                best_full = h;
                has_full = true;
            }
        } else if (!has_full || h.score > best_full.score) {
            best_full = h;
            has_full = true;
        }
    }
    if (has_full) {
        out = best_full;
        return true;
    }
    return false;
}

Matcher::VersionVerdict Matcher::verify_candidate_audio(const std::vector<float>& mic6k, double shazam_offset_sec, const std::string&) {
    ensure_stats();
    if (static_cast<int>(mic6k.size()) < 3 * RATE || reference_.size() < mic6k.size()) {
        return {false, "UNVERIFIED", "insufficient_audio", 0, 0.0, 1e9, false};
    }
    int half = static_cast<int>(mic6k.size()) / 2;
    if (half >= 2 * RATE) {
        std::vector<float> part_a(mic6k.begin(), mic6k.begin() + half);
        std::vector<float> part_b(mic6k.begin() + half, mic6k.end());
        std::vector<Hit> cands_a, cands_b;
        if (std::isfinite(shazam_offset_sec) && shazam_offset_sec >= 0.0) {
            int hint_sample = static_cast<int>(std::llround(shazam_offset_sec * RATE));
            Hit near_a, near_b;
            bool has_a = track_range(part_a, hint_sample - 12 * RATE, hint_sample + 40 * RATE, "ver_a", near_a, 0.20, 1.15);
            bool has_b = track_range(part_b, hint_sample + half - 12 * RATE, hint_sample + half + 40 * RATE, "ver_b", near_b, 0.20, 1.15);
            int max_hint_diff = (140 * RATE) / 1000;
            if (has_a && has_b && std::abs((near_b.start - near_a.start) - half) <= max_hint_diff) {
                cands_a.push_back(near_a);
                cands_b.push_back(near_b);
            } else {
                cands_a = locate_candidates(part_a, 6, false);
                cands_b = locate_candidates(part_b, 6, false);
                if (has_a) cands_a.push_back(near_a);
                if (has_b) cands_b.push_back(near_b);
            }
        } else {
            cands_a = locate_candidates(part_a, 6, false);
            cands_b = locate_candidates(part_b, 6, false);
        }
        int max_diff_samples = (140 * RATE) / 1000;
        Hit best_a;
        bool has_best = false;
        double best_score = 0.0, runner_score = 0.0, best_err_ms = 1e9;
        int consistent_count = 0;
        for (const auto& ha : cands_a) {
            for (const auto& hb : cands_b) {
                int diff = std::abs((hb.start - ha.start) - half);
                if (diff <= max_diff_samples) {
                    double sc = std::min(ha.score, hb.score);
                    if (sc >= 0.24) {
                        consistent_count++;
                        double err_ms = 1000.0 * diff / RATE;
                        if (sc > best_score) {
                            runner_score = std::max(runner_score, best_score);
                            best_score = sc;
                            best_a = ha;
                            has_best = true;
                            best_err_ms = err_ms;
                        } else {
                            runner_score = std::max(runner_score, sc);
                        }
                    }
                }
            }
        }
        if (has_best) {
            bool ambig = consistent_count > 1 && best_score < 1.18 * runner_score;
            return {true, "VERIFIED", "multi_section_aligned", best_a.start, best_score, best_err_ms, ambig};
        }
        if ((!cands_a.empty() && !cands_b.empty() && cands_a[0].score >= 0.45 && cands_b[0].score >= 0.45) ||
            (!cands_a.empty() && cands_a[0].score >= 0.58) ||
            (!cands_b.empty() && cands_b[0].score >= 0.58)) {
            double sc = std::max(!cands_a.empty() ? cands_a[0].score : 0.0, !cands_b.empty() ? cands_b[0].score : 0.0);
            return {false, "MISMATCH_SECTION", "inconsistent_cut_or_inserted_section", 0, sc, 9999.0, false};
        }
    }

    Hit direct_hit;
    bool has_direct = false;
    if (std::isfinite(shazam_offset_sec) && shazam_offset_sec >= 0.0) {
        int hint = static_cast<int>(std::llround(shazam_offset_sec * RATE));
        has_direct = track_range(mic6k, hint - 12 * RATE, hint + 40 * RATE, "ver_full", direct_hit, 0.22, 1.15);
    }
    if (!has_direct) {
        auto lm = locate_candidates(mic6k, 1, false);
        if (!lm.empty()) {
            direct_hit = lm[0];
            has_direct = true;
        }
    }
    if (has_direct && direct_hit.score >= 0.34) {
        return {true, "VERIFIED", "single_section_aligned", direct_hit.start, direct_hit.score, 0.0, false};
    }

    int probe_start = std::max(0, static_cast<int>(mic6k.size()) - 4 * RATE);
    std::vector<float> probe_slice(mic6k.begin() + probe_start, mic6k.end());
    for (double ratio : {0.88, 1.12}) {
        auto warped = resample_linear(probe_slice, ratio);
        if (static_cast<int>(warped.size()) >= 2 * RATE) {
            auto wc = locate_candidates(warped, 2, false);
            if (!wc.empty() && wc[0].score >= 0.36) {
                char buf[64];
                std::snprintf(buf, sizeof(buf), "tempo_mismatch_%.2fx", ratio);
                return {false, "MISMATCH_TEMPO", buf, 0, wc[0].score, 9999.0, false};
            }
        }
    }
    return {false, "MISMATCH_AUDIO", "no_matching_audio_section", 0, 0.0, 9999.0, false};
}

} // namespace songsync
