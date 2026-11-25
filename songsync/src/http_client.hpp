#pragma once
#include <cstdint>
#include <string>
#include <vector>

namespace songsync::http {

struct Response {
    int status = 0;
    std::string body;
    std::string error;
    bool ok() const { return error.empty() && status >= 200 && status < 300; }
};

Response get(const std::string& url, int timeout_ms = 8000,
             const std::vector<std::pair<std::string, std::string>>& headers = {});

Response post_json(const std::string& url, const std::string& json_body, int timeout_ms = 8000,
                   const std::vector<std::pair<std::string, std::string>>& headers = {});

bool download_file(const std::string& url, const std::string& dest_path, int timeout_ms = 30000, std::string* err = nullptr);

std::string url_encode(const std::string& s);

} // namespace songsync::http
