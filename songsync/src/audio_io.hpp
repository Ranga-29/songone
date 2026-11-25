#pragma once
#include "effects.hpp"
#include "matcher.hpp"
#include "playback_timing.hpp"

#include <atomic>
#include <condition_variable>
#include <cstdint>
#include <memory>
#include <mutex>
#include <string>
#include <vector>

namespace songsync {

struct AudioDeviceInfo {
    std::string id;
    std::string name;
    bool is_default = false;
};

struct DecodedAudio {
    int playback_rate = 48000;
    int channels = 2;
    std::vector<float> playback_pcm; // interleaved stereo at playback_rate
    std::vector<float> matching_6k;  // mono at Matcher::RATE (6000 Hz)
    int total_frames() const { return channels > 0 ? static_cast<int>(playback_pcm.size()) / channels : 0; }
    int duration_ms() const { return playback_rate > 0 ? static_cast<int>(static_cast<int64_t>(total_frames()) * 1000 / playback_rate) : 0; }
};

bool decode_audio_file(const std::string& path, DecodedAudio& out, std::string* err = nullptr);

struct CaptureSnapshot {
    std::vector<float> query;
    std::vector<float> tracking;
    int64_t end_ns = 0;
};

class CaptureWindow {
public:
    static constexpr int CAPTURE_RATE = 48000;
    static constexpr int MAX_SECONDS = 32;

    void push_48k_mono(const float* samples, size_t count, int64_t now_ns);
    bool snapshot(int query_samples_6k, int tracking_samples_6k, CaptureSnapshot& out) const;
    bool snapshot_initial(int min_query_6k, int max_query_6k, int tracking_samples_6k, CaptureSnapshot& out) const;
    std::vector<int16_t> snapshot_shazam_16k(int seconds, int64_t* out_clip_start_ns = nullptr) const;
    std::vector<int16_t> snapshot_shazam_16k_range(int skip_recent_sec, int clip_sec, int64_t* out_clip_start_ns = nullptr) const;
    void clear();

private:
    mutable std::mutex mu_;
    std::vector<float> ring_6k_;
    std::vector<int16_t> ring_16k_;
    int64_t last_sample_ns_ = 0;
    double acc_6k_ = 0.0;
    int acc_6k_n_ = 0;
    double acc_16k_ = 0.0;
    int acc_16k_n_ = 0;
};

class AudioDeviceManager {
public:
    static std::vector<AudioDeviceInfo> list_capture_devices();
    static std::vector<AudioDeviceInfo> list_playback_devices();
};

class CaptureSession {
public:
    CaptureSession();
    ~CaptureSession();

    bool start(const std::string& device_id, std::shared_ptr<CaptureWindow> window, std::string* err = nullptr);
    void stop();

private:
    struct Impl;
    std::unique_ptr<Impl> impl_;
};

class PcmPlayer {
public:
    PcmPlayer();
    ~PcmPlayer();

    bool start(std::shared_ptr<const DecodedAudio> audio, const std::string& output_device_id,
               double start_ms, AudioMode mode, ChannelRoutingMode routing, double volume, std::string* err = nullptr);
    void stop();
    void set_paused(bool paused);
    bool is_paused() const;
    void seek_ms(double ms);
    void set_rate_scale(double scale);
    void set_audio_mode(AudioMode mode);
    void set_channel_routing(ChannelRoutingMode routing);
    void set_volume(double vol);
    double position_ms() const;
    int64_t position_ns() const;
    std::vector<float> recent_playback_6k(int samples, int64_t at_ns) const;

private:
    struct Impl;
    std::unique_ptr<Impl> impl_;
};

int64_t steady_now_ns();

} // namespace songsync
