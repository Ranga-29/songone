import importlib
import json
import sys
import threading
import time
from pathlib import Path
from types import ModuleType


def _load_embedded_downloader(monkeypatch):
    if "yt_dlp" not in sys.modules:
        yt_dlp = ModuleType("yt_dlp")
        yt_dlp_utils = ModuleType("yt_dlp.utils")

        class DownloadError(Exception):
            pass

        def match_filter_func(_spec):
            return lambda _info, *, incomplete=False: None

        class StubYoutubeDL:
            def __init__(self, _opts):
                pass

            def __enter__(self):
                return self

            def __exit__(self, *_args):
                return False

            def download(self, _urls):
                return 0

            def extract_info(self, _query, download=False):
                return {"entries": []}

        yt_dlp.YoutubeDL = StubYoutubeDL
        yt_dlp_utils.DownloadError = DownloadError
        yt_dlp_utils.match_filter_func = match_filter_func
        monkeypatch.setitem(sys.modules, "yt_dlp", yt_dlp)
        monkeypatch.setitem(sys.modules, "yt_dlp.utils", yt_dlp_utils)

    android_dir = str(Path(__file__).resolve().parent.parent / "android")
    if android_dir not in sys.path:
        monkeypatch.syspath_prepend(android_dir)
    sys.modules.pop("embedded_downloader", None)
    return importlib.import_module("embedded_downloader")


class _FakeState:
    def __init__(self, active=True, lookup_fn=None):
        self.active = active
        self.stages = []
        self._lookup_fn = lookup_fn

    def isActive(self):
        return self.active

    def stage(self, message):
        self.stages.append(message)

    def lookupVideo(self):
        return self._lookup_fn() if self._lookup_fn else None


def test_fetch_runs_direct_and_search_simultaneously_search_wins_fast(tmp_path, monkeypatch):
    ed = _load_embedded_downloader(monkeypatch)
    direct_url = "https://www.youtube.com/watch?v=direct00001"
    search_url = "https://www.youtube.com/watch?v=search00002"
    target = tmp_path / "out.audio"
    quickjs = tmp_path / "qjs"
    quickjs.write_bytes(b"")

    both_started = threading.Barrier(2, timeout=2.0)

    class FakeYoutubeDL:
        def __init__(self, opts):
            self.outtmpl = opts["outtmpl"]
            self.hook = opts["progress_hooks"][0]

        def __enter__(self):
            return self

        def __exit__(self, *_args):
            return False

        def download(self, links):
            link = links[0]
            both_started.wait()
            if link == direct_url:
                # Simulate a slow/stalled direct download that checks cancellation ticks.
                deadline = time.monotonic() + 2.5
                while time.monotonic() < deadline:
                    self.hook({"downloaded_bytes": 1024})
                    time.sleep(0.05)
                return
            out = Path(self.outtmpl.replace("%(ext)s", "m4a"))
            out.write_bytes(b"search-audio-bytes")

    monkeypatch.setattr(ed, "YoutubeDL", FakeYoutubeDL)
    monkeypatch.setattr(ed, "search", lambda title, artist, is_active=None: [search_url])

    started = time.monotonic()
    raw = ed.fetch(direct_url, "Free Bird", "Lynyrd Skynyrd", target, quickjs, _FakeState())
    elapsed = time.monotonic() - started

    assert json.loads(raw) == {"video": search_url}
    assert target.read_bytes() == b"search-audio-bytes"
    assert elapsed < 1.0


def test_fetch_runs_lookup_video_in_parallel_with_search_when_url_missing(tmp_path, monkeypatch):
    ed = _load_embedded_downloader(monkeypatch)
    looked_up_url = "https://www.youtube.com/watch?v=direct00003"
    search_url = "https://www.youtube.com/watch?v=search00004"
    target = tmp_path / "out.audio"
    quickjs = tmp_path / "qjs"
    quickjs.write_bytes(b"")

    search_started = threading.Event()
    direct_started = threading.Event()

    def slow_lookup():
        # Search should already be running before Shazam's video lookup returns.
        assert search_started.wait(timeout=1.5)
        return looked_up_url

    class FakeYoutubeDL:
        def __init__(self, opts):
            self.outtmpl = opts["outtmpl"]

        def __enter__(self):
            return self

        def __exit__(self, *_args):
            return False

        def download(self, links):
            link = links[0]
            if link == looked_up_url:
                direct_started.set()
                out = Path(self.outtmpl.replace("%(ext)s", "m4a"))
                out.write_bytes(b"direct-audio-bytes")

    def fake_search(title, artist, is_active=None):
        search_started.set()
        assert direct_started.wait(timeout=1.5)
        time.sleep(0.2)
        return [search_url]

    monkeypatch.setattr(ed, "YoutubeDL", FakeYoutubeDL)
    monkeypatch.setattr(ed, "search", fake_search)

    raw = ed.fetch(
        None, "Dreams", "Fleetwood Mac", target, quickjs, _FakeState(lookup_fn=slow_lookup)
    )
    assert json.loads(raw) == {"video": looked_up_url}
    assert target.read_bytes() == b"direct-audio-bytes"


def test_fetch_returns_error_when_both_methods_fail(tmp_path, monkeypatch):
    ed = _load_embedded_downloader(monkeypatch)
    target = tmp_path / "out.audio"
    quickjs = tmp_path / "qjs"
    quickjs.write_bytes(b"")

    class FailingYoutubeDL:
        def __init__(self, _opts):
            pass

        def __enter__(self):
            return self

        def __exit__(self, *_args):
            return False

        def download(self, _links):
            raise RuntimeError("boom")

    monkeypatch.setattr(ed, "YoutubeDL", FailingYoutubeDL)
    monkeypatch.setattr(
        ed,
        "search",
        lambda title, artist, is_active=None: ["https://www.youtube.com/watch?v=search00005"],
    )

    raw = ed.fetch(
        "https://www.youtube.com/watch?v=direct00006",
        "Dreams",
        "Fleetwood Mac",
        target,
        quickjs,
        _FakeState(),
    )
    assert "error" in json.loads(raw)
    assert not target.exists()


