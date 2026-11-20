"""v15 regression tests & benchmarks: recognition, version matching, chorus ties, & bounded recovery."""

from __future__ import annotations

import importlib.util
import sys
import time
import tracemalloc
from pathlib import Path
from threading import Event
from unittest.mock import patch

import numpy as np
from scipy.io import wavfile
from scipy.signal import resample_poly

from songsync import align, config, online, versioning
from songsync.audio_io import Recording
from songsync.database import Database, build_library
from songsync.recognize import recognize_with_report

RATE = 11025


def _load_embedded_downloader():
    import types

    if "yt_dlp" not in sys.modules:
        yt_dlp = types.ModuleType("yt_dlp")
        yt_dlp.YoutubeDL = object
        utils = types.ModuleType("yt_dlp.utils")
        utils.DownloadError = RuntimeError
        utils.match_filter_func = lambda _expr: lambda _info, incomplete=False: None
        sys.modules["yt_dlp"] = yt_dlp
        sys.modules["yt_dlp.utils"] = utils
    path = Path(__file__).resolve().parents[1] / "android" / "embedded_downloader.py"
    spec = importlib.util.spec_from_file_location("android_embedded_downloader", path)
    module = importlib.util.module_from_spec(spec)
    sys.modules["android_embedded_downloader"] = module
    assert spec and spec.loader
    spec.loader.exec_module(module)
    return module


def _song_audio(seed: int, duration_s: float = 30.0) -> np.ndarray:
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


def test_mazhai_vara_version_matching_and_incompatible_rejection(tmp_path: Path) -> None:
    """Mazhai Vara: distinguish Studio vs Extended Intro vs Movie Cut vs Slowed vs Live."""
    studio = _song_audio(101, 28.0)
    intro_tail = _song_audio(102, 16.0)
    extended_intro = np.concatenate([intro_tail, studio])

    dialogue_gap = _song_audio(103, 3.0)
    movie_cut = np.concatenate([studio[: 9 * RATE], dialogue_gap, studio[9 * RATE :]])

    slowed = resample_poly(studio, 100, 88).astype(np.float32)
    live = _song_audio(104, 28.0)

    # Playing 6s from the Studio master (6s..12s, spanning across 9s split where movie_cut inserts 3s gap)
    mic_query = studio[6 * RATE : 12 * RATE]

    # Case A: Extended intro vs Movie cut vs Slowed vs Live
    candidates = [
        versioning.VersionCandidate(
            "live_v", "Mazhai Vara (Live Concert)", live, versioning.VersionKind.LIVE
        ),
        versioning.VersionCandidate(
            "movie_v",
            "Mazhai Vara (Movie Version)",
            movie_cut,
            versioning.VersionKind.MOVIE_VERSION,
        ),
        versioning.VersionCandidate(
            "slow_v", "Mazhai Vara (Slowed + Reverb)", slowed, versioning.VersionKind.SLOWED_SPED_UP
        ),
        versioning.VersionCandidate(
            "ext_v",
            "Mazhai Vara (Extended Intro)",
            extended_intro,
            versioning.VersionKind.EXTENDED_INTRO,
            rough_offset_s=6.0,
        ),
    ]
    res = versioning.select_best_version(
        mic_query, candidates, RATE, expected_title="Mazhai Vara", min_correlation=0.25
    )
    assert res.status == "VERIFIED"
    assert res.selected is not None and res.selected.identifier == "ext_v"
    assert res.verification is not None and res.verification.offset_s is not None
    # Query at 6s in studio corresponds to 16 + 6 = 22s inside extended_intro
    assert abs(res.verification.offset_s - 22.0) <= 0.05
    rej_map = dict(res.rejected)
    assert "live_v" in rej_map
    assert "movie_v" in rej_map
    assert "slow_v" in rej_map

    # Case B: Slowed-only check explicitly reports VERSION_MISMATCH_TEMPO (never false synced)
    slow_ver = versioning.verify_version_audio(
        slowed, mic_query, RATE, version_kind=versioning.VersionKind.UNKNOWN, min_correlation=0.25
    )
    assert not slow_ver.compatible and slow_ver.status == "VERSION_MISMATCH_TEMPO"


