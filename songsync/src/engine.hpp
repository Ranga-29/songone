#pragma once
#include "audio_io.hpp"
#include "echo_cancel.hpp"
#include "lyrics.hpp"
#include "online.hpp"
#include "playback_timing.hpp"
#include "recognition.hpp"
#include "storage.hpp"
#include "tracker.hpp"

#include <nlohmann/json.hpp>
#include <atomic>
#include <future>
#include <memory>
#include <mutex>
#include <string>
#include <thread>
#include <vector>

namespace songsync {

class SyncEngine {
public:
    SyncEngine();
    SyncEngine(std::string data_dir, std::string cache_dir);
    ~SyncEngine();

    nlohmann::json get_state_json() const;
    nlohmann::json get_library_json(const std::string& query) const;
    nlohmann::json get_devices_json() const;

    void start_identify_online();
    bool start_uploaded_song(const std::string& song_id);
    void play_search_candidate(const OnlineTrack& track, int duration_ms);
    void stop_session(const std::string& reason = "Stopped");
    void toggle_pause();
    void dismiss_mini_bar();

    void adjust_offset_ms(int delta_ms);
    void reset_offset_ms();
    void set_volume(double vol);
    void update_settings(const nlohmann::json& patch);
    void mark_sync_issue();
    void cycle_lyrics_alt();

    nlohmann::json search_online(const std::string& query);
    nlohmann::json upload_audio_dialog();
    nlohmann::json upload_audio_file(const std::string& path);
    nlohmann::json delete_upload(const std::string& song_id);
    nlohmann::json create_playlist(const std::string& name);
    nlohmann::json add_to_playlist(const std::string& playlist_id, const std::string& song_id);
    nlohmann::json remove_from_playlist(const std::string& playlist_id, const std::string& song_id);
    nlohmann::json delete_playlist(const std::string& playlist_id);
    nlohmann::json clear_history();
    std::string export_sync_log();

private:
    std::string data_dir_;
    std::string cache_dir_;
    std::string bin_dir_;
    std::string settings_path_;

    mutable std::mutex state_mu_;
    std::mutex session_mu_;
    AppSettings settings_;
    UploadLibrary upload_library_;
    HistoryStore history_store_;
    RecentAudioCache recent_cache_;
    SyncLog sync_log_;
    DeviceCalibration device_cal_;

    std::atomic<uint64_t> session_seq_{0};
    std::atomic<bool> capture_active_{false};
    std::atomic<bool> online_task_active_{false};
    std::atomic<bool> paused_{false};
    std::atomic<bool> started_{false};
    bool mini_dismissed_ = false;

    std::string track_title_;
    std::string track_artist_;
    std::string track_album_;
    std::string track_artwork_url_;
    std::string status_text_ = "Ready · tap Identify & sync to begin";
    std::string sync_state_str_ = "IDLE";
    std::string version_status_str_ = "UNVERIFIED";
    double mic_dbfs_ = -120.0;
    double position_ms_ = 0.0;
    int duration_ms_ = 0;
    int mark_count_ = 0;
    double shazam_offset_sec_ = -1.0;
    int64_t shazam_clip_start_ns_ = 0;
    int pre_verified_intro_shift_ms_ = 0;
    bool has_pre_verified_intro_shift_ = false;

    LyricsData lyrics_;
    std::shared_ptr<CaptureWindow> capture_window_;
    std::unique_ptr<CaptureSession> capture_session_;
    std::unique_ptr<PcmPlayer> player_;
    std::thread worker_thread_;
    std::vector<std::future<void>> lyrics_tasks_;

    void stop_session_locked(const std::string& reason);
    void start_playback_matching(uint64_t sid, std::shared_ptr<const DecodedAudio> audio,
                                 const OnlineTrack& track, const std::string& source_label);
    void fetch_lyrics_async(uint64_t sid, std::string title, std::string artist, std::string album,
                            int dur_sec, std::string fallback);
    void record_history(const std::string& type, const OnlineTrack& track, const std::string& source, const std::string& outcome);
};

} // namespace songsync
