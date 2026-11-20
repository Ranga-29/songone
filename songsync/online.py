"""Opt-in online recognition and simultaneous MP3 conversion helpers."""

import io
import json
import math
import os
import re
import shutil
import subprocess
import time
import unicodedata
from collections.abc import Callable, Iterable
from dataclasses import dataclass
from enum import StrEnum
from pathlib import Path
from tempfile import TemporaryDirectory
from threading import Condition, Event, Lock, Thread
from urllib.parse import parse_qs, quote_plus, urlencode, urlsplit
from urllib.request import HTTPRedirectHandler, ProxyHandler, Request, build_opener

import numpy as np
from scipy.io import wavfile

from songsync.audio_io import AudioError, Recording
from songsync.download_manager import validate_downloaded_file
from songsync.versioning import romanized_fold, title_matches_text

PROGRESSIVE_CHECK_SECONDS = (2, 4, 6, 8, 12)
MAX_DURATION_S = 720
ALTERNATE_ALWAYS = re.compile(
    r"\b(?:cover|mashup|nightcore|equalizer|making video|reaction|8d audio|"
    r"stage performance|audio launch|success meet|jukebox|1 hour|teaser|promo|trailer|ringtone)\b"
)
ALTERNATE_CONDITIONAL_PHRASES = re.compile(r"\b(?:sped up|slowed|bass boosted)\b")
ALTERNATE_CONDITIONAL = (
    "live",
    "concert",
    "concerts",
    "tour",
    "festival",
    "unplugged",
    "session",
    "sessions",
    "rehearsal",
    "soundcheck",
    "encore",
    "remix",
    "karaoke",
    "instrumental",
    "acoustic",
    "coachella",
    "glastonbury",
    "wembley",
    "woodstock",
    "npr",
    "kexp",
    "snl",
    "mtv",
    "grammy",
    "grammys",
    "colors",
)
LIVE_PHRASE_RE = re.compile(
    r"\b(?:tiny desk|live lounge|bbc radio|jools holland|madison square garden|royal albert hall|"
    r"live aid|vevo live|at the bbc|in concert|live at|live from|live on|official live|"
    r"live performance|live session|live video|a colors show|colors studio|on tour|world tour|"
    r"recorded live)\b"
)
LANGUAGE_TAGS = frozenset(
    {
        "hindi",
        "tamil",
        "telugu",
        "malayalam",
        "kannada",
        "bengali",
        "marathi",
        "punjabi",
        "gujarati",
        "bhojpuri",
        "odia",
        "spanish",
        "french",
        "german",
        "italian",
        "portuguese",
        "arabic",
        "korean",
        "japanese",
        "dubbed",
    }
)
SOURCE_CREDIT = re.compile(r'\s*\(from\s+["“]([^"”]+)["”]\)\s*$', re.IGNORECASE)
EDITION_SUFFIX = re.compile(
    r"\s*(?:\([^)]*(?:remaster(?:ed)?|version|mix|edit|mono|stereo|feat\.?|ft\.?|with\s+[^)]+|explicit|clean|\b\d{4}\b)[^)]*\)"
    r"|\[[^\]]*(?:remaster(?:ed)?|version|mix|edit|audio|video|explicit|clean|\b\d{4}\b)[^\]]*\]"
    r"|-\s*(?:(?:\d{4}\s+)?remaster(?:ed)?(?:\s+\d{4})?|(?:single|album|mono|stereo|original|soundtrack|radio)\s*(?:version|mix|edit)?|mono|stereo|\d{4}))\s*$",
    re.IGNORECASE,
)
TRAILING_PARENS = re.compile(r"\s*\([^)]+\)\s*$")
CREDIT_SEPARATOR = re.compile(
    r"\s*,\s*|\s+&\s+|\s+(?:feat\.?|ft\.?|with)\s+|\s+×\s+", re.IGNORECASE
)


@dataclass(frozen=True)
class DiscoveredTrack:
    title: str
    artist: str
    url: str | None
    key: str = ""

    @property
    def search_url(self) -> str:
        query = urlencode({"search_query": f"{self.artist} {self.title}".strip()})
        return f"https://www.youtube.com/results?{query}"

    def same_song(self, other: "DiscoveredTrack | None") -> bool:
        if other is None:
            return False
        if self.key and other.key:
            return self.key == other.key
        return (
            self.title.casefold() == other.title.casefold()
            and self.artist.casefold() == other.artist.casefold()
        )


