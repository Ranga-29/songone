#include "downloader.hpp"
#include "http_client.hpp"
#include "utf8_path.hpp"
#include <nlohmann/json.hpp>

#ifndef NOMINMAX
#define NOMINMAX
#endif
#include <windows.h>

#include <algorithm>
#include <cctype>
#include <chrono>
#include <filesystem>
#include <regex>
#include <set>
#include <sstream>

namespace fs = std::filesystem;

namespace songsync {
namespace {

std::set<std::string> split_words(const std::string& s) {
    std::set<std::string> w;
    std::istringstream iss(s);
    std::string tok;
    while (iss >> tok) w.insert(tok);
    return w;
}

bool contains_word(const std::string& padded, const std::string& word) {
    return padded.find(" " + word + " ") != std::string::npos;
}

std::string run_process_capture(const std::wstring& cmdline, int timeout_ms, const std::function<bool()>& is_active) {
    SECURITY_ATTRIBUTES sa{sizeof(sa), nullptr, TRUE};
    HANDLE read_pipe = nullptr, write_pipe = nullptr;
    if (!CreatePipe(&read_pipe, &write_pipe, &sa, 0)) return "";
    SetHandleInformation(read_pipe, HANDLE_FLAG_INHERIT, 0);

    STARTUPINFOW si{};
    si.cb = sizeof(si);
    si.dwFlags = STARTF_USESTDHANDLES | STARTF_USESHOWWINDOW;
    si.wShowWindow = SW_HIDE;
    si.hStdOutput = write_pipe;
    si.hStdError = write_pipe;

    PROCESS_INFORMATION pi{};
    std::wstring mutable_cmd = cmdline;
    BOOL ok = CreateProcessW(nullptr, mutable_cmd.data(), nullptr, nullptr, TRUE,
                             CREATE_NO_WINDOW, nullptr, nullptr, &si, &pi);
    CloseHandle(write_pipe);
    if (!ok) {
        CloseHandle(read_pipe);
        return "";
    }

    std::string output;
    auto start = std::chrono::steady_clock::now();
    char buf[4096];
    while (true) {
        if (is_active && !is_active()) {
            TerminateProcess(pi.hProcess, 1);
            WaitForSingleObject(pi.hProcess, 1000);
            break;
        }
        auto elapsed = std::chrono::duration_cast<std::chrono::milliseconds>(
            std::chrono::steady_clock::now() - start).count();
        if (elapsed > timeout_ms) {
            TerminateProcess(pi.hProcess, 1);
            WaitForSingleObject(pi.hProcess, 1000);
            break;
        }
        DWORD avail = 0;
        if (PeekNamedPipe(read_pipe, nullptr, 0, nullptr, &avail, nullptr) && avail > 0) {
            DWORD rd = 0;
            if (ReadFile(read_pipe, buf, sizeof(buf), &rd, nullptr) && rd > 0) {
                output.append(buf, rd);
            }
        } else {
            if (WaitForSingleObject(pi.hProcess, 50) == WAIT_OBJECT_0) {
                while (PeekNamedPipe(read_pipe, nullptr, 0, nullptr, &avail, nullptr) && avail > 0) {
                    DWORD rd = 0;
                    if (ReadFile(read_pipe, buf, sizeof(buf), &rd, nullptr) && rd > 0) output.append(buf, rd);
                    else break;
                }
                break;
            }
        }
    }
    CloseHandle(read_pipe);
    CloseHandle(pi.hProcess);
    CloseHandle(pi.hThread);
    return output;
}

std::wstring utf8_to_wide(const std::string& s) {
    if (s.empty()) return {};
    int len = MultiByteToWideChar(CP_UTF8, 0, s.c_str(), static_cast<int>(s.size()), nullptr, 0);
    std::wstring w(len, L'\0');
    MultiByteToWideChar(CP_UTF8, 0, s.c_str(), static_cast<int>(s.size()), w.data(), len);
    return w;
}
} // namespace

std::string Downloader::normalized(const std::string& text) {
    std::string out;
    bool prev_space = true;
    for (unsigned char c : text) {
        if (std::isalnum(c)) {
            out.push_back(static_cast<char>(std::tolower(c)));
            prev_space = false;
        } else if (!prev_space) {
            out.push_back(' ');
            prev_space = true;
        }
    }
    if (!out.empty() && out.back() == ' ') out.pop_back();
    return out;
}

bool Downloader::has_forbidden_alternate(const std::string& extra, const std::string& expected_text) {
    static const std::regex always_re(
        R"(\b(?:cover|mashup|nightcore|equalizer|making video|reaction|8d audio|stage performance|audio launch|success meet|jukebox|1 hour|slowed reverb|teaser|promo|trailer|ringtone)\b)");
    static const std::regex cond_phrases_re(
        R"(\b(?:sped up|slowed|bass boosted|lo fi|fan made|all heroes|status video)\b)");
    static const std::regex live_phrase_re(
        R"(\b(?:tiny desk|live lounge|bbc radio|jools holland|madison square garden|royal albert hall|live aid|vevo live|at the bbc|in concert|live at|live from|live on|official live|live performance|live session|live video|a colors show|colors studio|on tour|world tour|recorded live)\b)");
    static const char* cond_words[] = {"live", "concert", "concerts", "tour", "colors"};

    if (std::regex_search(extra, always_re)) return true;
    auto expected_words = split_words(expected_text);
    for (std::sregex_iterator it(extra.begin(), extra.end(), cond_phrases_re), end; it != end; ++it) {
        if (expected_text.find((*it)[0].str()) == std::string::npos) return true;
    }
    std::string padded = " " + extra + " ";
    for (const char* w : cond_words) {
        if (!expected_words.count(w) && contains_word(padded, w)) return true;
    }
    if (!expected_words.count("live") && !expected_words.count("concert")) {
        for (std::sregex_iterator it(extra.begin(), extra.end(), live_phrase_re), end; it != end; ++it) {
            if (expected_text.find((*it)[0].str()) == std::string::npos) return true;
        }
    }
    return false;
}

std::vector<std::string> Downloader::rank_candidates(const std::vector<SearchEntry>& entries,
                                                   const std::string& title, const std::string& artist,
                                                   int expected_duration_s, bool clean_only) {
    std::string exp_text = normalized(title);
    auto exp_words = split_words(exp_text);
    auto artist_words = split_words(normalized(artist));
    std::vector<std::pair<int, std::string>> ranked;

    for (const auto& e : entries) {
        if (e.id.size() != 11 || e.was_live) continue;
        std::string nt = normalized(e.title);
        std::string nc = normalized(e.channel);
        if (has_forbidden_alternate(nt + " " + nc, exp_text)) continue;

        auto tw = split_words(nt);
        auto cw = split_words(nc);
        int title_hits = 0;
        for (const auto& w : exp_words) {
            if (tw.count(w)) title_hits++;
        }
        if (!exp_words.empty() && title_hits == 0) continue;

        int artist_hits = 0;
        for (const auto& w : artist_words) {
            if (tw.count(w) || cw.count(w)) artist_hits++;
        }

        int score = title_hits * 6 + artist_hits * 4;
        if (nc.find("topic") != std::string::npos) score += 12;
        if (e.channel_is_verified) score += 5;
        if (nt.find("official audio") != std::string::npos) score += 7;
        if (nt.find("lyrics") != std::string::npos) score += 3;
        if (clean_only) {
            if (nt.find("clean") != std::string::npos || nt.find("radio edit") != std::string::npos) score += 18;
            if (nt.find("explicit") != std::string::npos) score -= 25;
        }
        if (expected_duration_s > 0 && e.duration_s > 0) {
            int diff = std::abs(e.duration_s - expected_duration_s);
            if (diff <= 6) score += 8;
            else if (diff <= 15) score += 3;
            else if (diff > 60) score -= 10;
        }
        ranked.emplace_back(score, "https://www.youtube.com/watch?v=" + e.id);
    }

    std::sort(ranked.begin(), ranked.end(), [](const auto& a, const auto& b) { return a.first > b.first; });
    std::vector<std::string> out;
    for (auto& [_, url] : ranked) out.push_back(std::move(url));
    return out;
}

std::string Downloader::ensure_ytdlp(const std::string& bin_dir, std::string* status_msg) {
    wchar_t exe_buf[MAX_PATH]{};
    GetModuleFileNameW(nullptr, exe_buf, MAX_PATH);
    fs::path exe_dir = fs::path(exe_buf).parent_path();
    fs::path beside = exe_dir / "yt-dlp.exe";
    if (fs::exists(beside)) return path_to_utf8(beside);

    fs::path local = path_from_utf8(bin_dir) / "yt-dlp.exe";
    std::error_code ec;
    if (fs::exists(local, ec)) {
        if (fs::file_size(local, ec) > 65536 && !ec) return path_to_utf8(local);
        fs::remove(local, ec);
    }

    wchar_t found[MAX_PATH]{};
    if (SearchPathW(nullptr, L"yt-dlp.exe", nullptr, MAX_PATH, found, nullptr) > 0) {
        return path_to_utf8(found);
    }

    if (status_msg) *status_msg = "Setting up audio fetcher (first run)…";
    fs::create_directories(local.parent_path(), ec);
    std::string err;
    if (http::download_file("https://github.com/yt-dlp/yt-dlp/releases/latest/download/yt-dlp.exe",
                            path_to_utf8(local), 45000, &err)) {
        return path_to_utf8(local);
    }
    return "";
}

Downloader::FetchResult Downloader::fetch(const std::string& direct_video_url, const std::string& title, const std::string& artist,
                                          const std::string& target_path, const std::string& bin_dir,
                                          bool fast_mode, bool clean_mode, int expected_duration_s,
                                          const std::function<bool()>& is_active) {
    FetchResult res;
    std::string ytdlp = ensure_ytdlp(bin_dir);
    if (ytdlp.empty()) {
        res.error = "Unable to locate or download yt-dlp.exe.";
        return res;
    }

    std::vector<std::string> candidates;
    if (!direct_video_url.empty() && !clean_mode) {
        candidates.push_back(direct_video_url);
    }

    std::string q = title + (artist.empty() ? "" : (" " + artist)) + (clean_mode ? " clean version" : " official audio");
    std::wstring search_cmd = L"\"" + utf8_to_wide(ytdlp) + L"\" --dump-json --flat-playlist --no-warnings --force-ipv4 "
                              L"--socket-timeout " + std::to_wstring(fast_mode ? 8 : 10) + L" --retries 1 \"ytsearch" +
                              std::to_wstring(clean_mode ? 6 : (fast_mode ? 4 : 8)) + L":" + utf8_to_wide(q) + L"\"";
    std::string raw_search = run_process_capture(search_cmd, fast_mode ? 14000 : 18000, is_active);
    std::vector<SearchEntry> entries;
    std::istringstream iss(raw_search);
    std::string line;
    while (std::getline(iss, line)) {
        if (line.empty() || line[0] != '{') continue;
        try {
            auto j = nlohmann::json::parse(line);
            SearchEntry e;
            e.id = j.value("id", "");
            e.title = j.value("title", "");
            e.channel = j.value("channel", j.value("uploader", ""));
            e.channel_is_verified = j.value("channel_is_verified", false);
            e.duration_s = static_cast<int>(j.value("duration", 0.0));
            e.was_live = j.value("was_live", false);
            if (!e.id.empty()) entries.push_back(std::move(e));
        } catch (...) {}
    }
    auto ranked = rank_candidates(entries, title, artist, expected_duration_s, clean_mode);
    for (auto& u : ranked) {
        if (std::find(candidates.begin(), candidates.end(), u) == candidates.end()) {
            candidates.push_back(std::move(u));
        }
    }
    if (candidates.empty() && !direct_video_url.empty()) candidates.push_back(direct_video_url);

    const auto target = path_from_utf8(target_path);
    const auto target_part = path_from_utf8(target_path + ".part");
    for (const auto& url : candidates) {
        if (is_active && !is_active()) {
            res.error = "Cancelled";
            return res;
        }
        std::error_code ec;
        fs::remove(target, ec);
        fs::remove(target_part, ec);
        std::wstring dl_cmd = L"\"" + utf8_to_wide(ytdlp) + L"\" --no-playlist --force-ipv4 --quiet --no-warnings "
                              L"--extractor-args \"youtube:player_client=visionos,tv_samsung\" "
                              L"-f \"bestaudio[ext=m4a]/bestaudio[ext=mp4]/bestaudio/best\" "
                              L"--max-filesize 48M --socket-timeout 9 --retries 2 --fragment-retries 2 -o \"" +
                              utf8_to_wide(target_path) + L"\" \"" + utf8_to_wide(url) + L"\"";
        run_process_capture(dl_cmd, fast_mode ? 26000 : 42000, is_active);
        if (fs::file_size(target, ec) > 4096 && !ec) {
            res.ok = true;
            res.video_url = url;
            return res;
        }
        if (is_active && !is_active()) {
            res.error = "Cancelled";
            return res;
        }
        fs::remove(target, ec);
        fs::remove(target_part, ec);
        std::wstring fallback_cmd = L"\"" + utf8_to_wide(ytdlp) + L"\" --no-playlist --force-ipv4 --quiet --no-warnings "
                                    L"-f \"bestaudio[ext=m4a]/bestaudio[ext=mp4]/bestaudio/best\" "
                                    L"--max-filesize 48M --socket-timeout 12 --retries 2 --fragment-retries 2 -o \"" +
                                    utf8_to_wide(target_path) + L"\" \"" + utf8_to_wide(url) + L"\"";
        run_process_capture(fallback_cmd, fast_mode ? 26000 : 42000, is_active);
        if (fs::file_size(target, ec) > 4096 && !ec) {
            res.ok = true;
            res.video_url = url;
            return res;
        }
    }
    res.error = "No matching video supplied playable audio.";
    return res;
}

} // namespace songsync
