#pragma once
#include <cstdint>
#include <string>

namespace songsync {

namespace PlaybackTiming {
constexpr int64_t FAST_CHECK_INTERVAL_NS = 450'000'000LL;
constexpr int64_t RECOVERY_CHECK_INTERVAL_NS = 280'000'000LL;
constexpr int64_t FAST_MODE_CHECK_INTERVAL_NS = 220'000'000LL;
constexpr int64_t FAST_MODE_RECOVERY_INTERVAL_NS = 150'000'000LL;
constexpr int64_t SHORT_MODE_CHECK_INTERVAL_NS = 180'000'000LL;
constexpr int64_t SHORT_MODE_RECOVERY_INTERVAL_NS = 125'000'000LL;
constexpr int SHORT_TRACK_MS = 140'000;
constexpr int64_t CHECK_INTERVAL_NS = 1'250'000'000LL;
constexpr int64_t RETRY_INTERVAL_NS = 650'000'000LL;
constexpr int64_t SILENCE_CHECK_INTERVAL_NS = 2'500'000'000LL;
constexpr int64_t MAX_CAPTURE_AGE_NS = 350'000'000LL;
constexpr int64_t MAX_MATCH_AGE_NS = 3'500'000'000LL;
constexpr int64_t SPEAKER_HOLD_GRACE_NS = 6'000'000'000LL;
constexpr int64_t CORRECTION_COOLDOWN_NS = 1'500'000'000LL;
constexpr int64_t FAST_CORRECTION_COOLDOWN_NS = 260'000'000LL;
constexpr int64_t LOOKUP_MAX_BUDGET_NS = 40'000'000'000LL;
constexpr int64_t FAST_LOOKUP_MAX_BUDGET_NS = 22'000'000'000LL;
constexpr int64_t AUTO_SCAN_IDLE_BUDGET_NS = 15'000'000'000LL;
constexpr int LOOKUP_MAX_RETRIES = 9;
constexpr double SYNC_TOLERANCE_MS = 80.0;
constexpr double DRIFT_TRIGGER_MS = 120.0;
constexpr double MAX_STABLE_SPREAD_MS = 65.0;
constexpr int VERIFICATION_OBSERVATIONS = 2;
constexpr int LARGE_ERROR_MS = 120;
constexpr int FAST_LARGE_ERROR_MS = 75;
constexpr int DEAD_BAND_MS = 15;

enum class RecognitionOutcome {
    None, Matched, NoMatch, Ambiguous, Timeout, ServiceError, PoorAudio, Cancelled
};

enum class VersionStatus {
    Unverified, Verified, Ambiguous, MismatchAudio, MismatchTempo, MismatchSection
};

enum class SyncState {
    Idle, Listening, Identifying, MatchCandidate, Verifying, Holding, Synced, DriftDetected, Resyncing, NoMatch, Error
};

enum class VerificationStatus {
    VerifiedSynced, UnverifiedSync, InsufficientEvidence, SyncLost, VerificationUnavailable
};

const char* to_string(SyncState s);
const char* to_string(VerificationStatus v);
const char* to_string(RecognitionOutcome o);
const char* to_string(VersionStatus v);

inline bool is_short_track(int duration_ms) {
    return duration_ms > 0 && duration_ms <= SHORT_TRACK_MS;
}

inline bool is_plausible_seek_jump(double shift_ms, double score, bool source_paused, double, double) {
    if (source_paused) return true;
    if (shift_ms < -5000.0) return score >= 0.50;
    return true;
}

inline double alignment_error_ms(double observed_source_ms, double expected_source_ms) {
    return observed_source_ms - expected_source_ms;
}

bool should_auto_scan_next_song(int64_t ms_since_real_match, int64_t ms_unmatched_music,
                                int64_t ms_quiet_since_real, bool fast_mode, bool short_track);

struct SyncTracker {
    SyncState state = SyncState::Idle;
    VerificationStatus verification = VerificationStatus::InsufficientEvidence;
    std::string track_id;
    int attempt_id = 0;
    int64_t last_verified_at_ns = 0;
    int64_t last_external_match_ns = 0;
    int stability_count = 0;
    int consecutive_misses = 0;
    int quiet_streak = 0;
    int64_t last_correction_at_ns = 0;
    int last_correction_dir = 0;
    double last_alignment_error_ms = 0.0;
    double last_alignment_confidence = 0.0;
    double last_id_confidence = 0.0;
    double last_signal_quality = 0.0;
    VersionStatus version_status = VersionStatus::Unverified;
    std::string version_kind = "unknown";
    RecognitionOutcome last_recognition_outcome = RecognitionOutcome::None;
    int retry_count = 0;
    int64_t last_lookup_duration_ms = 0;
    std::string last_rejection_reason;
    double recent_errors_ms[4]{};
    int recent_error_count = 0;
    bool requires_post_jump_verification = false;

    int next_attempt() { return ++attempt_id; }
    void transition(SyncState next, int64_t now_ns, const std::string& reason, const std::string& next_track_id, bool live_link);
    void reset_for_listening();
    void on_playback_started(const std::string& track_id, int64_t now_ns, bool live_link);
    bool can_apply_correction(int64_t now_ns, double alignment_error_ms, bool fast_mode = false) const;
    void record_correction(int64_t now_ns, double alignment_error_ms);
    void record_verified_observation(int64_t now_ns, double err_ms, double confidence, bool live_link);
    int64_t next_check_interval_ns(bool started, bool fast_mode) const;
};

struct SampleCursor {
    int rate = 48000;
    int total_frames = 0;
    int64_t cursor_fp = 0;
    double rate_scale = 1.0;

    static constexpr int64_t FRAC_BITS = 16;
    static constexpr int64_t FRAC_ONE = 1LL << FRAC_BITS;

    SampleCursor(int sample_rate, int total_frames)
        : rate(sample_rate > 0 ? sample_rate : 48000), total_frames(total_frames > 0 ? total_frames : 0) {}

    void seek_frames(int frame);
    double position_ms() const;
    int step(int out_frames);
};

} // namespace PlaybackTiming

} // namespace songsync
