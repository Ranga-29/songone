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
std::wstring find_edge_exe() {
    const wchar_t* candidates[] = {
        L"C:\\Program Files (x86)\\Microsoft\\Edge\\Application\\msedge.exe",
        L"C:\\Program Files\\Microsoft\\Edge\\Application\\msedge.exe"
    };
    for (const auto* p : candidates) {
        if (fs::exists(p)) return p;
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
} // namespace

int WINAPI WinMain(HINSTANCE, HINSTANCE, LPSTR, int) {
    CoInitializeEx(nullptr, COINIT_APARTMENTTHREADED);

    songsync::SyncEngine engine;
    songsync::LocalServer server(engine);
    int port = server.start();
    if (port <= 0) return 1;

    std::wstring url = L"http://127.0.0.1:" + std::to_wstring(port);
    std::wstring edge = find_edge_exe();

    HANDLE app_process = nullptr;
    if (!edge.empty()) {
        std::wstring profile = utf8_to_wide(songsync::app_cache_dir()) + L"\\ui-profile";
        std::wstring cmd = L"\"" + edge + L"\" --app=" + url +
                           L" --user-data-dir=\"" + profile + L"\" --window-size=1140,760";
        STARTUPINFOW si{};
        si.cb = sizeof(si);
        PROCESS_INFORMATION pi{};
        if (CreateProcessW(nullptr, cmd.data(), nullptr, nullptr, FALSE, 0, nullptr, nullptr, &si, &pi)) {
            app_process = pi.hProcess;
            CloseHandle(pi.hThread);
        }
    }

    if (app_process) {
        // Wait briefly for Edge app window; if it spawned into an existing Edge process and exited, fall back to heartbeat loop.
        DWORD wait_res = WaitForSingleObject(app_process, 1500);
        if (wait_res == WAIT_TIMEOUT) {
            WaitForSingleObject(app_process, INFINITE);
        } else {
            while (server.has_recent_heartbeat()) {
                std::this_thread::sleep_for(std::chrono::milliseconds(500));
            }
        }
        CloseHandle(app_process);
    } else {
        ShellExecuteW(nullptr, L"open", url.c_str(), nullptr, nullptr, SW_SHOWNORMAL);
        while (server.has_recent_heartbeat()) {
            std::this_thread::sleep_for(std::chrono::milliseconds(500));
        }
    }

    server.stop();
    engine.stop_session("App closed");
    CoUninitialize();
    return 0;
}
