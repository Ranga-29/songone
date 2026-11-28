#define MINIAUDIO_IMPLEMENTATION
#include "audio_io.hpp"
#include "utf8_path.hpp"
#include <miniaudio.h>

#ifndef NOMINMAX
#define NOMINMAX
#endif
#include <windows.h>
#include <mfapi.h>
#include <mfidl.h>
#include <mfreadwrite.h>
#include <mferror.h>

#include <algorithm>
#include <chrono>
#include <cmath>
#include <cstring>

namespace songsync {

int64_t steady_now_ns() {
    return std::chrono::duration_cast<std::chrono::nanoseconds>(
        std::chrono::steady_clock::now().time_since_epoch()).count();
}

namespace {
std::vector<float> build_matching_6k(const std::vector<float>& stereo_48k) {
    size_t frames = stereo_48k.size() / 2;
    size_t out_n = frames / 8;
    std::vector<float> out(out_n);
    for (size_t i = 0; i < out_n; ++i) {
        double sum = 0.0;
        size_t base = i * 8;
        for (size_t k = 0; k < 8; ++k) {
            size_t idx = (base + k) * 2;
            sum += 0.5 * (stereo_48k[idx] + stereo_48k[idx + 1]);
        }
        out[i] = static_cast<float>(sum / 8.0);
    }
    return out;
}

bool decode_with_mf(const std::filesystem::path& path, DecodedAudio& out, std::string* err) {
    HRESULT hr_com = CoInitializeEx(nullptr, COINIT_MULTITHREADED);
    bool did_com = SUCCEEDED(hr_com);
    HRESULT hr_mf = MFStartup(MF_VERSION, MFSTARTUP_NOSOCKET);
    if (FAILED(hr_mf)) {
        if (did_com) CoUninitialize();
        if (err) *err = "MFStartup failed";
        return false;
    }

    IMFSourceReader* reader = nullptr;
    HRESULT hr = MFCreateSourceReaderFromURL(path.c_str(), nullptr, &reader);
    if (FAILED(hr) || !reader) {
        MFShutdown();
        if (did_com) CoUninitialize();
        if (err) *err = "Media Foundation could not open audio file";
        return false;
    }

    IMFMediaType* partial = nullptr;
    hr = MFCreateMediaType(&partial);
    if (FAILED(hr)) {
        reader->Release();
        MFShutdown();
        if (did_com) CoUninitialize();
        if (err) *err = "Failed to create Media Foundation audio format";
        return false;
    }
    partial->SetGUID(MF_MT_MAJOR_TYPE, MFMediaType_Audio);
    partial->SetGUID(MF_MT_SUBTYPE, MFAudioFormat_Float);
    partial->SetUINT32(MF_MT_AUDIO_SAMPLES_PER_SECOND, 48000);
    partial->SetUINT32(MF_MT_AUDIO_NUM_CHANNELS, 2);
    partial->SetUINT32(MF_MT_AUDIO_BITS_PER_SAMPLE, 32);
    hr = reader->SetCurrentMediaType(static_cast<DWORD>(MF_SOURCE_READER_FIRST_AUDIO_STREAM), nullptr, partial);
    partial->Release();
    if (FAILED(hr)) {
        reader->Release();
        MFShutdown();
        if (did_com) CoUninitialize();
        if (err) *err = "Failed to configure Media Foundation PCM output";
        return false;
    }

    std::vector<float> pcm;
    while (true) {
        DWORD flags = 0;
        IMFSample* sample = nullptr;
        hr = reader->ReadSample(static_cast<DWORD>(MF_SOURCE_READER_FIRST_AUDIO_STREAM), 0, nullptr, &flags, nullptr, &sample);
        if (FAILED(hr) || (flags & MF_SOURCE_READERF_ENDOFSTREAM)) {
            if (sample) sample->Release();
            break;
        }
        if (sample) {
            IMFMediaBuffer* buf = nullptr;
            if (SUCCEEDED(sample->ConvertToContiguousBuffer(&buf)) && buf) {
                BYTE* data = nullptr;
                DWORD len = 0;
                if (SUCCEEDED(buf->Lock(&data, nullptr, &len))) {
                    if (data && len >= sizeof(float)) {
                        size_t floats = len / sizeof(float);
                        size_t old = pcm.size();
                        pcm.resize(old + floats);
                        std::memcpy(pcm.data() + old, data, floats * sizeof(float));
                    }
                    buf->Unlock();
                }
                buf->Release();
            }
            sample->Release();
        }
        if (pcm.size() > static_cast<size_t>(Matcher::MAX_SAMPLES) * 16) break;
    }

    reader->Release();
    MFShutdown();
    if (did_com) CoUninitialize();

    if (FAILED(hr)) {
        if (err) *err = "Media Foundation could not finish decoding audio";
        return false;
    }
    if (pcm.size() < 48000) {
        if (err) *err = "Decoded audio was too short";
        return false;
    }
    out.playback_rate = 48000;
    out.channels = 2;
    out.playback_pcm = std::move(pcm);
    out.matching_6k = build_matching_6k(out.playback_pcm);
    return true;
}
} // namespace

bool decode_audio_file(const std::string& path, DecodedAudio& out, std::string* err) {
    const auto native_path = path_from_utf8(path);
    if (decode_with_mf(native_path, out, err)) return true;

    ma_decoder_config cfg = ma_decoder_config_init(ma_format_f32, 2, 48000);
    ma_decoder decoder;
    if (ma_decoder_init_file_w(native_path.c_str(), &cfg, &decoder) != MA_SUCCESS) {
        return false;
    }
    std::vector<float> pcm;
    float chunk[4096 * 2];
    while (true) {
        ma_uint64 read_frames = 0;
        ma_result r = ma_decoder_read_pcm_frames(&decoder, chunk, 4096, &read_frames);
        if (read_frames > 0) {
            pcm.insert(pcm.end(), chunk, chunk + read_frames * 2);
        }
        if (r != MA_SUCCESS || read_frames == 0 ||
            pcm.size() >= static_cast<size_t>(Matcher::MAX_SAMPLES) * 16) break;
    }
    ma_decoder_uninit(&decoder);
    if (pcm.size() < 48000) return false;
    out.playback_rate = 48000;
    out.channels = 2;
    out.playback_pcm = std::move(pcm);
    out.matching_6k = build_matching_6k(out.playback_pcm);
    return true;
}

void CaptureWindow::push_48k_mono(const float* samples, size_t count, int64_t now_ns) {
    std::lock_guard<std::mutex> lock(mu_);
    last_sample_ns_ = now_ns;
    for (size_t i = 0; i < count; ++i) {
        float s = samples[i];
        acc_6k_ += s;
        if (++acc_6k_n_ == 8) {
            ring_6k_.push_back(static_cast<float>(acc_6k_ / 8.0));
            acc_6k_ = 0.0;
            acc_6k_n_ = 0;
        }
        acc_16k_ += s;
        if (++acc_16k_n_ == 3) {
            double v = (acc_16k_ / 3.0) * 32767.0;
            ring_16k_.push_back(static_cast<int16_t>(std::max(-32767.0, std::min(32767.0, std::round(v)))));
            acc_16k_ = 0.0;
            acc_16k_n_ = 0;
        }
    }
    constexpr size_t max_6k = static_cast<size_t>(MAX_SECONDS) * Matcher::RATE;
    if (ring_6k_.size() > max_6k) {
        ring_6k_.erase(ring_6k_.begin(), ring_6k_.begin() + (ring_6k_.size() - max_6k));
    }
    constexpr size_t max_16k = static_cast<size_t>(MAX_SECONDS) * 16000;
    if (ring_16k_.size() > max_16k) {
        ring_16k_.erase(ring_16k_.begin(), ring_16k_.begin() + (ring_16k_.size() - max_16k));
    }
}

bool CaptureWindow::snapshot(int query_samples_6k, int tracking_samples_6k, CaptureSnapshot& out) const {
    std::lock_guard<std::mutex> lock(mu_);
    if (static_cast<int>(ring_6k_.size()) < std::max(query_samples_6k, tracking_samples_6k) || last_sample_ns_ == 0) {
        return false;
    }
    out.query.assign(ring_6k_.end() - query_samples_6k, ring_6k_.end());
    out.tracking.assign(ring_6k_.end() - tracking_samples_6k, ring_6k_.end());
    out.end_ns = last_sample_ns_;
    return true;
}

bool CaptureWindow::snapshot_initial(int min_query_6k, int max_query_6k, int tracking_samples_6k, CaptureSnapshot& out) const {
    std::lock_guard<std::mutex> lock(mu_);
    if (static_cast<int>(ring_6k_.size()) < std::max(min_query_6k, tracking_samples_6k) || last_sample_ns_ == 0) {
        return false;
    }
    int q_len = std::min(max_query_6k, static_cast<int>(ring_6k_.size()));
    out.query.assign(ring_6k_.end() - q_len, ring_6k_.end());
    out.tracking.assign(ring_6k_.end() - tracking_samples_6k, ring_6k_.end());
    out.end_ns = last_sample_ns_;
    return true;
}

std::vector<int16_t> CaptureWindow::snapshot_shazam_16k(int seconds, int64_t* out_clip_start_ns) const {
    return snapshot_shazam_16k_range(0, seconds, out_clip_start_ns);
}

std::vector<int16_t> CaptureWindow::snapshot_shazam_16k_range(int skip_recent_sec, int clip_sec, int64_t* out_clip_start_ns) const {
    std::lock_guard<std::mutex> lock(mu_);
    size_t skip = static_cast<size_t>(std::max(0, skip_recent_sec)) * 16000;
    size_t want = static_cast<size_t>(std::max(1, clip_sec)) * 16000;
    if (ring_16k_.size() <= skip + 16000) return {};
    size_t end = ring_16k_.size() - skip;
    size_t start = end > want ? (end - want) : 0;
    if (out_clip_start_ns) {
        int64_t age_ns = static_cast<int64_t>(ring_16k_.size() - start) * 1'000'000'000LL / 16000LL;
        *out_clip_start_ns = last_sample_ns_ - age_ns;
    }
    return std::vector<int16_t>(ring_16k_.begin() + start, ring_16k_.begin() + end);
}

void CaptureWindow::clear() {
    std::lock_guard<std::mutex> lock(mu_);
    ring_6k_.clear();
    ring_16k_.clear();
    last_sample_ns_ = 0;
    acc_6k_ = 0.0; acc_6k_n_ = 0;
    acc_16k_ = 0.0; acc_16k_n_ = 0;
}

std::vector<AudioDeviceInfo> AudioDeviceManager::list_capture_devices() {
    std::vector<AudioDeviceInfo> out;
    ma_context ctx;
    if (ma_context_init(nullptr, 0, nullptr, &ctx) != MA_SUCCESS) return out;
    ma_device_info* cap = nullptr;
    ma_uint32 cap_count = 0;
    if (ma_context_get_devices(&ctx, nullptr, nullptr, &cap, &cap_count) == MA_SUCCESS) {
        for (ma_uint32 i = 0; i < cap_count; ++i) {
            out.push_back({std::to_string(i), cap[i].name, cap[i].isDefault != 0});
        }
    }
    ma_context_uninit(&ctx);
    return out;
}

std::vector<AudioDeviceInfo> AudioDeviceManager::list_playback_devices() {
    std::vector<AudioDeviceInfo> out;
    ma_context ctx;
    if (ma_context_init(nullptr, 0, nullptr, &ctx) != MA_SUCCESS) return out;
    ma_device_info* pb = nullptr;
    ma_uint32 pb_count = 0;
    if (ma_context_get_devices(&ctx, &pb, &pb_count, nullptr, nullptr) == MA_SUCCESS) {
        for (ma_uint32 i = 0; i < pb_count; ++i) {
            out.push_back({std::to_string(i), pb[i].name, pb[i].isDefault != 0});
        }
    }
    ma_context_uninit(&ctx);
    return out;
}

struct CaptureSession::Impl {
    ma_context ctx{};
    ma_device dev{};
    bool ctx_ok = false;
    bool dev_ok = false;
    std::shared_ptr<CaptureWindow> window;