def test_marana_mass_reference_validation_and_live_link_rejection(tmp_path: Path) -> None:
    """Marana Mass: reject unrelated live/stage videos via metadata + audio validation."""
    ed = _load_embedded_downloader()
    entries = [
        {
            "id": "live1111111",
            "title": "Marana Mass - Stage Performance Live at Audio Launch",
            "channel": "Concert Hits",
            "duration": 240,
        },
        {
            "id": "slow2222222",
            "title": "Marana Mass (Slowed Reverb) - Petta",
            "channel": "Chill Vibes",
            "duration": 210,
        },
        {
            "id": "studio33333",
            "title": 'Marana Mass (From "Petta") - Anirudh Ravichander, S.P. Balasubrahmanyam',
            "channel": "SonyMusicSouthVEVO",
            "channel_is_verified": True,
            "duration": 216,
        },
    ]
    ranked_android = ed.ranked_videos(
        'Marana Mass (From "Petta")', "Anirudh Ravichander & SPB", entries
    )
    assert ranked_android == ["https://www.youtube.com/watch?v=studio33333"]

    ranked_py = online._rank_videos(
        online.DiscoveredTrack(
            'Marana Mass (From "Petta")', "Anirudh Ravichander, S.P. Balasubrahmanyam", None
        ),
        entries,
    )
    assert ranked_py == ["https://www.youtube.com/watch?v=studio33333"]

    # Audio-level validation rejects an unrelated live stream even if title sneaks past metadata
    studio_audio = _song_audio(201, 25.0)
    live_audio = _song_audio(202, 25.0)
    mic = studio_audio[5 * RATE : 11 * RATE]
    live_ver = versioning.verify_version_audio(
        live_audio, mic, RATE, version_kind=versioning.VersionKind.UNKNOWN
    )
    assert not live_ver.compatible


def test_boomi_enna_suthude_transliteration_and_metadata_ranking() -> None:
    """Boomi Enna Suthude: romanized spelling Suthude vs Suthudhe & Osthe vs Osthi match."""
    ed = _load_embedded_downloader()
    entries = [
        {
            "id": "wrong111111",
            "title": "Boomi Enna Suthudhe Cover Version",
            "channel": "Random Singer",
            "duration": 220,
        },
        {
            "id": "valid222222",
            "title": "Ethir Neechal - Boomi Enna Suthudhe Official Audio | Anirudh Ravichander",
            "channel": "Sony Music South",
            "channel_is_verified": True,
            "duration": 255,
        },
    ]
    ranked = ed.ranked_videos(
        'Boomi Enna Suthude (From "Ethir Neechal")', "Anirudh Ravichander", entries
    )
    assert ranked == ["https://www.youtube.com/watch?v=valid222222"]