def test_fetch_filters_live_concert_direct_and_prefers_studio_topic(tmp_path, monkeypatch):
    ed = _load_embedded_downloader(monkeypatch)
    target = tmp_path / "out.audio"
    quickjs = tmp_path / "qjs"
    quickjs.write_bytes(b"")
    downloaded_links = []

    class FilteringYoutubeDL:
        def __init__(self, opts):
            self.opts = opts

        def __enter__(self):
            return self

        def __exit__(self, *_args):
            return False

        def download(self, links):
            downloaded_links.extend(links)
            match_filter = self.opts["match_filter"]
            info = (
                {
                    "title": "Dreams (Live at The Forum 1977)",
                    "channel": "Classic Live Vault",
                    "description": "Recorded live in concert.",
                    "was_live": False,
                }
                if "direct00007" in links[0]
                else {
                    "title": "Dreams",
                    "channel": "Fleetwood Mac - Topic",
                    "description": "Provided to YouTube by Warner Records.",
                    "was_live": False,
                }
            )
            reason = match_filter(info, incomplete=False)
            if reason:
                return 0
            out = Path(self.opts["outtmpl"].replace("%(ext)s", "m4a"))
            out.write_bytes(b"studio-audio-bytes")
            return 0

    monkeypatch.setattr(ed, "YoutubeDL", FilteringYoutubeDL)

    entries = [
        {
            "id": "livevid0001",
            "title": "Fleetwood Mac - Dreams (Tiny Desk Concert)",
            "channel": "NPR Music",
        },
        {"id": "waslive0002", "title": "Dreams", "channel": "Fleetwood Mac", "was_live": True},
        {
            "id": "mvvid000003",
            "title": "Fleetwood Mac - Dreams (Official Music Video)",
            "channel": "Fleetwood Mac",
        },
        {"id": "topic000004", "title": "Dreams", "channel": "Fleetwood Mac - Topic"},
    ]
    ranked = ed.ranked_videos("Dreams (2004 Remaster)", "Fleetwood Mac", entries)
    assert ranked == [
        "https://www.youtube.com/watch?v=topic000004",
        "https://www.youtube.com/watch?v=mvvid000003",
    ]
    monkeypatch.setattr(ed, "_run_search", lambda _q: entries)

    raw = ed.fetch(
        "https://www.youtube.com/watch?v=direct00007",
        "Dreams",
        "Fleetwood Mac",
        target,
        quickjs,
        _FakeState(),
    )
    assert json.loads(raw) == {"video": "https://www.youtube.com/watch?v=topic000004"}
    assert target.read_bytes() == b"studio-audio-bytes"
    assert "https://www.youtube.com/watch?v=direct00007" in downloaded_links


def test_search_normalizes_older_tracks_and_uses_audio_fallback(monkeypatch):
    ed = _load_embedded_downloader(monkeypatch)
    seen_queries = []

    def fake_search(query):
        seen_queries.append(query)
        if len(seen_queries) == 3:
            return [
                {
                    "id": "oldsong0001",
                    "title": "Mere Sapno Ki Rani | Kishore Kumar | Aradhana",
                    "channel": "Saregama - Topic",
                },
            ]
        return []

    monkeypatch.setattr(ed, "_run_search", fake_search)
    links = ed.search(
        'Mere Sapno Ki Rani (From "Aradhana") - Single Version (1969)',
        "Kishore Kumar feat. R. D. Burman",
    )
    assert links == ["https://www.youtube.com/watch?v=oldsong0001"]
    assert len(seen_queries) == 3
    assert seen_queries[2].endswith("audio")

    # Parenthetical alternate title + initial merging ("R. D. Burman") should also match.
    frank = ed.ranked_videos(
        "Fly Me to the Moon (In Other Words) (2008 Remastered)",
        "Frank Sinatra",
        [
            {
                "id": "sinatra0001",
                "title": "Frank Sinatra - Fly Me To The Moon",
                "channel": "Frank Sinatra - Topic",
            },
        ],
    )
    assert frank == ["https://www.youtube.com/watch?v=sinatra0001"]
    rd = ed.ranked_videos(
        "Mehbooba Mehbooba",
        "R. D. Burman",
        [
            {
                "id": "rdburman001",
                "title": "Mehbooba Mehbooba - RD Burman",
                "channel": "Universal Music India",
            },
        ],
    )
    assert rd == ["https://www.youtube.com/watch?v=rdburman001"]


def test_fetch_downloads_first_search_query_lazily_without_extra_searches(tmp_path, monkeypatch):
    ed = _load_embedded_downloader(monkeypatch)
    target = tmp_path / "out.audio"
    quickjs = tmp_path / "qjs"
    quickjs.write_bytes(b"")
    queries_run = []

    def fake_run_search(query):
        queries_run.append(query)
        return [{"id": "fast0000001", "title": "Vaseegara", "channel": "Harris Jayaraj - Topic"}]

    class FastYoutubeDL:
        def __init__(self, opts):
            self.opts = opts

        def __enter__(self):
            return self

        def __exit__(self, *_args):
            return False

        def download(self, _links):
            out = Path(self.opts["outtmpl"].replace("%(ext)s", "m4a"))
            out.write_bytes(b"fast-m4a-bytes")
            return 0

    monkeypatch.setattr(ed, "_run_search", fake_run_search)
    monkeypatch.setattr(ed, "YoutubeDL", FastYoutubeDL)

    raw = ed.fetch(
        None,
        "Vaseegara",
        "Harris Jayaraj",
        target,
        quickjs,
        _FakeState(),
    )
    assert json.loads(raw) == {"video": "https://www.youtube.com/watch?v=fast0000001"}
    assert len(queries_run) == 1
    assert target.read_bytes() == b"fast-m4a-bytes"


def test_fetch_hq_downloads_high_quality_format_for_selected_video(tmp_path, monkeypatch):
    ed = _load_embedded_downloader(monkeypatch)
    target = tmp_path / "hq.audio"
    quickjs = tmp_path / "qjs"
    quickjs.write_bytes(b"")
    seen_opts = {}

    class HqYoutubeDL:
        def __init__(self, opts):
            seen_opts.update(opts)

        def __enter__(self):
            return self

        def __exit__(self, *_args):
            return False

        def download(self, _links):
            out = Path(seen_opts["outtmpl"].replace("%(ext)s", "m4a"))
            out.write_bytes(b"hq-m4a-bytes")
            return 0

    monkeypatch.setattr(ed, "YoutubeDL", HqYoutubeDL)
    raw = ed.fetch_hq(
        "https://www.youtube.com/watch?v=fast0000001",
        "Vaseegara",
        "Harris Jayaraj",
        target,
        quickjs,
        _FakeState(),
    )
    assert json.loads(raw) == {"video": "https://www.youtube.com/watch?v=fast0000001"}
    assert seen_opts["format"] == ed.HQ_PLAYABLE
    assert target.read_bytes() == b"hq-m4a-bytes"


def test_fetch_retries_transient_failure_and_allows_expected_phonk_slowed(tmp_path, monkeypatch):
    ed = _load_embedded_downloader(monkeypatch)
    target = tmp_path / "retry.audio"
    quickjs = tmp_path / "qjs"
    quickjs.write_bytes(b"")
    attempts = [0]

    class FlakyYoutubeDL:
        def __init__(self, opts):
            self.opts = opts

        def __enter__(self):
            return self

        def __exit__(self, *_args):
            return False

        def download(self, _links):
            attempts[0] += 1
            if attempts[0] == 1:
                raise RuntimeError("transient TLS timeout")
            out = Path(self.opts["outtmpl"].replace("%(ext)s", "m4a"))
            out.write_bytes(b"recovered-bytes")
            return 0

    monkeypatch.setattr(ed, "YoutubeDL", FlakyYoutubeDL)
    monkeypatch.setattr(ed, "_iter_search", lambda *_args, **_kwargs: iter([]))

    raw = ed.fetch(
        "https://www.youtube.com/watch?v=phonk000001",
        "Sahara (Slowed)",
        "Hensonn",
        target,
        quickjs,
        _FakeState(),
    )
    assert json.loads(raw) == {"video": "https://www.youtube.com/watch?v=phonk000001"}
    assert attempts[0] == 2
    assert target.read_bytes() == b"recovered-bytes"

    slowed_ranked = ed.ranked_videos(
        "Sahara (Slowed)",
        "Hensonn",
        [{"id": "phonk000001", "title": "Hensonn - Sahara (Slowed)", "channel": "Hensonn - Topic"}],
    )
    assert slowed_ranked == ["https://www.youtube.com/watch?v=phonk000001"]


