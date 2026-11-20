"""File decoding and timestamped microphone capture."""

import math
import os
import shutil
import subprocess
import sys
import time
import warnings
from collections import deque
from collections.abc import Callable
from dataclasses import dataclass
from pathlib import Path
from threading import Event, Lock

import numpy as np
from scipy.io import wavfile
from scipy.signal import resample_poly

AUDIO_SUFFIXES = frozenset(
    {
        ".aac",
        ".aif",
        ".aifc",
        ".aiff",
        ".alac",
        ".flac",
        ".m4a",
        ".m4b",
        ".mp3",
        ".mp4",
        ".oga",
        ".ogg",
        ".opus",
        ".wav",
        ".wave",
        ".wma",
    }
)


class AudioError(RuntimeError):
    """An audio file or device could not be used."""


@dataclass(frozen=True)
class Recording:
    samples: np.ndarray
    started_at: float


def resample(samples: np.ndarray, source_rate: int, target_rate: int) -> np.ndarray:
    if source_rate == target_rate:
        return samples
    divisor = math.gcd(source_rate, target_rate)
    return resample_poly(samples, target_rate // divisor, source_rate // divisor, axis=0)


def _decode_wav(path: Path, sample_rate: int, channels: int) -> np.ndarray:
    with warnings.catch_warnings():
        warnings.simplefilter("ignore", wavfile.WavFileWarning)
        source_rate, raw = wavfile.read(path)
    samples = raw.astype(np.float32)
    if raw.dtype.kind in "iu":
        scale = 2 ** (raw.dtype.itemsize * 8 - 1)
        if raw.dtype.kind == "u":
            samples -= scale
        samples /= scale
    if samples.ndim == 1:
        if channels == 2:
            samples = np.repeat(samples[:, None], 2, axis=1)
    elif channels == 1:
        samples = samples.mean(axis=1)
    elif samples.shape[1] != 2:
        raise ValueError("Use FFmpeg to downmix multichannel WAV")
    if not samples.size:
        raise AudioError(f"No audio samples in {path.name}")
    return resample(samples, source_rate, sample_rate)


def _find_ffmpeg() -> str | None:
    ffmpeg = shutil.which("ffmpeg")
    if ffmpeg is None and sys.platform == "darwin":
        # Finder may omit the Homebrew and MacPorts directories from PATH.
        ffmpeg = shutil.which("ffmpeg", path="/opt/homebrew/bin:/usr/local/bin:/opt/local/bin")
    if ffmpeg is None and sys.platform == "win32":
        # An already-running launcher may still have the PATH from before FFmpeg was installed.
        import winreg

        for hive, key in (
            (winreg.HKEY_CURRENT_USER, r"Environment"),
            (
                winreg.HKEY_LOCAL_MACHINE,
                r"SYSTEM\CurrentControlSet\Control\Session Manager\Environment",
            ),
        ):
            try:
                with winreg.OpenKey(hive, key) as env_key:
                    path, _ = winreg.QueryValueEx(env_key, "Path")
            except OSError:
                continue
            ffmpeg = shutil.which("ffmpeg", path=os.path.expandvars(path))
            if ffmpeg is not None:
                break
    return ffmpeg


def load_audio(path: Path, sample_rate: int, *, channels: int = 1) -> np.ndarray:
    if channels not in (1, 2):
        raise ValueError("Require mono or stereo output")
    if path.suffix.lower() in {".wav", ".wave"}:
        try:
            return _clean(_decode_wav(path, sample_rate, channels))
        except (ValueError, EOFError):
            pass
    ffmpeg = _find_ffmpeg()
    if ffmpeg is None:
        raise AudioError(f"Install FFmpeg and add it to PATH to decode {path.name}")
    env = os.environ.copy()
    if getattr(sys, "frozen", False) and sys.platform.startswith("linux"):
        original = env.pop("LD_LIBRARY_PATH_ORIG", None)
        env.pop("LD_LIBRARY_PATH", None)
        if original is not None:
            env["LD_LIBRARY_PATH"] = original
    command = [
        ffmpeg,
        "-nostdin",
        "-hide_banner",
        "-loglevel",
        "error",
        "-protocol_whitelist",
        "file",
        "-i",
        os.fspath(path.resolve()),
        "-map",
        "0:a:0",
        "-ac",
        str(channels),
        "-ar",
        str(sample_rate),
        "-c:a",
        "pcm_f32le",
        "-f",
        "f32le",
        "pipe:1",
    ]
    try:
        result = subprocess.run(
            command,
            capture_output=True,
            check=True,
            env=env,
            creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0),
        )
    except FileNotFoundError as exc:
        raise AudioError(f"Install FFmpeg and add it to PATH to decode {path.name}") from exc
    except subprocess.CalledProcessError as exc:
        detail = exc.stderr.decode(errors="replace").strip()
        raise AudioError(f"Could not decode {path.name}: {detail}") from exc
    samples = np.frombuffer(result.stdout, dtype="<f4").astype(np.float32, copy=True)
    if not samples.size:
        raise AudioError(f"No audio samples in {path.name}")
    return _clean(samples if channels == 1 else samples.reshape(-1, channels))