@dataclass(frozen=True)
class Recognition:
    track: DiscoveredTrack
    match_count: int
    time_skew: float
    freq_skew: float
    confident: bool


class RecognitionStatus(StrEnum):
    MATCHED = "MATCHED"
    NO_MATCH = "NO_MATCH"
    AMBIGUOUS = "AMBIGUOUS"
    TIMEOUT = "TIMEOUT"
    SERVICE_ERROR = "SERVICE_ERROR"
    POOR_AUDIO = "POOR_AUDIO"
    CANCELLED = "CANCELLED"


@dataclass(frozen=True)
class RecognitionOutcome:
    status: RecognitionStatus
    track: DiscoveredTrack | None
    attempt_id: int
    duration_ms: float
    retry_count: int
    candidates: tuple[DiscoveredTrack, ...] = ()
    rejection_reason: str | None = None
    id_confidence: float = 0.0


def is_confident_match(
    sample_ms: int, match_count: int, time_skew: float, freq_skew: float
) -> bool:
    if match_count < 1 or not (math.isfinite(time_skew) and math.isfinite(freq_skew)):
        return False
    if sample_ms < 4000:
        return abs(time_skew) <= 0.015 and abs(freq_skew) <= 0.015
    return abs(time_skew) <= 0.025 and abs(freq_skew) <= 0.025


def video_url(value: str) -> str:
    parsed = urlsplit(value.strip())
    if parsed.scheme == "https" and parsed.netloc in {
        "youtube.com",
        "www.youtube.com",
        "m.youtube.com",
    }:
        ident = parse_qs(parsed.query).get("v", [""])[0] if parsed.path == "/watch" else ""
    elif parsed.scheme == "https" and parsed.netloc == "youtu.be":
        ident = parsed.path.lstrip("/")
    else:
        ident = ""
    if not re.fullmatch(r"[A-Za-z0-9_-]{11}", ident):
        raise ValueError("Enter a YouTube video link such as a watch or youtu.be link.")
    return f"https://www.youtube.com/watch?v={ident}"


def _search_text(text: str) -> str:
    cleaned = re.sub(r"['’`]", "", unicodedata.normalize("NFKC", text).casefold())
    return " ".join(re.findall(r"[^\W_]+", cleaned))


def _song_source(title: str) -> tuple[str, str]:
    match = SOURCE_CREDIT.search(title)
    return (title[: match.start()], match.group(1)) if match else (title, "")


def _strip_edition_suffixes(title: str) -> str:
    cleaned = title.strip()
    while True:
        updated = EDITION_SUFFIX.sub("", cleaned).strip()
        if updated == cleaned or not updated:
            return cleaned
        cleaned = updated


def _title_variants(raw_title: str) -> tuple[list[str], str]:
    without_album, album = _song_source(raw_title)
    base = _strip_edition_suffixes(without_album)
    stripped_parens = TRAILING_PARENS.sub("", base).strip()
    variants: list[str] = []
    for candidate in (without_album, base, stripped_parens, raw_title):
        norm = _search_text(candidate)
        if norm and norm not in variants and (candidate != stripped_parens or len(norm) >= 4):
            variants.append(norm)
    return variants, _search_text(album)


def _merge_initials(name: str) -> str:
    parts = name.split()
    out: list[str] = []
    i = 0
    while i < len(parts):
        if len(parts[i]) == 1 and i + 1 < len(parts) and len(parts[i + 1]) == 1:
            run = parts[i]
            while i + 1 < len(parts) and len(parts[i + 1]) == 1:
                i += 1
                run += parts[i]
            out.append(run)
        else:
            out.append(parts[i])
        i += 1
    return " ".join(out)


def _has_forbidden_alternate(extra: str, expected_words: set[str], expected_text: str = "") -> bool:
    if ALTERNATE_ALWAYS.search(extra):
        return True
    if any(
        match.group(0) not in expected_text
        for match in ALTERNATE_CONDITIONAL_PHRASES.finditer(extra)
    ):
        return True
    if any(
        word not in expected_words and re.search(rf"\b{word}\b", extra)
        for word in ALTERNATE_CONDITIONAL
    ):
        return True
    return any(match.group(0) not in expected_text for match in LIVE_PHRASE_RE.finditer(extra))


