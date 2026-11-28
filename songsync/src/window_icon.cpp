#include "window_icon.hpp"
#include "resource.h"

#include <propsys.h>
#include <propkey.h>
#include <shellapi.h>

#include <string>

namespace songsync {
namespace {

HICON load_icon(int width_metric, int height_metric) {
    return static_cast<HICON>(LoadImageW(GetModuleHandleW(nullptr), MAKEINTRESOURCEW(IDI_SONG_SYNC),
        IMAGE_ICON, GetSystemMetrics(width_metric), GetSystemMetrics(height_metric), 0));
}

struct WindowIcons {
    HICON small = load_icon(SM_CXSMICON, SM_CYSMICON);
    HICON large = load_icon(SM_CXICON, SM_CYICON);

    ~WindowIcons() {
        if (small) DestroyIcon(small);
        if (large) DestroyIcon(large);
    }
};

void set_icon(HWND window, WPARAM size, HICON icon) {
    if (!icon) return;
    constexpr UINT flags = SMTO_ABORTIFHUNG | SMTO_ERRORONEXIT;
    DWORD_PTR current = 0;
    if (SendMessageTimeoutW(window, WM_GETICON, size, 0, flags, 250, &current) &&
        current != reinterpret_cast<DWORD_PTR>(icon)) {
        SendMessageTimeoutW(window, WM_SETICON, size, reinterpret_cast<LPARAM>(icon), flags, 250, nullptr);
    }
}

void set_string(IPropertyStore& properties, REFPROPERTYKEY key, std::wstring value) {
    PROPVARIANT property{};
    property.vt = VT_LPWSTR;
    property.pwszVal = value.data();
    properties.SetValue(key, property);
}

} // namespace

void set_window_icons(HWND window) {
    static const WindowIcons icons;
    set_icon(window, ICON_BIG, icons.large);
    set_icon(window, ICON_SMALL, icons.small);
}

void set_taskbar_identity(HWND window) {
    std::wstring executable(32768, L'\0');
    const DWORD size = GetModuleFileNameW(nullptr, executable.data(), static_cast<DWORD>(executable.size()));
    if (!size || size >= executable.size()) return;
    executable.resize(size);

    IPropertyStore* properties = nullptr;
    if (FAILED(SHGetPropertyStoreForWindow(window, IID_PPV_ARGS(&properties)))) return;
    set_string(*properties, PKEY_AppUserModel_RelaunchCommand, L"\"" + executable + L"\"");
    set_string(*properties, PKEY_AppUserModel_RelaunchIconResource,
               executable + L",-" + std::to_wstring(IDI_SONG_SYNC));
    set_string(*properties, PKEY_AppUserModel_RelaunchDisplayNameResource,
               L"@" + executable + L",-" + std::to_wstring(IDS_SONG_SYNC));
    // Setting the ID refreshes the taskbar's cached relaunch properties.
    set_string(*properties, PKEY_AppUserModel_ID, L"SongSync.Desktop");
    properties->Release();
}

} // namespace songsync