def _clean(samples: np.ndarray) -> np.ndarray:
    np.nan_to_num(samples, copy=False, posinf=0.0, neginf=0.0)
    return np.clip(samples, -1, 1, out=samples)


def audio_device():
    try:
        import sounddevice
    except (ImportError, OSError) as exc:
        raise AudioError("Install sounddevice and PortAudio to use audio devices") from exc
    return sounddevice


def device_info(kind: str, device: int | None = None) -> dict:
    sd = audio_device()
    try:
        return sd.query_devices(device, kind=kind)
    except (ValueError, sd.PortAudioError) as exc:
        raise AudioError(f"Could not open the {kind} audio device: {exc}") from exc


def input_devices() -> list[tuple[int, str]]:
    sd = audio_device()
    try:
        host_apis = sd.query_hostapis()
        return [
            (index, f"{device['name']} ({host_apis[device['hostapi']]['name']})")
            for index, device in enumerate(sd.query_devices())
            if device["max_input_channels"] > 0
        ]
    except sd.PortAudioError as exc:
        raise AudioError(f"Could not list microphones: {exc}") from exc


def output_format() -> tuple[int, int]:
    device = device_info("output")
    return round(device["default_samplerate"]), min(2, device["max_output_channels"])


def device_signature(input_device: int | None = None) -> str:
    devices = [device_info("input", input_device), device_info("output")]
    return " | ".join(f"{device['hostapi']}:{device['name']}" for device in devices)


def _input_start(timing, now: float, fallback: float) -> float:
    delay = timing.currentTime - timing.inputBufferAdcTime
    if timing.inputBufferAdcTime > 0 and 0 <= delay < 2:
        return now - delay
    return now - fallback


