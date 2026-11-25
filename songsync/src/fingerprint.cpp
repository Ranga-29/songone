#include "fingerprint.hpp"
#include "matcher.hpp"

#include <algorithm>
#include <cmath>
#include <cstdint>
#include <vector>

namespace songsync {
namespace {
constexpr double PI = 3.14159265358979323846;
constexpr int FRAME = 2048;
constexpr int HOP = 128;
constexpr int BINS = FRAME / 2 + 1;
constexpr int HISTORY = 256;
constexpr int FREQ_DISTANCES[] = {2, 3, 6, 9};
constexpr int TIME_DISTANCES[] = {4, 7, 14, 21, 28, 35, 42};
constexpr int SPREAD_LAGS[] = {1, 3, 6};

inline int slot_idx(int frame) {
    return frame & (HISTORY - 1);
}

inline double magnitude_val(float power) {
    return std::log(std::max(1.0f / 64.0f, power)) * 1477.3 + 6144.0;
}

inline int band_for_hz(int hertz) {
    if (hertz < 250 || hertz > 5500) return -1;
    if (hertz < 520) return 0;
    if (hertz < 1450) return 1;
    return hertz < 3500 ? 2 : 3;
}

bool is_peak(float peak, int bin, int frame, const std::vector<float>& neighbors,
             const std::vector<std::vector<float>>& spread) {
    for (int d : FREQ_DISTANCES) {
        if (peak <= neighbors[bin - d] || peak <= neighbors[bin + d]) return false;
    }
    for (int d : TIME_DISTANCES) {
        if (peak <= spread[slot_idx(frame - d)][bin] || peak <= spread[slot_idx(frame + d)][bin]) {
            return false;
        }
    }
    return true;
}

void write_le(std::vector<uint8_t>& out, uint32_t value, int bytes) {
    for (int i = 0; i < bytes; ++i) {
        out.push_back(static_cast<uint8_t>((value >> (8 * i)) & 0xFF));
    }
}

uint32_t crc32_ieee(const uint8_t* data, size_t len) {
    uint32_t crc = 0xFFFFFFFFu;
    for (size_t i = 0; i < len; ++i) {
        crc ^= data[i];
        for (int b = 0; b < 8; ++b) {
            crc = (crc & 1u) ? ((crc >> 1) ^ 0xEDB88320u) : (crc >> 1);
        }
    }
    return ~crc;
}

std::string base64_encode(const std::vector<uint8_t>& data) {
    static constexpr char B64[] = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
    std::string out;
    out.reserve(((data.size() + 2) / 3) * 4);
    for (size_t i = 0; i < data.size(); i += 3) {
        uint32_t b = static_cast<uint32_t>(data[i]) << 16;
        if (i + 1 < data.size()) b |= static_cast<uint32_t>(data[i + 1]) << 8;
        if (i + 2 < data.size()) b |= static_cast<uint32_t>(data[i + 2]);
        out.push_back(B64[(b >> 18) & 0x3F]);
        out.push_back(B64[(b >> 12) & 0x3F]);
        out.push_back(i + 1 < data.size() ? B64[(b >> 6) & 0x3F] : '=');
        out.push_back(i + 2 < data.size() ? B64[b & 0x3F] : '=');
    }
    return out;
}
} // namespace

std::string OnlineFingerprint::encode(const std::vector<int16_t>& samples) {
    std::vector<float> window(FRAME);
    for (int i = 0; i < FRAME; ++i) {
        double w = std::sin(PI * (i + 1) / (FRAME + 1));
        window[i] = static_cast<float>(w * w);
    }
    std::vector<float> re(FRAME, 0.0f), im(FRAME, 0.0f);
    std::vector<std::vector<float>> power(HISTORY, std::vector<float>(BINS, 0.0f));
    std::vector<std::vector<float>> spread(HISTORY, std::vector<float>(BINS, 0.0f));
    std::vector<uint8_t> bands[4];
    int last_frame[4]{0, 0, 0, 0};

    int n_samples = static_cast<int>(samples.size());
    for (int frame = 0; (frame + 1) * HOP <= n_samples; ++frame) {
        int start = (frame + 1) * HOP - FRAME;
        for (int i = 0; i < FRAME; ++i) {
            re[i] = (start + i < 0) ? 0.0f : static_cast<float>(samples[start + i]) * window[i];
        }
        std::fill(im.begin(), im.end(), 0.0f);
        Matcher::fft(re, im, false);
        auto& p = power[slot_idx(frame)];
        auto& s = spread[slot_idx(frame)];
        for (int i = 0; i < BINS; ++i) {
            p[i] = std::max(1e-10f, (re[i] * re[i] + im[i] * im[i]) / 131072.0f);
        }
        for (int i = 0; i < BINS; ++i) {
            s[i] = (i + 2 < BINS) ? std::max(p[i], std::max(p[i + 1], p[i + 2])) : p[i];
        }
        for (int lag : SPREAD_LAGS) {
            auto& earlier = spread[slot_idx(frame - lag)];
            for (int bin = 0; bin < BINS; ++bin) {
                earlier[bin] = std::max(earlier[bin], s[bin]);
            }
        }
        if (frame < 45) continue;
        const auto& candidate = power[slot_idx(frame - 45)];
        const auto& neighbors = spread[slot_idx(frame - 48)];
        for (int bin = 10; bin <= 1014; ++bin) {
            float peak = candidate[bin];
            if (peak < 1.0f / 64.0f || peak < neighbors[bin - 1] || !is_peak(peak, bin - 1, frame - 48, neighbors, spread)) {
                continue;
            }
            double mag = magnitude_val(peak);
            double lower = magnitude_val(candidate[bin - 1]);
            double upper = magnitude_val(candidate[bin + 1]);
            double curvature = 2.0 * mag - lower - upper;
            if (curvature <= 0.0) continue;
            int refined_bin = bin * 64 + static_cast<int>((upper - lower) * 32.0 / curvature);
            int band = band_for_hz(refined_bin * 125 / 1024);
            if (band < 0) continue;
            auto& out = bands[band];
            int peak_frame = frame - 45;
            int delta = peak_frame - last_frame[band];
            if (delta >= 255) {
                out.push_back(255);
                write_le(out, static_cast<uint32_t>(peak_frame), 4);
                delta = 0;
            }
            out.push_back(static_cast<uint8_t>(delta));
            write_le(out, static_cast<uint32_t>(static_cast<int>(mag)), 2);
            write_le(out, static_cast<uint32_t>(refined_bin), 2);
            last_frame[band] = peak_frame;
        }
    }

    std::vector<uint8_t> body;
    for (int i = 0; i < 4; ++i) {
        if (bands[i].empty()) continue;
        write_le(body, 0x60030040u + static_cast<uint32_t>(i), 4);
        write_le(body, static_cast<uint32_t>(bands[i].size()), 4);
        body.insert(body.end(), bands[i].begin(), bands[i].end());
        while (body.size() % 4 != 0) body.push_back(0);
    }
    if (body.empty()) return "";

    uint32_t length = static_cast<uint32_t>(body.size() + 8);
    std::vector<uint8_t> buf;
    buf.reserve(48 + length);
    write_le(buf, 0xcafe2580u, 4);
    write_le(buf, 0u, 4);
    write_le(buf, length, 4);
    write_le(buf, 0x94119c00u, 4);
    write_le(buf, 0u, 4);
    write_le(buf, 0u, 4);
    write_le(buf, 0u, 4);
    write_le(buf, 3u << 27, 4);
    write_le(buf, 0u, 4);
    write_le(buf, 0u, 4);
    write_le(buf, static_cast<uint32_t>(n_samples + 3840), 4);
    write_le(buf, 0x007c0000u, 4);
    write_le(buf, 0x40000000u, 4);
    write_le(buf, length, 4);
    buf.insert(buf.end(), body.begin(), body.end());

    uint32_t crc = crc32_ieee(buf.data() + 8, buf.size() - 8);
    buf[4] = static_cast<uint8_t>(crc & 0xFF);
    buf[5] = static_cast<uint8_t>((crc >> 8) & 0xFF);
    buf[6] = static_cast<uint8_t>((crc >> 16) & 0xFF);
    buf[7] = static_cast<uint8_t>((crc >> 24) & 0xFF);
    return "data:audio/vnd.shazam.sig;base64," + base64_encode(buf);
}

} // namespace songsync