    static void callback(ma_device* dev, void*, const void* input, ma_uint32 frame_count) {
        auto* impl = static_cast<Impl*>(dev->pUserData);
        if (!impl || !impl->window || !input || frame_count == 0) return;
        impl->window->push_48k_mono(static_cast<const float*>(input), frame_count, steady_now_ns());
    }
};

CaptureSession::CaptureSession() = default;
CaptureSession::~CaptureSession() { stop(); }

bool CaptureSession::start(const std::string& device_id, std::shared_ptr<CaptureWindow> window, std::string* err) {
    stop();
    impl_ = std::make_unique<Impl>();
    impl_->window = std::move(window);
    if (ma_context_init(nullptr, 0, nullptr, &impl_->ctx) != MA_SUCCESS) {
        if (err) *err = "Audio context init failed";
        return false;
    }
    impl_->ctx_ok = true;

    ma_device_config cfg = ma_device_config_init(ma_device_type_capture);
    cfg.capture.format = ma_format_f32;
    cfg.capture.channels = 1;
    cfg.sampleRate = CaptureWindow::CAPTURE_RATE;
    cfg.dataCallback = &Impl::callback;
    cfg.pUserData = impl_.get();

    if (!device_id.empty()) {
        ma_device_info* cap = nullptr;
        ma_uint32 cap_count = 0;
        if (ma_context_get_devices(&impl_->ctx, nullptr, nullptr, &cap, &cap_count) == MA_SUCCESS) {
            try {
                ma_uint32 idx = static_cast<ma_uint32>(std::stoul(device_id));
                if (idx < cap_count) cfg.capture.pDeviceID = &cap[idx].id;
            } catch (...) {}
        }
    }

    if (ma_device_init(&impl_->ctx, &cfg, &impl_->dev) != MA_SUCCESS) {
        if (err) *err = "Microphone open failed";
        stop();
        return false;
    }
    impl_->dev_ok = true;
    if (ma_device_start(&impl_->dev) != MA_SUCCESS) {
        if (err) *err = "Microphone start failed";
        stop();
        return false;
    }
    return true;
}

void CaptureSession::stop() {
    if (!impl_) return;
    if (impl_->dev_ok) {
        ma_device_uninit(&impl_->dev);
        impl_->dev_ok = false;
    }
    if (impl_->ctx_ok) {
        ma_context_uninit(&impl_->ctx);
        impl_->ctx_ok = false;
    }
    impl_.reset();
}

struct PcmPlayer::Impl {
    ma_context ctx{};
    ma_device dev{};
    bool ctx_ok = false;
    bool dev_ok = false;
    std::shared_ptr<const DecodedAudio> audio;
    mutable std::mutex mu;
    PlaybackTiming::SampleCursor cursor{48000, 0};
    FadeEnvelope fade{48000, 180.0, 120.0};
    BiquadShelfFilter eq{AudioMode::Normal, 48000, 2};
    ChannelRoutingMode routing = ChannelRoutingMode::Stereo;
    double volume = 1.0;
    bool paused = false;
    int64_t last_cb_ns = 0;

