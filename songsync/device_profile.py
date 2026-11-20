"""Conservative, evidence-based audio device identification and latency calibration profiles."""

from __future__ import annotations

import json
import time
from dataclasses import dataclass, field
from enum import StrEnum
from pathlib import Path
from statistics import median


class OutputDeviceType(StrEnum):
    BUILT_IN_SPEAKER = "built_in_speaker"
    WIRED_HEADPHONES = "wired_headphones"
    BLUETOOTH_A2DP = "bluetooth_a2dp"
    USB_AUDIO = "usb_audio"
    EXTERNAL_SPEAKER = "external_speaker"
    UNKNOWN = "unknown"


def infer_output_device(device_name: str, api_name: str = "") -> tuple[OutputDeviceType, str]:
    """Infer output type conservatively from OS device name; return UNKNOWN when ambiguous."""
    raw = f"{device_name} {api_name}".casefold()
    if any(k in raw for k in ("bluetooth", "a2dp", "airpods", "buds", "bt ", "hands-free")):
        return OutputDeviceType.BLUETOOTH_A2DP, "name_matched_bluetooth"
    if any(k in raw for k in ("headphone", "headset", "earphone", "3.5mm", "jack")):
        return OutputDeviceType.WIRED_HEADPHONES, "name_matched_headphone"
    if any(k in raw for k in ("usb", "dac", "focusrite", "scarlett")):
        return OutputDeviceType.USB_AUDIO, "name_matched_usb"
    if any(k in raw for k in ("hdmi", "displayport", "line out", "external")):
        return OutputDeviceType.EXTERNAL_SPEAKER, "name_matched_external"
    if any(k in raw for k in ("speaker", "realtek", "built-in", "internal", "macbook")):
        return OutputDeviceType.BUILT_IN_SPEAKER, "name_matched_speaker"
    return OutputDeviceType.UNKNOWN, "os_api_does_not_expose_physical_jack"


@dataclass
class DeviceCalibrationProfile:
    device_id: str
    device_type: OutputDeviceType
    input_id: str = "default"
    audio_mode: str = "Normal"
    estimated_output_latency_ms: float = 0.0
    estimated_capture_latency_ms: float = 0.0
    learned_offset_ms: float = 0.0
    confidence: float = 0.0
    measurement_count: int = 0
    last_calibrated_at: float = 0.0
    samples_ms: list[float] = field(default_factory=list)

    MIN_SAMPLES_FOR_USE = 3
    MIN_CONFIDENCE_FOR_USE = 0.70
    MAX_SAMPLES = 12
    MAX_OFFSET_MIN_MS = -250.0
    MAX_OFFSET_MAX_MS = 450.0

    @property
    def usable(self) -> bool:
        return (
            self.measurement_count >= self.MIN_SAMPLES_FOR_USE
            and self.confidence >= self.MIN_CONFIDENCE_FOR_USE
        )

    def active_correction_ms(self) -> float:
        return self.learned_offset_ms if self.usable else 0.0

    def record_verified_measurement(
        self,
        observed_offset_ms: float,
        *,
        sync_verified: bool,
        alignment_confidence: float,
        id_confidence: float,
        signal_usable: bool,
        now: float | None = None,
    ) -> bool:
        """Accept measurement ONLY during verified, high-confidence sync; reject outliers."""
        if (
            not sync_verified
            or not signal_usable
            or alignment_confidence < 0.45
            or id_confidence < 0.65
            or abs(observed_offset_ms) > 350.0
        ):
            return False

        if len(self.samples_ms) >= 3:
            med = median(self.samples_ms)
            mad = max(8.0, median([abs(x - med) for x in self.samples_ms]))
            if abs(observed_offset_ms - med) > 3.5 * mad and abs(observed_offset_ms - med) > 35.0:
                return False

        self.samples_ms.append(round(float(observed_offset_ms), 2))
        if len(self.samples_ms) > self.MAX_SAMPLES:
            self.samples_ms.pop(0)
        self.measurement_count = len(self.samples_ms)
        new_med = float(median(self.samples_ms))
        spread = max(self.samples_ms) - min(self.samples_ms)
        count_score = min(1.0, self.measurement_count / 4.0)
        spread_score = max(0.0, 1.0 - spread / 80.0)
        self.confidence = round(0.55 * count_score + 0.45 * spread_score, 3)
        self.learned_offset_ms = round(
            max(self.MAX_OFFSET_MIN_MS, min(self.MAX_OFFSET_MAX_MS, new_med)), 2
        )
        self.last_calibrated_at = time.time() if now is None else now
        return True

    def reset(self) -> None:
        self.samples_ms.clear()
        self.measurement_count = 0
        self.learned_offset_ms = 0.0
        self.confidence = 0.0
        self.last_calibrated_at = 0.0


