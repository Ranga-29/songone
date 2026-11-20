"""Comprehensive v14 regression, verification, drift-recovery, and SNR benchmarks."""

from __future__ import annotations

import json
from pathlib import Path
from threading import Event
from unittest.mock import patch

import numpy as np
from scipy.io import wavfile

from songsync import config, diagnostics, online, player, sync_state
from songsync.audio_io import Recording
from songsync.database import Database, build_library
from songsync.recognize import recognize_with_report

RATE = 11025


def _song_audio(seed: int, duration_s: float = 28.0) -> np.ndarray:
    rng = np.random.default_rng(seed)
    total = int(duration_s * RATE)
    track = np.zeros(total, dtype=np.float32)
    t_all = np.arange(total, dtype=np.float32) / RATE
    for _ in range(int(duration_s * 14)):
        start = int(rng.integers(0, max(1, total - RATE // 2)))
        length = int((0.08 + float(rng.random()) * 0.25) * RATE)
        freq = 240.0 + float(rng.random()) * 1600.0
        amp = 0.08 + float(rng.random()) * 0.14
        t = np.arange(length, dtype=np.float32) / RATE
        env = 0.5 * (1.0 - np.cos(2.0 * np.pi * np.arange(length, dtype=np.float32) / length))
        track[start : start + length] += (
            amp
            * env
            * (
                np.sin(2 * np.pi * freq * t)
                + 0.45 * np.sin(2 * np.pi * min(2600.0, 2.0 * freq) * t)
            )
        )
    track += 0.03 * np.sin(2 * np.pi * 110.0 * t_all)
    peak = float(np.max(np.abs(track)))
    if peak > 0:
        track = (track / peak * 0.7).astype(np.float32)
    return track


class _Clock:
    def __init__(self, start: float = 100.0) -> None:
        self.now = start

    def __call__(self) -> float:
        return self.now

    def advance(self, delta_s: float) -> float:
        self.now += delta_s
        return self.now


class _Capture:
    def __init__(self, source_samples: np.ndarray, clock: _Clock) -> None:
        self.source = source_samples
        self.clock = clock
        self.offset_s = 0.0
        self.paused = False
        self.pause_sample = 0
        self.mode = "track"
        self.scale = 1.0
        self.noise_std = 0.0
        self.rng = np.random.default_rng(17)

    def set_delay_ms(self, delay_ms: float) -> None:
        self.offset_s -= delay_ms / 1000.0

    def pause_source(self) -> None:
        if not self.paused:
            at_s = self.clock.now - 100.0 + self.offset_s
            self.pause_sample = max(0, min(len(self.source) - 1, int(at_s * RATE)))
            self.paused = True

    def resume_source(self) -> None:
        if self.paused:
            self.offset_s = (self.pause_sample / RATE) - (self.clock.now - 100.0)
            self.paused = False

    def read_recording(self, duration: float, sample_rate: int = RATE) -> Recording:
        n = int(round(duration * sample_rate))
        started_at = self.clock.now - duration
        if self.mode == "silence" or self.paused:
            samples = np.zeros(n, dtype=np.float32)
        elif self.mode == "white_noise":
            samples = self.rng.normal(0.0, max(self.noise_std, 0.02), size=n).astype(np.float32)
        else:
            end_s = (self.clock.now - 100.0) + self.offset_s
            end_idx = int(round(end_s * RATE))
            start_idx = max(0, end_idx - n)
            if start_idx + n > len(self.source):
                samples = np.zeros(n, dtype=np.float32)
                avail = max(0, len(self.source) - start_idx)
                if avail > 0:
                    samples[:avail] = self.source[start_idx : start_idx + avail]
            else:
                samples = self.source[start_idx : start_idx + n].copy()
            samples = samples * float(self.scale)
            if self.noise_std > 0:
                noise = self.rng.normal(0.0, self.noise_std, size=n).astype(np.float32)
                samples = (samples + noise).astype(np.float32)
        return Recording(samples=samples, started_at=started_at)


class _Player:
    def __init__(self, clock: _Clock, *, supports_seek: bool = True) -> None:
        self.clock = clock
        self.supports_seek = supports_seek
        self.started_at = 0.0
        self.base_pos = 0.0
        self.playing = False

    def start(self, position: float) -> None:
        self.started_at = self.clock.now
        self.base_pos = float(position)
        self.playing = True

    def seek(self, position: float) -> bool:
        if not self.supports_seek:
            return False
        self.base_pos = float(position)
        self.started_at = self.clock.now
        return True

    def position(self) -> float:
        return self.base_pos + (self.clock.now - self.started_at) if self.playing else 0.0


def _build_fixture(tmp_path: Path, *, seed: int = 11) -> tuple[np.ndarray, object, config.Settings]:
    folder = tmp_path / f"music_{seed}"
    folder.mkdir(parents=True, exist_ok=True)
    track = _song_audio(seed, 30.0)
    wavfile.write(folder / "Fixture Track.wav", RATE, track)
    settings = config.Settings(
        db_path=tmp_path / f"index_{seed}.db",
        query_seconds=4.0,
        drift_interval=1.25,
        sync_tolerance_ms=80.0,
        drift_trigger_ms=120.0,
        verification_observations=2,
        correction_cooldown_s=1.5,
        max_verified_age_s=4.0,
        fast_check_interval_s=0.45,
        stable_check_interval_s=1.25,
        silence_check_interval_s=2.5,
    )
    res = build_library(folder, settings, report=lambda _: None)
    assert res.indexed == 1
    with Database.open(settings.db_path) as db:
        song = db.song(1)
    assert song is not None
    return track, song, settings


def test_normal_synced_requires_mandatory_verification_and_locks(tmp_path: Path) -> None:
    track, song, settings = _build_fixture(tmp_path, seed=11)
    clock = _Clock(100.0)
    cap = _Capture(track, clock)
    out = _Player(clock)
    clock.advance(6.0)

    out.start(6.0)
    sm = sync_state.SyncStateMachine(
        sync_tolerance_ms=settings.sync_tolerance_ms,
        drift_trigger_ms=settings.drift_trigger_ms,
        verification_observations=settings.verification_observations,
        max_verified_age_s=settings.max_verified_age_s,
    )
    sm.on_playback_started(song.title, clock.now, live_link=True)
    assert sm.state == sync_state.SyncState.VERIFYING

    clock.advance(0.45)
    rec1 = cap.read_recording(3.0)
    al1 = player._track_position(track, rec1, player.Position(out.position(), clock.now), settings)
    assert al1 is not None
    q1 = sync_state.evaluate_signal_quality(rec1.samples, RATE)
    err1 = sync_state.compute_alignment_error_ms(al1.offset + 3.0, out.position())
    sm.observe_match(
        now=clock.now,
        track_id=song.title,
        alignment_error_ms=err1,
        id_confidence=1.0,
        alignment_confidence=al1.correlation,
        signal_quality=q1,
    )
    assert sm.state == sync_state.SyncState.VERIFYING

    clock.advance(0.45)
    rec2 = cap.read_recording(3.0)
    al2 = player._track_position(track, rec2, player.Position(out.position(), clock.now), settings)
    assert al2 is not None
    q2 = sync_state.evaluate_signal_quality(rec2.samples, RATE)
    err2 = sync_state.compute_alignment_error_ms(al2.offset + 3.0, out.position())
    sm.observe_match(
        now=clock.now,
        track_id=song.title,
        alignment_error_ms=err2,
        id_confidence=1.0,
        alignment_confidence=al2.correlation,
        signal_quality=q2,
    )
    assert sm.state == sync_state.SyncState.SYNCED
    assert sm.verification_status == sync_state.VerificationStatus.VERIFIED_SYNCED
    print(f"V14_BENCHMARK normal_verify_ms={(clock.now - 106.0) * 1000:.0f} err_ms={err2:+.1f}")


def test_delay_offsets_100ms_to_2000ms_recover_automatically(tmp_path: Path) -> None:
    track, song, settings = _build_fixture(tmp_path, seed=19)
    results = []
    for delay_ms in (100.0, 250.0, 500.0, 1000.0, 2000.0):
        clock = _Clock(100.0)
        cap = _Capture(track, clock)
        out = _Player(clock)
        clock.advance(8.0)
        out.start(8.0)
        sm = sync_state.SyncStateMachine(
            sync_tolerance_ms=settings.sync_tolerance_ms,
            drift_trigger_ms=settings.drift_trigger_ms,
            verification_observations=settings.verification_observations,
        )
        sm.on_playback_started(song.title, clock.now, live_link=True)
        for _ in range(2):
            clock.advance(0.45)
            rec = cap.read_recording(3.0)
            al = player._track_position(
                track, rec, player.Position(out.position(), clock.now), settings
            )
            assert al is not None
            err = sync_state.compute_alignment_error_ms(al.offset + 3.0, out.position())
            q = sync_state.evaluate_signal_quality(rec.samples, RATE)
            sm.observe_match(
                now=clock.now,
                track_id=song.title,
                alignment_error_ms=err,
                id_confidence=1.0,
                alignment_confidence=al.correlation,
                signal_quality=q,
            )
        assert sm.state == sync_state.SyncState.SYNCED

        t_inject = clock.now
        cap.set_delay_ms(delay_ms)
        clock.advance(settings.stable_check_interval_s)
        rec_d = cap.read_recording(5.0)
        al_d = player._track_position(
            track,
            rec_d,
            player.Position(out.position(), clock.now),
            settings,
            wide=True,
        )
        assert al_d is not None, f"Failed local wide tracking at delay={delay_ms}ms"
        obs_end_s = al_d.offset + 5.0
        align_err = sync_state.compute_alignment_error_ms(obs_end_s, out.position())
        assert abs(abs(align_err) - delay_ms) <= 35.0, f"expected ~-{delay_ms}ms, got {align_err}"
        assert align_err < 0.0
        detect_ms = (clock.now - t_inject) * 1000.0

        assert sm.can_correct(clock.now, align_err)
        assert out.seek(obs_end_s)
        sm.record_correction(clock.now, align_err, large_seek=abs(align_err) >= 250.0)
        interval = sm.next_interval_s(has_playback=True, max_interval_s=settings.drift_interval)
        assert interval == settings.fast_check_interval_s

        for _ in range(2):
            clock.advance(
                sm.next_interval_s(has_playback=True, max_interval_s=settings.drift_interval)
            )
            rec_r = cap.read_recording(3.0)
            al_r = player._track_position(
                track, rec_r, player.Position(out.position(), clock.now), settings
            )
            assert al_r is not None
            post_err = sync_state.compute_alignment_error_ms(al_r.offset + 3.0, out.position())
            q_r = sync_state.evaluate_signal_quality(rec_r.samples, RATE)
            sm.observe_match(
                now=clock.now,
                track_id=song.title,
                alignment_error_ms=post_err,
                id_confidence=1.0,
                alignment_confidence=al_r.correlation,
                signal_quality=q_r,
            )
        assert sm.state == sync_state.SyncState.SYNCED
        assert sm.last_alignment_error_ms is not None and abs(sm.last_alignment_error_ms) <= 25.0
        recover_ms = (clock.now - t_inject) * 1000.0
        results.append((delay_ms, detect_ms, recover_ms, sm.last_alignment_error_ms))
    for delay_ms, detect_ms, recover_ms, residual in results:
        print(
            f"V14_BENCHMARK offset_ms={delay_ms:.0f} detect_ms={detect_ms:.0f} "
            f"recover_ms={recover_ms:.0f} residual_ms={residual:+.1f}"
        )


def test_source_pause_and_resume_with_listen_loop(tmp_path: Path) -> None:
    track, song, settings = _build_fixture(tmp_path, seed=23)
    clock = _Clock(100.0)
    cap = _Capture(track, clock)
    stop = Event()
    statuses: list[player.Status] = []

    class FakeMic:
        def __init__(self, *_args, **_kwargs) -> None:
            self.level = 0.05

        def __enter__(self):
            return self

        def __exit__(self, *_args) -> None:
            return None

        def read_window(self, seconds, _stop, _lvl=None, *, min_started_at=None):
            clock.advance(0.1)
            return cap.read_recording(seconds)

        def snapshot(self, seconds):
            return cap.read_recording(seconds)

        def read(self, _stop, _lvl=None):
            clock.advance(settings.query_seconds)
            return cap.read_recording(settings.query_seconds)

        def close(self) -> None:
            return None

    class FakePlayback:
        def __init__(self, song_obj, position, *_args, **_kwargs) -> None:
            self.song = song_obj
            self.started_at = clock.now
            self.base_pos = position.seconds
            self.done = Event()
            self.cursor = type(
                "Cursor",
                (),
                {
                    "position": position,
                    "reference": position,
                    "paused": False,
                    "underflows": 0,
                    "jumps": 0,
                },
            )()
            self.source_paused = False

        def pause(self) -> None:
            self.source_paused = True

        def resume(self, position=None) -> None:
            self.source_paused = False
            if position is not None:
                self.base_pos = position.seconds
                self.started_at = clock.now
                self.cursor.reference = position

        def __enter__(self):
            return self

        def __exit__(self, *_args) -> None:
            return None

        def update(self, new_pos, **_kwargs) -> None:
            self.base_pos = new_pos.seconds
            self.started_at = clock.now
            self.cursor.reference = new_pos
            self.cursor.position = new_pos
            self.source_paused = False

        def pause_source(self) -> None:
            self.source_paused = True

        def flush_if_behind(self) -> None:
            return None

        def close(self) -> None:
            return None

        @property
        def finished(self) -> bool:
            return stop.is_set()

    clock.advance(7.0)
    wait_calls = 0

    def fake_wait(delay: float = 0.0) -> bool:
        nonlocal wait_calls
        wait_calls += 1
        clock.advance(delay)
        if wait_calls == 6:
            cap.pause_source()
        elif wait_calls == 14:
            cap.resume_source()
        elif wait_calls >= 24:
            stop.set()
        return stop.is_set()

    with (
        patch("songsync.player.RollingCapture", FakeMic),
        patch("songsync.player.Playback", FakePlayback),
        patch("songsync.player.time.perf_counter", side_effect=clock),
        patch.object(stop, "wait", side_effect=fake_wait),
    ):
        player.listen(
            settings,
            stop,
            statuses.append,
            find_audio=lambda _rec: song,
        )

    assert any(st.state == sync_state.SyncState.SYNCED for st in statuses)
    assert any("paused" in st.message.lower() for st in statuses)
    assert statuses[-1].state == sync_state.SyncState.SYNCED
    print(f"V14_BENCHMARK pause_resume_statuses={len(statuses)}")


def test_different_song_and_noise_rejected(tmp_path: Path) -> None:
    _, song_a, settings = _build_fixture(tmp_path, seed=31)
    track_b = _song_audio(99, 24.0)
    clock = _Clock(100.0)
    cap_b = _Capture(track_b, clock)
    clock.advance(8.0)

    with Database.open(settings.db_path) as db:
        rep_b = recognize_with_report(cap_b.read_recording(6.0).samples, db, settings)
        assert rep_b.match is None

        cap_b.mode = "silence"
        rep_s = recognize_with_report(cap_b.read_recording(4.0).samples, db, settings)
        assert rep_s.match is None
        assert rep_s.rejection_reason == "silence"

        cap_b.mode = "white_noise"
        rep_n = recognize_with_report(cap_b.read_recording(4.0).samples, db, settings)
        assert rep_n.match is None
        assert rep_n.rejection_reason == "low_snr_flat_noise"

    assert not online.is_confident_match(6000, 0, 0.0, 0.0)


def test_low_volume_signal_benchmarks_with_and_without_noise(tmp_path: Path) -> None:
    track, song, settings = _build_fixture(tmp_path, seed=37)
    clock = _Clock(100.0)
    cap = _Capture(track, clock)
    clock.advance(8.0)

    with Database.open(settings.db_path) as db:
        levels = ((0.05, 0.0), (0.01, 0.0), (0.004, 0.0), (0.02, 0.0005), (0.02, 0.001))
        for scale, noise_std in levels:
            cap.scale = scale
            cap.noise_std = noise_std
            rec = cap.read_recording(6.0)
            q = sync_state.evaluate_signal_quality(rec.samples, RATE)
            rep = recognize_with_report(rec.samples, db, settings)
            assert q.usable
            assert rep.match is not None and rep.match.song.title == song.title
            assert abs(rep.match.offset - 2.0) <= 0.05
            err_ms = (rep.match.offset - 2.0) * 1000.0
            print(
                f"V14_BENCHMARK low_vol scale={scale} noise={noise_std} rms={q.rms:.5f} "
                f"snr_db={q.snr_db:.1f} conf={rep.match.confidence:.3f} offset_err_ms={err_ms:+.1f}"
            )


def test_marana_mass_live_link_and_out_of_sync_never_show_synced() -> None:
    sm = sync_state.SyncStateMachine()
    sm.on_playback_started("Marana Mass (Live Link)", 100.0, live_link=True)
    assert sm.state != sync_state.SyncState.SYNCED
    assert sm.verification_status == sync_state.VerificationStatus.UNVERIFIED_SYNC

    sm.observe_miss(now=101.0, quiet=False, verification_unavailable=True)
    assert sm.verification_status == sync_state.VerificationStatus.VERIFICATION_UNAVAILABLE
    assert sm.state != sync_state.SyncState.SYNCED

    sm.observe_match(
        now=102.0,
        track_id="Marana Mass",
        alignment_error_ms=650.0,
        id_confidence=0.95,
        alignment_confidence=0.88,
        signal_quality=sync_state.SignalQuality(0.05, -26.0, 0.005, 18.0, 0.35, True, False),
    )
    assert sm.state == sync_state.SyncState.DRIFT_DETECTED
    assert sm.verification_status != sync_state.VerificationStatus.VERIFIED_SYNCED


def test_overlapping_attempts_and_structured_logs(tmp_path: Path) -> None:
    sm = sync_state.SyncStateMachine()
    a1 = sm.next_attempt()
    a2 = sm.next_attempt()
    assert a1 != a2 and a2 == sm.attempt_id

    sm.record_correction(100.0, 200.0, large_seek=False)
    assert not sm.can_correct(100.5, -140.0)
    assert sm.can_correct(101.6, -140.0)

    log = diagnostics.SessionLog(
        tmp_path / "logs",
        RATE,
        on_error=lambda _: None,
        allow_audio_clips=False,
    )
    log.log_structured(
        "STATE_CHANGE",
        attempt_id=a2,
        current_state="VERIFYING",
        previous_state="IDENTIFYING",
        track_id="Song X",
        measured_offset_ms=150.0,
        confidence={"id_confidence": 0.91, "alignment_confidence": 0.84},
        reason="initial_verify",
        deduplicate=True,
    )
    log.log_structured(
        "STATE_CHANGE",
        attempt_id=a2,
        current_state="VERIFYING",
        previous_state="IDENTIFYING",
        track_id="Song X",
        measured_offset_ms=152.0,
        reason="initial_verify",
        deduplicate=True,
    )
    events = [
        json.loads(line)
        for line in (log._folder / "events.jsonl").read_text(encoding="utf-8").splitlines()
    ]
    assert len(events) == 1
    assert events[0]["attempt_id"] == a2
    assert "clip_b64" not in events[0]
    assert "VERIFYING" in events[0]["summary"]
