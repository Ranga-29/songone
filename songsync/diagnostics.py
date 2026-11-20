"""Local structured event log for troubleshooting synchronization and recognition."""

import json
import time
import uuid
from collections.abc import Callable
from datetime import UTC, datetime
from pathlib import Path
from tempfile import mkdtemp

import numpy as np
from scipy.io import wavfile

from songsync.audio_io import Recording
from songsync.database import Song

MAX_CLIPS = 60
CLIP_SECONDS = 8
CLIP_INTERVAL = 20
SEVERITIES = ("DEBUG", "INFO", "WARNING", "ERROR")


def track_details(song: Song | None) -> dict | None:
    if song is None:
        return None
    return {"title": song.title, "artist": song.artist, "duration_s": song.duration}


def format_log_summary(
    event_type: str,
    *,
    offset_ms: float | None = None,
    confidence: float | None = None,
    previous_state: str | None = None,
    current_state: str | None = None,
    reason: str | None = None,
) -> str:
    parts = [f"[{event_type}]"]
    if offset_ms is not None:
        parts.append(f"offset={offset_ms:+.0f}ms")
    if confidence is not None:
        parts.append(f"confidence={confidence:.2f}")
    if previous_state and current_state and previous_state != current_state:
        parts.append(f"state={previous_state}->{current_state}")
    elif current_state:
        parts.append(f"state={current_state}")
    if reason:
        parts.append(f"reason={reason}")
    return " ".join(parts)


class SessionLog:
    """Write from the listening worker so disk I/O stays outside the audio callback."""

    def __init__(
        self,
        root: Path,
        rate: int,
        on_error: Callable[[str], None],
        *,
        allow_audio_clips: bool = True,
        min_severity: str = "INFO",
    ) -> None:
        self._on_error = on_error
        self._started = time.perf_counter()
        self._rate = rate
        self._count = 0
        self._last_status = None
        self._last_dedup_key: tuple | None = None
        self._last_clips: dict[tuple[str, Song | None], float] = {}
        self._allow_audio_clips = allow_audio_clips
        self._min_sev_idx = SEVERITIES.index(min_severity) if min_severity in SEVERITIES else 1
        self.session_id = uuid.uuid4().hex[:12]
        self._folder: Path | None = None
        try:
            root.mkdir(parents=True, exist_ok=True)
            prefix = datetime.now(UTC).strftime("%Y-%m-%d_%H-%M-%S_")
            self._folder = Path(mkdtemp(dir=root, prefix=prefix))
        except OSError as error:
            self._disable(error)

    def _disable(self, error: OSError | ValueError) -> None:
        self._folder = None
        self._on_error(f"Couldn’t save diagnostics: {error}")

    def write(self, event: str, **fields) -> None:
        if self._folder is None:
            return
        severity = str(fields.pop("severity", "INFO")).upper()
        sev_idx = SEVERITIES.index(severity) if severity in SEVERITIES else 1
        if sev_idx < self._min_sev_idx:
            return
        entry = {
            "at": datetime.now(UTC).isoformat(timespec="milliseconds"),
            "timestamp": datetime.now(UTC).isoformat(timespec="milliseconds"),
            "elapsed_s": round(time.perf_counter() - self._started, 3),
            "session_id": fields.pop("session_id", self.session_id),
            "severity": severity,
            "event": event,
            "event_type": fields.pop("event_type", event.upper()),
            **fields,
        }
        try:
            with (self._folder / "events.jsonl").open("a", encoding="utf-8") as output:
                output.write(json.dumps(entry, ensure_ascii=False, allow_nan=False) + "\n")
        except (OSError, ValueError) as error:
            self._disable(error)

    def log_structured(
        self,
        event_type: str,
        *,
        severity: str = "INFO",
        attempt_id: int | None = None,
        current_state: str | None = None,
        previous_state: str | None = None,
        track_id: str | None = None,
        measured_offset_ms: float | None = None,
        confidence: float | dict | None = None,
        duration_ms: float | None = None,
        reason: str | None = None,
        error_details: str | None = None,
        deduplicate: bool = False,
        **extra,
    ) -> None:
        if deduplicate and severity == "INFO":
            key = (event_type, current_state, track_id, reason)
            if key == self._last_dedup_key:
                return
            self._last_dedup_key = key
        else:
            self._last_dedup_key = None
        summary_conf = (
            confidence.get("alignment_confidence")
            if isinstance(confidence, dict)
            else confidence
        )
        self.write(
            event_type.lower(),
            event_type=event_type,
            severity=severity,
            attempt_id=attempt_id,
            current_state=current_state,
            previous_state=previous_state,
            track_id=track_id,
            measured_offset_ms=round(measured_offset_ms, 2)
            if measured_offset_ms is not None
            else None,
            confidence=confidence,
            duration_ms=round(duration_ms, 2) if duration_ms is not None else None,
            reason=reason,
            error_details=error_details,
            summary=format_log_summary(
                event_type,
                offset_ms=measured_offset_ms,
                confidence=summary_conf if isinstance(summary_conf, (int, float)) else None,
                previous_state=previous_state,
                current_state=current_state,
                reason=reason,
            ),
            **extra,
        )

    def status(self, message: str, song: Song | None) -> None:
        if message == "Playing · checking sync":
            return
        key = message, song
        if key != self._last_status:
            self._last_status = key
            self.write("status", message=message, track=track_details(song))

    def clip(self, recording: Recording, reason: str, song: Song | None) -> None:
        if self._folder is None or not self._allow_audio_clips:
            return
        if self._count >= MAX_CLIPS:
            if self._count == MAX_CLIPS:
                self.write("clip_limit", max_clips=MAX_CLIPS)
                self._count += 1
            return
        key = reason, song
        last = self._last_clips.get(key, float("-inf"))
        if reason != "manual" and recording.started_at - last < CLIP_INTERVAL:
            return
        samples = recording.samples[-CLIP_SECONDS * self._rate :]
        if not len(samples):
            return
        filename = f"clip-{self._count + 1:03d}-{reason}.wav"
        pcm = (np.clip(samples, -1, 1) * 32767).astype(np.int16)
        try:
            wavfile.write(self._folder / filename, self._rate, pcm)
        except OSError as error:
            self._disable(error)
            return
        self._count += 1
        self._last_clips[key] = recording.started_at
        elapsed = recording.started_at - self._started
        elapsed += (len(recording.samples) - len(samples)) / self._rate
        self.write(
            "microphone_clip",
            file=filename,
            reason=reason,
            track=track_details(song),
            clip_start_elapsed_s=round(elapsed, 3),
            duration_s=len(samples) / self._rate,
        )
