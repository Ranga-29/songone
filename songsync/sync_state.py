"""Synchronization state machine, signal quality evaluation, and verification logic."""

import math
from dataclasses import dataclass, field
from enum import StrEnum

import numpy as np


class SyncState(StrEnum):
    IDLE = "IDLE"
    LISTENING = "LISTENING"
    IDENTIFYING = "IDENTIFYING"
    MATCH_CANDIDATE = "MATCH_CANDIDATE"
    VERIFYING = "VERIFYING"
    SYNCED = "SYNCED"
    DRIFT_DETECTED = "DRIFT_DETECTED"
    RESYNCING = "RESYNCING"
    NO_MATCH = "NO_MATCH"
    ERROR = "ERROR"


class VerificationStatus(StrEnum):
    VERIFIED_SYNCED = "VERIFIED_SYNCED"
    UNVERIFIED_SYNC = "UNVERIFIED_SYNC"
    INSUFFICIENT_EVIDENCE = "INSUFFICIENT_EVIDENCE"
    SYNC_LOST = "SYNC_LOST"
    VERIFICATION_UNAVAILABLE = "VERIFICATION_UNAVAILABLE"


@dataclass(frozen=True)
class SignalQuality:
    rms: float
    dbfs: float
    noise_floor_rms: float
    snr_db: float
    spectral_flatness: float
    usable: bool
    is_silence: bool

    @property
    def normalized_score(self) -> float:
        if not self.usable:
            return 0.0
        snr_part = min(1.0, max(0.0, self.snr_db / 18.0))
        tonal_part = min(1.0, max(0.0, (0.85 - self.spectral_flatness) / 0.65))
        return round(0.65 * snr_part + 0.35 * tonal_part, 4)


def evaluate_signal_quality(
    samples: np.ndarray,
    sample_rate: int,
    *,
    silence_rms: float = 4e-5,
) -> SignalQuality:
    """Measure level, noise floor, SNR, and flatness to separate quiet music from noise."""
    if len(samples) == 0:
        return SignalQuality(0.0, -180.0, 0.0, 0.0, 1.0, False, True)
    x = np.asarray(samples, dtype=np.float64)
    x = x - np.mean(x)
    rms = float(np.sqrt(np.mean(x * x)))
    dbfs = float(20.0 * np.log10(max(rms, 1e-9)))
    if rms < silence_rms:
        return SignalQuality(rms, dbfs, rms, 0.0, 1.0, False, True)

    block_size = max(128, min(len(x), round(0.05 * max(sample_rate, 1000))))
    num_blocks = len(x) // block_size
    if num_blocks >= 4:
        blocks = x[: num_blocks * block_size].reshape(num_blocks, block_size)
        block_rms = np.sqrt(np.mean(blocks * blocks, axis=1))
        noise_floor = float(np.percentile(block_rms, 15))
        signal_peak_rms = float(np.percentile(block_rms, 90))
        snr_db = float(20.0 * np.log10(max(signal_peak_rms, 1e-9) / max(noise_floor, 1e-9)))
    else:
        noise_floor = rms * 0.5
        snr_db = 6.0

    # Measure FFT magnitude spectral flatness on a slice to spot broadband random noise.
    spec_len = min(len(x), 4096)
    mag = np.abs(np.fft.rfft(x[:spec_len]))
    mag = mag[1:] + 1e-12
    geo = float(np.exp(np.mean(np.log(mag))))
    arith = float(np.mean(mag))
    flatness = min(1.0, geo / arith) if arith > 0 else 1.0

    # Broadband noise has high flatness (> 0.78) and narrow dynamic variation (snr_db < 3 dB).
    is_tonal_music = flatness <= 0.78 or snr_db >= 3.0
    usable = rms >= silence_rms and is_tonal_music
    return SignalQuality(rms, dbfs, noise_floor, snr_db, flatness, usable, False)


@dataclass(frozen=True)
class VerificationMetrics:
    id_confidence: float
    alignment_confidence: float
    signal_quality: float
    stability_count: int
    offset_spread_ms: float
    verified_at: float | None = None


def compute_alignment_error_ms(observed_source_s: float, expected_source_s: float) -> float:
    """
    Signed alignment error convention:
        alignment_error = observed_source_position - expected_source_position

    Positive: observed external source is ahead of expected playback (playback is behind).
    Negative: observed external source is behind expected playback (playback is ahead).
    """
    return (observed_source_s - expected_source_s) * 1000.0