def _language_penalty(extra_words: set[str], expected_langs: set[str]) -> int | None:
    if "dubbed" in extra_words and "dubbed" not in expected_langs:
        return None
    extra_langs = (extra_words & LANGUAGE_TAGS) - expected_langs
    if not extra_langs:
        return 0
    if expected_langs or "version" in extra_words:
        return None
    return -6 * len(extra_langs)


def _rank_videos(track: DiscoveredTrack, videos: Iterable[dict]) -> list[str]:
    title_variants, album = _title_variants(track.title)
    names = {
        _search_text(track.artist),
        *(_search_text(name) for name in CREDIT_SEPARATOR.split(track.artist)),
    }
    for name in list(names):
        if name.startswith("the ") and len(name) > 4:
            names.add(name[4:])
        merged = _merge_initials(name)
        if merged != name:
            names.add(merged)
    names.discard("")
    if not title_variants or not names:
        return []
    compact = {name.replace(" ", "") for name in names}
    shortened = set()
    for name in names:
        short = " ".join(part for part in name.split() if len(part) > 1)
        if short != name and len(short) >= 4:
            shortened.add(short)
    artist_channels = {
        name + suffix for name in compact for suffix in ("", "topic", "vevo", "official")
    }
    expected_text = " ".join(title_variants)
    expected_words = set(expected_text.split())
    expected_langs = LANGUAGE_TAGS & (
        expected_words | set(" ".join(names).split()) | set(album.split())
    )

    ranked: list[tuple[int, str]] = []
    for video in videos:
        if not isinstance(video, dict):
            continue
        ident = video.get("id") or ""
        if (
            not isinstance(ident, str)
            or not re.fullmatch(r"[A-Za-z0-9_-]{11}", ident)
            or video.get("live_status") in {"is_live", "was_live", "post_live"}
            or video.get("was_live") is True
        ):
            continue
        duration = video.get("duration")
        if isinstance(duration, (int, float)) and duration > MAX_DURATION_S:
            continue
        name = " " + _search_text(video.get("title", "")) + " "
        channel = _search_text(video.get("channel") or video.get("uploader") or "")
        compact_channel = channel.replace(" ", "")
        artist_channel = compact_channel in artist_channels or any(
            len(c) >= 5 and (compact_channel.startswith(c) or compact_channel.endswith(c + "topic"))
            for c in compact
        )
        matched_title = title_matches_text(title_variants, name)
        if matched_title is None:
            continue
        exact_credit = any(
            f" {credit} " in name or f" {romanized_fold(credit)} " in f" {romanized_fold(name)} "
            for credit in (names | compact)
            if credit
        )
        short_credit = any(f" {credit} " in name for credit in shortened)
        album_match = bool(
            album
            and (
                f" {album} " in name or f" {romanized_fold(album)} " in f" {romanized_fold(name)} "
            )
        )
        verified = video.get("channel_is_verified") is True
        if not (artist_channel or exact_credit or (album_match and (short_credit or verified))):
            continue
        extra = name.replace(f" {matched_title} ", " ")
        for credit in names:
            extra = extra.replace(f" {credit} ", " ")
        if _has_forbidden_alternate(f"{extra} {channel}", expected_words, expected_text):
            continue
        lang_score = _language_penalty(set(extra.split()), expected_langs)
        if lang_score is None:
            continue
        topic_channel = channel.endswith(" topic")
        exact_audio = (
            " official audio " in extra
            or (" audio " in extra and " video " not in extra)
            or topic_channel
        )
        lyric_video = " lyric " in extra or " lyrics " in extra
        music_video = (
            " official music video " in extra
            or " official video " in extra
            or " music video " in extra
        )
        score = (
            4 * int(artist_channel)
            + 3 * int(exact_credit)
            + 2 * int(verified)
            + 2 * int(album_match)
            + int(short_credit)
            + 5 * int(exact_audio)
            + 2 * int(topic_channel)
            + 2 * int(lyric_video)
            - (3 if music_video and not exact_audio else 0)
            + lang_score
        )
        ranked.append((score, ident))
    ranked.sort(key=lambda item: item[0], reverse=True)
    return [f"https://www.youtube.com/watch?v={ident}" for _, ident in ranked]


