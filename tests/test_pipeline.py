import shutil
import subprocess
import time
from contextlib import nullcontext
from dataclasses import replace
from threading import Event
from types import SimpleNamespace

import numpy as np
import pytest
from scipy.io import wavfile
from scipy.signal import butter, sosfilt

from songsync import player
from songsync.align import align, align_excerpt, align_microphone, comparison_audio
from songsync.audio_io import Recording, load_audio
from songsync.calibrate import estimate_latency
from songsync.cli import main
from songsync.config import Settings, load_settings, save_settings
from songsync.database import Database, build_library
from songsync.fingerprint import fingerprint
from songsync.recognize import recognize

RATE = 11025


def generated_track(seed: int) -> np.ndarray:
    rng = np.random.default_rng(seed)
    track = np.zeros(27 * RATE, dtype=np.float32)
    for _ in range(450):
        start = int(rng.integers(0, len(track) - RATE))
        length = int(rng.uniform(0.08, 0.36) * RATE)
        times = np.arange(length) / RATE
        frequency = rng.uniform(180, 4900)
        pulse = rng.uniform(0.02, 0.18) * np.hanning(length)
        track[start : start + length] += pulse * np.sin(2 * np.pi * frequency * times)
    return track


@pytest.fixture(scope="module")
def library(tmp_path_factory):
    directory = tmp_path_factory.mktemp("pipeline")
    folder = directory / "music"
    folder.mkdir()
    settings = Settings(db_path=directory / "index.db")
    for seed, title in [(7, "Étage"), (19, "Other Track")]:
        wavfile.write(folder / f"{title}.wav", RATE, generated_track(seed))
    result = build_library(folder, settings, report=lambda _: None)
    assert result.indexed == 2
    return folder, settings


def test_hashes_and_database_round_trip(library):
    folder, settings = library
    path = folder / "Étage.wav"
    first = fingerprint(load_audio(path, RATE), settings.fingerprint)
    second = fingerprint(load_audio(path, RATE), settings.fingerprint)
    assert len(first) > 100
    assert first == second
    with Database.open(settings.db_path) as db:
        rows = list(db.lookup(item.hash for item in first))
        song_id = next(song_id for _, song_id, _ in rows if db.song(song_id).path == path)
        assert {(key, frame) for key, sid, frame in rows if sid == song_id} == {
            (item.hash, item.frame) for item in first
        }
        assert db.song(song_id).duration == 27


def test_ffmpeg_decodes_compressed_audio(tmp_path):
    ffmpeg = shutil.which("ffmpeg")
    if ffmpeg is None:
        pytest.skip("FFmpeg is a system dependency")
    source, encoded = tmp_path / "tones.wav", tmp_path / "tones.flac"
    tones = np.round(generated_track(7)[:RATE] * 32767).astype(np.int16)
    wavfile.write(source, RATE, tones)
    subprocess.run([ffmpeg, "-v", "error", "-i", source, encoded], check=True)
    assert np.allclose(load_audio(encoded, RATE), load_audio(source, RATE), atol=1 / 32768)


@pytest.mark.parametrize("start", [2.621, 9.137, 15.882])
@pytest.mark.parametrize("snr", [None, 10])
def test_recognize_and_align(library, start, snr):
    folder, settings = library
    reference = load_audio(folder / "Étage.wav", RATE)
    sample = round(start * RATE)
    clip = reference[sample : sample + 8 * RATE].copy()
    if snr is not None:
        noise = np.random.default_rng(3).standard_normal(len(clip))
        clip += noise * np.sqrt(np.mean(clip**2) / np.mean(noise**2) / 10 ** (snr / 10))
    with Database.open(settings.db_path) as db:
        match = recognize(clip, db, settings)
    assert match is not None
    assert match.song.title == "Étage"
    assert match.aligned_hashes >= 15
    assert match.ratio >= 2
    assert abs(match.offset - start) < 0.1
    result = align(reference, clip, RATE, match.offset)
    assert result is not None
    assert abs(result.offset - start) < 0.01