    static void callback(ma_device* dev, void* output, const void*, ma_uint32 frame_count) {
        auto* impl = static_cast<Impl*>(dev->pUserData);
        float* out = static_cast<float*>(output);
        if (!impl || !impl->audio || frame_count == 0) {
            if (out) std::memset(out, 0, frame_count * 2 * sizeof(float));
            return;
        }
        std::lock_guard<std::mutex> lock(impl->mu);
        impl->last_cb_ns = steady_now_ns();
        if (impl->paused) {
            std::memset(out, 0, frame_count * 2 * sizeof(float));
            return;
        }
        const auto& pcm = impl->audio->playback_pcm;
        int total_frames = impl->audio->total_frames();
        for (ma_uint32 f = 0; f < frame_count; ++f) {
            int cur_frame = static_cast<int>(impl->cursor.cursor_fp >> PlaybackTiming::SampleCursor::FRAC_BITS);
            double l = 0.0, r = 0.0;
            if (cur_frame < total_frames) {
                l = pcm[static_cast<size_t>(cur_frame) * 2];
                r = pcm[static_cast<size_t>(cur_frame) * 2 + 1];
            }
            double fl = 0.0, fr = 0.0;
            impl->eq.process_stereo_frame(l * 32767.0, r * 32767.0, fl, fr);
            double env = impl->fade.next_sample_gain() * impl->volume;
            out[f * 2] = static_cast<float>((fl / 32767.0) * env);
            out[f * 2 + 1] = static_cast<float>((fr / 32767.0) * env);
            impl->cursor.step(1);
        }
        apply_channel_routing(out, static_cast<int>(frame_count), impl->routing);
    }
};

PcmPlayer::PcmPlayer() = default;
PcmPlayer::~PcmPlayer() { stop(); }

bool PcmPlayer::start(std::shared_ptr<const DecodedAudio> audio, const std::string& output_device_id,
                      double start_ms, AudioMode mode, ChannelRoutingMode routing, double volume, std::string* err) {
    stop();
    if (!audio || audio->total_frames() == 0) return false;
    impl_ = std::make_unique<Impl>();
    impl_->audio = std::move(audio);
    impl_->cursor = PlaybackTiming::SampleCursor(impl_->audio->playback_rate, impl_->audio->total_frames());
    impl_->cursor.seek_frames(static_cast<int>(std::llround(start_ms * impl_->audio->playback_rate / 1000.0)));
    impl_->eq.set_mode(mode);
    impl_->routing = routing;
    impl_->volume = std::max(0.0, std::min(1.0, volume));
    impl_->last_cb_ns = steady_now_ns();

    if (ma_context_init(nullptr, 0, nullptr, &impl_->ctx) != MA_SUCCESS) {
        if (err) *err = "Playback context init failed";
        return false;
    }
    impl_->ctx_ok = true;

    ma_device_config cfg = ma_device_config_init(ma_device_type_playback);
    cfg.playback.format = ma_format_f32;
    cfg.playback.channels = 2;
    cfg.sampleRate = impl_->audio->playback_rate;
    cfg.dataCallback = &Impl::callback;
    cfg.pUserData = impl_.get();

    if (!output_device_id.empty()) {
        ma_device_info* pb = nullptr;
        ma_uint32 pb_count = 0;
        if (ma_context_get_devices(&impl_->ctx, &pb, &pb_count, nullptr, nullptr) == MA_SUCCESS) {
            try {
                ma_uint32 idx = static_cast<ma_uint32>(std::stoul(output_device_id));
                if (idx < pb_count) cfg.playback.pDeviceID = &pb[idx].id;
            } catch (...) {}
        }
    }

    if (ma_device_init(&impl_->ctx, &cfg, &impl_->dev) != MA_SUCCESS) {
        if (err) *err = "Speaker/headphone open failed";
        stop();
        return false;
    }
    impl_->dev_ok = true;
    if (ma_device_start(&impl_->dev) != MA_SUCCESS) {
        if (err) *err = "Playback start failed";
        stop();
        return false;
    }
    return true;
}

void PcmPlayer::stop() {
    if (!impl_) return;
    if (impl_->dev_ok) {
        ma_device_uninit(&impl_->dev);
        impl_->dev_ok = false;
    }
    if (impl_->ctx_ok) {
        ma_context_uninit(&impl_->ctx);
        impl_->ctx_ok = false;
    }
    impl_.reset();
}

void PcmPlayer::set_paused(bool paused) {
    if (!impl_) return;
    std::lock_guard<std::mutex> lock(impl_->mu);
    impl_->paused = paused;
    if (!paused) impl_->fade.start_fade_in();
}

bool PcmPlayer::is_paused() const {
    if (!impl_) return false;
    std::lock_guard<std::mutex> lock(impl_->mu);
    return impl_->paused;
}

void PcmPlayer::seek_ms(double ms) {
    if (!impl_) return;
    std::lock_guard<std::mutex> lock(impl_->mu);
    impl_->cursor.seek_frames(static_cast<int>(std::llround(ms * impl_->audio->playback_rate / 1000.0)));
    impl_->fade.start_fade_in();
}

void PcmPlayer::set_rate_scale(double scale) {
    if (!impl_) return;
    std::lock_guard<std::mutex> lock(impl_->mu);
    impl_->cursor.rate_scale = std::max(0.95, std::min(1.05, scale));
}

void PcmPlayer::set_audio_mode(AudioMode mode) {
    if (!impl_) return;
    std::lock_guard<std::mutex> lock(impl_->mu);
    impl_->eq.set_mode(mode);
}

void PcmPlayer::set_channel_routing(ChannelRoutingMode routing) {
    if (!impl_) return;
    std::lock_guard<std::mutex> lock(impl_->mu);
    impl_->routing = routing;
}

void PcmPlayer::set_volume(double vol) {
    if (!impl_) return;
    std::lock_guard<std::mutex> lock(impl_->mu);
    impl_->volume = std::max(0.0, std::min(1.0, vol));
}

double PcmPlayer::position_ms() const {
    if (!impl_) return 0.0;
    std::lock_guard<std::mutex> lock(impl_->mu);
    return impl_->cursor.position_ms();
}

int64_t PcmPlayer::position_ns() const {
    if (!impl_) return 0;
    std::lock_guard<std::mutex> lock(impl_->mu);
    return impl_->last_cb_ns;
}

std::vector<float> PcmPlayer::recent_playback_6k(int samples, int64_t) const {
    if (!impl_ || !impl_->audio || samples <= 0) return {};
    std::lock_guard<std::mutex> lock(impl_->mu);
    int cur_6k = static_cast<int>(std::llround(impl_->cursor.position_ms() * Matcher::RATE / 1000.0));
    int start = std::max(0, cur_6k - samples);
    int end = std::min(static_cast<int>(impl_->audio->matching_6k.size()), cur_6k);
    if (end <= start) return {};
    return std::vector<float>(impl_->audio->matching_6k.begin() + start, impl_->audio->matching_6k.begin() + end);
}

} // namespace songsync
