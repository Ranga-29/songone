#include "tracker.hpp"
#include "matcher.hpp"
#include <algorithm>
#include <cmath>
#include <cstring>

namespace songsync {

std::vector<float> ChromaIndex::extract_chroma(const std::vector<float>& pcm_6k, int& out_frames) {
    out_frames = 0;
    if (static_cast<int>(pcm_6k.size()) < FRAME) return {};
    int nf = (static_cast<int>(pcm_6k.size()) - FRAME) / HOP + 1;
    out_frames = nf;
    std::vector<float> out(static_cast<size_t>(nf) * 12, 0.0f);
    std::vector<float> re(FRAME), im(FRAME);
    for (int f = 0; f < nf; ++f) {
        int base = f * HOP;
        for (int i = 0; i < FRAME; ++i) {
            double w = 0.5 * (1.0 - std::cos(2.0 * 3.14159265358979323846 * i / FRAME));
            re[i] = static_cast<float>(pcm_6k[base + i] * w);
            im[i] = 0.0f;
        }
        Matcher::fft(re, im, false);
        float* row = &out[static_cast<size_t>(f) * 12];
        for (int b = 12; b < FRAME / 2; ++b) {
            double freq = static_cast<double>(b) * Matcher::RATE / FRAME;
            if (freq < 65.0 || freq > 2600.0) continue;
            double midi = 69.0 + 12.0 * std::log2(freq / 440.0);
            int pc = ((static_cast<int>(std::llround(midi)) % 12) + 12) % 12;
            float p = re[b] * re[b] + im[b] * im[b];
            row[pc] += p;
        }
        double norm = 0.0;
        for (int pc = 0; pc < 12; ++pc) norm += row[pc] * row[pc];
        norm = std::sqrt(norm);
        if (norm > 1e-9) {
            for (int pc = 0; pc < 12; ++pc) row[pc] = static_cast<float>(row[pc] / norm);
        }
    }
    return out;
}

ChromaIndex ChromaIndex::build(const std::vector<float>& pcm_6k) {
    ChromaIndex idx;
    idx.chroma_frames_ = extract_chroma(pcm_6k, idx.num_frames);
    return idx;
}

std::vector<ChromaIndex::Hit> ChromaIndex::search_top_k(const std::vector<float>& query_6k, int k, double min_cosine, int min_sep_samples) const {
    int qf = 0;
    auto q_chroma = extract_chroma(query_6k, qf);
    if (qf == 0 || num_frames < qf) return {};
    int limit = num_frames - qf;
    std::vector<Hit> hits;
    for (int pos = 0; pos <= limit; ++pos) {
        double sum = 0.0;
        for (int t = 0; t < qf; ++t) {
            const float* rf = &chroma_frames_[static_cast<size_t>(pos + t) * 12];
            const float* qrow = &q_chroma[static_cast<size_t>(t) * 12];
            for (int pc = 0; pc < 12; ++pc) sum += rf[pc] * qrow[pc];
        }
        double cos_sim = sum / static_cast<double>(qf);
        if (cos_sim >= min_cosine) {
            int sample_pos = pos * HOP;
            bool merged = false;
            for (auto& h : hits) {
                if (std::abs(h.start_sample - sample_pos) <= min_sep_samples) {
                    if (cos_sim > h.cosine) {
                        h.start_sample = sample_pos;
                        h.cosine = cos_sim;
                    }
                    merged = true;
                    break;
                }
            }
            if (!merged) hits.push_back({sample_pos, cos_sim});
        }
    }
    std::sort(hits.begin(), hits.end(), [](const Hit& a, const Hit& b) { return a.cosine > b.cosine; });
    if (static_cast<int>(hits.size()) > k) hits.resize(k);
    return hits;
}

void SongIdentityTracker::confirm(const std::string& key, int64_t now_ms) {
    confirmed_key_ = key;
    confirmed_at_ms_ = now_ms;
    candidate_key_.clear();
    candidate_hits_ = 0;
}

void SongIdentityTracker::on_local_match(int64_t now_ms) {
    last_local_match_ms_ = now_ms;
    candidate_key_.clear();
    candidate_hits_ = 0;
}

void SongIdentityTracker::reset() {
    confirmed_key_.clear();
    candidate_key_.clear();
    candidate_hits_ = 0;
    confirmed_at_ms_ = 0;
    last_local_match_ms_ = 0;
}

bool SongIdentityTracker::observe_candidate(const std::string& key, double confidence, int64_t, bool fast_mode) {
    if (key.empty() || key == confirmed_key_) {
        candidate_key_.clear();
        candidate_hits_ = 0;
        return false;
    }
    if (key == candidate_key_) {
        candidate_hits_++;
    } else {
        candidate_key_ = key;
        candidate_hits_ = 1;
    }
    int needed = (fast_mode && confidence >= 0.85) ? 1 : 2;
    return candidate_hits_ >= needed;
}

int64_t SongIdentityTracker::next_check_delay_ms(int64_t ms_since_real, bool audible_external, bool fast_mode, bool short_track) const {
    if (!audible_external) return 6000;
    if (fast_mode || short_track) {
        return ms_since_real >= 6000 ? 1800 : 2800;
    }
    return ms_since_real >= 8000 ? 3500 : 5000;
}

} // namespace songsync