def test_fetch_surfaces_error_uses_fallback_client_and_ignores_spam_tags(tmp_path, monkeypatch):
    ed = _load_embedded_downloader(monkeypatch)
    target = tmp_path / "fallback.audio"
    quickjs = tmp_path / "qjs"
    quickjs.write_bytes(b"")
    seen_opts = []

    class RetryYoutubeDL:
        def __init__(self, opts):
            self.opts = opts
            seen_opts.append(opts)

        def __enter__(self):
            return self

        def __exit__(self, *_args):
            return False

        def download(self, _links):
            reason = self.opts["match_filter"](
                {
                    "title": "Official Audio Song",
                    "channel": "Sony Music South",
                    "channel_is_verified": True,
                    "tags": ["ringtone", "remix", "live", "jukebox"],
                    "description": "Recorded live promo audio launch",
                    "was_live": False,
                },
                incomplete=False,
            )
            assert reason is None
            if "http_chunk_size" not in self.opts:
                raise RuntimeError("HTTP Error 403: Forbidden")
            out = Path(self.opts["outtmpl"].replace("%(ext)s", "m4a"))
            # Fragmented MP4 styp header should be accepted cleanly.
            out.write_bytes(b"\x00\x00\x00\x18stypmsdh\x00\x00\x00\x00" + b"\x00" * 64)
            return 0

    monkeypatch.setattr(ed, "YoutubeDL", RetryYoutubeDL)
    monkeypatch.setattr(ed, "_iter_search", lambda *_args, **_kwargs: iter([]))

    raw = ed.fetch(
        "https://www.youtube.com/watch?v=styp0000001",
        "Official Audio Song",
        "",
        target,
        quickjs,
        _FakeState(),
    )
    assert json.loads(raw) == {"video": "https://www.youtube.com/watch?v=styp0000001"}
    assert len(seen_opts) == 2
    assert "http_chunk_size" not in seen_opts[0]
    assert seen_opts[0]["throttledratelimit"] == 24576
    assert seen_opts[1]["http_chunk_size"] == 1048576
    assert seen_opts[1]["source_address"] == "0.0.0.0"
    assert seen_opts[0]["extractor_args"]["youtube"]["player_client"] == [
        "visionos",
        "tv_samsung",
        "android_vr",
    ]
    assert seen_opts[1]["extractor_args"]["youtube"]["player_client"] == [
        "tv_samsung",
        "visionos",
        "android_vr",
        "web",
    ]
    assert ed.ranked_videos(
        "Solo Title Track",
        "",
        [
            {
                "id": "solo0000001",
                "title": "Solo Title Track (Official Audio)",
                "channel": "Artist - Topic",
            }
        ],
    ) == ["https://www.youtube.com/watch?v=solo0000001"]

    # When every attempt raises, surface concrete error detail cleanly.
    class AlwaysFailYoutubeDL:
        def __init__(self, _opts):
            pass

        def __enter__(self):
            return self

        def __exit__(self, *_args):
            return False

        def download(self, _links):
            raise RuntimeError("HTTP Error 403: Forbidden")

    target_fail = tmp_path / "fail.audio"
    monkeypatch.setattr(ed, "YoutubeDL", AlwaysFailYoutubeDL)
    fail_raw = ed.fetch(
        "https://www.youtube.com/watch?v=fail0000002",
        "Official Audio Song",
        "Artist",
        target_fail,
        quickjs,
        _FakeState(),
    )
    fail_err = json.loads(fail_raw)["error"]
    assert "HTTP Error 403: Forbidden" in fail_err

    # When the fetch deadline expires with no recorded error, surface the last active phase.
    class SlowYoutubeDL:
        def __init__(self, _opts):
            pass

        def __enter__(self):
            return self

        def __exit__(self, *_args):
            return False

        def download(self, _links):
            import time

            time.sleep(0.25)
            return 1

    monkeypatch.setattr(ed, "YoutubeDL", SlowYoutubeDL)
    monkeypatch.setattr(ed, "MAX_FETCH_BUDGET_S", 0.05)
    timeout_raw = ed.fetch(
        "https://www.youtube.com/watch?v=slow0000003",
        "Official Audio Song",
        "Artist",
        tmp_path / "slow.audio",
        quickjs,
        _FakeState(),
    )
    timeout_err = json.loads(timeout_raw)["error"]
    assert "timed out at dl:slow0000003:extract" in timeout_err


def test_stall_watchdog_starts_after_first_payload_chunk(tmp_path, monkeypatch):
    ed = _load_embedded_downloader(monkeypatch)
    quickjs = tmp_path / "qjs"
    quickjs.write_bytes(b"")
    clock = [0.0]
    seen_fallback = []

    class FakeMonotonic:
        @staticmethod
        def monotonic():
            return clock[0]

    monkeypatch.setattr(ed.time, "monotonic", FakeMonotonic.monotonic)
    monkeypatch.setattr(ed, "_iter_search", lambda *_args, **_kwargs: iter([]))

    class SlowExtractThenStallYDL:
        def __init__(self, opts):
            self.opts = opts
            seen_fallback.append("http_chunk_size" in opts)

        def __enter__(self):
            return self

        def __exit__(self, *_args):
            return False

        def download(self, _links):
            hook = self.opts["progress_hooks"][0]
            # Slow extract (> 8s) before the first byte arrives must NOT trigger a 0% stall.
            clock[0] += 12.0
            hook({"status": "downloading", "downloaded_bytes": 1024, "total_bytes": 3_000_000})
            if "http_chunk_size" not in self.opts:
                # Stalling after the first byte (< 32 KiB in >= 8s) must trigger fallback.
                clock[0] += 8.5
                hook({"status": "downloading", "downloaded_bytes": 2048, "total_bytes": 3_000_000})
                raise AssertionError("Expected DownloadError on post-first-byte stall")
            out = Path(self.opts["outtmpl"].replace("%(ext)s", "m4a"))
            out.write_bytes(b"\x00\x00\x00\x18ftypM4A \x00\x00\x00\x00" + b"\x00" * 64)
            return 0

    monkeypatch.setattr(ed, "YoutubeDL", SlowExtractThenStallYDL)
    raw = ed.fetch(
        "https://www.youtube.com/watch?v=trn00000004",
        "Training Season",
        "Dua Lipa",
        tmp_path / "trn.audio",
        quickjs,
        _FakeState(),
    )
    assert json.loads(raw) == {"video": "https://www.youtube.com/watch?v=trn00000004"}
    assert seen_fallback == [False, True]


def test_ranked_videos_deprioritizes_upscaled_video_songs_below_lyric_and_song_uploads(
    monkeypatch,
):
    ed = _load_embedded_downloader(monkeypatch)
    entries = [
        {
            "id": "0vDAGh2ZW6w",
            "title": (
                "Marana Mass 8K/4K 60FPS Video Song | Petta | Rajinikanth | Anirudh Ravichander"
            ),
            "channel": "Sony Music South",
            "channel_is_verified": True,
            "duration": 228,
        },
        {
            "id": "vSqO5il8ujQ",
            "title": "Petta - Marana Mass Tamil Lyric | Rajinikanth | Anirudh Ravichander",
            "channel": "Sony Music South",
            "channel_is_verified": True,
            "duration": 220,
        },
        {
            "id": "dar6845tzSM",
            "title": "Petta - Marana Mass Tamil Song | Rajinikanth | Anirudh Ravichander",
            "channel": "SonyMusicSouthVEVO",
            "channel_is_verified": True,
            "duration": 218,
        },
    ]
    ranked = ed.ranked_videos('Marana Mass (From "Petta")', "Anirudh Ravichander", entries)
    ids = [link.rsplit("v=", 1)[-1] for link in ranked]
    assert ids[0] == "vSqO5il8ujQ"
    assert ids.index("dar6845tzSM") < ids.index("0vDAGh2ZW6w")


