#include "http_client.hpp"
#include "utf8_path.hpp"

#ifndef NOMINMAX
#define NOMINMAX
#endif
#include <windows.h>
#include <winhttp.h>

#include <cstdio>
#include <filesystem>
#include <fstream>
#include <sstream>

namespace fs = std::filesystem;

namespace songsync::http {
namespace {

std::wstring to_wide(const std::string& s) {
    if (s.empty()) return {};
    int len = MultiByteToWideChar(CP_UTF8, 0, s.c_str(), static_cast<int>(s.size()), nullptr, 0);
    std::wstring w(len, L'\0');
    MultiByteToWideChar(CP_UTF8, 0, s.c_str(), static_cast<int>(s.size()), w.data(), len);
    return w;
}

Response request_impl(const std::wstring& method, const std::string& url, const std::string* body,
                      int timeout_ms, const std::vector<std::pair<std::string, std::string>>& headers,
                      size_t max_bytes = 24 * 1024 * 1024) {
    Response res;
    std::wstring wurl = to_wide(url);
    URL_COMPONENTS uc{};
    uc.dwStructSize = sizeof(uc);
    wchar_t host[256]{};
    wchar_t path[2048]{};
    uc.lpszHostName = host;
    uc.dwHostNameLength = 256;
    uc.lpszUrlPath = path;
    uc.dwUrlPathLength = 2048;
    if (!WinHttpCrackUrl(wurl.c_str(), 0, 0, &uc)) {
        res.error = "Invalid URL";
        return res;
    }

    HINTERNET hSession = WinHttpOpen(L"song-sync/0.23", WINHTTP_ACCESS_TYPE_AUTOMATIC_PROXY,
                                     WINHTTP_NO_PROXY_NAME, WINHTTP_NO_PROXY_BYPASS, 0);
    if (!hSession) {
        res.error = "WinHttpOpen failed";
        return res;
    }
    WinHttpSetTimeouts(hSession, timeout_ms, timeout_ms, timeout_ms, timeout_ms);

    HINTERNET hConnect = WinHttpConnect(hSession, host, uc.nPort, 0);
    if (!hConnect) {
        WinHttpCloseHandle(hSession);
        res.error = "WinHttpConnect failed";
        return res;
    }

    DWORD flags = (uc.nScheme == INTERNET_SCHEME_HTTPS) ? WINHTTP_FLAG_SECURE : 0;
    HINTERNET hRequest = WinHttpOpenRequest(hConnect, method.c_str(), path, nullptr,
                                            WINHTTP_NO_REFERER, WINHTTP_DEFAULT_ACCEPT_TYPES, flags);
    if (!hRequest) {
        WinHttpCloseHandle(hConnect);
        WinHttpCloseHandle(hSession);
        res.error = "WinHttpOpenRequest failed";
        return res;
    }

    std::wstring hdrs;
    for (const auto& [k, v] : headers) {
        hdrs += to_wide(k + ": " + v + "\r\n");
    }
    if (!hdrs.empty()) {
        WinHttpAddRequestHeaders(hRequest, hdrs.c_str(), static_cast<DWORD>(hdrs.size()), WINHTTP_ADDREQ_FLAG_ADD);
    }

    const void* payload = body ? body->data() : WINHTTP_NO_REQUEST_DATA;
    DWORD payload_len = body ? static_cast<DWORD>(body->size()) : 0;
    if (!WinHttpSendRequest(hRequest, WINHTTP_NO_ADDITIONAL_HEADERS, 0,
                            const_cast<void*>(payload), payload_len, payload_len, 0) ||
        !WinHttpReceiveResponse(hRequest, nullptr)) {
        res.error = "HTTP request failed (" + std::to_string(GetLastError()) + ")";
        WinHttpCloseHandle(hRequest);
        WinHttpCloseHandle(hConnect);
        WinHttpCloseHandle(hSession);
        return res;
    }

    DWORD status = 0;
    DWORD status_sz = sizeof(status);
    WinHttpQueryHeaders(hRequest, WINHTTP_QUERY_STATUS_CODE | WINHTTP_QUERY_FLAG_NUMBER,
                        WINHTTP_HEADER_NAME_BY_INDEX, &status, &status_sz, WINHTTP_NO_HEADER_INDEX);
    res.status = static_cast<int>(status);

    DWORD avail = 0;
    while (WinHttpQueryDataAvailable(hRequest, &avail) && avail > 0) {
        std::string chunk(avail, '\0');
        DWORD read_bytes = 0;
        if (WinHttpReadData(hRequest, chunk.data(), avail, &read_bytes) && read_bytes > 0) {
            if (res.body.size() + read_bytes > max_bytes) {
                res.error = "Response exceeded maximum allowed size";
                res.status = 0;
                res.body.clear();
                WinHttpCloseHandle(hRequest);
                WinHttpCloseHandle(hConnect);
                WinHttpCloseHandle(hSession);
                return res;
            }
            res.body.append(chunk.data(), read_bytes);
        } else {
            break;
        }
    }

    WinHttpCloseHandle(hRequest);
    WinHttpCloseHandle(hConnect);
    WinHttpCloseHandle(hSession);
    return res;
}
} // namespace

Response get(const std::string& url, int timeout_ms, const std::vector<std::pair<std::string, std::string>>& headers) {
    return request_impl(L"GET", url, nullptr, timeout_ms, headers);
}

Response post_json(const std::string& url, const std::string& json_body, int timeout_ms,
                   const std::vector<std::pair<std::string, std::string>>& headers) {
    auto all_headers = headers;
    all_headers.emplace_back("Content-Type", "application/json");
    return request_impl(L"POST", url, &json_body, timeout_ms, all_headers);
}

bool download_file(const std::string& url, const std::string& dest_path, int timeout_ms, std::string* err) {
    auto res = request_impl(L"GET", url, nullptr, timeout_ms, {}, 80 * 1024 * 1024);
    if (!res.ok()) {
        if (err) *err = res.error.empty() ? ("HTTP " + std::to_string(res.status)) : res.error;
        return false;
    }
    const fs::path dest = path_from_utf8(dest_path);
    const fs::path part = path_from_utf8(dest_path + ".part");
    std::error_code ec;
    fs::remove(part, ec);
    {
        std::ofstream out(part, std::ios::binary | std::ios::trunc);
        if (!out) {
            if (err) *err = "Failed to open destination file";
            return false;
        }
        out.write(res.body.data(), static_cast<std::streamsize>(res.body.size()));
        out.flush();
        if (!out.good()) {
            out.close();
            fs::remove(part, ec);
            if (err) *err = "Failed to write destination file";
            return false;
        }
    }
    fs::remove(dest, ec);
    fs::rename(part, dest, ec);
    if (ec) {
        fs::remove(part, ec);
        if (err) *err = "Failed to finalize downloaded file";
        return false;
    }
    return true;
}

std::string url_encode(const std::string& s) {
    std::ostringstream oss;
    for (unsigned char c : s) {
        if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') ||
            c == '-' || c == '_' || c == '.' || c == '~') {
            oss << c;
        } else {
            char buf[4];
            std::snprintf(buf, sizeof(buf), "%%%02X", c);
            oss << buf;
        }
    }
    return oss.str();
}

} // namespace songsync::http
