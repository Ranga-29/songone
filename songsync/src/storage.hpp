#pragma once
#include <cstdint>
#include <mutex>
#include <string>
#include <vector>

namespace songsync {

struct AppSettings {
    bool fast_mode = true;
    bool clean_mode = false;
    bool hq_mode = true;
    bool cache_recent_songs = true;
    bool dev_mode = false;
    bool show_tamil_reading = true;
    std::string audio_mode = "NORMAL";
    std::string channel_routing = "STEREO";
    int manual_offset_ms = 0;
    double volume = 1.0;
    std::string input_device_id;
    std::string output_device_id;

    static AppSettings load(const std::string& path);
    void save(const std::string& path) const;
};

struct UploadedSong {
    std::string id;
    std::string title;
    std::string artist;
    std::string album;
    std::string file_name;
    int64_t size_bytes = 0;
    int duration_ms = 0;
    int64_t added_at_ms = 0;
};

struct Playlist {
    std::string id;
    std::string name;
    int64_t created_at_ms = 0;
    std::vector<std::string> song_ids;
};

class UploadLibrary {
public:
    explicit UploadLibrary(std::string dir);

    struct Data {
        std::vector<UploadedSong> songs;
        std::vector<Playlist> playlists;
    };

    Data load() const;
    Data add_upload_from_file(const std::string& src_path, const std::string& title, const std::string& artist, const std::string& album, int duration_ms);
    Data remove_upload(const std::string& song_id);
    Playlist create_playlist(const std::string& name);
    Data add_song_to_playlist(const std::string& playlist_id, const std::string& song_id);
    Data remove_song_from_playlist(const std::string& playlist_id, const std::string& song_id);
    Data delete_playlist(const std::string& playlist_id);
    std::string song_file_path(const std::string& song_id) const;

private:
    std::string dir_;
    mutable std::mutex mu_;
    std::string db_path() const;
    Data load_locked() const;
    void save_locked(const Data& data) const;
};

struct HistoryEntry {
    int64_t timestamp_ms = 0;
    std::string type;
    std::string recording_key;
    std::string title;
    std::string artist;
    std::string album;
    std::string source;
    std::string outcome;
};

class HistoryStore {
public:
    explicit HistoryStore(std::string path);
    std::vector<HistoryEntry> load() const;
    void append(const HistoryEntry& entry);
    void clear();

private:
    std::string path_;
    mutable std::mutex mu_;
};

class RecentAudioCache {
public:
    static constexpr int MAX_ENTRIES = 3;

    struct Entry {
        std::string id;
        std::string key;
        std::string title;
        std::string artist;
        bool clean = false;
        std::string video_url;
        bool has_intro_shift = false;
        int intro_shift_ms = 0;
        std::string file_path;
        int64_t last_used_ms = 0;
    };

    explicit RecentAudioCache(std::string dir);
    bool find(const std::string& key, const std::string& title, const std::string& artist, bool require_clean, Entry& out);
    void put(const std::string& key, const std::string& title, const std::string& artist, bool clean,
             const std::string& video_url, bool has_intro_shift, int intro_shift_ms, const std::string& src_audio_path);
    void clear();
    int size() const;

private:
    std::string dir_;
    mutable std::mutex mu_;
    std::vector<Entry> load_locked() const;
    void save_locked(const std::vector<Entry>& entries) const;
};

class SyncLog {
public:
    explicit SyncLog(std::string path);
    void mark(const std::string& json_line);
    std::string path() const { return path_; }

private:
    std::string path_;
    mutable std::mutex mu_;
};

std::string app_data_dir();
std::string app_cache_dir();

} // namespace songsync