def test_unindexed_audio_and_silence_are_rejected(library):
    _, settings = library
    with Database.open(settings.db_path) as db:
        assert recognize(generated_track(99)[: 8 * RATE], db, settings) is None
        assert recognize(np.zeros(8 * RATE, dtype=np.float32), db, settings) is None


def test_listen_compares_small_library_if_landmark_match_fails(library, monkeypatch):
    folder, settings = library
    reference = load_audio(folder / "Étage.wav", RATE)
    start = round(9.137 * RATE)
    samples = reference[start : start + 8 * RATE]
    band = butter(2, [180, 3100], fs=RATE, btype="bandpass", output="sos")
    room = sosfilt(band, samples)
    room[340:] += 0.45 * room[:-340]
    noise = np.random.default_rng(7).normal(size=len(room))
    room += 0.32 * np.std(room) * noise
    settings = replace(settings, min_hashes=100_000)
    now = time.perf_counter()
    recording = Recording(room, now - 8)
    assert player.identify(recording, settings) is None
    stop = Event()
    assert player._compare_library(Recording(noise, now), settings, stop) is None
    assert player._compare_library(Recording(np.zeros_like(room), now), settings, stop) is None
    playback = []

    class SimulatedPlayback:
        def __init__(self, song, reference, settings, *, input_device, adjustment):
            playback.append((song, reference))
            self.song = song
            self.cursor = player._SampleCursor(RATE, reference, settings.correction_threshold)
            stop.set()

        def close(self):
            pass

    microphone = SimpleNamespace(read=lambda *args: recording)
    monkeypatch.setattr(player, "RollingCapture", lambda *args: nullcontext(microphone))
    monkeypatch.setattr(player, "Playback", SimulatedPlayback)
    player.listen(settings, stop, lambda _: None)
    assert len(playback) == 1
    song, position = playback[0]
    assert song.title == "Étage"
    assert position.seconds == pytest.approx(start / RATE, abs=0.01)


def test_alignment_handles_clip_starting_before_track():
    reference = generated_track(33)
    clip = np.pad(reference[: 8 * RATE], (round(0.27 * RATE), 0))[: 8 * RATE]
    result = align(reference, clip, RATE, -0.2)
    assert result.offset == pytest.approx(-0.27, abs=1 / RATE)


def test_edited_excerpt_recovers_position_after_cut():
    reference = generated_track(7)
    other = generated_track(19)
    offset = round(8.37 * RATE)
    clip = reference[offset : offset + 8 * RATE].copy()
    clip[: 4 * RATE] = other[: 4 * RATE]
    filtered = comparison_audio(reference, RATE)
    query = comparison_audio(clip, RATE)
    result = align_excerpt(filtered, query, 6000, 0.8)
    assert result.offset == pytest.approx(offset / RATE, abs=0.01)

    clip[6 * RATE :] = other[6 * RATE : 8 * RATE]
    assert align_excerpt(filtered, comparison_audio(clip, RATE), 6000, 0.18) is None


def test_microphone_alignment_recovers_match_obscured_outside_speaker_band():
    reference = generated_track(7)
    start = round(8.37 * RATE)
    original = reference[start : start + 8 * RATE]
    band = butter(5, [350, 1800], fs=RATE, btype="bandpass", output="sos")
    audible = sosfilt(band, original)
    highpass = butter(8, 3900, fs=RATE, btype="highpass", output="sos")
    noise = sosfilt(highpass, np.random.default_rng(32).normal(size=len(audible)))
    query = audible + 5 * np.std(audible) / np.std(noise) * noise
    rough = start / RATE - 0.02
    assert align(reference, query, RATE, rough).correlation < 0.18
    result = align_microphone(reference, query, RATE, rough, 0.5, 0.18)
    assert result is not None
    assert result.offset == pytest.approx(start / RATE, abs=0.01)