def test_options_enable_continuedl_and_retries_across_profiles(tmp_path, monkeypatch):
    ed = _load_embedded_downloader(monkeypatch)
    qjs = tmp_path / "qjs"
    for hq, fb, min_retries in [(False, False, 1), (False, True, 2), (True, False, 3)]:
        opts = ed.options(tmp_path, qjs, lambda _d: None, high_quality=hq, fallback=fb)
        assert opts["continuedl"] is True
        assert opts["retries"] >= min_retries
        assert opts["fragment_retries"] >= min_retries
        assert opts["extractor_retries"] >= min_retries
        assert callable(opts["retry_sleep_functions"]["http"])
        assert callable(opts["retry_sleep_functions"]["fragment"])


def test_clean_mode_ranked_videos_prefers_clean_and_rejects_explicit(monkeypatch):
    ed = _load_embedded_downloader(monkeypatch)
    entries = [
        {
            "id": "exp00000001",
            "title": "Sample Song (Explicit) - Sample Artist",
            "channel": "Sample Artist",
            "channel_is_verified": True,
            "duration": 200,
        },
        {
            "id": "age00000002",
            "title": "Sample Song - Sample Artist (Official Audio)",
            "channel": "Sample Artist - Topic",
            "age_limit": 18,
            "duration": 200,
        },
        {
            "id": "raw00000003",
            "title": "Sample Song (Official Audio) - Sample Artist",
            "channel": "Sample Artist - Topic",
            "duration": 200,
        },
        {
            "id": "cln00000004",
            "title": "Sample Song (Clean Version) - Sample Artist",
            "channel": "Sample Artist",
            "duration": 200,
        },
    ]

    clean_soft = ed.ranked_videos("Sample Song", "Sample Artist", entries, clean_only=True)
    ids_soft = [link.rsplit("v=", 1)[-1] for link in clean_soft]
    assert "exp00000001" not in ids_soft
    assert "age00000002" not in ids_soft
    assert ids_soft[0] == "cln00000004"

    clean_strict = ed.ranked_videos(
        "Sample Song",
        "Sample Artist",
        entries,
        clean_only=True,
        require_clean_tag=True,
    )
    assert clean_strict == ["https://www.youtube.com/watch?v=cln00000004"]


def test_clean_mode_fetch_skips_direct_explicit_url_and_picks_clean_edit(tmp_path, monkeypatch):
    ed = _load_embedded_downloader(monkeypatch)
    direct_url = "https://www.youtube.com/watch?v=directexp01"
    clean_url = "https://www.youtube.com/watch?v=cleanedit02"
    target = tmp_path / "out.audio"
    quickjs = tmp_path / "qjs"
    quickjs.write_bytes(b"")

    downloaded_urls = []

    class FakeYoutubeDL:
        def __init__(self, opts):
            self.outtmpl = opts["outtmpl"]
            self.base_filter = opts["match_filter"]

        def __enter__(self):
            return self

        def __exit__(self, *_args):
            return False

        def download(self, links):
            link = links[0]
            downloaded_urls.append(link)
            info = {
                "webpage_url": link,
                "title": (
                    "Sample Song (Clean Version)"
                    if link == clean_url
                    else "Sample Song (Official Audio)"
                ),
                "channel": "Sample Artist",
                "duration": 180,
                "tags": [],
            }
            if self.base_filter(info):
                return
            out = Path(self.outtmpl.replace("%(ext)s", "m4a"))
            out.write_bytes(b"clean-audio")

    monkeypatch.setattr(ed, "YoutubeDL", FakeYoutubeDL)
    monkeypatch.setattr(
        ed,
        "_iter_search",
        lambda title, artist, is_active=None, clean_only=False, require_clean_tag=False, fast_mode=False, short_track=False: (
            iter([clean_url])
        ),
    )

    raw = ed.fetch(
        direct_url,
        "Sample Song",
        "Sample Artist",
        target,
        quickjs,
        _FakeState(),
        clean_only=True,
        track_is_explicit=True,
    )
    assert json.loads(raw) == {"video": clean_url}
    assert direct_url not in downloaded_urls
    assert target.read_bytes() == b"clean-audio"


def test_fast_mode_options_and_fetch_budget(tmp_path, monkeypatch):
    ed = _load_embedded_downloader(monkeypatch)
    fast_opts = ed.options(tmp_path, tmp_path / "qjs", lambda _p: None, fast_mode=True)
    assert fast_opts["format"] == ed.FAST_PLAYABLE
    assert fast_opts["socket_timeout"] == 7
    assert fast_opts["retries"] == 1
    assert fast_opts["throttledratelimit"] == 24576
    assert ed.FAST_FETCH_BUDGET_S < ed.MAX_FETCH_BUDGET_S

    short_opts = ed.options(
        tmp_path, tmp_path / "qjs", lambda _p: None, fast_mode=True, short_track=True
    )
    assert short_opts["format"] == ed.SHORT_PLAYABLE
    assert short_opts["socket_timeout"] == 6
    assert short_opts["throttledratelimit"] == 24576
    assert ed.SHORT_DURATION_S == 140
    assert ed.SHORT_FETCH_BUDGET_S < ed.FAST_FETCH_BUDGET_S


def test_stream_first_reuses_the_extracted_source_for_a_file_fallback(tmp_path, monkeypatch):
    ed = _load_embedded_downloader(monkeypatch)
    url = "https://www.youtube.com/watch?v=stream00001"
    media = "https://example.org/fixture.m4a"
    calls = []

    class YoutubeDL:
        def __init__(self, opts):
            self.opts = opts

        def __enter__(self):
            return self

        def __exit__(self, *_args):
            return False

        def extract_info(self, link, download):
            calls.append(("extract", link, download))
            return {
                "title": "Song",
                "url": media,
                "protocol": "https",
                "ext": "m4a",
                "vcodec": "none",
                "http_headers": {"User-Agent": "fixture", "Cookie": "excluded"},
            }

        def process_info(self, info):
            calls.append(("download", info["url"]))
            Path(self.opts["outtmpl"].replace("%(ext)s", "m4a")).write_bytes(b"fallback-audio")

    monkeypatch.setattr(ed, "YoutubeDL", YoutubeDL)
    monkeypatch.setattr(ed, "_iter_search", lambda *_args, **_kwargs: iter([]))

    class State(_FakeState):
        def __init__(self, accepts_stream):
            super().__init__()
            self.accepts_stream = accepts_stream

        def verifyStream(self, video, url, headers):
            calls.append(("stream", video, url, json.loads(headers)))
            return self.accepts_stream

    for accepts_stream in (True, False):
        calls.clear()
        destination = tmp_path / f"recording-{accepts_stream}.audio"
        result = ed.fetch(
            url,
            "Song",
            "Artist",
            destination,
            tmp_path / "qjs",
            State(accepts_stream),
            stream_first=True,
        )
        expected_calls = [
            ("extract", url, False),
            ("stream", url, media, {"User-Agent": "fixture"}),
        ]
        if accepts_stream:
            assert json.loads(result) == {"video": url, "streamed": True}
            assert not destination.exists()
        else:
            assert json.loads(result) == {"video": url}
            assert destination.read_bytes() == b"fallback-audio"
            expected_calls.append(("download", media))
        assert calls == expected_calls


