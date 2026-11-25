#include "server.hpp"
#include "ui_bundle.hpp"

#ifndef NOMINMAX
#define NOMINMAX
#endif
#include <winsock2.h>
#include <ws2tcpip.h>

#include <nlohmann/json.hpp>
#include <chrono>
#include <sstream>

namespace songsync {
namespace {
int64_t now_ms() {
    return std::chrono::duration_cast<std::chrono::milliseconds>(
        std::chrono::steady_clock::now().time_since_epoch()).count();
}

std::string url_decode(const std::string& s) {
    std::string out;
    for (size_t i = 0; i < s.size(); ++i) {
        if (s[i] == '%' && i + 2 < s.size()) {
            int val = std::stoi(s.substr(i + 1, 2), nullptr, 16);
            out.push_back(static_cast<char>(val));
            i += 2;
        } else if (s[i] == '+') {
            out.push_back(' ');
        } else {
            out.push_back(s[i]);
        }
    }
    return out;
}

void send_http(SOCKET s, const std::string& status, const std::string& content_type, const char* data, size_t len) {
    std::ostringstream hdr;
    hdr << "HTTP/1.1 " << status << "\r\n"
        << "Content-Type: " << content_type << "\r\n"
        << "Content-Length: " << len << "\r\n"
        << "Cache-Control: no-store\r\n"
        << "Connection: close\r\n\r\n";
    std::string h = hdr.str();
    send(s, h.data(), static_cast<int>(h.size()), 0);
    size_t sent = 0;
    while (sent < len) {
        int chunk = send(s, data + sent, static_cast<int>(len - sent), 0);
        if (chunk <= 0) break;
        sent += static_cast<size_t>(chunk);
    }
}

void send_json(SOCKET s, const nlohmann::json& j) {
    std::string body = j.dump();
    send_http(s, "200 OK", "application/json; charset=utf-8", body.data(), body.size());
}
} // namespace

LocalServer::LocalServer(SyncEngine& engine) : engine_(engine) {}

LocalServer::~LocalServer() { stop(); }

int LocalServer::start() {
    WSADATA wsa{};
    WSAStartup(MAKEWORD(2, 2), &wsa);

    SOCKET sock = socket(AF_INET, SOCK_STREAM, IPPROTO_TCP);
    if (sock == INVALID_SOCKET) return 0;

    sockaddr_in addr{};
    addr.sin_family = AF_INET;
    addr.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
    addr.sin_port = 0;

    if (bind(sock, reinterpret_cast<sockaddr*>(&addr), sizeof(addr)) != 0 || listen(sock, 16) != 0) {
        closesocket(sock);
        return 0;
    }

    int addr_len = sizeof(addr);
    getsockname(sock, reinterpret_cast<sockaddr*>(&addr), &addr_len);
    int port = ntohs(addr.sin_port);

    listen_sock_ = static_cast<uintptr_t>(sock);
    running_ = true;
    last_heartbeat_ms_ = now_ms();
    accept_thread_ = std::thread(&LocalServer::accept_loop, this);
    return port;
}

void LocalServer::stop() {
    running_ = false;
    if (listen_sock_ != ~uintptr_t(0)) {
        closesocket(static_cast<SOCKET>(listen_sock_));
        listen_sock_ = ~uintptr_t(0);
    }
    if (accept_thread_.joinable()) accept_thread_.join();
}

bool LocalServer::has_recent_heartbeat() const {
    return (now_ms() - last_heartbeat_ms_.load()) < 5000;
}

void LocalServer::accept_loop() {
    SOCKET ls = static_cast<SOCKET>(listen_sock_);
    while (running_) {
        SOCKET cs = accept(ls, nullptr, nullptr);
        if (cs == INVALID_SOCKET) break;
        std::thread(&LocalServer::handle_client, this, static_cast<uintptr_t>(cs)).detach();
    }
}

void LocalServer::handle_client(uintptr_t client_sock) {
    SOCKET s = static_cast<SOCKET>(client_sock);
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
                    content_len = std::stoul(hdrs.substr(cl_pos + 15));
                }
            }
        }
        if (hdr_end != std::string::npos && req.size() >= hdr_end + 4 + content_len) break;
        if (req.size() > 1024 * 1024) break;
    }

    if (req.empty()) {
        closesocket(s);
        return;
    }

    auto sp1 = req.find(' ');
    auto sp2 = sp1 == std::string::npos ? std::string::npos : req.find(' ', sp1 + 1);
    std::string method = sp1 == std::string::npos ? "GET" : req.substr(0, sp1);
    std::string target = (sp1 != std::string::npos && sp2 != std::string::npos) ? req.substr(sp1 + 1, sp2 - sp1 - 1) : "/";
    std::string body = (hdr_end != std::string::npos && req.size() >= hdr_end + 4) ? req.substr(hdr_end + 4) : "";

    std::string path = target;
    std::string query_str;
    auto qpos = target.find('?');
    if (qpos != std::string::npos) {
        path = target.substr(0, qpos);
        query_str = target.substr(qpos + 1);
    }

    last_heartbeat_ms_ = now_ms();

    if (method == "GET" && (path == "/" || path == "/index.html")) {
        send_http(s, "200 OK", "text/html; charset=utf-8", reinterpret_cast<const char*>(UI_INDEX_HTML), UI_INDEX_HTML_LEN);
    } else if (method == "GET" && path == "/styles.css") {
        send_http(s, "200 OK", "text/css; charset=utf-8", reinterpret_cast<const char*>(UI_STYLES_CSS), UI_STYLES_CSS_LEN);
    } else if (method == "GET" && path == "/app.js") {
        send_http(s, "200 OK", "application/javascript; charset=utf-8", reinterpret_cast<const char*>(UI_APP_JS), UI_APP_JS_LEN);
    } else if (method == "GET" && path == "/api/state") {
        send_json(s, engine_.get_state_json());
    } else if (method == "GET" && path == "/api/library") {
        std::string q;
        if (query_str.rfind("q=", 0) == 0) q = url_decode(query_str.substr(2));
        send_json(s, engine_.get_library_json(q));
    } else if (method == "GET" && path == "/api/devices") {
        send_json(s, engine_.get_devices_json());
    } else if (method == "GET" && path == "/api/search") {
        std::string q;
        if (query_str.rfind("q=", 0) == 0) q = url_decode(query_str.substr(2));
        send_json(s, engine_.search_online(q));
    } else if (method == "POST" && path == "/api/identify") {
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
    } else if (method == "POST" && path == "/api/offset") {
        auto j = nlohmann::json::parse(body, nullptr, false);
        if (j.value("reset", false)) engine_.reset_offset_ms();
        else engine_.adjust_offset_ms(j.value("delta_ms", 0));
        send_json(s, {{"ok", true}});
    } else if (method == "POST" && path == "/api/volume") {
        auto j = nlohmann::json::parse(body, nullptr, false);
        engine_.set_volume(j.value("volume", 1.0));
        send_json(s, {{"ok", true}});
    } else if (method == "POST" && path == "/api/settings") {
        auto j = nlohmann::json::parse(body, nullptr, false);
        if (j.is_object()) engine_.update_settings(j);
        send_json(s, {{"ok", true}});
    } else if (method == "POST" && path == "/api/mark") {
        engine_.mark_sync_issue();
        send_json(s, {{"ok", true}});
    } else if (method == "POST" && path == "/api/lyrics/alt") {
        engine_.cycle_lyrics_alt();
        send_json(s, {{"ok", true}});
    } else if (method == "POST" && path == "/api/play/upload") {
        auto j = nlohmann::json::parse(body, nullptr, false);
        engine_.start_uploaded_song(j.value("id", ""));
        send_json(s, {{"ok", true}});
    } else if (method == "POST" && path == "/api/play/search") {
        auto j = nlohmann::json::parse(body, nullptr, false);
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
        auto j = nlohmann::json::parse(body, nullptr, false);
        send_json(s, engine_.delete_upload(j.value("id", "")));
    } else if (method == "POST" && path == "/api/playlist/create") {
        auto j = nlohmann::json::parse(body, nullptr, false);
        send_json(s, engine_.create_playlist(j.value("name", "")));
    } else if (method == "POST" && path == "/api/playlist/add") {
        auto j = nlohmann::json::parse(body, nullptr, false);
        send_json(s, engine_.add_to_playlist(j.value("playlist_id", ""), j.value("song_id", "")));
    } else if (method == "POST" && path == "/api/playlist/remove") {
        auto j = nlohmann::json::parse(body, nullptr, false);
        send_json(s, engine_.remove_from_playlist(j.value("playlist_id", ""), j.value("song_id", "")));
    } else if (method == "POST" && path == "/api/playlist/delete") {
        auto j = nlohmann::json::parse(body, nullptr, false);
        send_json(s, engine_.delete_playlist(j.value("playlist_id", "")));
    } else if (method == "POST" && path == "/api/history/clear") {
        send_json(s, engine_.clear_history());
    } else if (method == "POST" && path == "/api/log/export") {
        send_json(s, {{"path", engine_.export_sync_log()}});
    } else {
        send_http(s, "404 Not Found", "text/plain", "Not Found", 9);
    }

    closesocket(s);
}

} // namespace songsync
