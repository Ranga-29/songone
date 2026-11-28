#include "server.hpp"
#include "ui_bundle.hpp"

#ifndef NOMINMAX
#define NOMINMAX
#endif
#include <winsock2.h>
#include <ws2tcpip.h>

#include <nlohmann/json.hpp>
#include <cctype>
#include <chrono>
#include <sstream>

namespace songsync {
namespace {
int64_t now_ms() {
    return std::chrono::duration_cast<std::chrono::milliseconds>(
        std::chrono::steady_clock::now().time_since_epoch()).count();
}

int hex_val(char c) {
    if (c >= '0' && c <= '9') return c - '0';
    if (c >= 'a' && c <= 'f') return c - 'a' + 10;
    if (c >= 'A' && c <= 'F') return c - 'A' + 10;
    return -1;
}

std::string url_decode(const std::string& s) {
    std::string out;
    out.reserve(s.size());
    for (size_t i = 0; i < s.size(); ++i) {
        if (s[i] == '%' && i + 2 < s.size()) {
            int h1 = hex_val(s[i + 1]);
            int h2 = hex_val(s[i + 2]);
            if (h1 >= 0 && h2 >= 0) {
                out.push_back(static_cast<char>((h1 << 4) | h2));
                i += 2;
                continue;
            }
        }
        if (s[i] == '+') {
            out.push_back(' ');
        } else {
            out.push_back(s[i]);
        }
    }
    return out;
}

std::string get_query_param(const std::string& query, const std::string& key) {
    size_t pos = 0;
    while (pos < query.size()) {
        size_t next = query.find('&', pos);
        std::string pair = query.substr(pos, next == std::string::npos ? std::string::npos : next - pos);
        if (pair.rfind(key + "=", 0) == 0) {
            return url_decode(pair.substr(key.size() + 1));
        }
        if (next == std::string::npos) break;
        pos = next + 1;
    }
    return {};
}

bool send_all(SOCKET s, const char* data, size_t len) {
    size_t sent = 0;
    while (sent < len) {
        int chunk = send(s, data + sent, static_cast<int>(len - sent), 0);
        if (chunk <= 0) return false;
        sent += static_cast<size_t>(chunk);
    }
    return true;
}

void send_http(SOCKET s, const std::string& status, const std::string& content_type, const char* data, size_t len) {
    std::ostringstream hdr;
    hdr << "HTTP/1.1 " << status << "\r\n"
        << "Content-Type: " << content_type << "\r\n"
        << "Content-Length: " << len << "\r\n"
        << "Access-Control-Allow-Origin: *\r\n"
        << "Access-Control-Allow-Methods: GET, POST, OPTIONS\r\n"
        << "Access-Control-Allow-Headers: Content-Type\r\n"
        << "Cache-Control: no-store\r\n"
        << "Connection: close\r\n\r\n";
    std::string h = hdr.str();
    if (send_all(s, h.data(), h.size())) {
        if (data && len > 0) {
            send_all(s, data, len);
        }
    }
}

void send_json(SOCKET s, const nlohmann::json& j, const std::string& status = "200 OK") {
    std::string body = j.dump(-1, ' ', false, nlohmann::json::error_handler_t::replace);
    send_http(s, status, "application/json; charset=utf-8", body.data(), body.size());
}

struct SocketGuard {
    SOCKET sock;
    ~SocketGuard() {
        if (sock != INVALID_SOCKET) {
            closesocket(sock);
        }
    }
};
} // namespace

LocalServer::LocalServer(SyncEngine& engine) : engine_(engine) {}

LocalServer::~LocalServer() { stop(); }

int LocalServer::start() {
    WSADATA wsa{};
    if (WSAStartup(MAKEWORD(2, 2), &wsa) != 0) return 0;

    SOCKET sock = socket(AF_INET, SOCK_STREAM, IPPROTO_TCP);
    if (sock == INVALID_SOCKET) {
        WSACleanup();
        return 0;
    }

    sockaddr_in addr{};
    addr.sin_family = AF_INET;
    addr.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
    addr.sin_port = 0;

    int addr_len = sizeof(addr);
    if (bind(sock, reinterpret_cast<sockaddr*>(&addr), sizeof(addr)) != 0 ||
        listen(sock, 16) != 0 ||
        getsockname(sock, reinterpret_cast<sockaddr*>(&addr), &addr_len) != 0) {
        closesocket(sock);
        WSACleanup();
        return 0;
    }

    int port = ntohs(addr.sin_port);

    listen_sock_ = static_cast<uintptr_t>(sock);
    running_ = true;
    last_heartbeat_ms_ = 0;
    desktop_window_ready_ = false;
    accept_thread_ = std::thread(&LocalServer::accept_loop, this);
    return port;
}

void LocalServer::stop() {
    if (listen_sock_ == ~uintptr_t(0)) return;
    running_ = false;
    closesocket(static_cast<SOCKET>(listen_sock_));
    if (accept_thread_.joinable()) accept_thread_.join();
    client_tasks_.clear();
    listen_sock_ = ~uintptr_t(0);
    WSACleanup();
}

bool LocalServer::ui_connected() const {
    return last_heartbeat_ms_.load() != 0;
}

void LocalServer::set_desktop_window_ready() {
    desktop_window_ready_ = true;
}

bool LocalServer::has_recent_heartbeat() const {
    const auto last = last_heartbeat_ms_.load();
    // Browsers may reduce background-tab timers to about once a minute.
    return last != 0 && now_ms() - last < 75000;
}

void LocalServer::accept_loop() {
    SOCKET ls = static_cast<SOCKET>(listen_sock_);
    while (running_) {
        SOCKET cs = accept(ls, nullptr, nullptr);
        if (cs == INVALID_SOCKET) break;
        std::erase_if(client_tasks_, [](const std::future<void>& task) {
            return task.wait_for(std::chrono::seconds(0)) == std::future_status::ready;
        });
        client_tasks_.push_back(std::async(std::launch::async, &LocalServer::handle_client,
                                          this, static_cast<uintptr_t>(cs)));
    }
}

void LocalServer::handle_client(uintptr_t client_sock) {
    SOCKET s = static_cast<SOCKET>(client_sock);
    SocketGuard guard{s};
    const DWORD timeout_ms = 5000;
    setsockopt(s, SOL_SOCKET, SO_RCVTIMEO, reinterpret_cast<const char*>(&timeout_ms), sizeof(timeout_ms));
    setsockopt(s, SOL_SOCKET, SO_SNDTIMEO, reinterpret_cast<const char*>(&timeout_ms), sizeof(timeout_ms));

    std::string req;
    char buf[4096];
    size_t content_len = 0;
    size_t hdr_end = std::string::npos;

    while (true) {
        int n = recv(s, buf, sizeof(buf), 0);
        if (n <= 0) break;
        req.append(buf, n);
        if (hdr_end == std::string::npos) {
            hdr_end = req.find("\r\n\r\n");
            if (hdr_end != std::string::npos) {
                std::string hdrs = req.substr(0, hdr_end);
                auto cl_pos = hdrs.find("Content-Length:");
                if (cl_pos == std::string::npos) cl_pos = hdrs.find("content-length:");
                if (cl_pos != std::string::npos) {
                    try {
                        content_len = std::stoul(hdrs.substr(cl_pos + 15));
                    } catch (...) {
                        content_len = 0;
                    }
                }
            }
        }
        if (hdr_end != std::string::npos && content_len <= req.size() - (hdr_end + 4)) break;
        if (req.size() > 1024 * 1024) break;
    }

    if (req.empty()) return;

    if (hdr_end == std::string::npos || content_len > req.size() - (hdr_end + 4)) {
        send_json(s, {{"error", "Incomplete request"}}, "400 Bad Request");
        return;
    }

    auto sp1 = req.find(' ');
    auto sp2 = sp1 == std::string::npos ? std::string::npos : req.find(' ', sp1 + 1);
    std::string method = sp1 == std::string::npos ? "GET" : req.substr(0, sp1);
    std::string target = (sp1 != std::string::npos && sp2 != std::string::npos) ? req.substr(sp1 + 1, sp2 - sp1 - 1) : "/";
    std::string body = req.substr(hdr_end + 4, content_len);

    std::string path = target;
    std::string query_str;
    auto qpos = target.find('?');
    if (qpos != std::string::npos) {
        path = target.substr(0, qpos);
        query_str = target.substr(qpos + 1);
    }

    if (method == "OPTIONS") {
        send_http(s, "204 No Content", "text/plain", "", 0);
        return;
    }

    auto parse_body = [&body]() -> nlohmann::json {
        if (body.empty()) return nlohmann::json::object();
        auto j = nlohmann::json::parse(body, nullptr, false);
        return (j.is_discarded() || !j.is_object()) ? nlohmann::json::object() : j;
    };

    try {
        if (method == "GET" && (path == "/" || path == "/index.html")) {
            send_http(s, "200 OK", "text/html; charset=utf-8", reinterpret_cast<const char*>(UI_INDEX_HTML), UI_INDEX_HTML_LEN);
        } else if (method == "GET" && path == "/styles.css") {
            send_http(s, "200 OK", "text/css; charset=utf-8", reinterpret_cast<const char*>(UI_STYLES_CSS), UI_STYLES_CSS_LEN);
        } else if (method == "GET" && path == "/app.js") {
            send_http(s, "200 OK", "application/javascript; charset=utf-8", reinterpret_cast<const char*>(UI_APP_JS), UI_APP_JS_LEN);
        } else if (method == "GET" && path == "/favicon.ico") {
            send_http(s, "200 OK", "image/x-icon", reinterpret_cast<const char*>(UI_ICON_ICO), UI_ICON_ICO_LEN);
        } else if (method == "GET" && path == "/api/state") {
            auto state = engine_.get_state_json();
            state["desktop_window_ready"] = desktop_window_ready_.load();
            send_json(s, state);
            last_heartbeat_ms_ = now_ms();
        } else if (method == "GET" && path == "/api/library") {
            std::string q = get_query_param(query_str, "q");
            send_json(s, engine_.get_library_json(q));
        } else if (method == "GET" && path == "/api/devices") {
            send_json(s, engine_.get_devices_json());
        } else if (method == "GET" && path == "/api/search") {
            std::string q = get_query_param(query_str, "q");
            send_json(s, engine_.search_online(q));
        } else if (method == "POST" && (path == "/api/identify" || path == "/api/start")) {
            engine_.start_identify_online();
            send_json(s, {{"ok", true}});
        } else if (method == "POST" && path == "/api/stop") {
            engine_.stop_session("Stopped");
            send_json(s, {{"ok", true}});
        } else if (method == "POST" && path == "/api/pause") {
            engine_.toggle_pause();
            send_json(s, {{"ok", true}});
        } else if (method == "POST" && path == "/api/mini/dismiss") {
            engine_.dismiss_mini_bar();
            send_json(s, {{"ok", true}});
        } else if (method == "POST" && (path == "/api/offset" || path == "/api/timing")) {
            auto j = parse_body();
            if (j.value("reset", false)) engine_.reset_offset_ms();
            else engine_.adjust_offset_ms(j.value("delta_ms", 0));
            send_json(s, {{"ok", true}});
        } else if (method == "POST" && path == "/api/volume") {
            auto j = parse_body();
            engine_.set_volume(j.value("volume", 1.0));
            send_json(s, {{"ok", true}});
        } else if (method == "POST" && path == "/api/settings") {
            auto j = parse_body();
            if (!j.empty()) engine_.update_settings(j);
            send_json(s, {{"ok", true}});
        } else if (method == "POST" && path == "/api/mark") {
            engine_.mark_sync_issue();
            send_json(s, {{"ok", true}});
        } else if (method == "POST" && path == "/api/lyrics/alt") {
            engine_.cycle_lyrics_alt();
            send_json(s, {{"ok", true}});
        } else if (method == "POST" && path == "/api/play/upload") {
            auto j = parse_body();
            if (engine_.start_uploaded_song(j.value("id", ""))) {
                send_json(s, {{"ok", true}});
            } else {
                send_json(s, {{"ok", false}, {"error", "Audio file is no longer in the library"}}, "404 Not Found");
            }
        } else if (method == "POST" && path == "/api/play/search") {
            auto j = parse_body();
            OnlineTrack tr;
            tr.title = j.value("title", "");
            tr.artist = j.value("artist", "");
            tr.album = j.value("album", "");
            tr.key = j.value("key", "");
            tr.artwork_url = j.value("artwork_url", "");
            tr.explicit_flag = j.value("explicit", false);
            engine_.play_search_candidate(tr, j.value("duration_ms", 0));
            send_json(s, {{"ok", true}});
        } else if (method == "POST" && path == "/api/upload/dialog") {
            send_json(s, engine_.upload_audio_dialog());
        } else if (method == "POST" && path == "/api/upload/delete") {
            auto j = parse_body();
            send_json(s, engine_.delete_upload(j.value("id", "")));
        } else if (method == "POST" && path == "/api/upload") {
            auto j = parse_body();
            if (j.contains("path")) send_json(s, engine_.upload_audio_file(j.value("path", "")));
            else send_json(s, engine_.upload_audio_dialog());
        } else if (method == "POST" && path == "/api/playlist/create") {
            auto j = parse_body();
            send_json(s, engine_.create_playlist(j.value("name", "")));
        } else if (method == "POST" && path == "/api/playlist/add") {
            auto j = parse_body();
            send_json(s, engine_.add_to_playlist(j.value("playlist_id", ""), j.value("song_id", "")));
        } else if (method == "POST" && path == "/api/playlist/remove") {
            auto j = parse_body();
            send_json(s, engine_.remove_from_playlist(j.value("playlist_id", ""), j.value("song_id", "")));
        } else if (method == "POST" && path == "/api/playlist/delete") {
            auto j = parse_body();
            send_json(s, engine_.delete_playlist(j.value("playlist_id", "")));
        } else if (method == "POST" && path == "/api/history/clear") {
            send_json(s, engine_.clear_history());
        } else if (method == "POST" && path == "/api/log/export") {
            send_json(s, {{"path", engine_.export_sync_log()}});
        } else {
            send_http(s, "404 Not Found", "text/plain", "Not Found", 9);
        }
    } catch (const std::exception&) {
        send_json(s, {{"error", "Internal error"}}, "500 Internal Server Error");
    }
}

} // namespace songsync