def test_stream_first_checks_direct_music_video_while_studio_search_is_pending(
    tmp_path, monkeypatch
):
    ed = _load_embedded_downloader(monkeypatch)
    url = "https://www.youtube.com/watch?v=04tYkKUPPv4"
    release_search = threading.Event()
    search_started = threading.Event()
    search_finished = threading.Event()
    monkeypatch.setattr(ed, "STREAM_FILE_FALLBACK_HEAD_START_S", 0.08)

    def slow_studio_search(*_args, **_kwargs):
        search_started.set()
        release_search.wait(timeout=2.0)
        search_finished.set()
        return iter(())

    class YoutubeDL:
        def __init__(self, options):
            self.options = options

        def __enter__(self):
            return self

        def __exit__(self, *_args):
            return False

        def extract_info(self, link, download):
            assert link == url and not download and search_started.wait(timeout=1.0)
            return {
                "webpage_url": url,
                "title": "Artist - Song (Official Music Video)",
                "channel": "Artist",
                "duration": 214,
                "url": "https://example.invalid/silence.m4a",
                "protocol": "https",
                "ext": "m4a",
                "vcodec": "none",
            }

        def process_info(self, _info):
            assert not search_finished.is_set()
            hook = self.options["progress_hooks"][0]
            hook({"status": "downloading", "downloaded_bytes": 12, "total_bytes": 13})
            hook({"status": "finished", "downloaded_bytes": 13, "total_bytes": 13})
            Path(self.options["outtmpl"].replace("%(ext)s", "m4a")).write_bytes(b"fallback-file")

    class State(_FakeState):
        def __init__(self, accepts_stream):
            super().__init__()
            self.accepts_stream = accepts_stream
            self.reports = []

        def verifyStream(self, link, *_args):
            assert link == url and not search_finished.is_set()
            return self.accepts_stream

        def verifyCandidate(self, path, link, kind, _title):
            assert not self.accepts_stream and link == url and kind == "music_video"
            assert Path(path).read_bytes() == b"fallback-file"
            return "ok"

        def fetchTimings(self, report):
            assert not search_finished.is_set()
            self.reports.append(json.loads(report))

    monkeypatch.setattr(ed, "YoutubeDL", YoutubeDL)
    monkeypatch.setattr(ed, "_iter_search", slow_studio_search)
    for accepts_stream in (True, False):
        release_search.clear()
        search_started.clear()
        search_finished.clear()
        state = State(accepts_stream)
        target = tmp_path / f"fast-direct-{accepts_stream}.audio"
        try:
            result = ed.fetch(
                url,
                "Song",
                "Artist",
                target,
                tmp_path / "qjs",
                state,
                expected_duration_s=214,
                stream_first=True,
            )
            assert len(state.reports) == 1
            report = state.reports[0]
            phases = report["workers"]["direct"]
            assert "extract" in phases and "buffer" in phases
            assert "search" in report["workers"]["search"]
            if accepts_stream:
                assert json.loads(result) == {"video": url, "streamed": True}
                assert report["outcome"] == "stream" and not target.exists()
                assert "prefer_studio" not in phases and "transfer" not in phases
            else:
                assert json.loads(result) == {"video": url}
                assert report["outcome"] == "download"
                assert phases["prefer_studio"] >= 60
                assert "transfer" in phases and "verify" in phases
                assert target.read_bytes() == b"fallback-file"
        finally:
            release_search.set()
            assert search_finished.wait(timeout=2.0)


def test_stream_first_skips_a_recording_rejected_by_the_file_matcher(tmp_path, monkeypatch):
    ed = _load_embedded_downloader(monkeypatch)
    wrong = "https://www.youtube.com/watch?v=wrong000001"
    correct = "https://www.youtube.com/watch?v=right000001"
    attempts = []

    class YoutubeDL:
        def __init__(self, opts):
            self.opts = opts

        def __enter__(self):
            return self

        def __exit__(self, *_args):
            return False

        def extract_info(self, link, download):
            attempts.append(link)
            return {
                "title": "Song",
                "url": f"https://example.org/{link.split('=')[-1]}.m4a",
                "protocol": "https",
                "ext": "m4a",
                "vcodec": "none",
            }

        def process_info(self, _info):
            Path(self.opts["outtmpl"].replace("%(ext)s", "m4a")).write_bytes(b"candidate")

    class State(_FakeState):
        def __init__(self):
            super().__init__()
            self.rejected = set()

        def allowsCandidate(self, video):
            return video not in self.rejected

        def verifyStream(self, video, *_args):
            return video == correct

        def verifyCandidate(self, _path, video, *_args):
            assert video == wrong
            self.rejected.add(video)
            return "reject:no_matching_audio_section"

    monkeypatch.setattr(ed, "YoutubeDL", YoutubeDL)
    monkeypatch.setattr(
        ed, "_iter_search", lambda *_args, **_kwargs: iter([wrong, wrong, wrong, correct])
    )
    state = State()
    target = tmp_path / "alternate.audio"
    result = ed.fetch(
        None, "Song", "Artist", target, tmp_path / "qjs", state, fast_mode=True, stream_first=True
    )
    assert json.loads(result) == {"video": correct, "streamed": True}
    assert attempts == [wrong, correct]
    assert not target.exists()

    retry = ed.fetch(
        wrong, "Song", "Artist", target, tmp_path / "qjs", state, fast_mode=True, stream_first=True
    )
    assert json.loads(retry) == {"video": correct, "streamed": True}
    assert attempts == [wrong, correct, correct]


def test_search_tries_another_video_before_retrying_a_forbidden_stream(tmp_path, monkeypatch):
    ed = _load_embedded_downloader(monkeypatch)
    forbidden = "https://www.youtube.com/watch?v=blocked0001"
    alternate = "https://www.youtube.com/watch?v=sources0001"
    attempts = []

    class YoutubeDL:
        def __init__(self, opts):
            self.opts = opts

        def __enter__(self):
            return self

        def __exit__(self, *_args):
            return False

        def download(self, links):
            attempts.append(links[0])
            if links[0] == forbidden:
                raise RuntimeError("HTTP Error 403: Forbidden")
            Path(self.opts["outtmpl"].replace("%(ext)s", "m4a")).write_bytes(b"alternate-audio")

    monkeypatch.setattr(ed, "YoutubeDL", YoutubeDL)
    monkeypatch.setattr(ed, "_iter_search", lambda *_args, **_kwargs: iter([forbidden, alternate]))
    target = tmp_path / "alternate.audio"
    raw = ed.fetch(None, "Song", "Artist", target, tmp_path / "qjs", _FakeState(), fast_mode=True)
    assert json.loads(raw) == {"video": alternate}
    assert attempts == [forbidden, alternate]
    assert target.read_bytes() == b"alternate-audio"


