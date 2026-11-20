"""Smooth playback fades, real-time Bass/Treble EQ modes, and vocal-isolation feasibility."""

from __future__ import annotations

import math
import time
from dataclasses import dataclass
from enum import StrEnum

import numpy as np


class AudioMode(StrEnum):
    NORMAL = "Normal"
    BASS_FOCUS = "Bass Focus"
    TREBLE_FOCUS = "Treble Focus"


class FadeEnvelope:
    """Block-level raised-cosine gain ramp that never alters the playback sample cursor."""

    def __init__(
        self,
        sample_rate: int,
        *,
        fade_in_ms: float = 180.0,
        fade_out_ms: float = 120.0,
    ) -> None:
        self.sample_rate = max(1000, int(sample_rate))
        self.fade_in_samples = max(1, round(self.sample_rate * fade_in_ms / 1000.0))
        self.fade_out_samples = max(1, round(self.sample_rate * fade_out_ms / 1000.0))
        self._gain = 0.0
        self._target = 1.0
        self._step_samples = self.fade_in_samples
        self._remaining = self.fade_in_samples
        self._start_gain = 0.0

    @property
    def current_gain(self) -> float:
        return self._gain

    @property
    def settled_silent(self) -> bool:
        return self._target == 0.0 and self._remaining == 0 and self._gain <= 1e-5

    def start_fade_in(self, *, duration_ms: float | None = None) -> None:
        samples = (
            self.fade_in_samples
            if duration_ms is None
            else max(1, round(self.sample_rate * duration_ms / 1000.0))
        )
        self._start_gain = self._gain
        self._target = 1.0
        self._step_samples = samples
        self._remaining = samples

    def start_fade_out(self, *, duration_ms: float | None = None) -> None:
        samples = (
            self.fade_out_samples
            if duration_ms is None
            else max(1, round(self.sample_rate * duration_ms / 1000.0))
        )
        self._start_gain = self._gain
        self._target = 0.0
        self._step_samples = samples
        self._remaining = samples

    def process_block(self, block: np.ndarray) -> np.ndarray:
        """Apply smooth raised-cosine ramp in-place (returns block) without shifting timing."""
        frames = len(block)
        if frames == 0:
            return block
        if self._remaining <= 0:
            if self._gain < 1.0 - 1e-6:
                block *= self._gain
            return block

        active = min(frames, self._remaining)
        done_before = self._step_samples - self._remaining
        idx = np.arange(done_before + 1, done_before + active + 1, dtype=np.float32)
        progress = np.clip(idx / float(self._step_samples), 0.0, 1.0)
        # Equal-loudness raised-cosine taper: zero derivative at endpoints eliminates clicks.
        taper = 0.5 * (1.0 - np.cos(np.pi * progress))
        ramp = self._start_gain + (self._target - self._start_gain) * taper
        if block.ndim == 2:
            block[:active] *= ramp[:, None]
        else:
            block[:active] *= ramp
        self._remaining -= active
        self._gain = float(ramp[-1]) if self._remaining > 0 else self._target
        if active < frames:
            tail_gain = self._gain
            if tail_gain < 1.0 - 1e-6:
                block[active:] *= tail_gain
        return block


def measure_block_discontinuity(samples: np.ndarray) -> float:
    """Max adjacent sample jump; used by click regression benchmarks."""
    if len(samples) < 2:
        return 0.0
    mono = np.mean(samples, axis=1) if samples.ndim == 2 else samples
    return float(np.max(np.abs(np.diff(mono.astype(np.float64)))))


class BiquadShelfFilter:
    """Zero-lookahead Direct-Form-II-Transposed biquad shelf EQ with headroom trim."""

    def __init__(self, mode: AudioMode, sample_rate: int, channels: int = 2) -> None:
        self.mode = mode
        self.sample_rate = max(8000, int(sample_rate))
        self.channels = max(1, int(channels))
        self._z1 = np.zeros(self.channels, dtype=np.float64)
        self._z2 = np.zeros(self.channels, dtype=np.float64)
        self.b0, self.b1, self.b2, self.a1, self.a2, self.headroom = _shelf_coeffs(
            mode, self.sample_rate
        )

    def reset(self) -> None:
        self._z1.fill(0.0)
        self._z2.fill(0.0)

    def set_mode(self, mode: AudioMode) -> None:
        if mode != self.mode:
            self.mode = mode
            self.b0, self.b1, self.b2, self.a1, self.a2, self.headroom = _shelf_coeffs(
                mode, self.sample_rate
            )
            self.reset()

    def process_block(self, block: np.ndarray) -> np.ndarray:
        """Process audio block in-place; zero extra latency for Normal, < 1ms phase for EQ."""
        if self.mode == AudioMode.NORMAL or len(block) == 0:
            return block
        was_1d = block.ndim == 1
        view = block[:, None] if was_1d else block
        b0, b1, b2, a1, a2, head = self.b0, self.b1, self.b2, self.a1, self.a2, self.headroom
        for ch in range(min(self.channels, view.shape[1])):
            z1 = float(self._z1[ch])
            z2 = float(self._z2[ch])
            col = view[:, ch]
            for i in range(len(col)):
                x = float(col[i]) * head
                y = b0 * x + z1
                z1 = b1 * x - a1 * y + z2
                z2 = b2 * x - a2 * y
                col[i] = max(-0.99, min(0.99, y))
            self._z1[ch] = z1
            self._z2[ch] = z2
        return block