def test_calibration_finds_output_delay():
    rng = np.random.default_rng(4)
    pattern = (rng.normal(0, 0.25, RATE // 3) * np.hanning(RATE // 3)).astype(np.float32)
    captured = rng.normal(0, 0.01, 3 * RATE).astype(np.float32)
    start = round((0.2 + 0.184) * RATE)
    captured[start : start + len(pattern)] -= pattern * 0.8
    calibration = estimate_latency(captured, pattern, RATE, 10.0, 10.2, 0.04)
    assert calibration.latency == pytest.approx(0.184, abs=0.001)
    assert calibration.stream_latency == 0.04


def test_start_and_drift_correction_are_sample_accurate():
    cursor = player._SampleCursor(48000, player.Position(3.0, 5.0), 0.03)
    # First output frame reaches the DAC 42 ms after a callback at t=10.
    assert cursor.next_block(10.042, 480, False) == (386016, 1)
    cursor.reference = player.Position(3.029, 5.0)
    assert cursor.next_block(10.052, 480, False) == (386496, 1)
    cursor.reference = player.Position(3.047, 5.0)
    assert cursor.next_block(10.062, 480, False) == (386976, 1.015)
    assert cursor.next_block(10.072, 480, False)[0] == pytest.approx(387463.2)
    for block in range(2, 315):
        cursor.next_block(10.062 + block / 100, 480, False)
    assert cursor.index == pytest.approx(389232 + 315 * 480)
    start, step = cursor.next_block(13.212, 480, False, advance=-0.01)
    assert start == pytest.approx(389232 + 315 * 480)
    assert step == 0.985


def test_pause_freezes_drift_correction_without_stopping_samples():
    cursor = player._SampleCursor(1000, player.Position(1, 0), 0.012)
    assert cursor.next_block(0, 100, False) == (1000, 1)
    cursor.reference = player.Position(1.08, 0)
    assert cursor.next_block(0.1, 100, False) == (1100, 1.015)
    assert cursor.next_block(0.2, 100, False, paused=True) == (1201.5, 1)
    assert cursor.next_block(0.3, 100, False, paused=True) == (1301.5, 1)
    cursor.reference = player.Position(1.08, 0)
    assert cursor.next_block(0.4, 100, False) == (1401.5, 1.015)


def test_output_catches_up_to_a_150_ms_delay_with_a_crossfade(monkeypatch):
    output = player.Playback.__new__(player.Playback)
    output.rate = 1000
    output.samples = np.linspace(0, 1, 1000, dtype=np.float32)[:, None]
    output.cursor = player._SampleCursor(1000, player.Position(0, 0), 0.012)
    output.adjustment = None
    output._fallback_latency = output._correction = 0
    clock = iter([0.0, 0.1])
    monkeypatch.setattr(player, "time", SimpleNamespace(perf_counter=lambda: next(clock)))
    timing = SimpleNamespace(outputBufferDacTime=0, currentTime=0)
    status = SimpleNamespace(output_underflow=False)
    block = np.empty((100, 1), dtype=np.float32)

    output._callback(block, len(block), timing, status)
    np.testing.assert_array_equal(block, output.samples[:100])
    output.cursor.reference = player.Position(0.15, 0)
    output._callback(block, len(block), timing, status)
    assert block[0, 0] == output.samples[100, 0]
    np.testing.assert_array_equal(block[7:], output.samples[257:350])


def test_incremental_build_cancel_and_cli(tmp_path, capsys):
    folder = tmp_path / "music"
    folder.mkdir()
    first, second = folder / "first.wav", folder / "second.wav"
    wavfile.write(first, RATE, generated_track(7))
    config = tmp_path / "settings.json"
    args = ["--config", str(config), "build-db", str(folder)]
    assert main(args) == 0
    assert "1 indexed" in capsys.readouterr().out
    settings = load_settings(config)
    assert build_library(folder, settings).unchanged == 1
    wavfile.write(second, RATE, generated_track(19))
    stop = Event()
    assert build_library(folder, settings, report=lambda _: stop.set(), stop=stop) is None
    with Database.open(settings.db_path) as db:
        assert db.connection.execute("SELECT count(*) FROM songs").fetchone() == (1,)
    first.unlink()
    result = build_library(folder, settings)
    assert (result.indexed, result.removed) == (1, 1)
    changed = replace(settings, fingerprint=replace(settings.fingerprint, hop=256))
    save_settings(config, changed)
    assert load_settings(config) == changed
    with Database.open(settings.db_path) as db, pytest.raises(ValueError, match="Rebuild"):
        db.check_settings(changed.fingerprint)
    assert build_library(folder, changed).indexed == 1


def test_listen_updates_reference_and_switches_songs(library, monkeypatch):
    folder, settings = library
    settings = replace(settings, drift_interval=1.25)
    stop = Event()
    streams = []
    reports = []
    clock = [time.perf_counter()]
    clips = iter(
        [
            ("Étage", 2.621),
            (None, 0),
            (None, 0),
            ("Other Track", 4.5),
            ("Étage", 9.137),
            ("Étage", None),
            ("Other Track", 3.25),
        ]
    )
    adjustment = player.TimingAdjustment()
    paused_at = None
    seek_started_at = None

    def capture(stop, report_level):
        nonlocal seek_started_at
        assert not adjustment.sync_paused
        item = next(clips, None)
        if item is None:
            stop.set()
            return None
        title, offset = item
        if title is None:
            assert len(streams) == 1 and not streams[0].closed
            return Recording(np.zeros(8 * RATE), clock[0] - 8)
        started_at = clock[0] - 8
        if offset == 9.137:
            seek_started_at = started_at
        elif offset is None:
            offset = 9.137 + started_at - seek_started_at
        samples = load_audio(folder / f"{title}.wav", RATE)
        start = round(offset * RATE)
        recorded = Recording(samples[start : start + 8 * RATE], started_at)
        return recorded

    class SimulatedPlayback:
        def __init__(self, song, reference, settings, *, input_device, adjustment):
            assert input_device == 2
            self.song = song
            self.cursor = player._SampleCursor(RATE, reference, settings.correction_threshold)
            self.done = Event()
            self.closed = False
            streams.append(self)

        def close(self):
            self.closed = True

    def open_microphone(seconds, rate, device):
        assert device == 2
        return nullcontext(SimpleNamespace(read=capture))

    def wait(seconds):
        clock[0] += seconds
        if adjustment.sync_paused and clock[0] - paused_at >= 1:
            assert len(streams) == 1 and not streams[0].closed
            assert streams[0].cursor.reference.seconds == pytest.approx(2.621, abs=0.01)
            adjustment.sync_revision += 1

    def align_microphone(reference, query, sample_rate, rough_offset, window, min_correlation):
        nonlocal paused_at
        if streams and paused_at is None:
            paused_at = clock[0]
            adjustment.sync_revision += 1
        return original_align(reference, query, sample_rate, rough_offset, window, min_correlation)

    original_align = player.align_microphone
    monkeypatch.setattr(stop, "wait", wait)
    monkeypatch.setattr(player, "RollingCapture", open_microphone)
    monkeypatch.setattr(player, "Playback", SimulatedPlayback)
    monkeypatch.setattr(player, "align_microphone", align_microphone)
    monkeypatch.setattr(player.time, "perf_counter", lambda: clock[0])
    player.listen(settings, stop, reports.append, input_device=2, adjustment=adjustment)
    assert [stream.song.title for stream in streams] == ["Étage", "Other Track"]
    assert streams[0].cursor.reference.at > seek_started_at
    assert streams[0].cursor.reference.estimate(seek_started_at) == pytest.approx(9.137, abs=0.01)
    assert streams[1].cursor.reference.seconds == pytest.approx(3.25, abs=0.01)
    assert all(stream.closed for stream in streams)
    assert any(status.message == "Playing · checking sync" for status in reports)
    assert any(status.message == "Sync paused · playing" for status in reports)
