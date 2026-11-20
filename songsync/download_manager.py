"""Authorized download integrity validation, safe caching, and anomalous loop detection."""

from __future__ import annotations

import hashlib
import threading
from dataclasses import dataclass
from pathlib import Path

import numpy as np


@dataclass(frozen=True)
class IntegrityReport:
    valid: bool
    container_format: str
    size_bytes: int
    sha256: str
    reason: str | None = None


def detect_container_format(header: bytes) -> str | None:
    """Validate actual container magic header instead of trusting file extensions."""
    if len(header) < 12:
        return None
    if header[4:8] == b"ftyp":
        return "mp4_m4a"
    if header[:4] == b"OggS":
        return "ogg"
    if header[:4] == b"\x1a\x45\xdf\xa3":
        return "webm_matroska"
    if header[:4] == b"RIFF" and header[8:12] == b"WAVE":
        return "wav"
    if header[:4] == b"fLaC":
        return "flac"
    if header[:3] == b"ID3" or (header[0] == 0xFF and (header[1] & 0xE0) == 0xE0):
        return "mp3"
    return None


def file_sha256(path: Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as f:
        while chunk := f.read(65536):
            h.update(chunk)
    return h.hexdigest()


def validate_downloaded_file(
    path: Path,
    *,
    expected_size_bytes: int | None = None,
    min_size_bytes: int = 4096,
    max_size_bytes: int = 64 * 1024 * 1024,
) -> IntegrityReport:
    """Check file presence, bounds, exact byte count (when known), magic bytes, and SHA-256."""
    if not path.is_file():
        return IntegrityReport(False, "missing", 0, "", "file_missing")
    size = path.stat().st_size
    if size < min_size_bytes:
        return IntegrityReport(False, "too_small", size, "", "incomplete_or_empty_file")
    if size > max_size_bytes:
        return IntegrityReport(False, "oversized", size, "", "exceeds_size_limit")
    if expected_size_bytes is not None and size != expected_size_bytes:
        return IntegrityReport(
            False, "truncated", size, "", f"size_mismatch_{size}_expected_{expected_size_bytes}"
        )
    with path.open("rb") as f:
        header = f.read(32)
    fmt = detect_container_format(header)
    if fmt is None:
        # Check HTML / JSON error pages saved by broken redirects.
        low = header.lstrip().lower()
        if low.startswith((b"<!doctype", b"<html", b"{")):
            return IntegrityReport(False, "error_document", size, "", "non_media_response_body")
        return IntegrityReport(False, "unknown", size, "", "unrecognized_container_header")
    return IntegrityReport(True, fmt, size, file_sha256(path), None)


def validate_decoded_duration(
    decoded_s: float, expected_s: float | None
) -> tuple[bool, str | None]:
    """Detect truncated or anomalously stretched/duplicated streams vs metadata duration."""
    if decoded_s < 6.0:
        return False, "duration_too_short"
    if expected_s is not None and expected_s > 10.0:
        diff = abs(decoded_s - expected_s)
        if diff > max(8.0, 0.12 * expected_s):
            return False, f"duration_mismatch_{decoded_s:.1f}s_vs_{expected_s:.1f}s"
    return True, None


def detect_corrupt_repetition(samples: np.ndarray, sample_rate: int) -> tuple[bool, str | None]:
    """
    Detect unnatural identical contiguous block duplication (>= 4s sample-exact loop) caused by
    concatenated/duplicated DASH/HLS segments while allowing natural musical chorus repeats.
    """
    block_s = 4.0
    block_len = round(block_s * sample_rate)
    if len(samples) < block_len * 3:
        return False, None
    mono = np.mean(samples, axis=1) if samples.ndim == 2 else samples
    mono = mono.astype(np.float64)
    step = max(1, block_len // 4)
    # Check adjacent contiguous half-track or back-to-back exact clones (residual energy < 1e-4).
    for i in range(0, len(mono) - block_len * 2, step):
        seg1 = mono[i : i + block_len]
        e1 = float(np.dot(seg1, seg1))
        if e1 < 1e-3:
            continue
        seg2 = mono[i + block_len : i + block_len * 2]
        diff = seg1 - seg2
        rel_diff = float(np.dot(diff, diff)) / e1
        if rel_diff < 1e-5:
            return True, f"sample_exact_adjacent_duplicate_at_{i / sample_rate:.1f}s"
    return False, None


class CacheCoordinator:
    """Prevent concurrent downloaders from overwriting the same key & clean up corrupt files."""

    def __init__(self, cache_dir: Path) -> None:
        self.cache_dir = cache_dir
        self.cache_dir.mkdir(parents=True, exist_ok=True)
        self._lock = threading.Lock()
        self._in_flight: dict[str, threading.Event] = {}

    def target_for(self, key: str, ext: str = ".audio") -> Path:
        safe = hashlib.sha1(key.encode("utf-8")).hexdigest()[:24]
        return self.cache_dir / f"{safe}{ext}"

    def acquire(self, key: str) -> tuple[threading.Event, bool]:
        with self._lock:
            ev = self._in_flight.get(key)
            if ev is not None and not ev.is_set():
                return ev, False
            ev = threading.Event()
            self._in_flight[key] = ev
            return ev, True

    def release(self, key: str, ev: threading.Event) -> None:
        ev.set()
        with self._lock:
            if self._in_flight.get(key) is ev:
                del self._in_flight[key]

    def quarantine_or_remove(self, path: Path) -> None:
        if path.is_file():
            try:
                path.unlink()
            except OSError:
                pass
