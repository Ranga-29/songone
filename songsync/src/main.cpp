#include "engine.hpp"
#include "server.hpp"
#include "storage.hpp"
#include "utf8_path.hpp"
#include "window_icon.hpp"

#ifndef NOMINMAX
#define NOMINMAX
#endif
#include <windows.h>
#include <objbase.h>
#include <shellapi.h>

#include <chrono>
#include <filesystem>
#include <string>
#include <string_view>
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

HANDLE launch_edge(const std::wstring& edge, const std::wstring& url) {
    const auto profile = (songsync::path_from_utf8(songsync::app_cache_dir()) / "ui-profile").wstring();
    std::wstring cmd = L"\"" + edge + L"\" --app=" + url +
                       L" --user-data-dir=\"" + profile + L"\" --window-size=1180,780 --force-dark-mode";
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

struct EdgeWindowSearch {
    const std::wstring& executable;
    const std::wstring& title;
    DWORD launched_process_id;
    HWND window = nullptr;
    DWORD process_id = 0;
};

BOOL CALLBACK find_edge_window(HWND window, LPARAM context) {
    auto& search = *reinterpret_cast<EdgeWindowSearch*>(context);
    if (!IsWindowVisible(window) || GetWindow(window, GW_OWNER)) return TRUE;

    wchar_t caption[256]{};
    GetWindowTextW(window, caption, static_cast<int>(std::size(caption)));
    const std::wstring_view title(caption);
    const bool matches_launch_title = title.starts_with(search.title);
    if (!matches_launch_title && title != L"Song Sync" && title != L"Song Sync - Microsoft Edge") return TRUE;

    DWORD process_id = 0;
    GetWindowThreadProcessId(window, &process_id);
    if (!process_id) return TRUE;
    if (process_id != search.launched_process_id) {
        if (!matches_launch_title) return TRUE;
        HANDLE process = OpenProcess(PROCESS_QUERY_LIMITED_INFORMATION, FALSE, process_id);
        if (!process) return TRUE;
        wchar_t path[MAX_PATH]{};
        DWORD size = static_cast<DWORD>(std::size(path));
        const BOOL queried = QueryFullProcessImageNameW(process, 0, path, &size);
        CloseHandle(process);
        if (!queried || _wcsicmp(path, search.executable.c_str()) != 0) return TRUE;
    }

    search.window = window;
    search.process_id = process_id;
    return FALSE;
}

void run_edge_window(const EdgeWindowSearch& app_window, songsync::LocalServer& server) {
    songsync::set_window_icons(app_window.window);
    songsync::set_taskbar_identity(app_window.window);
    server.set_desktop_window_ready();
    // Edge can replace the icon when the page reloads or its favicon changes.
    while (true) {
        std::this_thread::sleep_for(500ms);
        DWORD process_id = 0;
        GetWindowThreadProcessId(app_window.window, &process_id);
        if (process_id != app_window.process_id) break;
        songsync::set_window_icons(app_window.window);
    }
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
    const auto edge = find_edge_exe();
    HANDLE app_process = edge.empty() ? nullptr : launch_edge(edge, url + L"/?desktop_window=" + std::to_wstring(port));
    bool connected = false;
    if (app_process) {
        const DWORD launched_process_id = GetProcessId(app_process);
        connected = wait_for_ui(server);
        CloseHandle(app_process);
        if (connected) {
            // Each server has its own port. The temporary caption identifies its window
            // even if Edge hands the launch to a browser process that was already open.
            const auto title = L"Song Sync (" + std::to_wstring(port) + L")";
            EdgeWindowSearch window{edge, title, launched_process_id};
            const auto deadline = std::chrono::steady_clock::now() + 5s;
            do {
                EnumWindows(find_edge_window, reinterpret_cast<LPARAM>(&window));
                if (window.window) {
                    run_edge_window(window, server);
                    return 0;
                }
                std::this_thread::sleep_for(100ms);
            } while (std::chrono::steady_clock::now() < deadline);
            server.set_desktop_window_ready();
        }
    }

    if (!connected) {
        const auto result = reinterpret_cast<INT_PTR>(
            ShellExecuteW(nullptr, L"open", url.c_str(), nullptr, nullptr, SW_SHOWNORMAL));
        if (result <= 32) {
            server.stop();
            return launch_error(L"Song Sync could not open a browser. Set a default browser in Windows and try again.");
        }
        if (!wait_for_ui(server)) {
            server.stop();
            return launch_error(L"The browser did not connect to Song Sync. Close its window and try again.");
        }
    }

    while (server.has_recent_heartbeat()) {
        std::this_thread::sleep_for(500ms);
    }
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
