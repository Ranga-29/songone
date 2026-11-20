import json
from contextlib import nullcontext
from threading import Event
from types import SimpleNamespace

import numpy as np
import pytest
from scipy.io.wavfile import write
from scipy.signal import butter, sosfilt
from test_pipeline import RATE, generated_track

from songsync import online, player
from songsync.audio_io import AudioError, Recording, load_audio
from songsync.config import Settings
from songsync.database import Song
from songsync.diagnostics import SessionLog
from songsync.online import (
    DiscoveredTrack,
    Recognition,
    _rank_videos,
    _select_video,
    fetch_mp3_parallel,
    find_videos,
    is_confident_match,
    recognize_online_progressive,
    video_url,
)


def test_online_candidate_is_verified_against_a_fresh_clip(tmp_path, monkeypatch):
    path = tmp_path / "track.wav"
    write(path, RATE, generated_track(7))
    samples = load_audio(path, RATE)
    query = samples[8 * RATE : 16 * RATE]
    # Strong in-band background noise masks the match in a whole-track waveform search.
    band = butter(3, [260, 2000], btype="bandpass", fs=RATE, output="sos")
    noise = sosfilt(band, np.random.default_rng(39).normal(size=len(query)))
    noisy = (query + noise * (4 * query.std() / noise.std())).astype(np.float32)
    clips = iter([Recording(samples[: 8 * RATE], 10), Recording(noisy, 18)])
    microphone = SimpleNamespace(read=lambda *_: next(clips))
    monkeypatch.setattr(player, "RollingCapture", lambda *_: nullcontext(microphone))
    monkeypatch.setattr(player.time, "perf_counter", lambda: 26)
    stop = Event()
    results = []

    def find_audio(recording):
        assert recording.started_at == 10
        return Song(-1, path, "Remote track", "", 0)

    class Output:
        def __init__(self, song, position, *_args, **_kwargs):
            self.song = song
            self.cursor = SimpleNamespace(position=position)
            results.append((song.duration, position.estimate(26)))
            stop.set()

        def close(self):
            pass

    monkeypatch.setattr(player, "Playback", Output)
    player.listen(
        Settings(db_path=tmp_path / "missing.db"), stop, lambda _: None, find_audio=find_audio
    )
    assert len(results) == 1
    assert results[0] == pytest.approx((27, 16), abs=0.002)


def test_online_alignment_disambiguates_a_repeated_section(tmp_path):
    path = tmp_path / "repeated.wav"
    samples = generated_track(7)
    samples[18 * RATE : 24 * RATE] = samples[3 * RATE : 9 * RATE]
    write(path, RATE, samples)
    query = samples[3 * RATE : 11 * RATE]
    band = butter(3, [260, 2000], btype="bandpass", fs=RATE, output="sos")
    noise = sosfilt(band, np.random.default_rng(39).normal(size=len(query)))
    noisy = (query + noise * (3.6 * query.std() / noise.std())).astype(np.float32)

    candidate = player._AudioCandidate(Song(-1, path, "Repeated section", "", 0), Settings())
    alignment = candidate.align(Recording(noisy, 0))
    assert alignment is not None
    assert alignment.offset == pytest.approx(3, abs=0.002)


def test_online_drift_keeps_playing_through_an_isolated_bad_offset(tmp_path, monkeypatch):
    path = tmp_path / "track.wav"
    samples = generated_track(7)
    write(path, RATE, samples)
    song = Song(-1, path, "Remote track", "", 0)
    clips = iter([(10, 0), (10, 0), (12, 13), (14, 4.04), (16, 11), (18, 13)])
    stop = Event()
    now = 18.0
    stream = None
    reference_offsets = []

    def read(*_):
        if stream is not None:
            reference_offsets.append(stream.cursor.reference.seconds)
        clip = next(clips, None)
        if clip is None:
            stop.set()
            return None
        when, offset = clip
        start = round(offset * RATE)
        return Recording(samples[start : start + 8 * RATE], when)

    def wait(seconds):
        nonlocal now
        now += seconds

    class Output:
        def __init__(self, song, position, settings, **_kwargs):
            nonlocal stream
            assert stream is None
            self.song = song
            self.cursor = player._SampleCursor(RATE, position, settings.correction_threshold)
            self.done = Event()
            stream = self

        def close(self):
            pass

    monkeypatch.setattr(stop, "wait", wait)
    monkeypatch.setattr(player, "time", SimpleNamespace(perf_counter=lambda: now))
    monkeypatch.setattr(
        player, "RollingCapture", lambda *_: nullcontext(SimpleNamespace(read=read))
    )
    monkeypatch.setattr(player, "Playback", Output)
    player.listen(
        Settings(db_path=tmp_path / "missing.db"), stop, lambda _: None, find_audio=lambda _: song
    )
    # Ignore the lone offset of 13 s, apply the 40 ms drift, then confirm the real seek.
    assert reference_offsets == pytest.approx([0, 0, 4.04, 4.04, 13], abs=0.002)