def _select_video(track: DiscoveredTrack, videos: Iterable[dict]) -> str | None:
    ranked = _rank_videos(track, videos)
    return ranked[0] if ranked else None


def recognize_online_details(
    recording: Recording,
    rate: int,
    python: Path,
    stop: Event,
    *,
    resolve_video: bool = True,
) -> Recognition | None:
    clip = io.BytesIO()
    samples = np.clip(recording.samples[-12 * rate :], -1, 1)
    wavfile.write(clip, rate, (samples * 32767).astype(np.int16))
    env = os.environ.copy()
    # A separately installed Python must use its own libraries, including when launched frozen.
    env.pop("PYTHONHOME", None)
    env.pop("PYTHONPATH", None)
    worker = Path(__file__).with_name("online_worker.py")
    cmd = [str(python), "-I", str(worker)]
    if not resolve_video:
        cmd.append("--no-video")
    with subprocess.Popen(
        cmd,
        stdin=subprocess.PIPE,
        stdout=subprocess.PIPE,
        stderr=subprocess.PIPE,
        env=env,
        creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0),
    ) as process:
        try:
            pending = clip.getvalue()
            for _ in range(80):
                if stop.is_set():
                    return None
                try:
                    output, _ = process.communicate(pending, timeout=0.25)
                    break
                except subprocess.TimeoutExpired:
                    pending = None
            else:
                raise AudioError("Online recognition timed out.")
        finally:
            if process.poll() is None:
                process.kill()
    try:
        result = json.loads(output)
    except (ValueError, UnicodeError) as error:
        raise AudioError(
            "Could not start online recognition. Check the Python path in Sources."
        ) from error
    if result is None:
        return None
    if "error" in result:
        raise AudioError(result["error"])
    link = None
    if result.get("url"):
        try:
            link = video_url(result["url"])
        except ValueError:
            pass
    track = DiscoveredTrack(
        result["title"], result.get("artist", ""), link, key=str(result.get("key") or "")
    )
    match_count = int(result.get("match_count") or 0)
    time_skew = float(result.get("time_skew") or 0.0)
    freq_skew = float(result.get("freq_skew") or 0.0)
    sample_ms = round(len(samples) * 1000 / rate)
    return Recognition(
        track=track,
        match_count=match_count,
        time_skew=time_skew,
        freq_skew=freq_skew,
        confident=is_confident_match(sample_ms, match_count, time_skew, freq_skew),
    )


def recognize_online(
    recording: Recording, rate: int, python: Path, stop: Event
) -> DiscoveredTrack | None:
    recognition = recognize_online_details(recording, rate, python, stop)
    return None if recognition is None else recognition.track


