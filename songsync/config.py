"""Persistent application settings."""

import json
import math
import os
import sys
from dataclasses import asdict, dataclass, field
from pathlib import Path
from tempfile import NamedTemporaryFile


def config_dir() -> Path:
    if sys.platform == "win32":
        return Path(os.environ.get("APPDATA") or Path.home() / "AppData" / "Roaming") / "song-sync"
    if sys.platform == "darwin":
        return Path.home() / "Library" / "Application Support" / "song-sync"
    return Path(os.environ.get("XDG_CONFIG_HOME") or Path.home() / ".config") / "song-sync"


@dataclass(frozen=True)
class FingerprintSettings:
    sample_rate: int = 11025
    n_fft: int = 2048
    hop: int = 512
    peak_neighborhood: int = 21
    peak_floor_db: float = 45.0
    fanout: int = 10
    min_delta: int = 1
    max_delta: int = 200

    def __post_init__(self) -> None:
        for name in (
            "sample_rate",
            "n_fft",
            "hop",
            "peak_neighborhood",
            "fanout",
            "min_delta",
            "max_delta",
        ):
            if type(getattr(self, name)) is not int or getattr(self, name) <= 0:
                raise ValueError(f"{name} must be a positive integer")
        if not 32 <= self.n_fft <= 2048 or self.hop > self.n_fft:
            raise ValueError("Require 32 <= n_fft <= 2048 and hop <= n_fft")
        if self.min_delta > self.max_delta or self.max_delta >= 4096:
            raise ValueError("Require min_delta <= max_delta < 4096")
        if self.peak_neighborhood % 2 == 0 or not _positive(self.peak_floor_db):
            raise ValueError("Require an odd peak_neighborhood and positive peak_floor_db")


def _positive(value: object) -> bool:
    return type(value) in (int, float) and math.isfinite(value) and value > 0


@dataclass(frozen=True)
class Settings:
    db_path: Path = field(default_factory=lambda: config_dir() / "fingerprints.db")
    fingerprint: FingerprintSettings = field(default_factory=FingerprintSettings)
    query_seconds: float = 8.0
    min_hashes: int = 15
    min_ratio: float = 2.0
    alignment_window: float = 0.5
    min_correlation: float = 0.18
    drift_interval: float = 30.0
    correction_threshold: float = 0.012
    output_latency: float | None = None
    calibration_stream_latency: float = 0.0
    calibration_device: str | None = None
    sync_tolerance_ms: float = 80.0
    drift_trigger_ms: float = 120.0
    verification_observations: int = 2
    max_verified_age_s: float = 4.0
    correction_cooldown_s: float = 1.5
    fast_check_interval_s: float = 0.45
    stable_check_interval_s: float = 1.25
    silence_check_interval_s: float = 2.5
    min_id_confidence: float = 0.55

    def __post_init__(self) -> None:
        for name in (
            "query_seconds",
            "min_ratio",
            "alignment_window",
            "min_correlation",
            "drift_interval",
            "correction_threshold",
            "sync_tolerance_ms",
            "drift_trigger_ms",
            "max_verified_age_s",
            "correction_cooldown_s",
            "fast_check_interval_s",
            "stable_check_interval_s",
            "silence_check_interval_s",
            "min_id_confidence",
        ):
            if not _positive(getattr(self, name)):
                raise ValueError(f"{name} must be a positive number")
        if type(self.min_hashes) is not int or self.min_hashes < 1:
            raise ValueError("min_hashes must be a positive integer")
        if type(self.verification_observations) is not int or self.verification_observations < 1:
            raise ValueError("verification_observations must be a positive integer")
        if self.min_ratio < 1 or self.min_correlation > 1 or self.min_id_confidence > 1:
            raise ValueError("Require min_ratio >= 1 and confidence thresholds <= 1")
        for name in ("output_latency", "calibration_stream_latency"):
            value = getattr(self, name)
            if name == "output_latency" and value is None:
                continue
            if type(value) not in (int, float) or not math.isfinite(value) or value < 0:
                raise ValueError(f"{name} must be a nonnegative number")
        if self.calibration_device is not None and not isinstance(self.calibration_device, str):
            raise ValueError("calibration_device must be a string or null")


def load_settings(path: Path) -> Settings:
    try:
        data = json.loads(path.read_text(encoding="utf-8"))
    except FileNotFoundError:
        data = {}
    except (UnicodeError, json.JSONDecodeError) as exc:
        raise ValueError(f"Invalid JSON in {path}: {exc}") from exc
    try:
        fingerprint = FingerprintSettings(**data.pop("fingerprint", {}))
        db_path = Path(data.pop("db_path", "fingerprints.db")).expanduser()
        return Settings(db_path=path.parent / db_path, fingerprint=fingerprint, **data)
    except (AttributeError, TypeError, ValueError) as exc:
        raise ValueError(f"Invalid settings in {path}: {exc}") from exc


def save_settings(path: Path, settings: Settings) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    data = asdict(settings)
    data["db_path"] = str(settings.db_path.resolve())
    with NamedTemporaryFile(mode="w", encoding="utf-8", dir=path.parent, delete=False) as stream:
        temporary = Path(stream.name)
        try:
            json.dump(data, stream, indent=2)
            stream.write("\n")
            stream.close()
            temporary.replace(path)
        finally:
            temporary.unlink(missing_ok=True)