@dataclass
class SyncStateMachine:
    """Explicit v14 state machine enforcing mandatory acoustic verification before SYNCED."""

    sync_tolerance_ms: float = 80.0
    drift_trigger_ms: float = 120.0
    verification_observations: int = 2
    max_verified_age_s: float = 4.0
    correction_cooldown_s: float = 1.5
    fast_check_interval_s: float = 0.45
    stable_check_interval_s: float = 1.25
    silence_check_interval_s: float = 2.5
    min_correlation: float = 0.18
    min_id_confidence: float = 0.55
    max_spread_ms: float = 65.0

    state: SyncState = SyncState.IDLE
    verification_status: VerificationStatus = VerificationStatus.INSUFFICIENT_EVIDENCE
    track_id: str | None = None
    attempt_id: int = 0
    last_verified_at: float | None = None
    last_observation_at: float | None = None
    consecutive_misses: int = 0
    quiet_streak: int = 0
    stability_count: int = 0
    recent_offsets_ms: list[float] = field(default_factory=list)
    last_alignment_error_ms: float | None = None
    last_id_confidence: float = 0.0
    last_alignment_confidence: float = 0.0
    last_signal_quality: float = 0.0
    last_correction_at: float = -1e9
    last_correction_dir: int = 0
    requires_post_seek_verification: bool = False

    def next_attempt(self) -> int:
        self.attempt_id += 1
        return self.attempt_id

    def transition(self, new_state: SyncState) -> tuple[SyncState, SyncState]:
        prev = self.state
        self.state = new_state
        return prev, new_state

    def start_listening(self) -> None:
        self.state = SyncState.LISTENING
        self.verification_status = VerificationStatus.INSUFFICIENT_EVIDENCE
        self.track_id = None
        self.last_verified_at = None
        self.consecutive_misses = 0
        self.quiet_streak = 0
        self.stability_count = 0
        self.recent_offsets_ms.clear()
        self.requires_post_seek_verification = False

    def on_playback_started(self, track_id: str, now: float, *, live_link: bool = False) -> None:
        self.track_id = track_id
        self.state = SyncState.VERIFYING
        self.verification_status = VerificationStatus.UNVERIFIED_SYNC
        self.stability_count = 0 if live_link else max(1, self.stability_count)
        self.requires_post_seek_verification = True
        self.last_observation_at = now

    def can_correct(self, now: float, alignment_error_ms: float) -> bool:
        direction = 1 if alignment_error_ms > 0 else (-1 if alignment_error_ms < 0 else 0)
        if direction == 0:
            return False
        if (
            self.last_correction_dir != 0
            and direction != self.last_correction_dir
            and (now - self.last_correction_at) < self.correction_cooldown_s
            and abs(alignment_error_ms) < 250.0
        ):
            return False
        return True

    def record_correction(self, now: float, alignment_error_ms: float, *, large_seek: bool) -> None:
        self.last_correction_at = now
        self.last_correction_dir = 1 if alignment_error_ms > 0 else -1
        if large_seek:
            self.state = SyncState.RESYNCING
            self.verification_status = VerificationStatus.UNVERIFIED_SYNC
            self.stability_count = 0
            self.recent_offsets_ms.clear()
            self.requires_post_seek_verification = True
        elif abs(alignment_error_ms) > self.sync_tolerance_ms or self.state != SyncState.SYNCED:
            self.state = SyncState.VERIFYING
            self.verification_status = VerificationStatus.UNVERIFIED_SYNC
            self.stability_count = 0
            self.recent_offsets_ms.clear()
            self.requires_post_seek_verification = True

    def observe_match(
        self,
        *,
        now: float,
        track_id: str,
        alignment_error_ms: float,
        id_confidence: float,
        alignment_confidence: float,
        signal_quality: SignalQuality,
        seek_applied: bool = False,
    ) -> VerificationMetrics:
        """Update verification metrics on a match and promote to SYNCED only when verified."""
        self.consecutive_misses = 0
        self.quiet_streak = 0
        self.last_observation_at = now
        self.last_alignment_error_ms = alignment_error_ms
        self.last_id_confidence = id_confidence
        self.last_alignment_confidence = alignment_confidence
        self.last_signal_quality = signal_quality.normalized_score

        if track_id != self.track_id or seek_applied:
            self.track_id = track_id
            self.stability_count = 0
            self.recent_offsets_ms.clear()
            self.requires_post_seek_verification = seek_applied

        if (
            not signal_quality.usable
            or not math.isfinite(alignment_error_ms)
            or alignment_confidence < self.min_correlation
            or id_confidence < self.min_id_confidence
        ):
            self.state = SyncState.VERIFYING
            self.verification_status = VerificationStatus.INSUFFICIENT_EVIDENCE
            self.stability_count = 0
            self.recent_offsets_ms.clear()
            return self.metrics()

        if abs(alignment_error_ms) > self.drift_trigger_ms:
            self.state = SyncState.DRIFT_DETECTED
            self.verification_status = VerificationStatus.UNVERIFIED_SYNC
            self.stability_count = 0
            self.recent_offsets_ms.clear()
            return self.metrics()

        if abs(alignment_error_ms) <= self.sync_tolerance_ms and not seek_applied:
            self.recent_offsets_ms.append(alignment_error_ms)
            if len(self.recent_offsets_ms) > max(3, self.verification_observations):
                self.recent_offsets_ms.pop(0)
            spread = max(self.recent_offsets_ms) - min(self.recent_offsets_ms)
            if spread <= self.max_spread_ms:
                self.stability_count += 1
            else:
                self.stability_count = 1
                self.recent_offsets_ms = [alignment_error_ms]
            self.requires_post_seek_verification = False
            if self.stability_count >= self.verification_observations:
                self.state = SyncState.SYNCED
                self.verification_status = VerificationStatus.VERIFIED_SYNCED
                self.last_verified_at = now
                return self.metrics()

        self.state = SyncState.VERIFYING
        self.verification_status = VerificationStatus.UNVERIFIED_SYNC
        return self.metrics()

    def observe_miss(
        self, *, now: float, quiet: bool, verification_unavailable: bool = False
    ) -> None:
        self.consecutive_misses += 1
        if quiet:
            self.quiet_streak += 1
        else:
            self.quiet_streak = 0

        if verification_unavailable:
            self.state = SyncState.VERIFYING
            self.verification_status = VerificationStatus.VERIFICATION_UNAVAILABLE
            self.stability_count = 0
            return

        verified_age = (
            now - self.last_verified_at if self.last_verified_at is not None else float("inf")
        )
        if self.state == SyncState.SYNCED:
            if verified_age > self.max_verified_age_s or self.consecutive_misses >= 2:
                self.state = SyncState.DRIFT_DETECTED
                self.verification_status = VerificationStatus.UNVERIFIED_SYNC
                self.stability_count = 0
        elif self.track_id is not None:
            if self.consecutive_misses >= 4 or verified_age > self.max_verified_age_s * 1.5:
                self.state = SyncState.NO_MATCH
                self.verification_status = VerificationStatus.SYNC_LOST
                self.stability_count = 0
            else:
                self.state = SyncState.VERIFYING
                self.verification_status = VerificationStatus.UNVERIFIED_SYNC
        else:
            self.state = SyncState.LISTENING if quiet else SyncState.NO_MATCH
            self.verification_status = VerificationStatus.INSUFFICIENT_EVIDENCE

    def next_interval_s(self, *, has_playback: bool, max_interval_s: float) -> float:
        if not has_playback:
            interval = (
                self.silence_check_interval_s
                if self.quiet_streak >= 3
                else self.fast_check_interval_s
            )
        elif self.quiet_streak >= 3:
            interval = self.silence_check_interval_s
        elif self.state in (
            SyncState.VERIFYING,
            SyncState.DRIFT_DETECTED,
            SyncState.RESYNCING,
            SyncState.MATCH_CANDIDATE,
            SyncState.NO_MATCH,
        ):
            interval = self.fast_check_interval_s
        else:
            interval = self.stable_check_interval_s
        return min(max_interval_s, interval)

    def metrics(self) -> VerificationMetrics:
        spread = (
            max(self.recent_offsets_ms) - min(self.recent_offsets_ms)
            if len(self.recent_offsets_ms) >= 2
            else 0.0
        )
        return VerificationMetrics(
            id_confidence=round(self.last_id_confidence, 4),
            alignment_confidence=round(self.last_alignment_confidence, 4),
            signal_quality=round(self.last_signal_quality, 4),
            stability_count=self.stability_count,
            offset_spread_ms=round(spread, 2),
            verified_at=self.last_verified_at,
        )