def test_fetch_does_not_publish_a_candidate_after_verification_times_out(tmp_path, monkeypatch):
    ed = _load_embedded_downloader(monkeypatch)
    monkeypatch.setattr(ed, "FAST_FETCH_BUDGET_S", 0.2)
    monkeypatch.setattr(ed, "VERIFY_GRACE_S", 0.1)
    target = tmp_path / "late.audio"
    released = threading.Event()
    worker_done = threading.Event()

    class State(_FakeState):
        def verifyCandidate(self, _path, _link, _kind, _title):
            released.wait(timeout=2.0)
            return "ok"

    class YoutubeDL:
        def __init__(self, opts):
            self.opts = opts

        def __enter__(self):
            return self

        def __exit__(self, *_args):
            return False

        def download(self, _links):
            Path(self.opts["outtmpl"].replace("%(ext)s", "m4a")).write_bytes(b"delayed-audio")

    original_move = ed.shutil.move

    def reject_late_move(*args, **kwargs):
        worker_done.set()
        return original_move(*args, **kwargs)

    monkeypatch.setattr(ed.shutil, "move", reject_late_move)
    monkeypatch.setattr(ed, "YoutubeDL", YoutubeDL)
    monkeypatch.setattr(ed, "_iter_search", lambda *_args, **_kwargs: iter([]))
    url = "https://www.youtube.com/watch?v=verify00001"
    try:
        raw = ed.fetch(url, "Song", "Artist", target, tmp_path / "qjs", State(), fast_mode=True)
        failure = json.loads(raw)
        assert "timed out at verify:verify00001" in failure["error"]
        assert "retryable" not in failure
    finally:
        released.set()
    assert not worker_done.wait(timeout=0.2)
    assert not target.exists()


def test_fetch_marks_extraction_timeout_for_immediate_recovery(tmp_path, monkeypatch):
    ed = _load_embedded_downloader(monkeypatch)
    monkeypatch.setattr(ed, "FAST_FETCH_BUDGET_S", 0.25)
    url = "https://www.youtube.com/watch?v=retry000001"
    target = tmp_path / "recovered.audio"
    release = threading.Event()
    attempts = []

    class YoutubeDL:
        def __init__(self, opts):
            self.opts = opts

        def __enter__(self):
            return self

        def __exit__(self, *_args):
            return False

        def download(self, _links):
            attempts.append(1)
            if len(attempts) == 1:
                release.wait(timeout=3.0)
                return
            Path(self.opts["outtmpl"].replace("%(ext)s", "m4a")).write_bytes(b"recovered-audio")

    monkeypatch.setattr(ed, "YoutubeDL", YoutubeDL)
    monkeypatch.setattr(ed, "_iter_search", lambda *_args, **_kwargs: iter([]))
    args = (url, "Song", "Artist", target, tmp_path / "qjs", _FakeState())
    try:
        failure = json.loads(ed.fetch(*args, fast_mode=True))
        assert failure["retryable"] is True
        assert "timed out at dl:retry000001:extract" in failure["error"]
        assert not target.exists()
        assert json.loads(ed.fetch(*args, quick_recovery=True)) == {"video": url}
        assert target.read_bytes() == b"recovered-audio"
        assert len(attempts) == 2
    finally:
        release.set()


def test_fetch_does_not_abort_during_post_download_verification(tmp_path, monkeypatch):
    ed = _load_embedded_downloader(monkeypatch)
    monkeypatch.setattr(ed, "FAST_FETCH_BUDGET_S", 0.25)
    target = tmp_path / "verified.audio"
    quickjs = tmp_path / "qjs"
    quickjs.write_bytes(b"")

    class _VerifyState:
        def isActive(self):
            return True

        def stage(self, _msg):
            pass

        def lookupVideo(self):
            return None

        def verifyCandidate(self, _path, _link, _kind, _title):
            # Verification completes after the 0.25s fetch budget expires, inside grace window.
            time.sleep(0.4)
            return "ok"

    class FakeYoutubeDL:
        def __init__(self, opts):
            self.outtmpl = opts["outtmpl"]
            self.base_filter = opts["match_filter"]

        def __enter__(self):
            return self

        def __exit__(self, *_args):
            return False

        def download(self, links):
            info = {
                "webpage_url": links[0],
                "title": "R.E.M (Official Audio)",
                "channel": "Ariana Grande - Topic",
                "duration": 246,
                "tags": [],
            }
            if self.base_filter(info):
                return
            out = Path(self.outtmpl.replace("%(ext)s", "m4a"))
            out.write_bytes(b"verified-audio")

    monkeypatch.setattr(ed, "YoutubeDL", FakeYoutubeDL)
    monkeypatch.setattr(
        ed,
        "_iter_search",
        lambda *_args, **_kwargs: iter([]),
    )
    raw = ed.fetch(
        "https://www.youtube.com/watch?v=AVPEP_KSldA",
        "R.E.M",
        "Ariana Grande",
        target,
        quickjs,
        _VerifyState(),
        fast_mode=True,
    )
    assert json.loads(raw) == {"video": "https://www.youtube.com/watch?v=AVPEP_KSldA"}
    assert target.read_bytes() == b"verified-audio"


def test_short_track_auto_detected_by_duration_under_140s(tmp_path, monkeypatch):
    ed = _load_embedded_downloader(monkeypatch)
    seen_formats = []
    target = tmp_path / "short.audio"
    quickjs = tmp_path / "qjs"
    quickjs.write_bytes(b"")

    class _FakeState:
        def isActive(self):
            return True

        def stage(self, _msg):
            pass

        def lookupVideo(self):
            return None

    class FakeYoutubeDL:
        def __init__(self, opts):
            self.outtmpl = opts["outtmpl"]
            self.base_filter = opts["match_filter"]
            seen_formats.append(opts["format"])

        def __enter__(self):
            return self

        def __exit__(self, *_args):
            return False

        def download(self, links):
            info = {
                "webpage_url": links[0],
                "title": "Short Song (Official Audio)",
                "channel": "Artist - Topic",
                "duration": 118,  # < 2:20 (140s)
                "tags": [],
            }
            if self.base_filter(info):
                return
            out = Path(self.outtmpl.replace("%(ext)s", "m4a"))
            out.write_bytes(b"short-audio")

    monkeypatch.setattr(ed, "YoutubeDL", FakeYoutubeDL)
    monkeypatch.setattr(
        ed,
        "_iter_search",
        lambda title, artist, is_active=None, clean_only=False, require_clean_tag=False, fast_mode=False, short_track=False: (
            iter([])
        ),
    )
    raw = ed.fetch(
        "https://www.youtube.com/watch?v=shorttrack1",
        "Short Song",
        "Artist",
        target,
        quickjs,
        _FakeState(),
        fast_mode=True,
        short_track=True,
    )
    assert json.loads(raw)["video"] == "https://www.youtube.com/watch?v=shorttrack1"
    assert ed.SHORT_PLAYABLE in seen_formats
    assert target.read_bytes() == b"short-audio"


