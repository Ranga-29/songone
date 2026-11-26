#include "engine.hpp"
#include "server.hpp"
#include "storage.hpp"

#ifndef NOMINMAX
#define NOMINMAX
#endif
#include <windows.h>
#include <objbase.h>
#include <shellapi.h>

#include <chrono>
#include <filesystem>
#include <string>
#include <thread>

namespace fs = std::filesystem;

namespace {
using namespace std::chrono_literals;

std::wstring find_edge_exe() {
    const wchar_t* candidates[] = {
        L"C:\\Program Files (x86)\\Microsoft\\Edge\\Application\\msedge.exe",
        L"C:\\Program Files\\Microsoft\\Edge\\Application\\msedge.exe"
    };
    for (const auto* p : candidates) {
        std::error_code error;
        if (fs::is_regular_file(p, error)) return p;
    }
    return {};
}

std::wstring utf8_to_wide(const std::string& s) {
    if (s.empty()) return {};
    int len = MultiByteToWideChar(CP_UTF8, 0, s.c_str(), static_cast<int>(s.size()), nullptr, 0);
    std::wstring w(len, L'\0');
    MultiByteToWideChar(CP_UTF8, 0, s.c_str(), static_cast<int>(s.size()), w.data(), len);
    return w;
}

HANDLE launch_edge(const std::wstring& url) {
    const std::wstring edge = find_edge_exe();
    if (edge.empty()) return nullptr;

    const std::wstring profile = utf8_to_wide(songsync::app_cache_dir()) + L"\\ui-profile";
    std::wstring cmd = L"\"" + edge + L"\" --app=" + url +
                       L" --user-data-dir=\"" + profile + L"\" --window-size=1180,780";
    STARTUPINFOW startup{};
    startup.cb = sizeof(startup);
    PROCESS_INFORMATION process{};
    if (!CreateProcessW(edge.c_str(), cmd.data(), nullptr, nullptr, FALSE, 0,
                        nullptr, nullptr, &startup, &process)) {
        return nullptr;
    }
    CloseHandle(process.hThread);
    return process.hProcess;
}

bool wait_for_ui(const songsync::LocalServer& server) {
    const auto deadline = std::chrono::steady_clock::now() + 30s;
    while (!server.ui_connected() && std::chrono::steady_clock::now() < deadline) {
        std::this_thread::sleep_for(200ms);
    }
    return server.ui_connected();
}

int launch_error(const wchar_t* message) {
    MessageBoxW(nullptr, message, L"Song Sync", MB_OK | MB_ICONERROR);
    return 1;
}

int run_app() {
    songsync::SyncEngine engine;
    songsync::LocalServer server(engine);
    const int port = server.start();
    if (port <= 0) return launch_error(L"Song Sync could not start its local interface. Close any other Song Sync windows and try again.");

    const std::wstring url = L"http://127.0.0.1:" + std::to_wstring(port);
    HANDLE app_process = launch_edge(url);
    bool connected = false;
    if (app_process) {
        // Edge may hand the window to an existing process. Wait for the page in either case.
        connected = wait_for_ui(server);
        if (connected && WaitForSingleObject(app_process, 0) == WAIT_TIMEOUT) {
            WaitForSingleObject(app_process, INFINITE);
            CloseHandle(app_process);
            engine.stop_session("App closed");
            server.stop();
            return 0;
        }
        CloseHandle(app_process);
    }

    if (!connected) {
        const auto result = reinterpret_cast<INT_PTR>(
            ShellExecuteW(nullptr, L"open", url.c_str(), nullptr, nullptr, SW_SHOWNORMAL));
        if (result <= 32) {
            engine.stop_session("App closed");
            server.stop();
            return launch_error(L"Song Sync could not open a browser. Set a default browser in Windows and try again.");
        }
        if (!wait_for_ui(server)) {
            engine.stop_session("App closed");
            server.stop();
            return launch_error(L"The browser did not connect to Song Sync. Close its window and try again.");
        }
    }

    while (server.has_recent_heartbeat()) {
        std::this_thread::sleep_for(500ms);
    }
    engine.stop_session("App closed");
    server.stop();
    return 0;
}
} // namespace

int WINAPI WinMain(HINSTANCE, HINSTANCE, LPSTR, int) {
    const HRESULT com = CoInitializeEx(nullptr, COINIT_APARTMENTTHREADED);
    const int result = run_app();
    if (SUCCEEDED(com)) CoUninitialize();
    return result;
}