class RollingCapture:
    """Keep one microphone stream open and read overlapping clips from memory."""

    def __init__(
        self, seconds: float, rate: int, device: int | None, *, max_seconds: float = 12.0
    ) -> None:
        self.sd = audio_device()
        self.native_rate = round(device_info("input", device)["default_samplerate"])
        self.rate = rate
        self.length = max(1, round(seconds * self.native_rate))
        self.seconds = seconds
        self.max_seconds = max(seconds, max_seconds)
        self.max_length = max(self.length, round(self.max_seconds * self.native_rate))
        self.blocks = deque()
        self.count = 0
        self.end = 0.0
        self.level = 0.0
        self.lock = Lock()
        try:
            self.stream = self.sd.InputStream(
                device=device,
                samplerate=self.native_rate,
                channels=1,
                dtype="float32",
                latency="high",
                callback=self._callback,
            )
        except self.sd.PortAudioError as exc:
            raise AudioError(f"Microphone capture failed: {exc}") from exc

    def __enter__(self):
        try:
            self.stream.start()
        except self.sd.PortAudioError as exc:
            self.stream.close()
            raise AudioError(f"Microphone capture failed: {exc}") from exc
        return self

    def __exit__(self, *exc) -> None:
        try:
            self.stream.close()
        except self.sd.PortAudioError as error:
            if exc[0] is None:
                raise AudioError(f"Could not close the microphone: {error}") from error

    def _callback(self, indata, frames, timing, status) -> None:
        now = time.perf_counter()
        duration = frames / self.native_rate
        end = _input_start(timing, now, duration) + duration
        block = indata[:, 0].copy()
        level = float(np.std(block))
        with self.lock:
            if status.input_overflow:
                self.blocks.clear()
                self.count = 0
            self.blocks.append(block)
            self.count += frames
            while len(self.blocks) > 1 and self.count - len(self.blocks[0]) >= self.max_length:
                self.count -= len(self.blocks.popleft())
            self.end = end
            self.level = level

    def _wait_window(
        self,
        target_length: int,
        seconds: float,
        stop: Event,
        report_level: Callable[[float], None] | None,
        *,
        min_started_at: float | None = None,
    ) -> Recording | None:
        deadline = time.perf_counter() + seconds + 5
        while not stop.is_set():
            with self.lock:
                level = self.level
                ready = self.count >= target_length and time.perf_counter() - self.end < 2.0
                if ready and min_started_at is not None:
                    ready = self.end - target_length / self.native_rate >= min_started_at
                if ready:
                    blocks = tuple(self.blocks)
                    end = self.end
                    break
            if report_level is not None:
                report_level(level)
            if time.perf_counter() >= deadline:
                raise AudioError("Microphone capture timed out")
            stop.wait(0.05)
        else:
            return None
        if report_level is not None:
            report_level(level)
        samples = np.concatenate(blocks)[-target_length:]
        return Recording(
            resample(samples, self.native_rate, self.rate), end - target_length / self.native_rate
        )

    def read(self, stop: Event, report_level: Callable[[float], None] | None) -> Recording | None:
        return self._wait_window(self.length, self.seconds, stop, report_level)

    def read_window(
        self,
        seconds: float,
        stop: Event,
        report_level: Callable[[float], None] | None,
        *,
        min_started_at: float | None = None,
    ) -> Recording | None:
        clamped = min(max(0.1, seconds), self.max_seconds)
        target_length = max(1, min(self.max_length, round(clamped * self.native_rate)))
        return self._wait_window(
            target_length, clamped, stop, report_level, min_started_at=min_started_at
        )


def record_clip(
    seconds: float,
    sample_rate: int,
    stop: Event,
    *,
    after_start: Callable[[], None] | None = None,
    device: int | None = None,
    report_level: Callable[[float], None] | None = None,
) -> Recording | None:
    """Timestamp the first ADC sample on the same clock used for playback."""
    sd = audio_device()
    native_rate = round(device_info("input", device)["default_samplerate"])
    capture = np.empty(round(seconds * native_rate), dtype=np.float32)
    if not len(capture):
        raise AudioError("Recording duration is shorter than one sample")
    done = Event()
    started_at = 0.0
    count = 0
    overflow = False

    def callback(indata, frames, timing, status):
        nonlocal started_at, count, overflow
        if status.input_overflow:
            overflow = True
            raise sd.CallbackAbort
        if count == 0:
            started_at = _input_start(timing, time.perf_counter(), frames / native_rate)
        n = min(frames, len(capture) - count)
        capture[count : count + n] = indata[:n, 0]
        count += n
        if count == len(capture):
            raise sd.CallbackStop

    try:
        with sd.InputStream(
            device=device,
            samplerate=native_rate,
            channels=1,
            dtype="float32",
            latency="high",
            callback=callback,
            finished_callback=done.set,
        ):
            if after_start is not None:
                after_start()
            deadline = time.perf_counter() + seconds + 5
            while not done.wait(0.05):
                if stop.is_set():
                    return None
                if report_level is not None:
                    end = count
                    if end > 0:
                        samples = capture[max(0, end - native_rate // 10) : end]
                        report_level(float(np.std(samples)))
                if time.perf_counter() >= deadline:
                    raise AudioError("Microphone capture timed out")
    except sd.PortAudioError as exc:
        raise AudioError(f"Microphone capture failed: {exc}") from exc
    if stop.is_set():
        return None
    if overflow or count != len(capture):
        raise AudioError("Microphone capture dropped samples. Try again.")
    return Recording(resample(capture, native_rate, sample_rate), started_at)