def test_neduvaali_intro_offset_and_local_boys_repeated_chorus_resolution(tmp_path: Path) -> None:
    """Neduvaali (+16s video bumper) and Local Boys (identical chorus loop + unique verse)."""
    folder = tmp_path / "lib"
    folder.mkdir()
    base = _song_audio(301, 30.0)
    # Local Boys fixture: make Chorus 1 (5s..10s) identical to Chorus 2 (17s..22s), unique after 22s
    chorus = base[5 * RATE : 10 * RATE].copy()
    local_boys_track = base.copy()
    local_boys_track[17 * RATE : 22 * RATE] = chorus

    # Neduvaali fixture with 15s intro bumper before song audio
    neduvaali_track = np.concatenate([_song_audio(302, 15.0), _song_audio(303, 25.0)])

    wavfile.write(folder / "Local Boys.wav", RATE, local_boys_track)
    wavfile.write(folder / "Neduvaali.wav", RATE, neduvaali_track)
    settings = config.Settings(db_path=tmp_path / "idx.db", query_seconds=4.0, alignment_window=1.0)
    build_library(folder, settings, report=lambda _: None)

    with Database.open(settings.db_path) as db:
        # Local Boys query right inside repeated Chorus 2 (17s..22s): song identity MUST succeed!
        mic_chorus = local_boys_track[17 * RATE : 22 * RATE]
        rep = recognize_with_report(mic_chorus, db, settings)
        assert rep.match is not None and rep.match.song.title == "Local Boys"
        assert rep.match.position_ambiguous

        # align_candidates finds BOTH occurrences instead of failing null; next slice into verse resolves 17s!
        cands = align.align_candidates(local_boys_track, mic_chorus, RATE, min_correlation=0.25)
        assert len(cands) >= 2
        mic_next = local_boys_track[19 * RATE : 24 * RATE]
        resolved = align.disambiguate_candidates(
            local_boys_track, mic_next, RATE, cands, delta_s=2.0, min_correlation=0.25
        )
        assert resolved is not None and abs(resolved.offset - 19.0) <= 0.05

        # Neduvaali shifted bumper check
        nedu_mic = neduvaali_track[17 * RATE : 23 * RATE]
        rep_n = recognize_with_report(nedu_mic, db, settings)
        assert rep_n.match is not None and rep_n.match.song.title == "Neduvaali"
        assert abs(rep_n.match.offset - 17.0) <= 0.25


def test_oh_baby_girl_adaptive_shifted_window_timeout_retry_and_silence(tmp_path: Path) -> None:
    """Oh Baby Girl: noisy intro rescued by shifted window; unknown/timeout/rapid-retry/silence never hang."""
    stop = Event()
    rate = 8000
    fake_track = online.DiscoveredTrack("Oh Baby Girl", "Harris Jayaraj", None, key="777")

    # 1. Noisy 0..2s intro spoils early 2s/4s/6s clips, rescued on 8s trailing shifted window
    def read_with_noisy_intro(seconds: float) -> Recording:
        rng = np.random.default_rng(1)
        samples = rng.normal(0.0, 0.05, size=int(seconds * rate)).astype(np.float32)
        return Recording(samples=samples, started_at=10.0)

    calls: list[int] = []

    def fake_recognize_details(rec: Recording, *_args, **_kwargs):
        calls.append(len(rec.samples))
        # Succeed when trailing shifted slice is used (6s = 48000 after 2s noisy intro trimmed at sec=8)
        if len(rec.samples) == 6 * rate and len(calls) >= 4:
            return online.Recognition(fake_track, 1, 0.0, 0.0, True)
        return None

    with patch("songsync.online.recognize_online_details", side_effect=fake_recognize_details):
        out = online.recognize_online_bounded(
            read_with_noisy_intro, rate, Path("python"), stop, attempt_id=10, max_budget_s=10.0
        )
    assert out.status == online.RecognitionStatus.MATCHED and out.track == fake_track

    # 2. Unknown recording exits cleanly with NO_MATCH without hanging
    with patch("songsync.online.recognize_online_details", return_value=None):
        unk = online.recognize_online_bounded(
            read_with_noisy_intro,
            rate,
            Path("python"),
            stop,
            attempt_id=11,
            max_budget_s=10.0,
            max_retries=3,
        )
    assert unk.status == online.RecognitionStatus.NO_MATCH
    assert unk.retry_count == 3

    # 3. Recognition timeout exits within budget without leaking state
    clock_t = [0.0]

    def slow_recognize(*_args, **_kwargs):
        clock_t[0] += 3.5
        return None

    with (
        patch("songsync.online.time.monotonic", side_effect=lambda: clock_t[0]),
        patch("songsync.online.recognize_online_details", side_effect=slow_recognize),
    ):
        timed_out = online.recognize_online_bounded(
            read_with_noisy_intro, rate, Path("python"), stop, attempt_id=12, max_budget_s=6.0
        )
    assert timed_out.status == online.RecognitionStatus.TIMEOUT

    # 4. Silent microphone never invents a song match
    silent = online.recognize_online_bounded(
        lambda s: Recording(samples=np.zeros(int(s * rate), dtype=np.float32), started_at=0.0),
        rate,
        Path("python"),
        stop,
        attempt_id=13,
        max_budget_s=5.0,
        max_retries=2,
    )
    assert silent.status == online.RecognitionStatus.POOR_AUDIO
    assert silent.track is None

    # 5. Ambiguous two conflicting low-confidence tracks exits AMBIGUOUS, never false MATCHED
    t1 = online.DiscoveredTrack("Track One", "Artist A", None, key="1")
    t2 = online.DiscoveredTrack("Track Two", "Artist B", None, key="2")
    responses = iter(
        [
            online.Recognition(t1, 1, 0.02, 0.0, False),
            online.Recognition(t2, 1, 0.02, 0.0, False),
        ]
    )
    with patch(
        "songsync.online.recognize_online_details", side_effect=lambda *a, **k: next(responses)
    ):
        ambig = online.recognize_online_bounded(
            read_with_noisy_intro,
            rate,
            Path("python"),
            stop,
            attempt_id=14,
            max_budget_s=10.0,
            max_retries=2,
        )
    assert ambig.status == online.RecognitionStatus.AMBIGUOUS
    assert ambig.track is None


