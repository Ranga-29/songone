#include "storage.hpp"
#include <nlohmann/json.hpp>

#ifndef NOMINMAX
#define NOMINMAX
#endif
#include <windows.h>
#include <shlobj.h>

#include <algorithm>
#include <chrono>
#include <filesystem>
#include <fstream>
#include <random>
#include <sstream>

namespace fs = std::filesystem;

namespace songsync {
namespace {
int64_t now_unix_ms() {
    return std::chrono::duration_cast<std::chrono::milliseconds>(
        std::chrono::system_clock::now().time_since_epoch()).count();
}

std::string sanitize_tab(std::string s) {
    for (char& c : s) {
        if (c == '\t' || c == '\n' || c == '\r') c = ' ';
    }
    return s;
}

std::string random_hex_id(const std::string& prefix) {
    static std::mt19937_64 rng{std::random_device{}()};
    char buf[32];
    std::snprintf(buf, sizeof(buf), "%s%012llx", prefix.c_str(),
                  static_cast<unsigned long long>(rng() & 0xFFFFFFFFFFFFULL));
    return buf;
}

std::string to_lower_str(std::string s) {
    for (char& c : s) c = static_cast<char>(std::tolower(static_cast<unsigned char>(c)));
    return s;
}

std::vector<std::string> split_tabs(const std::string& line) {
    std::vector<std::string> parts;
    size_t start = 0;
    while (true) {
        size_t pos = line.find('\t', start);
        if (pos == std::string::npos) {
            parts.push_back(line.substr(start));
            break;
        }
        parts.push_back(line.substr(start, pos - start));
        start = pos + 1;
    }
    return parts;
}
} // namespace

std::string app_data_dir() {
    PWSTR p = nullptr;
    std::string out = "song-sync-data";
    if (SUCCEEDED(SHGetKnownFolderPath(FOLDERID_RoamingAppData, 0, nullptr, &p)) && p) {
        int len = WideCharToMultiByte(CP_UTF8, 0, p, -1, nullptr, 0, nullptr, nullptr);
        if (len > 1) {
            out.resize(len - 1);
            WideCharToMultiByte(CP_UTF8, 0, p, -1, out.data(), len, nullptr, nullptr);
        }
        CoTaskMemFree(p);
    }
    fs::path dir = fs::path(out) / "song-sync";
    std::error_code ec;
    fs::create_directories(dir, ec);
    return dir.string();
}

std::string app_cache_dir() {
    PWSTR p = nullptr;
    std::string out = "song-sync-cache";
    if (SUCCEEDED(SHGetKnownFolderPath(FOLDERID_LocalAppData, 0, nullptr, &p)) && p) {
        int len = WideCharToMultiByte(CP_UTF8, 0, p, -1, nullptr, 0, nullptr, nullptr);
        if (len > 1) {
            out.resize(len - 1);
            WideCharToMultiByte(CP_UTF8, 0, p, -1, out.data(), len, nullptr, nullptr);
        }
        CoTaskMemFree(p);
    }
    fs::path dir = fs::path(out) / "song-sync" / "cache";
    std::error_code ec;
    fs::create_directories(dir, ec);
    return dir.string();
}

AppSettings AppSettings::load(const std::string& path) {
    AppSettings s;
    std::ifstream in(path);
    if (!in) return s;
    try {
        nlohmann::json j;
        in >> j;
        s.fast_mode = j.value("fast_mode", true);
        s.clean_mode = j.value("clean_mode", false);
        s.hq_mode = j.value("hq_mode", true);
        s.cache_recent_songs = j.value("cache_recent_songs", true);
        s.dev_mode = j.value("dev_mode", false);
        s.show_tamil_reading = j.value("show_tamil_reading", true);
        s.audio_mode = j.value("audio_mode", "NORMAL");
        s.channel_routing = j.value("channel_routing", "STEREO");
        s.manual_offset_ms = j.value("manual_offset_ms", 0);
        s.volume = j.value("volume", 1.0);
        s.input_device_id = j.value("input_device_id", "");
        s.output_device_id = j.value("output_device_id", "");
    } catch (...) {}
    return s;
}

void AppSettings::save(const std::string& path) const {
    std::error_code ec;
    fs::create_directories(fs::path(path).parent_path(), ec);
    nlohmann::json j = {
        {"fast_mode", fast_mode},
        {"clean_mode", clean_mode},
        {"hq_mode", hq_mode},
        {"cache_recent_songs", cache_recent_songs},
        {"dev_mode", dev_mode},
        {"show_tamil_reading", show_tamil_reading},
        {"audio_mode", audio_mode},
        {"channel_routing", channel_routing},
        {"manual_offset_ms", manual_offset_ms},
        {"volume", volume},
        {"input_device_id", input_device_id},
        {"output_device_id", output_device_id}
    };
    std::ofstream out(path, std::ios::trunc);
    out << j.dump(2);
}

UploadLibrary::UploadLibrary(std::string dir) : dir_(std::move(dir)) {
    std::error_code ec;
    fs::create_directories(dir_, ec);
}

std::string UploadLibrary::db_path() const { return (fs::path(dir_) / "uploads.db").string(); }
std::string UploadLibrary::song_file_path(const std::string& song_id) const {
    return (fs::path(dir_) / (song_id + ".audio")).string();
}

UploadLibrary::Data UploadLibrary::load() const {
    std::lock_guard<std::mutex> lock(mu_);
    Data d;
    std::ifstream in(db_path());
    if (!in) return d;
    std::string line;
    if (!std::getline(in, line)) return d;
    while (std::getline(in, line)) {
        if (!line.empty() && line.back() == '\r') line.pop_back();
        auto p = split_tabs(line);
        if (p.empty()) continue;
        if (p[0] == "S" && p.size() >= 9) {
            UploadedSong s;
            s.id = p[1]; s.title = p[2]; s.artist = p[3]; s.album = p[4]; s.file_name = p[5];
            s.size_bytes = std::stoll(p[6]); s.duration_ms = std::stoi(p[7]); s.added_at_ms = std::stoll(p[8]);
            d.songs.push_back(std::move(s));
        } else if (p[0] == "P" && p.size() >= 5) {
            Playlist pl;
            pl.id = p[1]; pl.name = p[2]; pl.created_at_ms = std::stoll(p[3]);
            std::istringstream iss(p[4]);
            std::string sid;
            while (std::getline(iss, sid, ',')) {
                if (!sid.empty()) pl.song_ids.push_back(sid);
            }
            d.playlists.push_back(std::move(pl));
        }
    }
    return d;
}

void UploadLibrary::save_locked(const Data& data) const {
    std::error_code ec;
    fs::create_directories(dir_, ec);
    std::ofstream out(db_path(), std::ios::trunc);
    out << "UPLOADS1\n";
    for (const auto& s : data.songs) {
        out << "S\t" << sanitize_tab(s.id) << "\t" << sanitize_tab(s.title) << "\t"
            << sanitize_tab(s.artist) << "\t" << sanitize_tab(s.album) << "\t"
            << sanitize_tab(s.file_name) << "\t" << s.size_bytes << "\t"
            << s.duration_ms << "\t" << s.added_at_ms << "\n";
    }
    for (const auto& pl : data.playlists) {
        out << "P\t" << sanitize_tab(pl.id) << "\t" << sanitize_tab(pl.name) << "\t" << pl.created_at_ms << "\t";
        for (size_t i = 0; i < pl.song_ids.size(); ++i) {
            if (i > 0) out << ",";
            out << sanitize_tab(pl.song_ids[i]);
        }
        out << "\n";
    }
}

UploadLibrary::Data UploadLibrary::add_upload_from_file(const std::string& src_path, const std::string& title,
                                                       const std::string& artist, const std::string& album, int duration_ms) {
    Data cur = load();
    std::lock_guard<std::mutex> lock(mu_);
    std::string id = random_hex_id("up_");
    std::string dest = song_file_path(id);
    std::error_code ec;
    fs::copy_file(src_path, dest, fs::copy_options::overwrite_existing, ec);
    UploadedSong s;
    s.id = id;
    s.file_name = fs::path(src_path).filename().string();
    s.title = title.empty() ? fs::path(src_path).stem().string() : title;
    s.artist = artist;
    s.album = album;
    s.size_bytes = fs::exists(dest, ec) ? static_cast<int64_t>(fs::file_size(dest, ec)) : 0;
    s.duration_ms = duration_ms;
    s.added_at_ms = now_unix_ms();
    cur.songs.insert(cur.songs.begin(), std::move(s));
    save_locked(cur);
    return cur;
}

UploadLibrary::Data UploadLibrary::remove_upload(const std::string& song_id) {
    Data cur = load();
    std::lock_guard<std::mutex> lock(mu_);
    cur.songs.erase(std::remove_if(cur.songs.begin(), cur.songs.end(),
        [&](const UploadedSong& s) { return s.id == song_id; }), cur.songs.end());
    for (auto& pl : cur.playlists) {
        pl.song_ids.erase(std::remove(pl.song_ids.begin(), pl.song_ids.end(), song_id), pl.song_ids.end());
    }
    std::error_code ec;
    fs::remove(song_file_path(song_id), ec);
    save_locked(cur);
    return cur;
}

Playlist UploadLibrary::create_playlist(const std::string& name) {
    Data cur = load();
    std::lock_guard<std::mutex> lock(mu_);
    Playlist pl;
    pl.id = random_hex_id("pl_");
    pl.name = name;
    pl.created_at_ms = now_unix_ms();
    cur.playlists.push_back(pl);
    save_locked(cur);
    return pl;
}

UploadLibrary::Data UploadLibrary::add_song_to_playlist(const std::string& playlist_id, const std::string& song_id) {
    Data cur = load();
    std::lock_guard<std::mutex> lock(mu_);
    for (auto& pl : cur.playlists) {
        if (pl.id == playlist_id && std::find(pl.song_ids.begin(), pl.song_ids.end(), song_id) == pl.song_ids.end()) {
            pl.song_ids.push_back(song_id);
        }
    }
    save_locked(cur);
    return cur;
}

UploadLibrary::Data UploadLibrary::remove_song_from_playlist(const std::string& playlist_id, const std::string& song_id) {
    Data cur = load();
    std::lock_guard<std::mutex> lock(mu_);
    for (auto& pl : cur.playlists) {
        if (pl.id == playlist_id) {
            pl.song_ids.erase(std::remove(pl.song_ids.begin(), pl.song_ids.end(), song_id), pl.song_ids.end());
        }
    }
    save_locked(cur);
    return cur;
}

UploadLibrary::Data UploadLibrary::delete_playlist(const std::string& playlist_id) {
    Data cur = load();
    std::lock_guard<std::mutex> lock(mu_);
    cur.playlists.erase(std::remove_if(cur.playlists.begin(), cur.playlists.end(),
        [&](const Playlist& pl) { return pl.id == playlist_id; }), cur.playlists.end());
    save_locked(cur);
    return cur;
}

HistoryStore::HistoryStore(std::string path) : path_(std::move(path)) {}

std::vector<HistoryEntry> HistoryStore::load() const {
    std::lock_guard<std::mutex> lock(mu_);
    std::vector<HistoryEntry> out;
    std::ifstream in(path_);
    std::string line;
    while (std::getline(in, line)) {
        if (line.empty()) continue;
        try {
            auto j = nlohmann::json::parse(line);
            HistoryEntry e;
            e.timestamp_ms = j.value("timestamp_ms", 0LL);
            e.type = j.value("type", "");
            e.recording_key = j.value("recording_key", "");
            e.title = j.value("title", "");
            e.artist = j.value("artist", "");
            e.album = j.value("album", "");
            e.source = j.value("source", "");
            e.outcome = j.value("outcome", "");
            out.push_back(std::move(e));
        } catch (...) {}
    }
    std::reverse(out.begin(), out.end());
    return out;
}

void HistoryStore::append(const HistoryEntry& entry) {
    std::lock_guard<std::mutex> lock(mu_);
    std::error_code ec;
    fs::create_directories(fs::path(path_).parent_path(), ec);
    nlohmann::json j = {
        {"timestamp_ms", entry.timestamp_ms},
        {"type", entry.type},
        {"recording_key", entry.recording_key},
        {"title", entry.title},
        {"artist", entry.artist},
        {"album", entry.album},
        {"source", entry.source},
        {"outcome", entry.outcome}
    };
    std::ofstream out(path_, std::ios::app);
    out << j.dump() << "\n";
}

void HistoryStore::clear() {
    std::lock_guard<std::mutex> lock(mu_);
    std::error_code ec;
    fs::remove(path_, ec);
}

RecentAudioCache::RecentAudioCache(std::string dir) : dir_(std::move(dir)) {
    std::error_code ec;
    fs::create_directories(dir_, ec);
}

std::vector<RecentAudioCache::Entry> RecentAudioCache::load_locked() const {
    std::vector<Entry> out;
    std::ifstream in(fs::path(dir_) / "index.db");
    if (!in) return out;
    std::string line;
    if (!std::getline(in, line)) return out;
    while (std::getline(in, line)) {
        if (!line.empty() && line.back() == '\r') line.pop_back();
        auto p = split_tabs(line);
        if (p.size() >= 11 && p[0] == "ENTRY") {
            Entry e;
            e.id = p[1]; e.key = p[2]; e.title = p[3]; e.artist = p[4];
            e.clean = p[5] == "1"; e.video_url = p[6];
            e.has_intro_shift = p[7] == "1"; e.intro_shift_ms = std::stoi(p[8]);
            e.file_path = (fs::path(dir_) / p[9]).string();
            e.last_used_ms = std::stoll(p[10]);
            std::error_code ec;
            if (fs::exists(e.file_path, ec) && fs::file_size(e.file_path, ec) > 0) {
                out.push_back(std::move(e));
            }
        }
    }
    std::sort(out.begin(), out.end(), [](const Entry& a, const Entry& b) { return a.last_used_ms > b.last_used_ms; });
    return out;
}

void RecentAudioCache::save_locked(const std::vector<Entry>& entries) const {
    std::error_code ec;
    fs::create_directories(dir_, ec);
    std::ofstream out(fs::path(dir_) / "index.db", std::ios::trunc);
    out << "CACHE1\n";
    for (const auto& e : entries) {
        std::string fname = fs::path(e.file_path).filename().string();
        out << "ENTRY\t" << sanitize_tab(e.id) << "\t" << sanitize_tab(e.key) << "\t"
            << sanitize_tab(e.title) << "\t" << sanitize_tab(e.artist) << "\t"
            << (e.clean ? "1" : "0") << "\t" << sanitize_tab(e.video_url) << "\t"
            << (e.has_intro_shift ? "1" : "0") << "\t" << e.intro_shift_ms << "\t"
            << sanitize_tab(fname) << "\t" << e.last_used_ms << "\n";
    }
}

bool RecentAudioCache::find(const std::string& key, const std::string& title, const std::string& artist, bool require_clean, Entry& out) {
    std::lock_guard<std::mutex> lock(mu_);
    auto entries = load_locked();
    std::string lt = to_lower_str(title), la = to_lower_str(artist);
    for (auto& e : entries) {
        if (require_clean && !e.clean) continue;
        bool match = (!key.empty() && !e.key.empty()) ? (e.key == key)
                                                     : (!lt.empty() && to_lower_str(e.title) == lt && to_lower_str(e.artist) == la);
        if (match) {
            e.last_used_ms = now_unix_ms();
            out = e;
            save_locked(entries);
            return true;
        }
    }
    return false;
}

void RecentAudioCache::put(const std::string& key, const std::string& title, const std::string& artist, bool clean,
                           const std::string& video_url, bool has_intro_shift, int intro_shift_ms, const std::string& src_audio_path) {
    std::lock_guard<std::mutex> lock(mu_);
    std::error_code ec;
    if (!fs::exists(src_audio_path, ec) || fs::file_size(src_audio_path, ec) == 0) return;
    auto entries = load_locked();
    std::string lt = to_lower_str(title), la = to_lower_str(artist);
    entries.erase(std::remove_if(entries.begin(), entries.end(), [&](const Entry& e) {
        if (e.clean != clean) return false;
        return (!key.empty() && !e.key.empty()) ? (e.key == key)
                                                : (!lt.empty() && to_lower_str(e.title) == lt && to_lower_str(e.artist) == la);
    }), entries.end());

    Entry e;
    e.id = random_hex_id("");
    e.key = key; e.title = title; e.artist = artist; e.clean = clean;
    e.video_url = video_url; e.has_intro_shift = has_intro_shift; e.intro_shift_ms = intro_shift_ms;
    e.file_path = (fs::path(dir_) / ("cache-" + e.id + ".audio")).string();
    e.last_used_ms = now_unix_ms();
    fs::copy_file(src_audio_path, e.file_path, fs::copy_options::overwrite_existing, ec);
    entries.insert(entries.begin(), std::move(e));
    while (static_cast<int>(entries.size()) > MAX_ENTRIES) {
        fs::remove(entries.back().file_path, ec);
        entries.pop_back();
    }
    save_locked(entries);
}

void RecentAudioCache::clear() {
    std::lock_guard<std::mutex> lock(mu_);
    std::error_code ec;
    for (const auto& p : fs::directory_iterator(dir_, ec)) {
        fs::remove(p.path(), ec);
    }
}

int RecentAudioCache::size() const {
    std::lock_guard<std::mutex> lock(mu_);
    return static_cast<int>(load_locked().size());
}

SyncLog::SyncLog(std::string path) : path_(std::move(path)) {}

void SyncLog::mark(const std::string& json_line) {
    std::lock_guard<std::mutex> lock(mu_);
    std::error_code ec;
    fs::create_directories(fs::path(path_).parent_path(), ec);
    std::ofstream out(path_, std::ios::app);
    out << json_line << "\n";
}

} // namespace songsync