def _shelf_coeffs(mode: AudioMode, fs: int) -> tuple[float, float, float, float, float, float]:
    if mode == AudioMode.NORMAL:
        return 1.0, 0.0, 0.0, 0.0, 0.0, 1.0
    if mode == AudioMode.BASS_FOCUS:
        fc, gain_db, headroom = 115.0, 6.0, 0.56
    else:
        fc, gain_db, headroom = 4200.0, 5.5, 0.62

    A = 10.0 ** (gain_db / 40.0)
    w0 = 2.0 * math.pi * min(fc, fs * 0.42) / fs
    cos_w0 = math.cos(w0)
    sin_w0 = math.sin(w0)
    S = 0.85
    alpha = sin_w0 / 2.0 * math.sqrt((A + 1.0 / A) * (1.0 / S - 1.0) + 2.0)
    two_sqrt_a_alpha = 2.0 * math.sqrt(A) * alpha

    if mode == AudioMode.BASS_FOCUS:
        b0 = A * ((A + 1.0) - (A - 1.0) * cos_w0 + two_sqrt_a_alpha)
        b1 = 2.0 * A * ((A - 1.0) - (A + 1.0) * cos_w0)
        b2 = A * ((A + 1.0) - (A - 1.0) * cos_w0 - two_sqrt_a_alpha)
        a0 = (A + 1.0) + (A - 1.0) * cos_w0 + two_sqrt_a_alpha
        a1 = -2.0 * ((A - 1.0) + (A + 1.0) * cos_w0)
        a2 = (A + 1.0) + (A - 1.0) * cos_w0 - two_sqrt_a_alpha
    else:
        b0 = A * ((A + 1.0) + (A - 1.0) * cos_w0 + two_sqrt_a_alpha)
        b1 = -2.0 * A * ((A - 1.0) + (A + 1.0) * cos_w0)
        b2 = A * ((A + 1.0) + (A - 1.0) * cos_w0 - two_sqrt_a_alpha)
        a0 = (A + 1.0) - (A - 1.0) * cos_w0 + two_sqrt_a_alpha
        a1 = 2.0 * ((A - 1.0) - (A + 1.0) * cos_w0)
        a2 = (A + 1.0) - (A - 1.0) * cos_w0 - two_sqrt_a_alpha

    return b0 / a0, b1 / a0, b2 / a0, a1 / a0, a2 / a0, headroom


@dataclass(frozen=True)
class VocalIsolationFeasibility:
    method: str
    practical_for_realtime: bool
    processing_ms: float
    vocal_preservation: float
    accompaniment_suppression_db: float
    limitation: str


def evaluate_vocal_isolation_feasibility(
    stereo_mix: np.ndarray,
    vocal_ref: np.ndarray,
    backing_ref: np.ndarray,
    sample_rate: int,
) -> VocalIsolationFeasibility:
    """Benchmark Mid-Side + vocal-band filtering on real mix to honestly assess isolation quality."""
    t0 = time.perf_counter()
    if stereo_mix.ndim != 2 or stereo_mix.shape[1] < 2:
        elapsed = (time.perf_counter() - t0) * 1000.0
        return VocalIsolationFeasibility(
            method="mid_side_center_extract",
            practical_for_realtime=False,
            processing_ms=round(elapsed, 3),
            vocal_preservation=0.0,
            accompaniment_suppression_db=0.0,
            limitation="mono_input_cannot_separate_center_from_sides",
        )

    left = stereo_mix[:, 0].astype(np.float64)
    right = stereo_mix[:, 1].astype(np.float64)
    # Center component estimate `(L + R) / 2 - 0.65 * |L - R|` STFT soft mask.
    n_fft = 1024
    hop = 256
    frames = max(1, (len(left) - n_fft) // hop + 1)
    win = np.hanning(n_fft)
    out = np.zeros_like(left)
    norm = np.zeros_like(left)
    freqs = np.fft.rfftfreq(n_fft, 1.0 / sample_rate)
    band_mask = (freqs >= 220.0) & (freqs <= 4200.0)
    for f in range(frames):
        s = f * hop
        L = np.fft.rfft(left[s : s + n_fft] * win)
        R = np.fft.rfft(right[s : s + n_fft] * win)
        mid = 0.5 * (L + R)
        side = 0.5 * (L - R)
        ratio = np.abs(mid) / (np.abs(mid) + np.abs(side) + 1e-9)
        soft = np.where(band_mask, np.clip((ratio - 0.48) * 2.2, 0.05, 1.0), 0.1)
        out[s : s + n_fft] += np.fft.irfft(mid * soft, n_fft) * win
        norm[s : s + n_fft] += win * win
    est = out / np.maximum(norm, 1e-9)
    elapsed_ms = (time.perf_counter() - t0) * 1000.0

    v_mono = np.mean(vocal_ref, axis=1) if vocal_ref.ndim == 2 else vocal_ref
    b_mono = np.mean(backing_ref, axis=1) if backing_ref.ndim == 2 else backing_ref
    v_corr = float(
        np.dot(est, v_mono) / (np.linalg.norm(est) * np.linalg.norm(v_mono) + 1e-12)
    )
    b_corr = float(
        abs(np.dot(est, b_mono) / (np.linalg.norm(est) * np.linalg.norm(b_mono) + 1e-12))
    )
    suppression_db = 20.0 * math.log10(max(1e-6, (abs(v_corr) + 1e-6) / (b_corr + 1e-6)))
    return VocalIsolationFeasibility(
        method="stft_mid_side_soft_mask",
        practical_for_realtime=False,
        processing_ms=round(elapsed_ms, 2),
        vocal_preservation=round(v_corr, 3),
        accompaniment_suppression_db=round(suppression_db, 2),
        limitation=(
            "Center-panned drums/bass bleed through Mid channel and panned backing vocals are attenuated; "
            "offline or ONNX neural separation (Demucs) required for genuine Vocal Only mode."
        ),
    )
