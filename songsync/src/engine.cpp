#include "engine.hpp"
#include "downloader.hpp"
#include "fingerprint.hpp"
#include "utf8_path.hpp"

#ifndef NOMINMAX
#define NOMINMAX
#endif
#include <windows.h>
#include <commdlg.h>

#include <algorithm>
#include <chrono>
#include <cmath>
#include <filesystem>
#include <fstream>

namespace fs = std::filesystem;

namespace songsync {
namespace {

int64_t unix_ms_now() {
    return std::chrono::duration_cast<std::chrono::milliseconds>(
        std::chrono::system_clock::now().time_since_epoch()).count();
}

std::string to_lower_copy(std::string s) {
    for (char& c : s) c = static_cast<char>(std::tolower(static_cast<unsigned char>(c)));
    return s;
}

} // namespace

SyncEngine::SyncEngine() : SyncEngine(app_data_dir(), app_cache_dir()) {}

SyncEngine::SyncEngine(std::string data_dir, std::string cache_dir)
    : data_dir_(std::move(data_dir)),
      cache_dir_(std::move(cache_dir)),
      bin_dir_(path_to_utf8(path_from_utf8(data_dir_) / "bin")),
      settings_path_(path_to_utf8(path_from_utf8(data_dir_) / "settings.json")),
      settings_(AppSettings::load(settings_path_)),
      upload_library_(path_to_utf8(path_from_utf8(data_dir_) / "uploads")),
      history_store_(path_to_utf8(path_from_utf8(data_dir_) / "history.jsonl")),
      recent_cache_(path_to_utf8(path_from_utf8(cache_dir_) / "recent_sync_cache")),
      sync_log_(path_to_utf8(path_from_utf8(data_dir_) / "sync-log.jsonl")) {
    if (!settings_.cache_recent_songs) recent_cache_.clear();
}

SyncEngine::~SyncEngine() {
    stop_session("Closed");
    lyrics_tasks_.clear();
}

void SyncEngine::record_history(const std::string& type, const OnlineTrack& track,
                                const std::string& source, const std::string& outcome) {
    HistoryEntry e;
    e.timestamp_ms = unix_ms_now();
    e.type = type;
    e.recording_key = track.key;
    e.title = track.title;
    e.artist = track.artist;
    e.album = track.album;
    e.source = source;
    e.outcome = outcome;
    history_store_.append(e);
}

void SyncEngine::fetch_lyrics_async(uint64_t sid, std::string title, std::string artist, std::string album,
                                    int dur_sec, std::string fallback) {
    std::erase_if(lyrics_tasks_, [](const std::future<void>& task) {
        return task.wait_for(std::chrono::seconds(0)) == std::future_status::ready;
    });
    lyrics_tasks_.push_back(std::async(std::launch::async, [this, sid, title = std::move(title), artist = std::move(artist),
                 album = std::move(album), dur_sec, fallback = std::move(fallback)]() {
        auto data = LyricsService::fetch(title, artist, album, dur_sec, fallback);
        std::lock_guard<std::mutex> lock(state_mu_);
        if (session_seq_ != sid) return;
        lyrics_ = std::move(data);
    }));
}

void SyncEngine::stop_session(const std::string& reason) {
    std::lock_guard<std::mutex> session_lock(session_mu_);
    stop_session_locked(reason);
}

void SyncEngine::stop_session_locked(const std::string& reason) {
    {
        std::lock_guard<std::mutex> lock(state_mu_);
        session_seq_.fetch_add(1);
        capture_active_ = false;
        online_task_active_ = false;
        started_ = false;
        if (capture_session_) capture_session_->stop();
        player_.reset();
    }
    if (worker_thread_.joinable()) worker_thread_.join();
    capture_session_.reset();
    capture_window_.reset();

    std::lock_guard<std::mutex> lock(state_mu_);
    paused_ = false;
    sync_state_str_ = "IDLE";
    status_text_ = reason;
    position_ms_ = 0.0;
    duration_ms_ = 0;
    shazam_offset_sec_ = -1.0;
    shazam_clip_start_ns_ = 0;
}

void SyncEngine::toggle_pause() {
    std::lock_guard<std::mutex> lock(state_mu_);
    if (!started_ || !player_) return;
    bool next = !paused_.load();
    paused_ = next;
    player_->set_paused(next);
    status_text_ = next ? "Paused" : "Playing · synced";
}

void SyncEngine::dismiss_mini_bar() {
    std::lock_guard<std::mutex> lock(state_mu_);
    if (!started_ && !capture_active_ && !online_task_active_) {
        mini_dismissed_ = true;
    }
}

void SyncEngine::adjust_offset_ms(int delta_ms) {
    std::lock_guard<std::mutex> lock(state_mu_);
    const int previous_offset = settings_.manual_offset_ms;
    settings_.manual_offset_ms = static_cast<int>(std::clamp<int64_t>(
        static_cast<int64_t>(previous_offset) + delta_ms, -2000, 2000));
    const auto applied_delta = static_cast<int64_t>(settings_.manual_offset_ms) - previous_offset;
    settings_.save(settings_path_);
    if (started_ && player_ && applied_delta != 0) {
        player_->seek_ms(std::max(0.0, player_->position_ms() + applied_delta));
    }
}

void SyncEngine::reset_offset_ms() {
    std::lock_guard<std::mutex> lock(state_mu_);
    int prev = settings_.manual_offset_ms;
    settings_.manual_offset_ms = 0;
    settings_.save(settings_path_);
    if (started_ && player_ && prev != 0) {
        player_->seek_ms(std::max(0.0, player_->position_ms() - prev));
    }
}

void SyncEngine::set_volume(double vol) {
    std::lock_guard<std::mutex> lock(state_mu_);
    settings_.volume = std::max(0.0, std::min(1.0, vol));
    settings_.save(settings_path_);
    if (player_) player_->set_volume(settings_.volume);
}

void SyncEngine::update_settings(const nlohmann::json& patch) {
    std::lock_guard<std::mutex> lock(state_mu_);
    if (patch.contains("fast_mode")) settings_.fast_mode = patch["fast_mode"].get<bool>();
    if (patch.contains("clean_mode")) settings_.clean_mode = patch["clean_mode"].get<bool>();
    if (patch.contains("hq_mode")) settings_.hq_mode = patch["hq_mode"].get<bool>();
    if (patch.contains("cache_recent_songs")) {
        settings_.cache_recent_songs = patch["cache_recent_songs"].get<bool>();
        if (!settings_.cache_recent_songs) recent_cache_.clear();
    }
    if (patch.contains("dev_mode")) settings_.dev_mode = patch["dev_mode"].get<bool>();
    if (patch.contains("show_tamil_reading")) settings_.show_tamil_reading = patch["show_tamil_reading"].get<bool>();
    if (patch.contains("audio_mode")) {
        settings_.audio_mode = patch["audio_mode"].get<std::string>();
        if (player_) player_->set_audio_mode(audio_mode_from_name(settings_.audio_mode));
    }
    if (patch.contains("channel_routing")) {
        settings_.channel_routing = patch["channel_routing"].get<std::string>();
        if (player_) player_->set_channel_routing(channel_routing_from_name(settings_.channel_routing));
    }
    if (patch.contains("input_device_id")) settings_.input_device_id = patch["input_device_id"].get<std::string>();
    if (patch.contains("output_device_id")) settings_.output_device_id = patch["output_device_id"].get<std::string>();
    settings_.save(settings_path_);
}

void SyncEngine::mark_sync_issue() {
    std::lock_guard<std::mutex> lock(state_mu_);
    mark_count_++;
    nlohmann::json ev = {
        {"event", "sync_issue_marked"},
        {"mark_index", mark_count_},
        {"timestamp_ms", unix_ms_now()},
        {"track", track_title_ + (track_artist_.empty() ? "" : (" · " + track_artist_))},
        {"position_ms", player_ ? player_->position_ms() : position_ms_},
        {"sync_state", sync_state_str_},
        {"mic_dbfs", mic_dbfs_}
    };
    sync_log_.mark(ev.dump());
}

void SyncEngine::cycle_lyrics_alt() {
    std::lock_guard<std::mutex> lock(state_mu_);
    if (lyrics_.alternatives.size() <= 1) return;
    lyrics_.alt_index = (lyrics_.alt_index + 1) % static_cast<int>(lyrics_.alternatives.size());
    const auto& alt = lyrics_.alternatives[lyrics_.alt_index];
    lyrics_.title = alt.title;
    lyrics_.artist = alt.artist;
    lyrics_.duration_sec = alt.duration_sec;
    lyrics_.instrumental = alt.instrumental;
    lyrics_.synced = alt.synced;
    lyrics_.plain = alt.plain;
}

void SyncEngine::start_identify_online() {
    std::lock_guard<std::mutex> session_lock(session_mu_);
    stop_session_locked("Listening…");
    uint64_t sid = session_seq_.fetch_add(1) + 1;
    std::string in_dev;
    bool fast_mode = true, clean_mode = false, cache_enabled = true;
    {
        std::lock_guard<std::mutex> lock(state_mu_);
        mini_dismissed_ = false;
        started_ = false;
        paused_ = false;
        track_title_ = "Listening for music…";
        track_artist_.clear();
        track_album_.clear();
        track_artwork_url_.clear();
        lyrics_ = LyricsData{};
        sync_state_str_ = "IDENTIFYING";
        status_text_ = "Listening to microphone…";
        in_dev = settings_.input_device_id;
        fast_mode = settings_.fast_mode;
        clean_mode = settings_.clean_mode;
        cache_enabled = settings_.cache_recent_songs;
    }

    capture_window_ = std::make_shared<CaptureWindow>();
    capture_session_ = std::make_unique<CaptureSession>();
    std::string cap_err;
    if (!capture_session_->start(in_dev, capture_window_, &cap_err)) {
        std::lock_guard<std::mutex> lock(state_mu_);
        sync_state_str_ = "ERROR";
        status_text_ = cap_err.empty() ? "Microphone unavailable" : cap_err;
        return;
    }

    capture_active_ = true;
    online_task_active_ = true;

    worker_thread_ = std::thread([this, sid, fast_mode, clean_mode, cache_enabled]() {
        const std::vector<int> checkpoints = fast_mode
            ? std::vector<int>{2, 4, 6, 9, 13, 17}
            : std::vector<int>{4, 7, 11, 15, 20, 26};
        RecognitionResult best;
        int64_t best_clip_start_ns = 0;
        std::string cand_key;
        double cand_offset = -1.0;
        int64_t cand_start_ns = 0;

        auto start_time = std::chrono::steady_clock::now();
        for (int sec : checkpoints) {
            while (online_task_active_ && session_seq_ == sid) {
                auto elapsed = std::chrono::duration_cast<std::chrono::seconds>(
                    std::chrono::steady_clock::now() - start_time).count();
                if (elapsed >= sec) break;
                std::this_thread::sleep_for(std::chrono::milliseconds(150));
            }
            if (!online_task_active_ || session_seq_ != sid) return;

            int64_t clip_start_ns = 0;
            auto raw16 = capture_window_->snapshot_shazam_16k(std::min(12, sec), &clip_start_ns);
            if (raw16.size() < 16000) continue;

            auto prepared = fast_mode
                ? prepare_smart_fast_lookup_clip(raw16, 1e-4)
                : prepare_lookup_clip(raw16, 1e-4);

            {
                std::lock_guard<std::mutex> lock(state_mu_);
                status_text_ = fast_mode ? "Identifying song (Fast Mode)…" : "Identifying song…";
            }

            auto rec = OnlineService::recognize(prepared);
            if (!online_task_active_ || session_seq_ != sid) return;
            if (rec.found) {
                if (rec.confident || !fast_mode) {
                    best = rec;
                    best_clip_start_ns = clip_start_ns;
                    break;
                }
                if (RecognitionEvidence::agrees(cand_key, cand_offset, cand_start_ns,
                                                rec.track.key, rec.offset_seconds, clip_start_ns)) {
                    best = rec;
                    best_clip_start_ns = clip_start_ns;
                    break;
                }
                cand_key = rec.track.key;
                cand_offset = rec.offset_seconds;
                cand_start_ns = clip_start_ns;
                best = rec;
                best_clip_start_ns = clip_start_ns;
            }
        }

        if (!online_task_active_ || session_seq_ != sid) return;
        if (!best.found) {
            std::lock_guard<std::mutex> lock(state_mu_);
            sync_state_str_ = "NO_MATCH";
            status_text_ = "No song match found · try moving closer";
            online_task_active_ = false;
            capture_active_ = false;
            if (capture_session_) capture_session_->stop();
            return;
        }

        auto track = best.track;
        record_history("recognized", track, "shazam", "MATCHED");
        {
            std::lock_guard<std::mutex> lock(state_mu_);
            track_title_ = track.title;
            track_artist_ = track.artist;
            track_album_ = track.album;
            track_artwork_url_ = track.artwork_url;
            shazam_offset_sec_ = best.offset_seconds;
            shazam_clip_start_ns_ = best_clip_start_ns;
            status_text_ = "Found “" + track.title + "” · fetching audio…";
        }
        fetch_lyrics_async(sid, track.title, track.artist, track.album, 0, track.fallback_lyrics);

        RecentAudioCache::Entry cached;
        std::string audio_path;
        bool from_cache = false;
        if (cache_enabled && recent_cache_.find(track.key, track.title, track.artist, clean_mode, cached)) {
            audio_path = cached.file_path;
            from_cache = true;
            std::lock_guard<std::mutex> lock(state_mu_);
            if (cached.has_intro_shift && std::abs(cached.intro_shift_ms) >= 1500) {
                has_pre_verified_intro_shift_ = true;
                pre_verified_intro_shift_ms_ = cached.intro_shift_ms;
            }
        } else {
            bool effective_clean = clean_mode;
            if (clean_mode && !track.explicit_flag) {
                if (OnlineService::is_track_explicit_lookup(track.title, track.artist)) {
                    track.explicit_flag = true;
                }
            }
            audio_path = path_to_utf8(path_from_utf8(cache_dir_) / ("dl-" + std::to_string(sid) + ".audio"));
            auto dl = Downloader::fetch(track.video_url, track.title, track.artist, audio_path, bin_dir_,
                                        fast_mode, effective_clean, 0,
                                        [this, sid]() { return online_task_active_ && session_seq_ == sid; });
            if (!dl.ok) {
                std::lock_guard<std::mutex> lock(state_mu_);
                sync_state_str_ = "ERROR";
                status_text_ = dl.error;
                online_task_active_ = false;
                capture_active_ = false;
                if (capture_session_) capture_session_->stop();
                return;
            }
            if (cache_enabled) {
                recent_cache_.put(track.key, track.title, track.artist, effective_clean, dl.video_url, false, 0, audio_path);
            }
        }

        auto decoded = std::make_shared<DecodedAudio>();
        std::string dec_err;
        if (!decode_audio_file(audio_path, *decoded, &dec_err)) {
            std::lock_guard<std::mutex> lock(state_mu_);
            sync_state_str_ = "ERROR";
            status_text_ = dec_err.empty() ? "Audio decode failed" : dec_err;
            online_task_active_ = false;
            capture_active_ = false;
            if (capture_session_) capture_session_->stop();
            return;
        }
        online_task_active_ = false;
        start_playback_matching(sid, decoded, track, from_cache ? "recent_cache" : "online_download");
    });
}

bool SyncEngine::start_uploaded_song(const std::string& song_id) {
    std::lock_guard<std::mutex> session_lock(session_mu_);
    auto data = upload_library_.load();
    const UploadedSong* found = nullptr;
    for (const auto& s : data.songs) {
        if (s.id == song_id) { found = &s; break; }
    }
    if (!found) return false;
    OnlineTrack tr;
    tr.key = found->id;
    tr.title = found->title;
    tr.artist = found->artist;
    tr.album = found->album;
    std::string path = upload_library_.song_file_path(found->id);

    stop_session_locked("Loading uploaded track…");
    uint64_t sid = session_seq_.fetch_add(1) + 1;
    std::string in_dev;
    {
        std::lock_guard<std::mutex> lock(state_mu_);
        mini_dismissed_ = false;
        track_title_ = tr.title;
        track_artist_ = tr.artist;
        track_album_ = tr.album;
        track_artwork_url_.clear();
        lyrics_ = LyricsData{};
        sync_state_str_ = "LISTENING";
        status_text_ = "Preparing audio…";
        in_dev = settings_.input_device_id;
    }

    capture_window_ = std::make_shared<CaptureWindow>();
    capture_session_ = std::make_unique<CaptureSession>();
    std::string cap_err;
    if (!capture_session_->start(in_dev, capture_window_, &cap_err)) {
        std::lock_guard<std::mutex> lock(state_mu_);
        sync_state_str_ = "ERROR";
        status_text_ = cap_err;
        return true;
    }
    capture_active_ = true;

    worker_thread_ = std::thread([this, sid, path, tr]() {
        auto decoded = std::make_shared<DecodedAudio>();
        std::string dec_err;
        if (!decode_audio_file(path, *decoded, &dec_err)) {
            std::lock_guard<std::mutex> lock(state_mu_);
            sync_state_str_ = "ERROR";
            status_text_ = dec_err;
            capture_active_ = false;
            if (capture_session_) capture_session_->stop();
            return;
        }
        fetch_lyrics_async(sid, tr.title, tr.artist, tr.album, decoded->duration_ms() / 1000, "");
        start_playback_matching(sid, decoded, tr, "uploaded_library");
    });
    return true;
}

void SyncEngine::play_search_candidate(const OnlineTrack& track, int duration_ms) {
    std::lock_guard<std::mutex> session_lock(session_mu_);
    stop_session_locked("Fetching “" + track.title + "”…");
    uint64_t sid = session_seq_.fetch_add(1) + 1;
    std::string in_dev;
    bool fast_mode = true, clean_mode = false, cache_enabled = true;
    {
        std::lock_guard<std::mutex> lock(state_mu_);
        mini_dismissed_ = false;
        track_title_ = track.title;
        track_artist_ = track.artist;
        track_album_ = track.album;
        track_artwork_url_ = track.artwork_url;
        lyrics_ = LyricsData{};
        sync_state_str_ = "IDENTIFYING";
        status_text_ = "Downloading “" + track.title + "”…";
        in_dev = settings_.input_device_id;
        fast_mode = settings_.fast_mode;
        clean_mode = settings_.clean_mode;
        cache_enabled = settings_.cache_recent_songs;
    }

    capture_window_ = std::make_shared<CaptureWindow>();
    capture_session_ = std::make_unique<CaptureSession>();
    std::string cap_err;
    if (!capture_session_->start(in_dev, capture_window_, &cap_err)) {
        std::lock_guard<std::mutex> lock(state_mu_);
        sync_state_str_ = "ERROR";
        status_text_ = cap_err;
        return;
    }
    capture_active_ = true;
    online_task_active_ = true;

    worker_thread_ = std::thread([this, sid, track, duration_ms, fast_mode, clean_mode, cache_enabled]() {
        fetch_lyrics_async(sid, track.title, track.artist, track.album, duration_ms / 1000, "");
        RecentAudioCache::Entry cached;
        std::string audio_path;
        bool from_cache = false;
        if (cache_enabled && recent_cache_.find(track.key, track.title, track.artist, clean_mode, cached)) {
            audio_path = cached.file_path;
            from_cache = true;
        } else {
            audio_path = path_to_utf8(path_from_utf8(cache_dir_) / ("dl-" + std::to_string(sid) + ".audio"));
            auto dl = Downloader::fetch(track.video_url, track.title, track.artist, audio_path, bin_dir_,
                                        fast_mode, clean_mode, duration_ms / 1000,
                                        [this, sid]() { return online_task_active_ && session_seq_ == sid; });
            if (!dl.ok) {
                std::lock_guard<std::mutex> lock(state_mu_);
                sync_state_str_ = "ERROR";
                status_text_ = dl.error;
                online_task_active_ = false;
                capture_active_ = false;
                if (capture_session_) capture_session_->stop();
                return;
            }
            if (cache_enabled) {
                recent_cache_.put(track.key, track.title, track.artist, clean_mode, dl.video_url, false, 0, audio_path);
            }
        }
        auto decoded = std::make_shared<DecodedAudio>();
        std::string dec_err;
        if (!decode_audio_file(audio_path, *decoded, &dec_err)) {
            std::lock_guard<std::mutex> lock(state_mu_);
            sync_state_str_ = "ERROR";
            status_text_ = dec_err;
            online_task_active_ = false;
            capture_active_ = false;
            if (capture_session_) capture_session_->stop();
            return;
        }
        online_task_active_ = false;
        start_playback_matching(sid, decoded, track, from_cache ? "recent_cache" : "online_download");
    });
}

void SyncEngine::start_playback_matching(uint64_t sid, std::shared_ptr<const DecodedAudio> audio,
                                         const OnlineTrack& track, const std::string& source_label) {
    int dur_ms = audio->duration_ms();
    {
        std::lock_guard<std::mutex> lock(state_mu_);
        if (session_seq_ != sid || !capture_active_) return;
        duration_ms_ = dur_ms;
        sync_state_str_ = "LISTENING";
        status_text_ = "Matching microphone…";
    }

    Matcher matcher(audio->matching_6k);
    matcher.warmup_landmarks_async();
    PlaybackTiming::SyncTracker tracker;
    tracker.reset_for_listening();

    double noise_floor = 1e-4;
    bool has_last = false;
    double last_pos_ms = 0.0;
    int64_t last_at_ns = 0;
    int64_t unmatched_music_start_ns = 0;
    int64_t continuous_quiet_start_ns = 0;
    int64_t last_check_ns = 0;
    int initial_misses = 0;
    std::vector<Matcher::Hit> chorus_cands;
    int64_t chorus_captured_ns = 0;

    constexpr int EARLY_QUERY_SAMPLES = 4 * Matcher::RATE;
    constexpr int QUERY_SAMPLES = 8 * Matcher::RATE;
    constexpr int TRACKING_SAMPLES = 3 * Matcher::RATE;

    while (capture_active_ && session_seq_ == sid) {
        if (paused_) {
            std::this_thread::sleep_for(std::chrono::milliseconds(150));
            continue;
        }
        bool fast;
        {
            std::lock_guard<std::mutex> lock(state_mu_);
            if (session_seq_ != sid) break;
            if (started_ && player_ && dur_ms > 0 && player_->position_ms() >= dur_ms) {
                sync_state_str_ = "IDLE";
                status_text_ = "Playback completed";
                position_ms_ = dur_ms;
                started_ = false;
                player_.reset();
                break;
            }
            fast = settings_.fast_mode;
        }

        bool short_track = PlaybackTiming::is_short_track(dur_ms);
        int64_t interval = !has_last
            ? (fast ? 150'000'000LL : 200'000'000LL)
            : (started_.load() ? (fast ? PlaybackTiming::FAST_MODE_CHECK_INTERVAL_NS : PlaybackTiming::FAST_CHECK_INTERVAL_NS)
                               : tracker.next_check_interval_ns(false, fast || short_track));

        int64_t now = steady_now_ns();
        if (last_check_ns != 0 && (now - last_check_ns) < interval) {
            std::this_thread::sleep_for(std::chrono::milliseconds(40));
            continue;
        }

        CaptureSnapshot snap;
        bool got = !has_last
            ? capture_window_->snapshot_initial(EARLY_QUERY_SAMPLES, QUERY_SAMPLES, TRACKING_SAMPLES, snap)
            : capture_window_->snapshot(QUERY_SAMPLES, TRACKING_SAMPLES, snap);
        if (!got) {
            std::this_thread::sleep_for(std::chrono::milliseconds(60));
            continue;
        }
        now = steady_now_ns();
        last_check_ns = now;

        double sum_sq = 0.0;
        for (float s : snap.query) sum_sq += static_cast<double>(s) * s;
        double rms = std::sqrt(sum_sq / static_cast<double>(snap.query.size()));
        double dbfs = 20.0 * std::log10(std::max(rms, 1e-9));
        auto sig_q = Matcher::evaluate_signal(snap.query.data(), snap.query.size(), Matcher::RATE);

        if (rms < noise_floor) {
            noise_floor = std::max(2e-5, std::min(0.02, noise_floor + 0.25 * (rms - noise_floor)));
        } else if ((sig_q.is_silence || !sig_q.usable) && rms < std::max(8e-5, noise_floor * 1.4)) {
            noise_floor = std::max(2e-5, std::min(0.02, noise_floor + 0.04 * (rms - noise_floor)));
        }
        bool quiet = sig_q.is_silence || rms < 4e-5 || (!sig_q.usable && rms < noise_floor * 1.25);

        int64_t track_at = snap.end_ns - static_cast<int64_t>(snap.tracking.size()) * 1'000'000'000LL / Matcher::RATE;
        int64_t query_at = snap.end_ns - static_cast<int64_t>(snap.query.size()) * 1'000'000'000LL / Matcher::RATE;
        int64_t at_ns = track_at;
        Matcher::Hit hit;
        bool has_hit = false;

        if (!quiet) {
            continuous_quiet_start_ns = 0;
            if (!has_last) {
                if (std::isfinite(shazam_offset_sec_) && shazam_offset_sec_ >= -15.0 && shazam_clip_start_ns_ > 0) {
                    double exp_track_sec = shazam_offset_sec_ + static_cast<double>(track_at - shazam_clip_start_ns_) / 1e9;
                    int exp_track_sample = static_cast<int>(std::llround(exp_track_sec * Matcher::RATE));
                    if (exp_track_sample >= 0 && exp_track_sample < static_cast<int>(audio->matching_6k.size()) - static_cast<int>(snap.tracking.size())) {
                        if (matcher.track_wide(snap.tracking, exp_track_sample, 2 * Matcher::RATE, hit) && hit.score >= 0.30) {
                            at_ns = track_at;
                            has_hit = true;
                        }
                    }
                    if (!has_hit && static_cast<int>(snap.query.size()) >= EARLY_QUERY_SAMPLES) {
                        double exp_q_sec = shazam_offset_sec_ + static_cast<double>(query_at - shazam_clip_start_ns_) / 1e9;
                        int exp_q_sample = static_cast<int>(std::llround(exp_q_sec * Matcher::RATE));
                        if (exp_q_sample >= -15 * Matcher::RATE && exp_q_sample < static_cast<int>(audio->matching_6k.size())) {
                            int clamped = std::max(0, std::min(static_cast<int>(audio->matching_6k.size()) - static_cast<int>(snap.query.size()), exp_q_sample));
                            if (matcher.track_near(snap.query, clamped, 8 * Matcher::RATE, hit)) {
                                at_ns = query_at;
                                has_hit = true;
                            } else if (matcher.track_range(snap.query, exp_q_sample - 12 * Matcher::RATE, exp_q_sample + 36 * Matcher::RATE, "hint_range", hit)) {
                                at_ns = query_at;
                                has_hit = true;
                            } else if (matcher.track_near(snap.query, clamped, 22 * Matcher::RATE, hit)) {
                                at_ns = query_at;
                                has_hit = true;
                            } else if (matcher.track_range(snap.query, exp_q_sample - 12 * Matcher::RATE, exp_q_sample + 40 * Matcher::RATE, "hint_lowvol", hit, 0.14, 1.22)) {
                                at_ns = query_at;
                                has_hit = true;
                            } else if (matcher.track_near(snap.query, clamped, 28 * Matcher::RATE, hit, 0.14)) {
                                at_ns = query_at;
                                has_hit = true;
                            }
                        }
                    }
                }
                if (!has_hit && !chorus_cands.empty() && chorus_captured_ns > 0) {
                    int delta_s = static_cast<int>(std::llround(static_cast<double>(query_at - chorus_captured_ns) * Matcher::RATE / 1e9));
                    if (delta_s > 0 && delta_s <= 15 * Matcher::RATE) {
                        if (matcher.disambiguate_candidates(snap.query, chorus_cands, delta_s, (250 * Matcher::RATE) / 1000, hit)) {
                            at_ns = query_at;
                            has_hit = true;
                            chorus_cands.clear();
                        }
                    } else if (delta_s > 15 * Matcher::RATE) {
                        chorus_cands.clear();
                    }
                }
                if (!has_hit) {
                    at_ns = query_at;
                    if (static_cast<int>(snap.query.size()) < QUERY_SAMPLES) {
                        if (matcher.locate_landmarks_only(snap.query, hit) && hit.score >= 0.30) has_hit = true;
                    } else {
                        has_hit = matcher.locate(snap.query, hit);
                        if (has_hit && hit.score < 0.28 && (hit.method == "landmarks" || hit.method == "fft_lowvol") && chorus_cands.empty()) {
                            auto amb = matcher.locate_candidates(snap.query, 5, false);
                            if (amb.size() >= 2 || (initial_misses < 2 && hit.score < 0.26)) {
                                chorus_cands = amb.size() >= 2 ? amb : std::vector<Matcher::Hit>{hit};
                                chorus_captured_ns = query_at;
                                has_hit = false;
                            }
                        }
                    }
                    if (!has_hit && initial_misses >= 1 && static_cast<int>(snap.query.size()) >= EARLY_QUERY_SAMPLES) {
                        has_hit = matcher.locate_best_effort(snap.query, -1, hit);
                    }
                    if (!has_hit) initial_misses++;
                }
            } else {
                double expected_track_ms = last_pos_ms + static_cast<double>(track_at - last_at_ns) / 1e6;
                int expected_sample = static_cast<int>(std::llround(expected_track_ms * Matcher::RATE / 1000.0));
                if (matcher.track(snap.tracking, expected_sample, Matcher::TRACK_RADIUS, hit)) {
                    at_ns = track_at;
                    has_hit = true;
                } else {
                    double expected_q_ms = last_pos_ms + static_cast<double>(query_at - last_at_ns) / 1e6;
                    int expected_q_sample = static_cast<int>(std::llround(expected_q_ms * Matcher::RATE / 1000.0));
                    if (matcher.track_wide(snap.query, expected_q_sample, (5 * Matcher::RATE) / 2, hit)) {
                        at_ns = query_at;
                        has_hit = true;
                    } else if (matcher.locate(snap.query, hit)) {
                        at_ns = query_at;
                        has_hit = true;
                    }
                }
            }
        } else {
            if (continuous_quiet_start_ns == 0) continuous_quiet_start_ns = snap.end_ns;
        }

        if (has_hit) {
            std::lock_guard<std::mutex> lock(state_mu_);
            if (session_seq_ != sid) break;
            if (paused_) continue;
            double observed_pos_ms = static_cast<double>(hit.start) * 1000.0 / Matcher::RATE +
                                     static_cast<double>(now - at_ns) / 1e6 + settings_.manual_offset_ms;
            if (!started_) {
                auto player = std::make_unique<PcmPlayer>();
                std::string pb_err;
                if (!player->start(audio, settings_.output_device_id, observed_pos_ms,
                                   audio_mode_from_name(settings_.audio_mode),
                                   channel_routing_from_name(settings_.channel_routing),
                                   settings_.volume, &pb_err)) {
                    sync_state_str_ = "ERROR";
                    status_text_ = pb_err.empty() ? "Could not start playback" : pb_err;
                    break;
                }
                player_ = std::move(player);
                started_ = true;
                tracker.on_playback_started(track.display_name(), now, false);
                record_history("sync_started", track, source_label, hit.method);
            } else if (player_) {
                double cur_ms = player_->position_ms();
                double err_ms = PlaybackTiming::alignment_error_ms(observed_pos_ms, cur_ms);
                tracker.record_verified_observation(now, err_ms, hit.score, false);
                if (std::abs(err_ms) > 600.0) {
                    player_->seek_ms(observed_pos_ms);
                    player_->set_rate_scale(1.0);
                } else if (std::abs(err_ms) > PlaybackTiming::DEAD_BAND_MS &&
                           tracker.can_apply_correction(now, err_ms, fast)) {
                    double scale = 1.0 + std::max(-0.025, std::min(0.025, err_ms / 4000.0));
                    player_->set_rate_scale(scale);
                    tracker.record_correction(now, err_ms);
                } else {
                    player_->set_rate_scale(1.0);
                }
            }
            has_last = true;
            last_pos_ms = static_cast<double>(hit.start) * 1000.0 / Matcher::RATE;
            last_at_ns = at_ns;
            unmatched_music_start_ns = 0;

            mic_dbfs_ = dbfs;
            position_ms_ = player_ ? player_->position_ms() : observed_pos_ms;
            sync_state_str_ = PlaybackTiming::to_string(tracker.state);
            status_text_ = tracker.state == PlaybackTiming::SyncState::Synced
                ? "Synced · playing in lock"
                : "Locked (" + hit.method + ") · verifying…";
        } else {
            if (!quiet && unmatched_music_start_ns == 0) unmatched_music_start_ns = now;
            std::lock_guard<std::mutex> lock(state_mu_);
            mic_dbfs_ = dbfs;
            if (started_.load() && player_) position_ms_ = player_->position_ms();
            if (!started_.load()) {
                status_text_ = quiet ? "Listening · audio is quiet" : "Listening · aligning track…";
            }
        }
    }

    std::lock_guard<std::mutex> lock(state_mu_);
    if (session_seq_ == sid) {
        capture_active_ = false;
        if (capture_session_) capture_session_->stop();
    }
}

nlohmann::json SyncEngine::get_state_json() const {
    std::lock_guard<std::mutex> lock(state_mu_);
    bool is_started = started_.load();
    double pos = (is_started && player_) ? player_->position_ms() : position_ms_;
    auto cue = LyricsService::compute_cue(lyrics_.synced, static_cast<int64_t>(pos) + lyrics_.auto_shift_ms);

    nlohmann::json synced_arr = nlohmann::json::array();
    for (const auto& l : lyrics_.synced) {
        synced_arr.push_back({{"time_ms", l.time_ms}, {"text", l.text}, {"reading", l.reading}});
    }

    return {
        {"active", capture_active_.load() || online_task_active_.load() || is_started},
        {"mic_active", capture_active_.load()},
        {"identifying", online_task_active_.load()},
        {"started", is_started},
        {"paused", paused_.load()},
        {"mini_dismissed", mini_dismissed_},
        {"title", track_title_},
        {"artist", track_artist_},
        {"album", track_album_},
        {"artwork_url", track_artwork_url_},
        {"status", status_text_},
        {"sync_state", sync_state_str_},
        {"mic_dbfs", std::round(mic_dbfs_ * 10.0) / 10.0},
        {"position_ms", static_cast<int64_t>(pos)},
        {"duration_ms", duration_ms_},
        {"settings", {
            {"fast_mode", settings_.fast_mode},
            {"clean_mode", settings_.clean_mode},
            {"hq_mode", settings_.hq_mode},
            {"cache_recent_songs", settings_.cache_recent_songs},
            {"dev_mode", settings_.dev_mode},
            {"show_tamil_reading", settings_.show_tamil_reading},
            {"audio_mode", settings_.audio_mode},
            {"channel_routing", settings_.channel_routing},
            {"manual_offset_ms", settings_.manual_offset_ms},
            {"volume", settings_.volume},
            {"input_device_id", settings_.input_device_id},
            {"output_device_id", settings_.output_device_id}
        }},
        {"lyrics", {
            {"found", lyrics_.found},
            {"source", lyrics_.source},
            {"instrumental", lyrics_.instrumental},
            {"synced", synced_arr},
            {"plain", lyrics_.plain},
            {"alt_index", lyrics_.alt_index},
            {"alt_count", static_cast<int>(lyrics_.alternatives.size())},
            {"cue_index", cue.line_index},
            {"cue_progress", cue.line_progress},
            {"word_end", cue.word_active_end}
        }}
    };
}

nlohmann::json SyncEngine::get_library_json(const std::string& query) const {
    std::string q = to_lower_copy(query);
    auto lib = upload_library_.load();
    auto hist = history_store_.load();

    nlohmann::json uploads = nlohmann::json::array();
    for (const auto& s : lib.songs) {
        if (!q.empty() && to_lower_copy(s.title).find(q) == std::string::npos &&
            to_lower_copy(s.artist).find(q) == std::string::npos) continue;
        uploads.push_back({
            {"id", s.id}, {"title", s.title}, {"artist", s.artist}, {"album", s.album},
            {"file_name", s.file_name}, {"size_bytes", s.size_bytes}, {"duration_ms", s.duration_ms}
        });
    }

    nlohmann::json playlists = nlohmann::json::array();
    for (const auto& pl : lib.playlists) {
        if (!q.empty() && to_lower_copy(pl.name).find(q) == std::string::npos) continue;
        playlists.push_back({
            {"id", pl.id}, {"name", pl.name}, {"song_ids", pl.song_ids}
        });
    }

    nlohmann::json history = nlohmann::json::array();
    for (const auto& h : hist) {
        if (h.title.empty()) continue;
        if (!q.empty() && to_lower_copy(h.title).find(q) == std::string::npos &&
            to_lower_copy(h.artist).find(q) == std::string::npos) continue;
        history.push_back({
            {"timestamp_ms", h.timestamp_ms},
            {"title", h.title},
            {"artist", h.artist},
            {"album", h.album}
        });
        if (history.size() >= 60) break;
    }

    return {{"uploads", uploads}, {"playlists", playlists}, {"history", history}};
}

nlohmann::json SyncEngine::get_devices_json() const {
    nlohmann::json ins = nlohmann::json::array();
    for (const auto& d : AudioDeviceManager::list_capture_devices()) {
        ins.push_back({{"id", d.id}, {"name", d.name}, {"is_default", d.is_default}});
    }
    nlohmann::json outs = nlohmann::json::array();
    for (const auto& d : AudioDeviceManager::list_playback_devices()) {
        outs.push_back({{"id", d.id}, {"name", d.name}, {"is_default", d.is_default}});
    }
    return {{"inputs", ins}, {"outputs", outs}};
}

nlohmann::json SyncEngine::search_online(const std::string& query) {
    auto res = OnlineService::search_tracks(query, 12);
    nlohmann::json arr = nlohmann::json::array();
    for (const auto& c : res) {
        arr.push_back({
            {"title", c.track.title},
            {"artist", c.track.artist},
            {"album", c.track.album},
            {"key", c.track.key},
            {"artwork_url", c.track.artwork_url},
            {"released", c.track.released},
            {"duration_ms", c.duration_ms},
            {"explicit", c.explicit_flag}
        });
    }
    return {{"results", arr}};
}

nlohmann::json SyncEngine::upload_audio_dialog() {
    wchar_t file_buf[32768]{};
    OPENFILENAMEW ofn{};
    ofn.lStructSize = sizeof(ofn);
    ofn.lpstrFilter = L"Audio Files (*.mp3;*.m4a;*.wav;*.flac;*.ogg;*.aac)\0*.mp3;*.m4a;*.wav;*.flac;*.ogg;*.aac\0All Files (*.*)\0*.*\0";
    ofn.lpstrFile = file_buf;
    ofn.nMaxFile = static_cast<DWORD>(std::size(file_buf));
    ofn.Flags = OFN_FILEMUSTEXIST | OFN_PATHMUSTEXIST | OFN_NOCHANGEDIR;
    if (!GetOpenFileNameW(&ofn)) {
        if (CommDlgExtendedError() == 0) return {{"cancelled", true}};
        return {{"ok", false}, {"error", "Could not open the audio file picker."}};
    }
    return upload_audio_file(path_to_utf8(file_buf));
}

nlohmann::json SyncEngine::upload_audio_file(const std::string& path) {
    std::error_code ec;
    const auto source = path_from_utf8(path);
    if (!fs::is_regular_file(source, ec)) {
        return {{"ok", false}, {"error", "The selected audio file could not be opened."}};
    }
    DecodedAudio dec;
    if (!decode_audio_file(path, dec)) {
        return {{"ok", false}, {"error", "This file could not be decoded as audio."}};
    }
    std::string stem = path_to_utf8(source.stem());
    std::string title = stem, artist;
    auto dash = stem.find(" - ");
    if (dash != std::string::npos) {
        artist = stem.substr(0, dash);
        title = stem.substr(dash + 3);
    }
    try {
        upload_library_.add_upload_from_file(path, title, artist, "", dec.duration_ms());
    } catch (const std::exception&) {
        return {{"ok", false}, {"error", "Could not save the audio file to your library."}};
    }
    return {{"ok", true}};
}

nlohmann::json SyncEngine::delete_upload(const std::string& song_id) {
    upload_library_.remove_upload(song_id);
    return {{"ok", true}};
}

nlohmann::json SyncEngine::create_playlist(const std::string& name) {
    auto pl = upload_library_.create_playlist(name);
    return {{"ok", true}, {"id", pl.id}};
}

nlohmann::json SyncEngine::add_to_playlist(const std::string& playlist_id, const std::string& song_id) {
    upload_library_.add_song_to_playlist(playlist_id, song_id);
    return {{"ok", true}};
}

nlohmann::json SyncEngine::remove_from_playlist(const std::string& playlist_id, const std::string& song_id) {
    upload_library_.remove_song_from_playlist(playlist_id, song_id);
    return {{"ok", true}};
}

nlohmann::json SyncEngine::delete_playlist(const std::string& playlist_id) {
    upload_library_.delete_playlist(playlist_id);
    return {{"ok", true}};
}

nlohmann::json SyncEngine::clear_history() {
    history_store_.clear();
    return {{"ok", true}};
}

std::string SyncEngine::export_sync_log() {
    return sync_log_.path();
}

} // namespace songsync
