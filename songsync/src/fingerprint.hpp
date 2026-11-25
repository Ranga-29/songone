#pragma once
#include <cstdint>
#include <string>
#include <vector>

namespace songsync {

class OnlineFingerprint {
public:
    static constexpr int RATE = 16000;
    static std::string encode(const std::vector<int16_t>& samples);
};

} // namespace songsync