def recognize_online_bounded(
    read_seconds: Callable[[float], Recording | None],
    rate: int,
    python: Path,
    stop: Event,
    *,
    attempt_id: int = 1,
    max_budget_s: float = 18.0,
    max_retries: int = 5,
    on_stage: Callable[[str], None] | None = None,
) -> RecognitionOutcome:
    """Bounded progressive online identification with shifted windows and explicit outcomes."""
    started = time.monotonic()
    tentative: DiscoveredTrack | None = None
    seen_candidates: list[DiscoveredTrack] = []
    retry_count = 0
    saw_usable_audio = False
    had_service_error: str | None = None
    had_conflict = False

    def elapsed_ms() -> float:
        return round((time.monotonic() - started) * 1000.0, 2)

    for idx, sec in enumerate(PROGRESSIVE_CHECK_SECONDS[: max(1, max_retries)]):
        if stop.is_set():
            return RecognitionOutcome(
                RecognitionStatus.CANCELLED,
                None,
                attempt_id,
                elapsed_ms(),
                retry_count,
                tuple(seen_candidates),
                "cancelled",
            )
        if (time.monotonic() - started) >= max_budget_s:
            return RecognitionOutcome(
                RecognitionStatus.TIMEOUT,
                None,
                attempt_id,
                elapsed_ms(),
                retry_count,
                tuple(seen_candidates),
                "budget_exhausted",
            )
        if on_stage is not None:
            on_stage(
                f"Listening for the song ({sec}s)…"
                if idx == 0
                else f"Listening to confirm ({sec}s)…"
                if tentative is not None
                else f"Listening for a clearer match ({sec}s)…"
            )
        recording = read_seconds(sec)
        if recording is None or stop.is_set():
            return RecognitionOutcome(
                RecognitionStatus.CANCELLED,
                None,
                attempt_id,
                elapsed_ms(),
                retry_count,
                tuple(seen_candidates),
                "capture_stopped",
            )
        # If leading audio was quiet/unclear or a longer clip failed earlier, probe trailing slice on >=8s.
        samples = recording.samples
        if sec >= 8 and len(samples) > 6 * rate and retry_count >= 2:
            tail = samples[2 * rate :]
            if float(np.std(tail)) >= float(np.std(samples)) * 0.8:
                samples = tail
        if float(np.std(samples)) < 4e-5:
            retry_count += 1
            continue
        saw_usable_audio = True
        probe_rec = Recording(samples=samples, started_at=recording.started_at)
        if on_stage is not None:
            on_stage(
                f"Checking: {tentative.title} ({sec}s)…"
                if tentative is not None
                else f"Checking at {sec}s…"
            )
        try:
            rec = recognize_online_details(probe_rec, rate, python, stop, resolve_video=False)
        except AudioError as exc:
            had_service_error = str(exc)
            retry_count += 1
            continue
        retry_count += 1
        if stop.is_set():
            return RecognitionOutcome(
                RecognitionStatus.CANCELLED,
                None,
                attempt_id,
                elapsed_ms(),
                retry_count,
                tuple(seen_candidates),
                "cancelled",
            )
        if rec is not None:
            if not any(c.same_song(rec.track) for c in seen_candidates):
                seen_candidates.append(rec.track)
            agrees = tentative is not None and tentative.same_song(rec.track)
            if rec.confident or agrees:
                return RecognitionOutcome(
                    RecognitionStatus.MATCHED,
                    rec.track,
                    attempt_id,
                    elapsed_ms(),
                    retry_count,
                    tuple(seen_candidates),
                    None,
                    1.0 if rec.confident else 0.82,
                )
            if tentative is not None and not tentative.same_song(rec.track):
                had_conflict = True
            tentative = rec.track

    if not saw_usable_audio:
        return RecognitionOutcome(
            RecognitionStatus.POOR_AUDIO,
            None,
            attempt_id,
            elapsed_ms(),
            retry_count,
            tuple(seen_candidates),
            "no_usable_audio",
        )
    if had_conflict:
        return RecognitionOutcome(
            RecognitionStatus.AMBIGUOUS,
            None,
            attempt_id,
            elapsed_ms(),
            retry_count,
            tuple(seen_candidates),
            "conflicting_uncorroborated_candidates",
        )
    if had_service_error is not None:
        return RecognitionOutcome(
            RecognitionStatus.SERVICE_ERROR,
            None,
            attempt_id,
            elapsed_ms(),
            retry_count,
            tuple(seen_candidates),
            had_service_error,
        )
    if (time.monotonic() - started) >= max_budget_s:
        return RecognitionOutcome(
            RecognitionStatus.TIMEOUT,
            None,
            attempt_id,
            elapsed_ms(),
            retry_count,
            tuple(seen_candidates),
            "timeout",
        )
    return RecognitionOutcome(
        RecognitionStatus.NO_MATCH,
        None,
        attempt_id,
        elapsed_ms(),
        retry_count,
        tuple(seen_candidates),
        "no_confident_match",
    )


def recognize_online_progressive(
    read_seconds: Callable[[float], Recording | None],
    rate: int,
    python: Path,
    stop: Event,
    *,
    on_stage: Callable[[str], None] | None = None,
) -> DiscoveredTrack | None:
    """Identify a song from one continuous capture, checking bounded adaptive windows."""
    outcome = recognize_online_bounded(read_seconds, rate, python, stop, on_stage=on_stage)
    return outcome.track