def test_rejected_short_teaser_does_not_poison_long_track_budget(tmp_path, monkeypatch):
    ed = _load_embedded_downloader(monkeypatch)
    monkeypatch.setattr(ed, "SHORT_FETCH_BUDGET_S", 0.01)
    monkeypatch.setattr(ed, "MAX_FETCH_BUDGET_S", 5.0)
    target = tmp_path / "freebird.audio"
    quickjs = tmp_path / "qjs"
    quickjs.write_bytes(b"")

    class _FakeState:
        def isActive(self):
            return True

        def stage(self, _msg):
            pass

        def lookupVideo(self):
            return None

    class FakeYoutubeDL:
        def __init__(self, opts):
            self.outtmpl = opts["outtmpl"]
            self.base_filter = opts["match_filter"]

        def __enter__(self):
            return self

        def __exit__(self, *_args):
            return False

        def download(self, links):
            if "teaser1" in links[0]:
                info = {
                    "webpage_url": links[0],
                    "title": "Free Bird Official Teaser",
                    "channel": "Lynyrd Skynyrd",
                    "duration": 35,
                    "tags": [],
                }
                reason = self.base_filter(info)
                assert reason is not None
                return
            # Allow SHORT_FETCH_BUDGET_S (0.01s) to pass if short_state had been poisoned.
            import time

            time.sleep(0.05)
            info = {
                "webpage_url": links[0],
                "title": "Free Bird (Official Audio)",
                "channel": "Lynyrd Skynyrd - Topic",
                "duration": 550,
                "tags": [],
            }
            if self.base_filter(info):
                return
            out = Path(self.outtmpl.replace("%(ext)s", "m4a"))
            out.write_bytes(b"free-bird-audio")

    monkeypatch.setattr(ed, "YoutubeDL", FakeYoutubeDL)
    monkeypatch.setattr(
        ed,
        "_iter_search",
        lambda title, artist, is_active=None, clean_only=False, require_clean_tag=False, fast_mode=False, short_track=False, err_sink=None: (
            iter(
                [
                    "https://www.youtube.com/watch?v=shortteaser1",
                    "https://www.youtube.com/watch?v=0LwcvjNJTuM",
                ]
            )
        ),
    )
    raw = ed.fetch(
        None,
        "Free Bird",
        "Lynyrd Skynyrd",
        target,
        quickjs,
        _FakeState(),
        fast_mode=False,
        short_track=False,
    )
    assert json.loads(raw) == {"video": "https://www.youtube.com/watch?v=0LwcvjNJTuM"}
    assert target.read_bytes() == b"free-bird-audio"


def test_run_search_surfaces_exception_message(tmp_path, monkeypatch):
    ed = _load_embedded_downloader(monkeypatch)
    target = tmp_path / "searchfail.audio"
    quickjs = tmp_path / "qjs"
    quickjs.write_bytes(b"")

    class _FakeState:
        def isActive(self):
            return True

        def stage(self, _msg):
            pass

        def lookupVideo(self):
            return None

    class FailingSearchYtdl:
        def __init__(self, _opts):
            pass

        def __enter__(self):
            return self

        def __exit__(self, *_args):
            return False

        def extract_info(self, *_args, **_kwargs):
            raise RuntimeError("search socket timed out")

    monkeypatch.setattr(ed, "YoutubeDL", FailingSearchYtdl)
    raw = ed.fetch(
        None,
        "Love Me Not",
        "Ravyn Lenae",
        target,
        quickjs,
        _FakeState(),
        fast_mode=True,
    )
    payload = json.loads(raw)
    assert "search socket timed out" in payload["error"]


def test_ranked_videos_rejects_lofi_flip_and_short_fan_edits_by_duration(monkeypatch):
    ed = _load_embedded_downloader(monkeypatch)
    entries = [
        {
            "id": "QXljJFu4nJk",
            "title": "Idhu Varai (Lofi Flip)",
            "channel": "Yuvan Shankar Raja - Topic",
            "duration": 129,
        },
        {
            "id": "-H_ETm5RbYY",
            "title": "Idhu Varai song all Heroes version | Goa | Yuvan Shankar Raja",
            "channel": "Iwin Talkies",
            "duration": 121,
        },
        {
            "id": "_-pdljs3KJA",
            "title": "Yuvanshankar Raja | Goa - Idhu Varai Video",
            "channel": "SonyMusicSouthVEVO",
            "channel_is_verified": True,
            "duration": 290,
        },
    ]
    ranked = ed.ranked_videos(
        'Idhu Varai (From "Goa")',
        "Yuvan Shankar Raja, Ajesh Ashok & Andrea Jeremiah",
        entries,
        expected_duration_s=284,
    )
    assert ranked == ["https://www.youtube.com/watch?v=_-pdljs3KJA"]


def test_fetch_defers_direct_music_video_so_label_lyric_audio_wins(tmp_path, monkeypatch):
    ed = _load_embedded_downloader(monkeypatch)
    target = tmp_path / "kadhale.audio"
    quickjs = tmp_path / "qjs"
    quickjs.write_bytes(b"")

    entries = [
        {
            "id": "L8V3ylj4NUA",
            "title": "Kadhale Kadhale Video Song | Indru Netru Naalai",
            "channel": "Think Music India",
            "duration": 295,
        },
        {
            "id": "4HZN0XHfw88",
            "title": "Kadhale Kadhale Song with Lyrics | Indru Netru Naalai",
            "channel": "Think Music India",
            "duration": 207,
        },
    ]

    class FilteringYtdl:
        def __init__(self, opts):
            self.opts = opts

        def __enter__(self):
            return self

        def __exit__(self, *_args):
            return False

        def download(self, links):
            link = links[0]
            info = (
                {
                    "webpage_url": link,
                    "title": "Kadhale Kadhale Video Song | Indru Netru Naalai",
                    "channel": "Think Music India",
                    "duration": 295,
                    "tags": [],
                }
                if "L8V3ylj4NUA" in link
                else {
                    "webpage_url": link,
                    "title": "Kadhale Kadhale Song with Lyrics | Indru Netru Naalai",
                    "channel": "Think Music India",
                    "duration": 207,
                    "tags": [],
                }
            )
            if self.opts["match_filter"](info, incomplete=False):
                return
            out = Path(self.opts["outtmpl"].replace("%(ext)s", "m4a"))
            out.write_bytes(b"lyric-audio")

    class _FakeState:
        def isActive(self):
            return True

        def stage(self, _msg):
            pass

        def lookupVideo(self):
            return None

    monkeypatch.setattr(ed, "YoutubeDL", FilteringYtdl)
    monkeypatch.setattr(ed, "_run_search", lambda _q, **_kw: entries)

    raw = ed.fetch(
        "https://www.youtube.com/watch?v=L8V3ylj4NUA",
        'Kadhale Kadhale (From "Indru Netru Naalai")',
        "Shankar Mahadevan & Padmalatha",
        target,
        quickjs,
        _FakeState(),
        expected_duration_s=207,
    )
    assert json.loads(raw) == {"video": "https://www.youtube.com/watch?v=4HZN0XHfw88"}
    assert target.read_bytes() == b"lyric-audio"


