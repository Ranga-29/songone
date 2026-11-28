#pragma once
#include "engine.hpp"
#include <atomic>
#include <cstdint>
#include <future>
#include <thread>
#include <vector>

namespace songsync {

class LocalServer {
public:
    explicit LocalServer(SyncEngine& engine);
    ~LocalServer();

    int start();
    void stop();
    bool ui_connected() const;
    bool has_recent_heartbeat() const;

private:
    SyncEngine& engine_;
    uintptr_t listen_sock_ = ~uintptr_t(0);
    std::atomic<bool> running_{false};
    std::atomic<int64_t> last_heartbeat_ms_{0};
    std::thread accept_thread_;
    std::vector<std::future<void>> client_tasks_;

    void accept_loop();
    void handle_client(uintptr_t client_sock);
};

} // namespace songsync
