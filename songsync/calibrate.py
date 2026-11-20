"""Measure output delay by recording a known click pattern through the microphone."""

import time
from dataclasses import dataclass, replace
from pathlib import Path
from threading import Event

import numpy as np
from scipy.signal import chirp

from songsync.align import align
from songsync.audio_io import AudioError, audio_device, device_signature, output_format, record_clip
from songsync.config import Settings, save_settings

OUTPUT_STREAM_LATENCY = "high"


def dac_lead(timing, fallback: float) -> float:
    delay = timing.outputBufferDacTime - timing.currentTime
    if timing.outputBufferDacTime > 0 and 0 <= delay < 2:
        return delay
    return fallback


@dataclass(frozen=True)
class Calibration:
    latency: float
    stream_latency: float


def estimate_latency(
    captured: np.ndarray,
    pattern: np.ndarray,
    rate: int,
    started_at: float,
    click_queued_at: float,
    stream_latency: float,
) -> Calibration:
    predicted = click_queued_at - started_at + stream_latency
    earliest = max(0.0, predicted - 0.2)
    latest = predicted + 0.6
    if latest < earliest:
        raise AudioError("Calibration timestamps were inconsistent. Try again.")
    result = align(captured, pattern, rate, (earliest + latest) / 2, (latest - earliest) / 2)
    if result is None or result.correlation < 0.25:
        raise AudioError("Calibration clicks were unclear. Move the output closer and try again.")
    delay = result.offset + started_at - click_queued_at
    if not -0.02 <= delay <= 1.25:
        raise AudioError("Calibration measured an implausible delay. Try again in a quiet room.")
    return Calibration(max(0.0, delay), stream_latency)


def calibrate(
    settings: Settings, path: Path, stop: Event, *, input_device: int | None = None
) -> Calibration | None:
    sd = audio_device()
    signature = device_signature(input_device)
    rate, channels = output_format()
    pulse_length = round(0.045 * rate)
    times = np.arange(pulse_length) / rate
    pulse = 0.45 * np.hanning(pulse_length)
    pattern = np.zeros(round(0.36 * rate), dtype=np.float32)
    for delay, first, last in [(0, 420, 2100), (0.11, 1800, 650), (0.28, 600, 3000)]:
        start = round(delay * rate)
        pattern[start : start + pulse_length] = pulse * chirp(times, first, times[-1], last)
    silence = round(0.2 * rate)
    signal = np.pad(pattern, (silence, 0))
    index = 0
    queued = None
    fallback = 0.0

    def callback(outdata, frames, timing, status):
        nonlocal index, queued
        if index == 0:
            queued = time.perf_counter() + silence / rate, dac_lead(timing, fallback)
        n = min(frames, len(signal) - index)
        outdata[:n] = signal[index : index + n, None]
        outdata[n:] = 0
        index += n
        if index == len(signal):
            raise sd.CallbackStop

    try:
        output = sd.OutputStream(
            samplerate=rate,
            channels=channels,
            dtype="float32",
            latency=OUTPUT_STREAM_LATENCY,
            callback=callback,
        )
        try:
            fallback = output.latency
            recording = record_clip(3.0, rate, stop, after_start=output.start, device=input_device)
        finally:
            output.close()
    except sd.PortAudioError as exc:
        raise AudioError(f"Calibration playback failed: {exc}") from exc
    if recording is None:
        return None
    if queued is None:
        raise AudioError("Calibration output did not start")
    if signature != device_signature(input_device):
        raise AudioError("Audio devices changed during calibration. Try again.")
    result = estimate_latency(recording.samples, pattern, rate, recording.started_at, *queued)
    save_settings(
        path,
        replace(
            settings,
            output_latency=result.latency,
            calibration_stream_latency=result.stream_latency,
            calibration_device=signature,
        ),
    )
    return result