def test_fetch_defers_shortened_direct_music_video_when_studio_duration_known(
    tmp_path, monkeypatch
):
    ed = _load_embedded_downloader(monkeypatch)
    target = tmp_path / "easylover.audio"
    quickjs = tmp_path / "qjs"
    quickjs.write_bytes(b"")

    entries = [
        {
            "id": "JkRKT6T0QLg",
            "title": "Philip Bailey, Phil Collins - Easy Lover",
            "channel": "PhilipBaileyVEVO",
            "duration": 287,
        },
        {
            "id": "Hr9GJUcP1-g",
            "title": "Philip Bailey, Phil Collins - Easy Lover (Audio)",
            "channel": "EarthWindandFireVEVO",
            "duration": 306,
        },
    ]

    class FilteringYtdl:
        def __init__(self, opts):
            self.opts = opts

        def __enter__(self):
            return self

        def __exit__(self, *_args):
            return False

        def download(self, links):
            link = links[0]
            info = (
                {
                    "webpage_url": link,
                    "title": "Philip Bailey, Phil Collins - Easy Lover",
                    "channel": "PhilipBaileyVEVO",
                    "duration": 287,
                    "tags": [],
                }
                if "JkRKT6T0QLg" in link
                else {
                    "webpage_url": link,
                    "title": "Philip Bailey, Phil Collins - Easy Lover (Audio)",
                    "channel": "EarthWindandFireVEVO",
                    "duration": 306,
                    "tags": [],
                }
            )
            if self.opts["match_filter"](info, incomplete=False):
                return
            out = Path(self.opts["outtmpl"].replace("%(ext)s", "m4a"))
            out.write_bytes(b"studio-audio")

    class _FakeState:
        def isActive(self):
            return True

        def stage(self, _msg):
            pass

        def lookupVideo(self):
            return None

    monkeypatch.setattr(ed, "YoutubeDL", FilteringYtdl)
    monkeypatch.setattr(ed, "_run_search", lambda _q, **_kw: entries)

    raw = ed.fetch(
        "https://www.youtube.com/watch?v=JkRKT6T0QLg",
        "Easy Lover",
        "Philip Bailey & Phil Collins",
        target,
        quickjs,
        _FakeState(),
        expected_duration_s=304,
    )
    assert json.loads(raw) == {"video": "https://www.youtube.com/watch?v=Hr9GJUcP1-g"}
    assert target.read_bytes() == b"studio-audio"


def test_clean_mode_strips_brackets_and_falls_back_to_non_explicit_topic_audio(
    tmp_path, monkeypatch
):
    ed = _load_embedded_downloader(monkeypatch)
    target = tmp_path / "highest.audio"
    quickjs = tmp_path / "qjs"
    quickjs.write_bytes(b"")

    entries = [
        {
            "id": "explicit001",
            "title": "Travis Scott - HIGHEST IN THE ROOM (Explicit)",
            "channel": "Travis Scott",
            "duration": 177,
        },
        {
            "id": "topic000002",
            "title": "HIGHEST IN THE ROOM (REMIX)",
            "channel": "Travis Scott - Topic",
            "duration": 245,
        },
    ]

    class FilteringYtdl:
        def __init__(self, opts):
            self.opts = opts

        def __enter__(self):
            return self

        def __exit__(self, *_args):
            return False

        def download(self, links):
            link = links[0]
            info = (
                {
                    "webpage_url": link,
                    "title": "Travis Scott - HIGHEST IN THE ROOM (Explicit)",
                    "channel": "Travis Scott",
                    "duration": 177,
                    "tags": [],
                }
                if "explicit001" in link
                else {
                    "webpage_url": link,
                    "title": "HIGHEST IN THE ROOM (REMIX)",
                    "channel": "Travis Scott - Topic",
                    "duration": 245,
                    "tags": [],
                }
            )
            if self.opts["match_filter"](info, incomplete=False):
                return
            out = Path(self.opts["outtmpl"].replace("%(ext)s", "m4a"))
            out.write_bytes(b"clean-topic-audio")

    class _FakeState:
        def isActive(self):
            return True

        def stage(self, _msg):
            pass

        def lookupVideo(self):
            return None

    monkeypatch.setattr(ed, "YoutubeDL", FilteringYtdl)
    monkeypatch.setattr(ed, "_run_search", lambda _q, **_kw: entries)

    raw = ed.fetch(
        None,
        "HIGHEST IN THE ROOM (REMIX) [feat. ROSALÍA & Lil Baby]",
        "Travis Scott",
        target,
        quickjs,
        _FakeState(),
        clean_only=True,
        track_is_explicit=True,
    )
    assert json.loads(raw) == {"video": "https://www.youtube.com/watch?v=topic000002"}
    assert target.read_bytes() == b"clean-topic-audio"


def test_fast_mode_allows_immediate_direct_download(tmp_path, monkeypatch):
    ed = _load_embedded_downloader(monkeypatch)
    direct_url = "https://www.youtube.com/watch?v=directmv001"
    target = tmp_path / "fast.audio"
    quickjs = tmp_path / "qjs"
    quickjs.write_bytes(b"")

    class DirectYtdl:
        def __init__(self, opts):
            self.opts = opts

        def __enter__(self):
            return self

        def __exit__(self, *_args):
            return False

        def download(self, links):
            link = links[0]
            info = {
                "webpage_url": link,
                "title": "Artist - Song (Official Music Video)",
                "channel": "ArtistVEVO",
                "duration": 210,
                "tags": [],
            }
            if self.opts["match_filter"](info, incomplete=False):
                return
            out = Path(self.opts["outtmpl"].replace("%(ext)s", "m4a"))
            out.write_bytes(b"fast-direct-audio")

    class _FakeState:
        def isActive(self):
            return True

        def stage(self, _msg):
            pass

        def lookupVideo(self):
            return None

    monkeypatch.setattr(ed, "YoutubeDL", DirectYtdl)
    monkeypatch.setattr(ed, "_run_search", lambda _q, **_kw: [])

    raw = ed.fetch(
        direct_url,
        "Song",
        "Artist",
        target,
        quickjs,
        _FakeState(),
        fast_mode=True,
        expected_duration_s=210,
    )
    assert json.loads(raw) == {"video": direct_url}
    assert target.read_bytes() == b"fast-direct-audio"


def test_primary_options_prefers_visionos_tv_samsung_and_ipv4(tmp_path, monkeypatch):
    ed = _load_embedded_downloader(monkeypatch)
    opts = ed.options(
        tmp_path,
        tmp_path / "qjs",
        lambda _d: None,
        fast_mode=True,
    )
    assert opts["source_address"] == "0.0.0.0"
    assert opts["extractor_args"]["youtube"]["player_client"] == [
        "visionos",
        "tv_samsung",
        "android_vr",
    ]
    assert ed.FAST_FETCH_BUDGET_S >= 18.0


def test_live_title_allows_official_live_video_and_performance(monkeypatch):
    ed = _load_embedded_downloader(monkeypatch)
    live_title = "Kasih Sayang Kepada Orang Tua (Live Version)"
    live_words = set(ed.normalized(live_title).split())
    live_text = ed.normalized(live_title)
    assert not ed._has_forbidden_alternate(
        ed.normalized("Mawang - Kasih Sayang Kepada Orang Tua (Official Live Video)"),
        live_words,
        live_text,
    )
    assert not ed._has_forbidden_alternate(
        ed.normalized("Mawang - Kasih Sayang Kepada Orang Tua (Live Performance)"),
        live_words,
        live_text,
    )

    studio_title = "Dreams"
    studio_words = set(ed.normalized(studio_title).split())
    studio_text = ed.normalized(studio_title)
    assert ed._has_forbidden_alternate(
        ed.normalized("Fleetwood Mac - Dreams (Official Live Video)"),
        studio_words,
        studio_text,
    )
    assert ed._has_forbidden_alternate(
        ed.normalized("Fleetwood Mac - Dreams (Live Performance)"),
        studio_words,
        studio_text,
    )