class _NoRedirect(HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None


def lookup_shazam_video(track: DiscoveredTrack, *, timeout: float = 6.0) -> str | None:
    """Resolve Shazam's suggested YouTube video link from track metadata."""
    if track.url:
        return track.url
    if not track.artist or not track.title:
        return None
    ident = track.key if re.fullmatch(r"[0-9]{1,20}", track.key) else "1"
    query = quote_plus(f"{track.artist} {track.title}")
    endpoint = f"https://cdn.shazam.com/video/v3/-/US/iphone/{ident}/youtube/video?q={query}"
    req = Request(endpoint, headers={"User-Agent": "song-sync/0.10"})
    client = build_opener(_NoRedirect())
    try:
        with client.open(req, timeout=timeout) as response:
            payload = json.loads(response.read(256 * 1024))
        for action in payload.get("actions") or ():
            if isinstance(action, dict) and action.get("name") == "video:youtube":
                uri = action.get("uri")
                if uri:
                    return video_url(uri)
    except (OSError, ValueError, KeyError, TypeError, AttributeError):
        return None
    return None


def find_videos(track: DiscoveredTrack, port: int) -> list[str]:
    """Return ranked candidate links using metadata only, filtering alternates and dubs."""
    if not track.artist or not track.title:
        return []
    title_without_album, album = _song_source(track.title)
    base_title = _strip_edition_suffixes(title_without_album) or title_without_album
    lead_credit = CREDIT_SEPARATOR.split(track.artist, 1)[0].strip()
    queries = [
        " ".join(part for part in (base_title, album, lead_credit, "official audio") if part),
        " ".join(part for part in (lead_credit, base_title) if part),
        " ".join(part for part in (base_title, lead_credit, "audio") if part),
    ]
    client = build_opener(ProxyHandler({}), _NoRedirect())
    seen: list[str] = []
    for index, text in enumerate(queries):
        if index == 2 and len(seen) >= 2:
            break
        query = urlencode({"q": text})
        try:
            with client.open(f"http://127.0.0.1:{port}/search?{query}", timeout=8) as response:
                videos = json.loads(response.read(128 * 1024))["videos"]
            for link in _rank_videos(track, videos):
                if link not in seen:
                    seen.append(link)
        except (OSError, ValueError, KeyError, TypeError, AttributeError):
            continue
        if len(seen) >= 3:
            break
    return seen


def find_video(track: DiscoveredTrack, port: int) -> str | None:
    """Resolve a link using metadata only, keeping browser search as a fallback."""
    if track.url or not track.artist:
        return track.url
    links = find_videos(track, port)
    return links[0] if links else None


def find_video_parallel(track: DiscoveredTrack, port: int) -> str | None:
    """Race Shazam's YouTube link lookup and ranked converter search simultaneously."""
    if track.url:
        return track.url
    if not track.artist or not track.title:
        return None

    lock = Lock()
    cond = Condition(lock)
    winner: list[str | None] = [None]
    remaining = [2]

    def run(resolver: Callable[[], str | None]) -> None:
        try:
            link = resolver()
            if link:
                with lock:
                    if winner[0] is None:
                        winner[0] = link
                        cond.notify_all()
        finally:
            with lock:
                remaining[0] -= 1
                cond.notify_all()

    for target_fn in (lambda: lookup_shazam_video(track), lambda: find_video(track, port)):
        Thread(target=run, args=(target_fn,), daemon=True).start()

    with lock:
        while winner[0] is None and remaining[0] > 0:
            cond.wait(timeout=0.1)
        return winner[0]


def fetch_mp3(link: str, port: int, target: Path, stop: Event) -> None:
    source = video_url(link)
    base = f"http://127.0.0.1:{port}"
    client = build_opener(ProxyHandler({}), _NoRedirect())
    part = target.with_name(target.name + ".part")
    try:
        with client.open(f"{base}/?{urlencode({'url': source})}", timeout=45) as response:
            token = json.loads(response.read(4096))["token"]
        if not isinstance(token, str) or not re.fullmatch(r"[A-Za-z0-9_-]{1,128}", token):
            raise ValueError("Invalid download token")
        if stop.is_set():
            return
        with client.open(f"{base}/download?{urlencode({'token': token})}", timeout=10) as audio:
            expected_len = -1
            raw_cl = audio.headers.get("Content-Length") if audio.headers else None
            if raw_cl and raw_cl.isdigit():
                expected_len = int(raw_cl)
            with part.open("wb") as output:
                size = 0
                while not stop.is_set() and (block := audio.read(65536)):
                    size += len(block)
                    if size > 64 * 1024 * 1024:
                        raise ValueError("MP3 exceeds 64 MiB")
                    output.write(block)
                if not size and not stop.is_set():
                    raise ValueError("Empty MP3")
            if stop.is_set():
                return
            if expected_len > 0 and size != expected_len:
                raise ValueError(f"Incomplete download ({size}/{expected_len} bytes)")
            if size >= 12:
                header = part.read_bytes()[:32].lstrip().lower()
                if header.startswith((b"<!doctype", b"<html", b"{")):
                    raise ValueError("Server returned an error page instead of audio")
            if size >= 4096:
                report = validate_downloaded_file(
                    part,
                    expected_size_bytes=expected_len if expected_len > 0 else None,
                )
                if not report.valid:
                    raise ValueError(f"Corrupt download: {report.reason}")
            part.replace(target)
    except (OSError, ValueError, KeyError) as error:
        raise AudioError(f"Converter on port {port} could not supply an MP3: {error}") from error
    finally:
        if part.is_file():
            try:
                part.unlink()
            except OSError:
                pass


def fetch_mp3_parallel(
    track: DiscoveredTrack,
    port: int,
    target: Path,
    stop: Event,
    *,
    direct_url: str | None = None,
    on_stage: Callable[[str], None] | None = None,
) -> str:
    """Simultaneously race direct/Shazam video download and ranked YouTube search download."""
    if stop.is_set():
        return ""

    target.parent.mkdir(parents=True, exist_ok=True)
    lock = Lock()
    cond = Condition(lock)
    winner_event = Event()
    worker_stop = Event()
    winner: dict[str, str] = {}
    errors: list[str] = []
    claimed: set[str] = set()
    remaining = [2]

    def still_running() -> bool:
        return not winner_event.is_set() and not stop.is_set()

    def sync_stop_watcher() -> None:
        while not winner_event.is_set() and not stop.is_set():
            with lock:
                if remaining[0] == 0:
                    return
            stop.wait(0.05)
        worker_stop.set()

    def claim(link: str) -> bool:
        with lock:
            if not still_running() or link in claimed:
                return False
            claimed.add(link)
            return True

    def try_download(link: str) -> bool:
        if not claim(link):
            return False
        try:
            with TemporaryDirectory(prefix="songsync-mp3-", dir=target.parent) as directory:
                part = Path(directory) / "track.mp3"
                fetch_mp3(link, port, part, worker_stop)
                if not still_running() or not part.is_file() or part.stat().st_size == 0:
                    return False
                with lock:
                    if winner_event.is_set() or stop.is_set():
                        return False
                    shutil.move(str(part), str(target))
                    winner["video"] = link
                    winner_event.set()
                    worker_stop.set()
                    cond.notify_all()
                    return True
        except AudioError as error:
            with lock:
                errors.append(str(error))
            return False

    def run_direct() -> None:
        try:
            candidate = direct_url or track.url
            canonical: str | None = None
            if candidate:
                try:
                    canonical = video_url(candidate)
                except ValueError as error:
                    with lock:
                        errors.append(str(error))
            elif still_running():
                canonical = lookup_shazam_video(track)
            if canonical and still_running():
                try_download(canonical)
        finally:
            with lock:
                remaining[0] -= 1
                cond.notify_all()

    def run_search() -> None:
        try:
            tries = 0
            for link in find_videos(track, port):
                if not still_running() or tries >= 4:
                    break
                tries += 1
                if try_download(link):
                    return
        finally:
            with lock:
                remaining[0] -= 1
                cond.notify_all()

    if on_stage is not None:
        on_stage(f"Fetching audio from both sources for {track.title}…")

    for name, fn in (
        ("songsync-pc-watcher", sync_stop_watcher),
        ("songsync-pc-direct", run_direct),
        ("songsync-pc-search", run_search),
    ):
        Thread(target=fn, name=name, daemon=True).start()

    with lock:
        while not winner_event.is_set() and not stop.is_set() and remaining[0] > 0:
            cond.wait(timeout=0.1)
        if winner_event.is_set():
            worker_stop.set()
            return winner["video"]
        if stop.is_set():
            worker_stop.set()
            return ""
    raise AudioError(errors[0] if errors else f"Converter on port {port} could not supply an MP3.")
