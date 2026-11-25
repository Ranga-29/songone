#pragma once
#include <cstdint>
#include <string>
#include <vector>

namespace songsync {

enum class RecognitionPhase {
    Listening,
    Identifying,
    CandidateFound,
    Verifying,
    Confirmed,
    Unsure,
    Rechecking,
    NoMatch,
    Error
};

std::string recognition_phase_label(RecognitionPhase phase);

class RecognitionEvidence {
public:
    static constexpr double MAX_OFFSET_DRIFT_SEC = 1.5;

    static bool agrees(const std::string& key1, double offset1_sec, int64_t clip_start1_ns,
                       const std::string& key2, double offset2_sec, int64_t clip_start2_ns);
};

std::vector<int16_t> prepare_lookup_clip(const std::vector<int16_t>& raw, double noise_floor_rms);
std::vector<int16_t> prepare_concert_lookup_clip(const std::vector<int16_t>& raw, double noise_floor_rms);
std::vector<int16_t> prepare_smart_fast_lookup_clip(const std::vector<int16_t>& raw, double noise_floor_rms);

} // namespace songsync