class DeviceCalibrationStore:
    """Persist per-device calibration profiles safely with strict route-change isolation."""

    def __init__(self, path: Path | None = None) -> None:
        self.path = path
        self._profiles: dict[str, DeviceCalibrationProfile] = {}
        self._active_key: str | None = None
        if path is not None and path.is_file():
            self._load()

    @staticmethod
    def key(device_id: str, audio_mode: str = "Normal", input_id: str = "default") -> str:
        return f"{device_id}|{input_id}|{audio_mode}"

    def profile_for(
        self,
        device_id: str,
        device_type: OutputDeviceType,
        *,
        audio_mode: str = "Normal",
        input_id: str = "default",
    ) -> tuple[DeviceCalibrationProfile, bool]:
        k = self.key(device_id, audio_mode, input_id)
        switched = self._active_key is not None and self._active_key != k
        self._active_key = k
        if k not in self._profiles:
            self._profiles[k] = DeviceCalibrationProfile(
                device_id=device_id,
                device_type=device_type,
                input_id=input_id,
                audio_mode=audio_mode,
            )
        return self._profiles[k], switched

    def reset_device(self, device_id: str) -> None:
        for prof in self._profiles.values():
            if prof.device_id == device_id:
                prof.reset()
        self.save()

    def save(self) -> None:
        if self.path is None:
            return
        self.path.parent.mkdir(parents=True, exist_ok=True)
        payload = {
            k: {
                "device_id": p.device_id,
                "device_type": p.device_type.value,
                "input_id": p.input_id,
                "audio_mode": p.audio_mode,
                "learned_offset_ms": p.learned_offset_ms,
                "confidence": p.confidence,
                "measurement_count": p.measurement_count,
                "last_calibrated_at": p.last_calibrated_at,
                "samples_ms": p.samples_ms,
            }
            for k, p in self._profiles.items()
        }
        tmp = self.path.with_suffix(".tmp")
        tmp.write_text(json.dumps(payload, indent=2), encoding="utf-8")
        tmp.replace(self.path)

    def _load(self) -> None:
        if self.path is None:
            return
        try:
            data = json.loads(self.path.read_text(encoding="utf-8"))
        except (OSError, ValueError):
            return
        for k, v in data.items():
            if not isinstance(v, dict):
                continue
            try:
                dtype = OutputDeviceType(v.get("device_type", "unknown"))
            except ValueError:
                dtype = OutputDeviceType.UNKNOWN
            self._profiles[k] = DeviceCalibrationProfile(
                device_id=str(v.get("device_id", k)),
                device_type=dtype,
                input_id=str(v.get("input_id", "default")),
                audio_mode=str(v.get("audio_mode", "Normal")),
                learned_offset_ms=float(v.get("learned_offset_ms", 0.0)),
                confidence=float(v.get("confidence", 0.0)),
                measurement_count=int(v.get("measurement_count", 0)),
                last_calibrated_at=float(v.get("last_calibrated_at", 0.0)),
                samples_ms=[float(x) for x in (v.get("samples_ms") or [])[-12:]],
            )
