#include "playback_timing.hpp"
#include <algorithm>
#include <cmath>

namespace songsync::PlaybackTiming {

const char* to_string(SyncState s) {
    switch (s) {
        case SyncState::Idle: return "IDLE";
        case SyncState::Listening: return "LISTENING";
        case SyncState::Identifying: return "IDENTIFYING";
        case SyncState::MatchCandidate: return "MATCH_CANDIDATE";
        case SyncState::Verifying: return "VERIFYING";
        case SyncState::Holding: return "HOLDING";
        case SyncState::Synced: return "SYNCED";
        case SyncState::DriftDetected: return "DRIFT_DETECTED";
        case SyncState::Resyncing: return "RESYNCING";
        case SyncState::NoMatch: return "NO_MATCH";
        case SyncState::Error: return "ERROR";
    }
    return "IDLE";
}

const char* to_string(VerificationStatus v) {
    switch (v) {
        case VerificationStatus::VerifiedSynced: return "VERIFIED_SYNCED";
        case VerificationStatus::UnverifiedSync: return "UNVERIFIED_SYNC";
        case VerificationStatus::InsufficientEvidence: return "INSUFFICIENT_EVIDENCE";
        case VerificationStatus::SyncLost: return "SYNC_LOST";
        case VerificationStatus::VerificationUnavailable: return "VERIFICATION_UNAVAILABLE";
    }
    return "INSUFFICIENT_EVIDENCE";
}

const char* to_string(RecognitionOutcome o) {
    switch (o) {
        case RecognitionOutcome::None: return "NONE";
        case RecognitionOutcome::Matched: return "MATCHED";
        case RecognitionOutcome::NoMatch: return "NO_MATCH";
        case RecognitionOutcome::Ambiguous: return "AMBIGUOUS";
        case RecognitionOutcome::Timeout: return "TIMEOUT";
        case RecognitionOutcome::ServiceError: return "SERVICE_ERROR";
        case RecognitionOutcome::PoorAudio: return "POOR_AUDIO";
        case RecognitionOutcome::Cancelled: return "CANCELLED";
    }
    return "NONE";
}

const char* to_string(VersionStatus v) {
    switch (v) {
        case VersionStatus::Unverified: return "UNVERIFIED";
        case VersionStatus::Verified: return "VERIFIED";
        case VersionStatus::Ambiguous: return "AMBIGUOUS";
        case VersionStatus::MismatchAudio: return "MISMATCH_AUDIO";
        case VersionStatus::MismatchTempo: return "MISMATCH_TEMPO";
        case VersionStatus::MismatchSection: return "MISMATCH_SECTION";
    }
    return "UNVERIFIED";
}

bool should_auto_scan_next_song(int64_t ms_since_real_match, int64_t ms_unmatched_music,
                                int64_t ms_quiet_since_real, bool fast_mode, bool short_track) {
    int64_t music_thresh = short_track ? 3500LL : (fast_mode ? 5000LL : 11000LL);
    if (ms_unmatched_music >= music_thresh && ms_since_real_match >= music_thresh) return true;
    int64_t quiet_thresh = fast_mode ? 15000LL : 22000LL;
    return ms_quiet_since_real >= quiet_thresh;
}

void SyncTracker::transition(SyncState next, int64_t now_ns, const std::string&, const std::string& next_track_id, bool live_link) {
    if (!next_track_id.empty()) track_id = next_track_id;
    state = next;
    if (next == SyncState::Idle || next == SyncState::Listening || next == SyncState::Identifying) {
        verification = VerificationStatus::InsufficientEvidence;
        stability_count = 0;
        recent_error_count = 0;
        last_verified_at_ns = 0;
    } else if (next == SyncState::NoMatch || next == SyncState::Error) {
        verification = live_link ? VerificationStatus::VerificationUnavailable : VerificationStatus::SyncLost;
        stability_count = 0;
        recent_error_count = 0;
    } else if (next == SyncState::Holding) {
        verification = VerificationStatus::InsufficientEvidence;
        stability_count = 0;
    } else if (next == SyncState::Verifying || next == SyncState::DriftDetected || next == SyncState::Resyncing) {
        verification = live_link ? VerificationStatus::VerificationUnavailable : VerificationStatus::UnverifiedSync;
        if (now_ns > 0) last_external_match_ns = now_ns;
    }
}

void SyncTracker::reset_for_listening() {
    state = SyncState::Listening;
    verification = VerificationStatus::InsufficientEvidence;
    track_id.clear();
    last_verified_at_ns = 0;
    last_external_match_ns = 0;
    stability_count = 0;
    consecutive_misses = 0;
    quiet_streak = 0;
    recent_error_count = 0;
    requires_post_jump_verification = false;
    version_status = VersionStatus::Unverified;
    version_kind = "unknown";
    last_rejection_reason.clear();
}

void SyncTracker::on_playback_started(const std::string& tid, int64_t now_ns, bool live_link) {
    track_id = tid;
    state = SyncState::Verifying;
    verification = live_link ? VerificationStatus::VerificationUnavailable : VerificationStatus::UnverifiedSync;
    stability_count = 0;
    recent_error_count = 0;
    requires_post_jump_verification = true;
    last_external_match_ns = now_ns;
}

bool SyncTracker::can_apply_correction(int64_t now_ns, double err_ms, bool fast_mode) const {
    int dir = err_ms > 0.0 ? 1 : (err_ms < 0.0 ? -1 : 0);
    if (dir == 0) return false;
    int64_t cooldown = fast_mode ? FAST_CORRECTION_COOLDOWN_NS : CORRECTION_COOLDOWN_NS;
    if (last_correction_dir != 0 && dir != last_correction_dir && last_correction_at_ns > 0 &&
        (now_ns - last_correction_at_ns) < cooldown && std::abs(err_ms) < (fast_mode ? 120.0 : 250.0)) {
        return false;
    }
    return true;
}

void SyncTracker::record_correction(int64_t now_ns, double err_ms) {
    last_correction_at_ns = now_ns;
    last_correction_dir = err_ms > 0.0 ? 1 : (err_ms < 0.0 ? -1 : 0);
}

void SyncTracker::record_verified_observation(int64_t now_ns, double err_ms, double confidence, bool live_link) {
    last_external_match_ns = now_ns;
    last_alignment_error_ms = err_ms;
    last_alignment_confidence = confidence;
    consecutive_misses = 0;
    quiet_streak = 0;
    if (recent_error_count < 4) {
        recent_errors_ms[recent_error_count++] = err_ms;
    } else {
        recent_errors_ms[0] = recent_errors_ms[1];
        recent_errors_ms[1] = recent_errors_ms[2];
        recent_errors_ms[2] = recent_errors_ms[3];
        recent_errors_ms[3] = err_ms;
    }
    if (std::abs(err_ms) <= SYNC_TOLERANCE_MS && confidence >= 0.25) {
        stability_count++;
    } else if (std::abs(err_ms) > DRIFT_TRIGGER_MS) {
        stability_count = 0;
    }
    double spread = 0.0;
    if (recent_error_count >= 2) {
        double lo = recent_errors_ms[0], hi = recent_errors_ms[0];
        for (int i = 1; i < recent_error_count; ++i) {
            lo = std::min(lo, recent_errors_ms[i]);
            hi = std::max(hi, recent_errors_ms[i]);
        }
        spread = hi - lo;
    }
    if (live_link) {
        verification = VerificationStatus::VerificationUnavailable;
        state = SyncState::Holding;
    } else if (stability_count >= VERIFICATION_OBSERVATIONS && spread <= MAX_STABLE_SPREAD_MS &&
               std::abs(err_ms) <= SYNC_TOLERANCE_MS) {
        verification = VerificationStatus::VerifiedSynced;
        state = SyncState::Synced;
        last_verified_at_ns = now_ns;
        requires_post_jump_verification = false;
    } else if (std::abs(err_ms) > DRIFT_TRIGGER_MS) {
        verification = VerificationStatus::UnverifiedSync;
        state = SyncState::DriftDetected;
    } else {
        verification = VerificationStatus::UnverifiedSync;
        state = SyncState::Verifying;
    }
}

int64_t SyncTracker::next_check_interval_ns(bool started, bool fast_mode) const {
    if (!started) return fast_mode ? 200'000'000LL : 450'000'000LL;
    if (quiet_streak >= 3) return SILENCE_CHECK_INTERVAL_NS;
    if (state == SyncState::Synced && consecutive_misses == 0) {
        return fast_mode ? FAST_MODE_CHECK_INTERVAL_NS : CHECK_INTERVAL_NS;
    }
    return fast_mode ? FAST_MODE_RECOVERY_INTERVAL_NS : RETRY_INTERVAL_NS;
}

void SampleCursor::seek_frames(int frame) {
    int clamped = std::max(0, std::min(total_frames, frame));
    cursor_fp = static_cast<int64_t>(clamped) << FRAC_BITS;
}

double SampleCursor::position_ms() const {
    return (static_cast<double>(cursor_fp) / static_cast<double>(FRAC_ONE)) * 1000.0 / static_cast<double>(rate);
}

int SampleCursor::step(int out_frames) {
    if (out_frames <= 0) return 0;
    int64_t inc = static_cast<int64_t>(std::llround(rate_scale * static_cast<double>(FRAC_ONE)));
    cursor_fp = std::min(static_cast<int64_t>(total_frames) << FRAC_BITS, cursor_fp + inc * out_frames);
    return static_cast<int>(cursor_fp >> FRAC_BITS);
}

} // namespace songsync::PlaybackTiming