def test_wrong_audio_can_be_replaced_without_another_lookup(tmp_path, monkeypatch):
    wrong, right = tmp_path / "wrong.wav", tmp_path / "right.wav"
    write(wrong, RATE, generated_track(19))
    write(right, RATE, generated_track(7))
    samples = load_audio(right, RATE)
    clips = iter(
        Recording(samples[start * RATE : (start + 8) * RATE], when)
        for start, when in enumerate([10, 18, 20, 22, 24])
    )
    stop = Event()
    now = 0.0
    actions = []
    errors = []
    log = SessionLog(tmp_path / "diagnostics", RATE, errors.append)

    def read(*_):
        nonlocal now
        recording = next(clips)
        now = recording.started_at + 8
        return recording

    def wait(delay):
        nonlocal now
        now += delay

    def find_audio(_):
        actions.append("lookup")
        return Song(-1, wrong, "Remote track", "", 0)

    def replace_audio():
        actions.append("replace")
        return Song(-1, right, "Remote track", "", 0)

    class Output:
        def __init__(self, song, position, *_args, **_kwargs):
            assert song.path == right
            assert position.estimate(now) == pytest.approx(12, abs=0.002)
            actions.append("play")
            self.song = song
            self.cursor = SimpleNamespace(position=position)
            stop.set()

        def close(self):
            pass

    monkeypatch.setattr(stop, "wait", wait)
    monkeypatch.setattr(player, "time", SimpleNamespace(perf_counter=lambda: now))
    monkeypatch.setattr(
        player, "RollingCapture", lambda *_: nullcontext(SimpleNamespace(read=read))
    )
    monkeypatch.setattr(player, "Playback", Output)
    player.listen(
        Settings(db_path=tmp_path / "missing.db"),
        stop,
        lambda _: None,
        find_audio=find_audio,
        replace_audio=replace_audio,
        diagnostics=log,
    )
    assert actions == ["lookup", "replace", "play"]
    assert errors == []
    events_path = next((tmp_path / "diagnostics").glob("*/events.jsonl"))
    events = [json.loads(line) for line in events_path.read_text(encoding="utf-8").splitlines()]
    checks = [event["outcome"] for event in events if event["event"] == "sync_check"]
    assert checks == ["no_match", "no_match", "no_match", "matched"]
    clips = [event for event in events if event["event"] == "microphone_clip"]
    assert len(clips) == 1
    assert clips[0]["reason"] == "no-match"
    assert clips[0]["duration_s"] == 8
    assert (events_path.parent / clips[0]["file"]).is_file()
    assert events[-1]["event"] == "playback_started"


def test_online_listen_advances_after_the_song_ends(tmp_path, monkeypatch):
    first, second = tmp_path / "first.wav", tmp_path / "second.wav"
    first_samples, second_samples = generated_track(7), generated_track(19)
    write(first, RATE, first_samples)
    write(second, RATE, second_samples)
    stop = Event()
    adjustment = player.TimingAdjustment()
    now = 18.0
    streams = []
    next_lookups = []
    returned_tail = False

    first_verifies = 0

    def read(*_):
        nonlocal returned_tail, first_verifies
        if not streams:
            return Recording(first_samples[: 8 * RATE], 10)
        if not streams[0].done.is_set():
            first_verifies += 1
            pos_s = max(0.0, now - 18.0)
            start = min(len(first_samples) - 8 * RATE, round(pos_s * RATE))
            return Recording(first_samples[start : start + 8 * RATE], now - 8)
        if not returned_tail:
            returned_tail = True
            return Recording(first_samples[-8 * RATE :], 17.5)
        start = min(len(second_samples) - 8 * RATE, max(0, round((now - 26) * RATE)))
        return Recording(second_samples[start : start + 8 * RATE], now - 8)

    def wait(seconds):
        nonlocal now
        now += seconds

    def following(clip):
        assert streams[0].closed and not adjustment.sync_paused
        assert clip.started_at >= 18
        next_lookups.append(clip.started_at)
        if len(next_lookups) == 1:
            return player.LookupResult.RETRY
        return Song(-1, second, "Second song", "", 0)

    class Output:
        def __init__(self, song, position, settings, **_kwargs):
            self.song = song
            self.cursor = player._SampleCursor(RATE, position, settings.correction_threshold)
            self.done = Event()
            self.closed = False
            streams.append(self)

        def close(self):
            self.closed = True

    def report(status):
        if status.message == "In sync":
            if len(streams) == 1:
                adjustment.sync_revision += 1
                streams[0].done.set()
            else:
                stop.set()

    monkeypatch.setattr(stop, "wait", wait)
    monkeypatch.setattr(player, "time", SimpleNamespace(perf_counter=lambda: now))
    monkeypatch.setattr(
        player, "RollingCapture", lambda *_: nullcontext(SimpleNamespace(read=read))
    )
    monkeypatch.setattr(player, "Playback", Output)
    player.listen(
        Settings(db_path=tmp_path / "missing.db"),
        stop,
        report,
        adjustment=adjustment,
        find_audio=lambda _: Song(-1, first, "First song", "", 0),
        find_next_audio=following,
    )
    assert [stream.song.path for stream in streams] == [first, second]
    assert next_lookups[1] - next_lookups[0] >= 8
    assert streams[1].cursor.reference.estimate(now) == pytest.approx(now - 18, abs=0.002)


