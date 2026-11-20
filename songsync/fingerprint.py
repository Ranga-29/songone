"""Spectral landmarks with frame-index timestamps."""

from dataclasses import dataclass

import numpy as np
from scipy.fft import rfft
from scipy.ndimage import maximum_filter
from scipy.signal.windows import hann

from songsync.config import FingerprintSettings

FINGERPRINT_VERSION = 1


@dataclass(frozen=True)
class Landmark:
    hash: int
    frame: int


def fingerprint(samples: np.ndarray, settings: FingerprintSettings) -> list[Landmark]:
    if len(samples) < settings.n_fft:
        return []
    frames = np.lib.stride_tricks.sliding_window_view(samples, settings.n_fft)[:: settings.hop]
    window = hann(settings.n_fft, sym=False).astype(np.float32)
    magnitude = np.abs(rfft(frames * window))[:, : settings.n_fft // 2]
    magnitude[:, 0] = 0
    loudest = float(magnitude.max())
    if loudest < 1e-7:
        return []
    frame_peaks = magnitude.max(axis=1)
    robust_loudest = (
        min(loudest, float(np.percentile(frame_peaks, 95)) * 2.0)
        if len(frame_peaks) > 4
        else loudest
    )
    effective_loudest = max(robust_loudest, loudest * 0.25)
    neighbors = maximum_filter(magnitude, size=settings.peak_neighborhood, mode="constant")
    threshold = effective_loudest * 10 ** (-settings.peak_floor_db / 20)
    times, frequencies = np.nonzero((magnitude == neighbors) & (magnitude >= threshold))
    first_targets = np.searchsorted(times, times + settings.min_delta)
    last_targets = np.searchsorted(times, times + settings.max_delta, side="right")

    result = set()
    peaks = zip(times.tolist(), frequencies.tolist(), first_targets, last_targets, strict=True)
    for time, frequency, first, last in peaks:
        for target in range(first, min(last, first + settings.fanout)):
            delta = int(times[target]) - time
            packed = (frequency << 22) | (int(frequencies[target]) << 12) | delta
            result.add(Landmark(packed, time))
    return sorted(result, key=lambda landmark: (landmark.frame, landmark.hash))
