"""Refine a rough offset with locally normalized FFT cross-correlation."""

from dataclasses import dataclass

import numpy as np
from scipy.signal import butter, correlate, sosfilt

from songsync.audio_io import resample


@dataclass(frozen=True)
class Alignment:
    offset: float
    correlation: float


def comparison_audio(samples: np.ndarray, sample_rate: int) -> np.ndarray:
    """Keep the frequencies that usually survive phone speakers and room capture."""
    rate = min(6000, sample_rate)
    high = min(2400, rate * 0.45)
    low = min(220, high / 2)
    band = butter(3, [low, high], fs=sample_rate, btype="bandpass", output="sos")
    return resample(sosfilt(band, samples), sample_rate, rate)


def align(
    reference: np.ndarray,
    query: np.ndarray,
    sample_rate: int,
    rough_offset: float,
    window: float = 0.5,
    *,
    unique: bool = False,
) -> Alignment | None:
    center = round(rough_offset * sample_rate)
    radius = round(window * sample_rate)
    minimum = max(round(0.1 * sample_rate), len(query) // 2)
    low = max(center - radius, minimum - len(query))
    high = min(center + radius, len(reference) - minimum)
    if low > high:
        return None
    # Use one shared portion of the query so all candidate offsets have the same support.
    start = max(0, -low)
    end = min(len(query), len(reference) - high)
    if end - start < minimum:
        return None
    needle = query[start:end].astype(np.float64)
    needle -= needle.mean()
    query_energy = np.dot(needle, needle)
    if query_energy < 1e-12:
        return None
    segment = reference[low + start : high + end].astype(np.float64)
    scores = correlate(segment, needle, mode="valid", method="fft")
    length = len(needle)
    sums = np.concatenate(([0.0], np.cumsum(segment)))
    squares = np.concatenate(([0.0], np.cumsum(segment**2)))
    variance = (squares[length:] - squares[:-length]) - (
        sums[length:] - sums[:-length]
    ) ** 2 / length
    variance_floor = max(0.0, float(variance.max()) * 1e-8) if unique else 0.0
    energy = np.sqrt(query_energy * np.maximum(variance, 0))
    # Microphones and speakers can invert polarity.
    scores = np.divide(
        np.abs(scores),
        energy,
        out=np.zeros_like(scores),
        where=(energy > 1e-10) & (variance > variance_floor),
    )
    best = int(np.argmax(scores))
    if unique:
        guard = round(0.35 * sample_rate)
        competitor = max(
            scores[: max(0, best - guard)].max(initial=0),
            scores[best + guard + 1 :].max(initial=0),
        )
        if scores[best] < 1.25 * competitor:
            return None
    return Alignment((low + best) / sample_rate, min(float(scores[best]), 1.0))


def align_excerpt(
    reference: np.ndarray, query: np.ndarray, sample_rate: int, min_correlation: float
) -> Alignment | None:
    """Compare several sections independently if an edit interrupts the full clip."""

    def search(samples: np.ndarray) -> Alignment | None:
        span = (len(reference) - len(samples)) / sample_rate
        return (
            align(reference, samples, sample_rate, span / 2, span / 2, unique=True)
            if span >= 0
            else None
        )

    result = search(query)
    if result is not None and result.correlation >= max(0.27, min_correlation):
        return result

    size = len(query) // 4
    if size < round(1.5 * sample_rate):
        return None
    previous = None
    for start in range(len(query) - size, -1, -size):
        result = search(query[start : start + size])
        if result is None or result.correlation < max(0.35, min_correlation):
            previous = None
            continue
        current = Alignment(result.offset - start / sample_rate, result.correlation)
        if previous is not None and abs(previous.offset - current.offset) <= 0.025:
            return Alignment(previous.offset, min(previous.correlation, current.correlation))
        previous = current
    return None


def align_microphone(
    reference: np.ndarray,
    query: np.ndarray,
    sample_rate: int,
    rough_offset: float,
    window: float,
    min_correlation: float,
) -> Alignment | None:
    """Refine a fingerprint match, retrying in the phone speaker's frequency range."""
    result = align(reference, query, sample_rate, rough_offset, window)
    if result is not None and result.correlation >= min_correlation:
        return result

    filtered = align(
        comparison_audio(reference, sample_rate),
        comparison_audio(query, sample_rate),
        min(6000, sample_rate),
        rough_offset,
        window,
    )
    if filtered is not None and filtered.correlation >= min_correlation:
        return filtered
    return None


def align_candidates(
    reference: np.ndarray,
    query: np.ndarray,
    sample_rate: int,
    *,
    min_correlation: float = 0.28,
    max_candidates: int = 6,
) -> list[Alignment]:
    """Return distinct local alignment peaks across repeated choruses/hooks rather than dropping ties."""
    min_guard_s = 0.5
    if len(query) < round(0.5 * sample_rate) or len(reference) < len(query):
        return []

    found: list[Alignment] = []
    # Probe coarse equal chunks + global peak suppression to surface repeated hook timestamps cleanly.
    total_s = len(reference) / sample_rate
    clip_s = len(query) / sample_rate
    step_s = max(clip_s, 18.0)
    t_s = 0.0
    while t_s <= max(0.0, total_s - clip_s):
        win_radius = step_s * 0.55
        center = min(max(0.0, total_s - clip_s), t_s + win_radius)
        hit = align(reference, query, sample_rate, center, win_radius)
        if hit is not None and hit.correlation >= min_correlation:
            if all(abs(existing.offset - hit.offset) >= min_guard_s for existing in found):
                found.append(hit)
        t_s += step_s * 0.85

    if not found:
        # Retry in speaker comparison band so room/bass filtering doesn't hide chorus candidates.
        ref_c = comparison_audio(reference, sample_rate)
        q_c = comparison_audio(query, sample_rate)
        comp_rate = min(6000, sample_rate)
        t_s = 0.0
        while t_s <= max(0.0, total_s - clip_s):
            win_radius = step_s * 0.55
            center = min(max(0.0, total_s - clip_s), t_s + win_radius)
            hit = align(ref_c, q_c, comp_rate, center, win_radius)
            if hit is not None and hit.correlation >= min_correlation:
                if all(abs(existing.offset - hit.offset) >= min_guard_s for existing in found):
                    found.append(hit)
            t_s += step_s * 0.85

    found.sort(key=lambda item: item.correlation, reverse=True)
    return found[:max_candidates]


def disambiguate_candidates(
    reference: np.ndarray,
    next_query: np.ndarray,
    sample_rate: int,
    prior_candidates: list[Alignment],
    delta_s: float,
    min_correlation: float,
    *,
    tolerance_s: float = 0.25,
) -> Alignment | None:
    """Resolve ties across repeated sections by checking continuity at candidate + delta_s."""
    if not prior_candidates or len(next_query) < round(0.5 * sample_rate):
        return None
    scored: list[Alignment] = []
    for cand in prior_candidates:
        expected = cand.offset + delta_s
        hit = align_microphone(
            reference, next_query, sample_rate, expected, tolerance_s, min_correlation
        )
        if hit is not None:
            scored.append(hit)
    if not scored:
        return None
    scored.sort(key=lambda item: item.correlation, reverse=True)
    if len(scored) == 1 or scored[0].correlation >= 1.15 * scored[1].correlation:
        return scored[0]
    return None