def test_video_url_discards_playlist_and_autoplay_parameters():
    assert video_url("https://youtu.be/Abc01234_XY?list=abc&autoplay=1") == (
        "https://www.youtube.com/watch?v=Abc01234_XY"
    )


def test_video_search_prefers_the_artist_recording():
    track = DiscoveredTrack("Pumped Up Kicks", "Foster the People", None)
    videos = [
        {"id": "aaaaaaaaaaa", "title": "Foster the People - Pumped Up Kicks (Cover)"},
        {"id": "bbbbbbbbbbb", "title": "Pumped Up Kicks", "channel": "Another Artist"},
        {
            "id": "ccccccccccc",
            "title": "Foster The People - Pumped Up Kicks (Official Video)",
            "channel": "FosterThePeople",
        },
        {"id": "ddddddddddd", "title": "Pumped Up Kicks", "channel": "Foster The People - Topic"},
    ]
    assert _select_video(track, videos[:2]) is None
    assert _select_video(track, videos) == "https://www.youtube.com/watch?v=ddddddddddd"


def test_video_ranking_handles_remasters_apostrophes_and_mismatched_languages():
    classic = DiscoveredTrack("Dreams (2004 Remaster)", "Fleetwood Mac", None)
    videos = [
        {"id": "11111111111", "title": "Fleetwood Mac - Dreams (Hindi Dubbed Version)"},
        {"id": "22222222222", "title": "Fleetwood Mac - Dreams (Acoustic Cover)"},
        {"id": "33333333333", "title": "Dreams", "channel": "Fleetwood Mac - Topic"},
    ]
    assert _rank_videos(classic, videos) == ["https://www.youtube.com/watch?v=33333333333"]


def test_confidence_thresholds_for_progressive_windows():
    assert is_confident_match(2000, 1, 0.01, -0.01)
    assert not is_confident_match(2000, 0, 0.0, 0.0)
    assert not is_confident_match(2000, 1, 0.03, 0.0)
    assert is_confident_match(4000, 1, 0.025, -0.02)
    assert not is_confident_match(4000, 0, 0.0, 0.0)


def test_progressive_recognition_confirms_at_4s_when_2s_is_unconfident(monkeypatch):
    samples = generated_track(7)
    checked_durations = []
    responses = iter(
        [
            Recognition(
                DiscoveredTrack("Dreams", "Fleetwood Mac", None, key="10"), 1, 0.025, 0.0, False
            ),
            Recognition(
                DiscoveredTrack("Dreams", "Fleetwood Mac", None, key="10"), 1, 0.01, 0.0, True
            ),
        ]
    )

    def read_seconds(sec):
        checked_durations.append(sec)
        return Recording(samples[: sec * RATE], 0.0)

    monkeypatch.setattr(online, "recognize_online_details", lambda *args, **kwargs: next(responses))
    stages = []
    found = recognize_online_progressive(
        read_seconds, RATE, player.Settings().db_path, Event(), on_stage=stages.append
    )
    assert found == DiscoveredTrack("Dreams", "Fleetwood Mac", None, key="10")
    assert checked_durations == [2, 4]