def test_v15_catalog_multiversion_and_benchmarks(tmp_path: Path) -> None:
    """Two indexed versions of the same song compete via audio verification; measure v15 metrics."""
    folder = tmp_path / "catalog"
    folder.mkdir()
    studio = _song_audio(401, 24.0)
    ext = np.concatenate([_song_audio(402, 10.0), studio])
    other = _song_audio(403, 24.0)

    wavfile.write(folder / "Mazhai Vara (Official Audio).wav", RATE, studio)
    wavfile.write(folder / "Mazhai Vara (Extended Intro).wav", RATE, ext)
    wavfile.write(folder / "Unrelated Track.wav", RATE, other)

    settings = config.Settings(db_path=tmp_path / "catalog.db")
    res = build_library(folder, settings, report=lambda _: None)
    assert res.indexed == 3

    tracemalloc.start()
    latencies_ms: list[float] = []
    id_ok = 0
    ver_ok = 0
    pos_errs_ms: list[float] = []
    false_ids = 0

    with Database.open(settings.db_path) as db:
        found_versions = db.versions_for_song('Mazhai Vara (From "Movie")')
        assert len(found_versions) == 2

        for offset_s in (4.0, 9.0, 14.0):
            q = studio[round(offset_s * RATE) : round((offset_s + 6.0) * RATE)]
            t0 = time.perf_counter()
            rep = recognize_with_report(q, db, settings)
            assert rep.match is not None
            id_ok += 1
            ver = versioning.verify_version_audio(
                studio, q, RATE, version_kind=versioning.VersionKind.STUDIO
            )
            latencies_ms.append((time.perf_counter() - t0) * 1000.0)
            if ver.compatible and ver.offset_s is not None:
                ver_ok += 1
                pos_errs_ms.append(abs(ver.offset_s - offset_s) * 1000.0)

        # Unknown track negative check
        unk_rep = recognize_with_report(_song_audio(999, 6.0), db, settings)
        if unk_rep.match is not None:
            false_ids += 1

    _, peak_bytes = tracemalloc.get_traced_memory()
    tracemalloc.stop()
    latencies_ms.sort()
    p50 = latencies_ms[len(latencies_ms) // 2]
    p95 = latencies_ms[-1]
    print(
        f"V15_BENCHMARK id_rate={id_ok}/3 ver_rate={ver_ok}/3 false_id={false_ids} "
        f"median_ms={p50:.1f} p95_ms={p95:.1f} max_pos_err_ms={max(pos_errs_ms):.1f} "
        f"peak_mem_kb={peak_bytes / 1024:.0f}"
    )
    assert id_ok == 3 and ver_ok == 3 and false_ids == 0 and max(pos_errs_ms) <= 25.0