def test_fetch_mp3_parallel_races_both_methods_simultaneously(tmp_path, monkeypatch):
    import threading
    import time

    direct_url = "https://www.youtube.com/watch?v=direct00001"
    search_url = "https://www.youtube.com/watch?v=search00002"
    target = tmp_path / "song.mp3"
    both_started = threading.Barrier(2, timeout=2.0)

    def fake_fetch(link, _port, part, worker_stop):
        both_started.wait()
        if link == direct_url:
            deadline = time.monotonic() + 2.5
            while not worker_stop.is_set() and time.monotonic() < deadline:
                time.sleep(0.05)
            raise AudioError("direct slow")
        part.write_bytes(b"winning-mp3-bytes")

    monkeypatch.setattr(online, "fetch_mp3", fake_fetch)
    monkeypatch.setattr(online, "find_videos", lambda _track, _port: [search_url])

    started = time.monotonic()
    winner = fetch_mp3_parallel(
        DiscoveredTrack("Free Bird", "Lynyrd Skynyrd", direct_url),
        5000,
        target,
        Event(),
    )
    assert winner == search_url
    assert target.read_bytes() == b"winning-mp3-bytes"
    assert time.monotonic() - started < 1.0


def test_listen_drives_progressive_lookup_checkpoints(tmp_path, monkeypatch):
    path = tmp_path / "track.wav"
    samples = generated_track(7)
    write(path, RATE, samples)
    song = Song(-1, path, "Remote track", "", 0)
    seen_windows = []
    stop = Event()
    results = []

    class ProgressiveCapture:
        level = 0.0

        def read_window(self, seconds, _stop, _report_level, *, min_started_at=None):
            seen_windows.append(seconds)
            return Recording(samples[: round(seconds * RATE)], 10.0)

        def read(self, _stop, _report_level):
            return Recording(samples[8 * RATE : 16 * RATE], 18.0)

    class Output:
        def __init__(self, song, position, *_args, **_kwargs):
            self.song = song
            self.cursor = SimpleNamespace(position=position)
            results.append((song.path, position.estimate(26.0)))
            stop.set()

        def close(self):
            pass

    monkeypatch.setattr(player, "RollingCapture", lambda *_: nullcontext(ProgressiveCapture()))
    monkeypatch.setattr(player, "Playback", Output)
    monkeypatch.setattr(player.time, "perf_counter", lambda: 26.0)

    def progressive(read_window):
        for sec in (2, 4):
            rec = read_window(sec)
            if sec == 4 and rec is not None:
                return song
        return None

    player.listen(
        Settings(db_path=tmp_path / "missing.db"),
        stop,
        lambda _: None,
        find_audio_progressive=progressive,
    )
    assert seen_windows == [2, 4]
    assert len(results) == 1
    assert results[0][0] == path


def test_video_ranking_filters_live_and_prefers_studio_over_music_video():
    track = DiscoveredTrack("Hotel California (2013 Remaster)", "Eagles", None)
    videos = [
        {
            "id": "live1111111",
            "title": "Eagles - Hotel California (Live 1977)",
            "channel": "Eagles",
        },
        {
            "id": "mv222222222",
            "title": "Eagles - Hotel California (Official Music Video)",
            "channel": "Eagles",
        },
        {"id": "topic333333", "title": "Hotel California", "channel": "Eagles - Topic"},
        {"id": "live4444444", "title": "Hotel California", "channel": "Eagles", "was_live": True},
    ]
    assert _rank_videos(track, videos) == [
        "https://www.youtube.com/watch?v=topic333333",
        "https://www.youtube.com/watch?v=mv222222222",
    ]


def test_find_videos_normalizes_older_tracks_and_uses_audio_fallback(monkeypatch):
    from http.server import BaseHTTPRequestHandler, HTTPServer
    from threading import Thread
    from urllib.parse import parse_qs, urlparse

    queries = []

    class Handler(BaseHTTPRequestHandler):
        def do_GET(self):
            parsed = urlparse(self.path)
            q = parse_qs(parsed.query).get("q", [""])[0]
            queries.append(q)
            payload = (
                {
                    "videos": [
                        {
                            "id": "oldies12345",
                            "title": "Frank Sinatra - Fly Me To The Moon",
                            "channel": "Frank Sinatra - Topic",
                        }
                    ]
                }
                if len(queries) == 3
                else {"videos": []}
            )
            body = json.dumps(payload).encode("utf-8")
            self.send_response(200)
            self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            self.wfile.write(body)

        def log_message(self, *_args):
            pass

    server = HTTPServer(("127.0.0.1", 0), Handler)
    thread = Thread(target=server.serve_forever, daemon=True)
    thread.start()
    try:
        track = DiscoveredTrack(
            "Fly Me to the Moon (In Other Words) - Single Version (1964)",
            "Frank Sinatra feat. Count Basie",
            None,
        )
        links = find_videos(track, server.server_address[1])
    finally:
        server.shutdown()
        server.server_close()

    assert links == ["https://www.youtube.com/watch?v=oldies12345"]
    assert len(queries) == 3
    assert queries[2].endswith("audio")
