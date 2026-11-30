"""Download one playable audio stream without transcoding."""

import concurrent.futures
import inspect
import json
import os
import re
import shutil
import tempfile
import threading
import time
import unicodedata
from contextlib import contextmanager
from pathlib import Path
from tempfile import TemporaryDirectory

from yt_dlp import YoutubeDL
from yt_dlp.utils import DownloadError, match_filter_func

CANONICAL_VIDEO = re.compile(r"https://www\.youtube\.com/watch\?v=[A-Za-z0-9_-]{11}")
VIDEO_ID = re.compile(r"[A-Za-z0-9_-]{11}")
ALTERNATE_ALWAYS = re.compile(
    r"\b(?:cover|mashup|nightcore|equalizer|making video|reaction|8d audio|"
    r"stage performance|audio launch|success meet|jukebox|1 hour|slowed reverb|"
    r"teaser|promo|trailer|ringtone)\b"
)
MAX_FETCH_BUDGET_S = 36.0
FAST_FETCH_BUDGET_S = 20.0
RECOVERY_FETCH_BUDGET_S = 12.0
VERIFY_GRACE_S = 8.0
SHORT_DURATION_S = 140
SHORT_FETCH_BUDGET_S = 15.0
STREAM_FILE_FALLBACK_HEAD_START_S = 2.0
EXPLICIT_VERSION_RE = re.compile(r"\b(?:explicit|dirty|uncensored|nsfw|parental advisory)\b")
CLEAN_VERSION_RE = re.compile(
    r"\b(?:clean(?:\s+(?:version|edit|mix|audio|lyrics|video))?|radio\s+(?:edit|version|mix)|censored|edited\s+version|sfw|no\s+swear(?:ing)?)\b"
)
ALTERNATE_CONDITIONAL_PHRASES = re.compile(
    r"\b(?:sped up|slowed|bass boosted|lo fi|fan made|all heroes|status video)\b"
)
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
    "lofi",
    "flip",
    "reverb",
    "8d",
    "status",
    "whatsapp",
    "fanmade",
    "shorts",
    "bgm",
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
LIVE_DESCRIPTION_RE = re.compile(
    r"\b(?:recorded live|live at|in concert|live performance|live session)\b"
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
    r"\s*(?:\([^)]*(?:remaster(?:ed)?|version|mix|mixed|remix|edit|mono|stereo|feat\.?|ft\.?|with\s+[^)]+|audio|video|official|explicit|clean|deluxe|\b\d{4}\b)[^)]*\)"
    r"|\[[^\]]*(?:remaster(?:ed)?|version|mix|mixed|remix|edit|mono|stereo|feat\.?|ft\.?|with\s+[^\]]+|audio|video|official|explicit|clean|deluxe|\b\d{4}\b)[^\]]*\]"
    r"|-\s*(?:(?:\d{4}\s+)?remaster(?:ed)?(?:\s+\d{4})?|(?:single|album|mono|stereo|original|soundtrack|radio)\s*(?:version|mix|edit)?|mono|stereo|\d{4}))\s*$",
    re.IGNORECASE,
)
TRAILING_PARENS = re.compile(r"\s*(?:\([^)]+\)|\[[^\]]+\])\s*$")
CREDIT_SEPARATOR = re.compile(
    r"\s*,\s*|\s+&\s+|\s+(?:feat\.?|ft\.?|with)\s+|\s+×\s+", re.IGNORECASE
)
# Prefer compact (~48-72 kbps) progressive HTTPS M4A/WebM streams first for fast initial sync;
# background HQ upgrade fetches full-bitrate audio right after sync locks.
PLAYABLE = (
    "bestaudio[ext=m4a][abr<=72][protocol^=http][protocol!*=m3u8][protocol!*=dash][filesize<=?48M]/"
    "bestaudio[ext=webm][abr<=80][protocol^=http][protocol!*=m3u8][protocol!*=dash][filesize<=?48M]/"
    "bestaudio[ext=m4a][abr<=140][protocol^=http][protocol!*=m3u8][protocol!*=dash][filesize<=?48M]/"
    "bestaudio[ext=webm][abr<=140][protocol^=http][protocol!*=m3u8][protocol!*=dash][filesize<=?48M]/"
    "bestaudio[abr<=140][protocol^=http][protocol!*=m3u8][protocol!*=dash][filesize<=?48M]/"
    "bestaudio[ext=m4a][protocol!*=m3u8][protocol!*=dash][filesize<=?48M]/"
    "bestaudio[ext=webm][protocol!*=m3u8][protocol!*=dash][filesize<=?48M]/"
    "bestaudio[ext=m4a][filesize<=?48M]/bestaudio[ext=webm][filesize<=?48M]/"
    "bestaudio[filesize<=?48M]/worst[ext=mp4][height<=480]/best[filesize<=?48M]"
)
FAST_PLAYABLE = (
    "bestaudio[ext=m4a][abr<=52][protocol^=http][protocol!*=m3u8][protocol!*=dash][filesize<=?20M]/"
    "bestaudio[ext=m4a][abr<=64][protocol^=http][protocol!*=m3u8][protocol!*=dash][filesize<=?24M]/"
    "bestaudio[ext=m4a][abr<=96][protocol^=http][protocol!*=m3u8][protocol!*=dash][filesize<=?24M]/"
    "bestaudio[ext=webm][abr<=72][protocol^=http][protocol!*=m3u8][protocol!*=dash][filesize<=?24M]/"
    f"{PLAYABLE}"
)
SHORT_PLAYABLE = (
    "bestaudio[ext=m4a][abr<=56][protocol^=http][protocol!*=m3u8][protocol!*=dash][filesize<=?12M]/"
    "bestaudio[ext=m4a][abr<=72][protocol^=http][protocol!*=m3u8][protocol!*=dash][filesize<=?12M]/"
    f"{FAST_PLAYABLE}"
)
HQ_PLAYABLE = (
    "bestaudio[ext=m4a][abr>=110][protocol!*=m3u8][protocol!*=dash][filesize<=?48M]/"
    "bestaudio[ext=webm][abr>=110][protocol!*=m3u8][protocol!*=dash][filesize<=?48M]/"
    "bestaudio[abr>=110][protocol!*=m3u8][protocol!*=dash][filesize<=?48M]/"
    "bestaudio[ext=m4a][filesize<=?48M]/bestaudio[ext=webm][filesize<=?48M]/"
    "bestaudio[filesize<=?48M]/bestaudio"
)
LABEL_CHANNELS = frozenset(
    {
        "adityamusic",
        "adityamusictamil",
        "tseries",
        "tseriestelugu",
        "tseriestamil",
        "tseriesapnaharyana",
        "sonymusicsouth",
        "sonymusicindia",
        "saregamatelugu",
        "saregamamusic",
        "saregamamusictamil",
        "saregamatamil",
        "zeemusiccompany",
        "zeemusicsouth",
        "zeemusictamil",
        "yrf",
        "thinkmusicindia",
        "laharimusic",
        "tipsofficial",
        "suntv",
        "junglemusic",
        "anirudhofficial",
        "gvprakash",
        "anandaudio",
        "erosnow",
        "speedrecords",
        "desimusicfactory",
        "geetmp3",
    }
)
MAX_BYTES = 48 * 1024 * 1024
MAX_DURATION_S = 720
ANSI_RE = re.compile(r"\x1b\[[0-9;]*m")


class QuietLog:
    def __init__(self, sink=None):
        self._sink = sink

    def debug(self, _message):
        pass

    def warning(self, _message):
        pass

    def error(self, message):
        if self._sink is not None and message:
            self._sink(message)


def _clean_error(err):
    text = ANSI_RE.sub("", str(err or "")).strip()
    if text.startswith("ERROR:"):
        text = text[6:].strip()
    text = re.sub(r"\s+", " ", text)
    return text[:140]


def _retry_sleep(attempt):
    return min(8, 1 << max(0, int(attempt) - 1))


def options(
    folder,
    quickjs,
    progress_hook,
    base_filter=None,
    high_quality=False,
    fallback=False,
    err_sink=None,
    fast_mode=False,
    short_track=False,
):
    if fallback:
        yt_args = {
            "skip": ["translated_subs"],
            "player_client": ["tv_samsung", "visionos", "android_vr", "web"],
        }
    else:
        yt_args = {
            "skip": ["translated_subs"],
            "player_client": ["visionos", "tv_samsung", "android_vr"],
        }
    base_fmt = (
        SHORT_PLAYABLE
        if (short_track and not high_quality)
        else (FAST_PLAYABLE if (fast_mode and not high_quality) else PLAYABLE)
    )
    fmt = (
        HQ_PLAYABLE
        if high_quality
        else (f"{base_fmt}/bestaudio/best[filesize<=?48M]" if fallback else base_fmt)
    )
    retries = 3 if high_quality else (1 if fast_mode or short_track else 2)
    opts = {
        "format": fmt,
        "source_address": "0.0.0.0",
        "format_sort": (
            ["proto:https", "acodec:aac", "ext:m4a", "abr"]
            if high_quality
            else (
                ["proto:https", "ext:m4a", "acodec:aac", "abr~48"]
                if short_track
                else (
                    ["proto:https", "ext:m4a", "acodec:aac", "abr~56"]
                    if fast_mode
                    else ["proto:https", "abr~64", "acodec:aac", "ext:m4a"]
                )
            )
        ),
        "outtmpl": str(folder / "track.%(ext)s"),
        "js_runtimes": {"quickjs": {"path": str(quickjs)}},
        "extractor_args": {"youtube": yt_args},
        "match_filter": base_filter
        or match_filter_func(f"duration <= {MAX_DURATION_S} & !is_live"),
        "concurrent_fragment_downloads": 1,
        "max_filesize": MAX_BYTES,
        "socket_timeout": (
            15
            if high_quality
            else (
                (8 if short_track else (9 if fast_mode else 12))
                if fallback
                else (6 if short_track else (7 if fast_mode else 9))
            )
        ),
        "retries": retries,
        "extractor_retries": retries,
        "fragment_retries": retries,
        "continuedl": True,
        "retry_sleep_functions": {
            "http": _retry_sleep,
            "fragment": _retry_sleep,
            "extractor": _retry_sleep,
        },
        "noplaylist": True,
        "fixup": "never",
        "cachedir": False,
        "quiet": True,
        "logger": QuietLog(err_sink),
        "progress_hooks": [progress_hook],
    }
    if not high_quality and not fallback:
        # Keep primary single-stream (avoids per-MB Range reconnect stalls on mobile/VPN) and bail fast if throttled.
        opts["throttledratelimit"] = 24576
    elif fallback:
        opts["http_chunk_size"] = 1048576
    return opts


def normalized(text):
    if not text:
        return ""
    cleaned = re.sub(r"['’`]", "", unicodedata.normalize("NFKC", text).casefold())
    return " ".join(re.findall(r"[^\W_]+", cleaned))


def romanized_fold(text):
    """Fold Romanized transliteration variants (dh->d, th->t, aa->a, ee->i, ey->e)."""
    norm = normalized(text)
    if not norm:
        return ""
    tokens = []
    for tok in norm.split():
        folded = (
            tok.replace("dh", "d")
            .replace("th", "t")
            .replace("bh", "b")
            .replace("kh", "k")
            .replace("gh", "g")
            .replace("ph", "f")
            .replace("aa", "a")
            .replace("ee", "i")
            .replace("oo", "u")
            .replace("uu", "u")
            .replace("ey", "e")
            .replace("z", "s")
        )
        folded = re.sub(r"([a-z0-9])\1+", r"\1", folded)
        tokens.append(folded)
    return " ".join(tokens)


def title_matches_text(title_variants, padded_name):
    matched = next((variant for variant in title_variants if f" {variant} " in padded_name), None)
    if matched is not None:
        return matched
    folded_name = f" {romanized_fold(padded_name)} "
    for variant in title_variants:
        folded_v = romanized_fold(variant)
        if len(folded_v) >= 4 and f" {folded_v} " in folded_name:
            return variant
    return None


def classify_version_kind(video_title, channel="", tags=()):
    text = f" {normalized(' '.join([video_title, channel, *(str(t) for t in tags[:10])]))} "
    if (
        " official audio " in text
        or channel.endswith(" topic")
        or (" audio " in text and " video " not in text)
    ):
        return "studio"
    if " lyric " in text or " lyrics " in text or " lyrical " in text:
        return "lyric_video"
    if " extended intro " in text or " extended version " in text:
        return "extended_intro"
    if " official music video " in text or " official video " in text or " music video " in text:
        return "music_video"
    if " movie version " in text or " video song " in text or " full video " in text:
        return "movie_version"
    return "unknown"


def song_source(title):
    match = SOURCE_CREDIT.search(title)
    return (title[: match.start()], match.group(1)) if match else (title, "")


def strip_edition_suffixes(title):
    cleaned = title.strip()
    while True:
        updated = EDITION_SUFFIX.sub("", cleaned).strip()
        if updated == cleaned or not updated:
            return cleaned
        cleaned = updated


def _title_variants(raw_title):
    without_album, album = song_source(raw_title)
    candidates = [without_album]
    cur = without_album.strip()
    while True:
        updated = EDITION_SUFFIX.sub("", cur).strip()
        if updated == cur or not updated:
            break
        candidates.append(updated)
        cur = updated
    stripped_parens = TRAILING_PARENS.sub("", cur).strip()
    if stripped_parens:
        candidates.append(stripped_parens)
    candidates.append(raw_title)
    variants = []
    for candidate in candidates:
        norm = normalized(candidate)
        if norm and norm not in variants and (candidate != stripped_parens or len(norm) >= 4):
            variants.append(norm)
    return variants, normalized(album)


def _merge_initials(name):
    parts = name.split()
    out = []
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


def _has_forbidden_alternate(extra, expected_words, expected_text=""):
    if not extra:
        return False
    expected_words = expected_words or set()
    expected_text = expected_text or ""
    if ALTERNATE_ALWAYS.search(extra):
        return True
    for match in ALTERNATE_CONDITIONAL_PHRASES.finditer(extra):
        if match.group(0) not in expected_text:
            return True
    for word in ALTERNATE_CONDITIONAL:
        if word not in expected_words and re.search(rf"\b{word}\b", extra):
            return True
    if "live" not in expected_words and "concert" not in expected_words:
        for match in LIVE_PHRASE_RE.finditer(extra):
            if match.group(0) not in expected_text:
                return True
    return False


def _language_penalty(extra_words, expected_langs):
    if "dubbed" in extra_words and "dubbed" not in expected_langs:
        return None
    extra_langs = (extra_words & LANGUAGE_TAGS) - expected_langs
    if not extra_langs:
        return 0
    if expected_langs or "version" in extra_words:
        return None
    return -6 * len(extra_langs)


def _has_explicit_tag(text, expected_text=""):
    if not text:
        return False
    expected_text = expected_text or ""
    for match in EXPLICIT_VERSION_RE.finditer(text):
        if match.group(0) not in expected_text:
            return True
    return False


def _has_clean_tag(text):
    if not text:
        return False
    return bool(CLEAN_VERSION_RE.search(text))


def ranked_videos(
    title,
    artist,
    entries,
    clean_only=False,
    require_clean_tag=False,
    expected_duration_s=0,
):
    title_variants, album = _title_variants(title)
    names = {
        normalized(artist),
        *(normalized(name) for name in CREDIT_SEPARATOR.split(artist or "")),
    }
    for name in list(names):
        if name.startswith("the ") and len(name) > 4:
            names.add(name[4:])
        merged = _merge_initials(name)
        if merged != name:
            names.add(merged)
    names.discard("")
    if not title_variants:
        return []
    compact = {name.replace(" ", "") for name in names}
    for name in names:
        parts = name.split()
        if len(parts) >= 2:
            for j in range(2, len(parts) + 1):
                joined = "".join(parts[:j])
                if len(joined) >= 7:
                    compact.add(joined)
    shortened = set()
    for name in names:
        parts = name.split()
        short = " ".join(part for part in parts if len(part) > 1)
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

    ranked = []
    for entry in entries:
        if not isinstance(entry, dict):
            continue
        ident = entry.get("id") or ""
        if (
            not isinstance(ident, str)
            or not VIDEO_ID.fullmatch(ident)
            or entry.get("live_status") in {"is_live", "was_live", "post_live"}
            or entry.get("was_live") is True
        ):
            continue
        duration = entry.get("duration")
        if isinstance(duration, (int, float)) and duration > MAX_DURATION_S:
            continue
        if (
            expected_duration_s >= 120
            and isinstance(duration, (int, float))
            and 0 < duration < expected_duration_s * 0.55
        ):
            continue
        name = f" {normalized(entry.get('title') or '')} "
        compact_name = name.replace(" ", "")
        channel = normalized(entry.get("channel") or entry.get("uploader") or "")
        compact_channel = channel.replace(" ", "")
        artist_channel = compact_channel in artist_channels or any(
            len(c) >= 5 and (compact_channel.startswith(c) or compact_channel.endswith(c + "topic"))
            for c in compact
        )
        matched_title = title_matches_text(title_variants, name)
        if matched_title is None:
            continue
        exact_credit = any(
            f" {credit} " in name
            or (len(credit) >= 4 and f" {romanized_fold(credit)} " in f" {romanized_fold(name)} ")
            or (len(credit) >= 7 and credit in compact_name)
            for credit in (names | compact)
        )
        short_credit = any(f" {credit} " in name for credit in shortened)
        album_match = bool(
            album
            and (
                f" {album} " in name or f" {romanized_fold(album)} " in f" {romanized_fold(name)} "
            )
        )
        verified = entry.get("channel_is_verified") is True
        label_channel = any(compact_channel.startswith(lbl) for lbl in LABEL_CHANNELS)
        topic_channel = channel.endswith(" topic")
        if names and not (
            artist_channel
            or exact_credit
            or (album_match and (short_credit or verified or label_channel))
            or (label_channel and len(matched_title) >= 6)
        ):
            continue
        extra = name.replace(f" {matched_title} ", " ")
        for credit in names:
            extra = extra.replace(f" {credit} ", " ")
        if _has_forbidden_alternate(f"{extra} {channel}", expected_words, expected_text):
            continue
        if clean_only:
            age_limit = entry.get("age_limit")
            if isinstance(age_limit, (int, float)) and age_limit >= 18:
                continue
            if _has_explicit_tag(f"{name} {channel}", expected_text):
                continue
            is_clean = _has_clean_tag(name)
            if require_clean_tag and not is_clean:
                continue
        else:
            is_clean = False
        lang_score = _language_penalty(set(extra.split()), expected_langs)
        if lang_score is None:
            continue
        official_audio = (
            " official audio " in extra
            or (" audio " in extra and " video " not in extra)
            or topic_channel
        )
        lyric_video = " lyric " in extra or " lyrics " in extra
        video_remaster = (
            " video song " in extra or " 4k " in extra or " 8k " in extra or " 60fps " in extra
        )
        music_video = (
            " official music video " in extra
            or " official video " in extra
            or " music video " in extra
            or (
                video_remaster
                and " audio " not in extra
                and " lyric " not in extra
                and " lyrics " not in extra
            )
        )
        dur_score = 0
        if isinstance(duration, (int, float)) and duration > 0:
            if expected_duration_s >= 120:
                if abs(duration - expected_duration_s) <= 8:
                    dur_score = 6
                elif abs(duration - expected_duration_s) <= 15:
                    dur_score = 4
                elif duration < expected_duration_s * 0.80 or duration > expected_duration_s * 1.28:
                    dur_score = -14
            elif duration < 95:
                dur_score = -8
            elif duration < 130:
                dur_score = -4
        label_bonus = (3 if label_channel else 0) + (
            3 if label_channel and (official_audio or lyric_video) else 0
        )
        score = (
            4 * artist_channel
            + 3 * exact_credit
            + 2 * verified
            + 2 * album_match
            + short_credit
            + 5 * official_audio
            + 2 * topic_channel
            + 2 * lyric_video
            + label_bonus
            + 18 * is_clean
            - (3 if music_video and not official_audio else 0)
            - (4 if video_remaster and not official_audio else 0)
            + lang_score
            + dur_score
        )
        ranked.append((score, ident))
    ranked.sort(key=lambda item: item[0], reverse=True)
    return [f"https://www.youtube.com/watch?v={ident}" for _, ident in ranked]


def _run_search(query_text, fast_mode=False, clean_only=False, err_sink=None):
    limit = 6 if clean_only else (4 if fast_mode else 8)
    try:
        with YoutubeDL(
            {
                "extract_flat": "in_playlist",
                "playlistend": limit,
                "cachedir": False,
                "quiet": True,
                "no_warnings": True,
                "logger": QuietLog(),
                "source_address": "0.0.0.0",
                "socket_timeout": 7 if fast_mode else 9,
                "retries": 1,
                "extractor_retries": 0,
            }
        ) as downloader:
            info = downloader.extract_info(f"ytsearch{limit}:{query_text[:250]}", download=False)
            return (info or {}).get("entries") or []
    except Exception as exc:
        if err_sink is not None:
            err_sink(str(exc) or exc.__class__.__name__)
        return []


def _iter_search(
    title,
    artist,
    is_active=None,
    clean_only=False,
    require_clean_tag=False,
    fast_mode=False,
    short_track=False,
    err_sink=None,
    expected_duration_s=0,
):
    title_without_album, album = song_source(title)
    base_title = strip_edition_suffixes(title_without_album) or title_without_album
    core_title = TRAILING_PARENS.sub("", base_title).strip() or base_title
    if not normalized(base_title):
        return
    lead_credit = CREDIT_SEPARATOR.split(artist or "", 1)[0].strip()

    seen = []
    if clean_only:
        queries = []
        if base_title != core_title:
            queries.append(" ".join(part for part in (base_title, lead_credit, "clean") if part))
        if lead_credit:
            queries.extend(
                [
                    " ".join(part for part in (core_title, lead_credit, "clean version") if part),
                    " ".join(part for part in (core_title, lead_credit, "clean") if part),
                    " ".join(part for part in (core_title, lead_credit, "radio edit") if part),
                ]
            )
            if not require_clean_tag:
                queries.append(
                    " ".join(
                        part for part in (core_title, album, lead_credit, "official audio") if part
                    )
                )
        else:
            queries.extend(
                [
                    " ".join(part for part in (core_title, "clean version") if part),
                    " ".join(part for part in (core_title, "radio edit") if part),
                ]
            )
            if not require_clean_tag:
                queries.append(
                    " ".join(part for part in (core_title, album, "official audio") if part)
                )
    elif lead_credit:
        queries = [
            " ".join(part for part in (base_title, album, lead_credit, "official audio") if part),
            " ".join(part for part in (lead_credit, base_title) if part),
            " ".join(part for part in (base_title, album or lead_credit, "audio") if part),
        ]
    else:
        queries = [
            " ".join(part for part in (base_title, album, "official audio") if part),
            " ".join(part for part in (base_title, album or "audio") if part),
        ]
    parallel_pool = None
    parallel_futures = {}
    run_kwargs = {}
    run_params = inspect.signature(_run_search).parameters
    if (fast_mode or short_track) and "fast_mode" in run_params:
        run_kwargs["fast_mode"] = True
    if clean_only and "clean_only" in run_params:
        run_kwargs["clean_only"] = True
    if err_sink is not None and "err_sink" in run_params:
        run_kwargs["err_sink"] = err_sink
    if (fast_mode or short_track) and len(queries) >= 2:
        parallel_pool = concurrent.futures.ThreadPoolExecutor(
            max_workers=2, thread_name_prefix="songsync-ytsearch"
        )
        for q_idx in (0, 1):
            parallel_futures[q_idx] = parallel_pool.submit(
                _run_search, queries[q_idx], **run_kwargs
            )
    try:
        for index, query in enumerate(queries):
            if is_active is not None and not is_active():
                break
            if index == 2 and not clean_only and (fast_mode or short_track or len(seen) >= 2):
                break
            if index in parallel_futures:
                try:
                    entries = parallel_futures[index].result(timeout=12.0)
                except concurrent.futures.TimeoutError:
                    if err_sink is not None:
                        err_sink("Search timed out")
                    entries = []
            else:
                entries = _run_search(query, **run_kwargs)
            ranked = (
                ranked_videos(
                    title,
                    artist,
                    entries,
                    clean_only=clean_only,
                    require_clean_tag=require_clean_tag,
                    expected_duration_s=expected_duration_s,
                )
                if clean_only
                else ranked_videos(title, artist, entries, expected_duration_s=expected_duration_s)
            )
            for link in ranked:
                if link not in seen:
                    seen.append(link)
                    yield link
            if len(seen) >= 3:
                break
    finally:
        if parallel_pool is not None:
            for fut in parallel_futures.values():
                fut.cancel()
            parallel_pool.shutdown(wait=False)


def search(title, artist, is_active=None, clean_only=False, require_clean_tag=False):
    if clean_only:
        return list(
            _iter_search(
                title,
                artist,
                is_active=is_active,
                clean_only=True,
                require_clean_tag=require_clean_tag,
            )
        )
    return list(_iter_search(title, artist, is_active=is_active))


_DEFAULT_SEARCH = search


def _valid_media_header(header):
    if len(header) < 12:
        return False
    low = header.lstrip().lower()
    if low.startswith((b"<!doctype", b"<html", b"{")):
        return False
    return (
        header[4:8] in (b"ftyp", b"styp", b"sidx", b"moov")
        or header[:4] == b"OggS"
        or header[:4] == b"\x1a\x45\xdf\xa3"
        or header[:4] == b"RIFF"
        or header[:4] == b"fLaC"
        or header[:3] == b"ID3"
        or (header[0] == 0xFF and (header[1] & 0xE0) == 0xE0)
    )


def _find_downloaded_audio(folder):
    for candidate in sorted(folder.glob("track.*")):
        if candidate.suffix in {".part", ".ytdl"}:
            continue
        if candidate.is_file():
            size = candidate.stat().st_size
            if 0 < size <= MAX_BYTES:
                if size >= 64:
                    with candidate.open("rb") as fh:
                        if not _valid_media_header(fh.read(32)):
                            continue
                return candidate
    return None


_ENV_LOCK = threading.Lock()
_ENV_ACTIVE = 0
_ENV_PREVIOUS_LD = None
_ENV_PREVIOUS_TEMP = None


@contextmanager
def _quickjs_env(quickjs_parent, cache_dir):
    global _ENV_ACTIVE, _ENV_PREVIOUS_LD, _ENV_PREVIOUS_TEMP
    # Reference-count shared loader/temp overrides so concurrent downloaders never clobber one another.
    with _ENV_LOCK:
        if _ENV_ACTIVE == 0:
            _ENV_PREVIOUS_LD = os.environ.get("LD_LIBRARY_PATH")
            _ENV_PREVIOUS_TEMP = tempfile.tempdir
            extra = os.pathsep + _ENV_PREVIOUS_LD if _ENV_PREVIOUS_LD else ""
            os.environ["LD_LIBRARY_PATH"] = str(quickjs_parent) + extra
            tempfile.tempdir = str(cache_dir)
        _ENV_ACTIVE += 1
    try:
        yield
    finally:
        with _ENV_LOCK:
            _ENV_ACTIVE -= 1
            if _ENV_ACTIVE == 0:
                if _ENV_PREVIOUS_LD is None:
                    os.environ.pop("LD_LIBRARY_PATH", None)
                else:
                    os.environ["LD_LIBRARY_PATH"] = _ENV_PREVIOUS_LD
                tempfile.tempdir = _ENV_PREVIOUS_TEMP
                _ENV_PREVIOUS_LD = None
                _ENV_PREVIOUS_TEMP = None


def fetch(
    url,
    title,
    artist,
    target,
    quickjs,
    active,
    high_quality=False,
    clean_only=False,
    track_is_explicit=False,
    fast_mode=False,
    short_track=False,
    expected_duration_s=0,
    stream_first=False,
    quick_recovery=False,
):
    if not active.isActive():
        return None

    target = Path(target)
    quickjs = Path(quickjs)
    title_variants, album = _title_variants(title)
    expected_text = " ".join(title_variants)
    expected_words = set(expected_text.split())
    expected_langs = LANGUAGE_TAGS & (
        expected_words | set(normalized(artist).split()) | set(album.split())
    )
    duration_filter = match_filter_func(f"duration <= {MAX_DURATION_S} & !is_live")

    winner_lock = threading.Lock()
    verify_lock = threading.Lock()
    done_cond = threading.Condition(winner_lock)
    winner_event = threading.Event()
    search_done = threading.Event()
    winner = {}
    rejected_candidates = set()
    access_blocked = set()
    last_errors = []
    fetch_closed = threading.Event()
    active_phases = {}
    phase_clocks = {}
    phase_totals = {}
    phase_state = threading.local()
    attempted = set()
    primary_finished = set()
    skip_direct = bool(clean_only and track_is_explicit)
    strict_clean_state = {"active": bool(clean_only and track_is_explicit)}
    remaining = [1 if skip_direct else 2]
    start_time = time.monotonic()
    short_state = {"active": bool(short_track and not high_quality)}
    budget_s = (
        45.0
        if high_quality
        else (
            SHORT_FETCH_BUDGET_S
            if short_state["active"]
            else (FAST_FETCH_BUDGET_S if fast_mode else MAX_FETCH_BUDGET_S)
        )
    )
    if quick_recovery and not high_quality:
        budget_s = min(budget_s, RECOVERY_FETCH_BUDGET_S)
    verify_grace_s = min(VERIFY_GRACE_S, 3.0) if quick_recovery else VERIFY_GRACE_S
    deadline_ref = [start_time + budget_s]
    verifying_count = [0]
    stream_attempts = [0]

    last_meta = {}
    candidate_allowed = getattr(active, "allowsCandidate", None)
    report_timings = getattr(active, "fetchTimings", None) if not high_quality else None

    def set_phase(label):
        worker = getattr(phase_state, "worker", None)
        if not worker:
            return
        with winner_lock:
            if fetch_closed.is_set():
                return
            if report_timings is not None:
                phase = label.split(":", 1)[0] if label else None
                if phase == "dl":
                    phase = "extract" if label.endswith(":extract") else "transfer"
                elif label == "direct:lookup":
                    phase = "lookup"
                elif phase == "queue":
                    phase = label.replace(":", "_", 1)
                previous = phase_clocks.get(worker)
                if previous is None or phase != previous[0]:
                    now = time.monotonic()
                    if previous is not None:
                        old_phase, since = previous
                        per_worker = phase_totals.setdefault(worker, {})
                        per_worker[old_phase] = per_worker.get(old_phase, 0.0) + now - since
                    if phase is None:
                        phase_clocks.pop(worker, None)
                    else:
                        phase_clocks[worker] = (phase, now)
            if label:
                active_phases[worker] = label
            else:
                active_phases.pop(worker, None)

    def finish_timing_report():
        with winner_lock:
            now = time.monotonic()
            for worker, (phase, since) in phase_clocks.items():
                per_worker = phase_totals.setdefault(worker, {})
                per_worker[phase] = per_worker.get(phase, 0.0) + now - since
            info = {
                "elapsed_ms": round((now - start_time) * 1000),
                "outcome": ("stream" if winner.get("streamed") else "download")
                if winner
                else "failed",
                "workers": {
                    worker: {phase: round(seconds * 1000) for phase, seconds in totals.items()}
                    for worker, totals in phase_totals.items()
                },
            }
        try:
            report_timings(json.dumps(info, separators=(",", ":")))
        except Exception:
            # Diagnostics cannot turn a successful transfer into a retry.
            pass

    def record_error(reason):
        cleaned = _clean_error(reason)
        if not cleaned or cleaned == "Cancelled":
            return
        with winner_lock:
            if cleaned not in last_errors:
                last_errors.append(cleaned)
            link = getattr(phase_state, "link", None)
            if link and (
                "confirm you" in cleaned.lower()
                and "bot" in cleaned.lower()
                or "sign in to confirm" in cleaned.lower()
            ):
                access_blocked.add(link)

    def still_running():
        return (
            not fetch_closed.is_set()
            and not winner_event.is_set()
            and active.isActive()
            and time.monotonic() < deadline_ref[0]
        )

    def prefer_studio(info):
        if (
            high_quality
            or fast_mode
            or getattr(phase_state, "worker", None) != "direct"
            or search_done.is_set()
        ):
            return False
        kind = classify_version_kind(
            info.get("title") or "",
            info.get("channel") or info.get("uploader") or "",
            info.get("tags") or (),
        )
        duration = info.get("duration")
        return kind in {"movie_version", "music_video"} or (
            expected_duration_s >= 120
            and isinstance(duration, (int, float))
            and (duration > expected_duration_s * 1.25 or duration < expected_duration_s * 0.96)
        )

    def url_filter(info, *, incomplete=False):
        if not still_running():
            return "Cancelled"
        base_reason = duration_filter(info, incomplete=incomplete)
        if base_reason:
            record_error(base_reason)
            return base_reason
        dur = info.get("duration")
        if info.get("was_live") is True or info.get("live_status") in {
            "is_live",
            "was_live",
            "post_live",
        }:
            record_error("Skipping live broadcast/recording.")
            return "Skipping live broadcast/recording."
        video_title = f" {normalized(info.get('title') or '')} "
        channel = normalized(info.get("channel") or info.get("uploader") or "")
        compact_channel = channel.replace(" ", "")
        if _has_forbidden_alternate(f"{video_title} {channel}", expected_words, expected_text):
            record_error("Skipping live/alternate version.")
            return "Skipping live/alternate version."
        if clean_only:
            age_limit = info.get("age_limit")
            if isinstance(age_limit, (int, float)) and age_limit >= 18:
                record_error("Skipping age-restricted video in Clean mode.")
                return "Skipping age-restricted video in Clean mode."
            tags_text = f" {normalized(' '.join(str(t) for t in (info.get('tags') or ())[:10]))} "
            if _has_explicit_tag(f"{video_title} {channel}", expected_text) or _has_explicit_tag(
                tags_text, expected_text
            ):
                record_error("Skipping explicit version in Clean mode.")
                return "Skipping explicit version in Clean mode."
            is_clean_cand = _has_clean_tag(video_title) or _has_clean_tag(tags_text)
            if not is_clean_cand:
                desc_norm = f" {normalized((info.get('description') or '')[:600])} "
                if _has_explicit_tag(desc_norm, expected_text):
                    record_error("Skipping explicit description in Clean mode.")
                    return "Skipping explicit description in Clean mode."
            if strict_clean_state["active"] and not is_clean_cand:
                record_error("Skipping untagged explicit track in Clean mode.")
                return "Skipping untagged explicit track in Clean mode."
        is_official = (
            channel.endswith(" topic")
            or info.get("channel_is_verified") is True
            or any(compact_channel.startswith(lbl) for lbl in LABEL_CHANNELS)
        )
        if not is_official and "live" not in expected_words and "concert" not in expected_words:
            desc = normalized((info.get("description") or "")[:500])
            for match in LIVE_DESCRIPTION_RE.finditer(desc):
                if match.group(0) not in expected_text:
                    record_error("Skipping live performance video.")
                    return "Skipping live performance video."
        if (
            expected_duration_s >= 120
            and isinstance(dur, (int, float))
            and 0 < dur < expected_duration_s * 0.55
        ):
            record_error("Skipping truncated or partial clip.")
            return "Skipping truncated or partial clip."
        if not stream_first and prefer_studio(info):
            phase_state.deferred = True
            record_error("Preferring studio/lyric audio over music video.")
            return "Preferring studio/lyric audio over music video."
        if _language_penalty(set(video_title.split()), expected_langs) is None:
            record_error("Skipping mismatched language version.")
            return "Skipping mismatched language version."
        # Tighten fetch deadline only after a short candidate (< 140s) clears all rejection filters,
        # and never when expected_duration_s already confirms the song is full-length.
        if (
            not high_quality
            and expected_duration_s < SHORT_DURATION_S
            and isinstance(dur, (int, float))
            and 0 < dur < SHORT_DURATION_S
            and not short_state["active"]
        ):
            with winner_lock:
                short_state["active"] = True
                now = time.monotonic()
                deadline_ref[0] = min(
                    deadline_ref[0],
                    max(now + 5.0, start_time + SHORT_FETCH_BUDGET_S + 2.0),
                )
        link_key = info.get("webpage_url") or ""
        last_meta[link_key] = {
            "title": str(info.get("title") or ""),
            "channel": channel,
            "tags": info.get("tags") or (),
        }
        return None

    def check_active(progress):
        if not still_running():
            raise DownloadError("Cancelled")
        if (progress.get("downloaded_bytes") or 0) > MAX_BYTES:
            raise DownloadError("Audio exceeds 48 MB")

    def claim_url(link, force_retry=False):
        if candidate_allowed is not None and not candidate_allowed(link):
            return False
        with winner_lock:
            if not still_running():
                return False
            attempt = (link, force_retry)
            if attempt in attempted or link in rejected_candidates or link in access_blocked:
                return False
            if force_retry and link not in primary_finished:
                return False
            attempted.add(attempt)
            return True

    def publish(audio, link, verified=False):
        with winner_lock:
            deadline = deadline_ref[0] + (verify_grace_s if verified else 0.0)
            if (
                fetch_closed.is_set()
                or winner_event.is_set()
                or not active.isActive()
                or time.monotonic() >= deadline
            ):
                return False
            shutil.move(audio, target)
            winner["video"] = link
            winner_event.set()
            done_cond.notify_all()
            return True

    def try_stream(info, link, vid):
        media_url = info.get("url") or ""
        if (
            not media_url.startswith("https://")
            or info.get("protocol") != "https"
            or info.get("ext") not in {"m4a", "webm"}
            or info.get("vcodec") != "none"
        ):
            return False
        headers = info.get("http_headers") or {}
        set_phase("queue:buffer")
        with verify_lock:
            with winner_lock:
                if not still_running() or stream_attempts[0] >= 2:
                    return False
                stream_attempts[0] += 1
                verifying_count[0] += 1
            set_phase(f"buffer:{vid}")
            try:
                accepted = active.verifyStream(
                    link,
                    media_url,
                    json.dumps(
                        {
                            name: headers[name]
                            for name in ("User-Agent", "Referer", "Origin")
                            if name in headers
                        }
                    ),
                )
                with winner_lock:
                    if not accepted or fetch_closed.is_set() or not active.isActive():
                        return False
                    winner.update(video=link, streamed=True)
                    winner_event.set()
                    done_cond.notify_all()
                    return True
            finally:
                with winner_lock:
                    verifying_count[0] -= 1
                    done_cond.notify_all()

    def download(link, force_retry=False):
        if not claim_url(link, force_retry=force_retry):
            return False
        phase_state.link = link
        vid = link.rsplit("v=", 1)[-1][:11]
        set_phase(f"dl:{vid}:extract")
        try:
            with TemporaryDirectory(prefix="songsync-fetch-", dir=target.parent) as directory:
                folder = Path(directory)

                stall_state = {"started": False, "bytes": 0, "at": 0.0}

                def _progress(progress):
                    check_active(progress)
                    total = progress.get("total_bytes") or progress.get("total_bytes_estimate") or 0
                    done = progress.get("downloaded_bytes") or 0
                    if total > 0:
                        set_phase(f"dl:{vid}:{min(100, int(done * 100 / total))}%")
                    else:
                        set_phase(f"dl:{vid}:downloading")
                    if not high_quality and progress.get("status") == "downloading":
                        now = time.monotonic()
                        if not stall_state["started"]:
                            # Start the stall clock on the first received payload byte, not before extract_info.
                            stall_state["started"] = True
                            stall_state["bytes"] = done
                            stall_state["at"] = now
                        elif done - stall_state["bytes"] >= 32768:
                            stall_state["bytes"] = done
                            stall_state["at"] = now
                        elif now - stall_state["at"] >= (
                            (6.5 if force_retry else 4.5)
                            if short_state["active"]
                            else (
                                (8.5 if force_retry else 6.0)
                                if fast_mode
                                else (14.0 if force_retry else 10.0)
                            )
                        ):
                            raise DownloadError(
                                f"Stream stalled at {min(100, int(done * 100 / total)) if total > 0 else 0}%"
                            )

                opts = options(
                    folder,
                    quickjs,
                    _progress,
                    base_filter=url_filter,
                    high_quality=high_quality,
                    fallback=force_retry,
                    err_sink=record_error,
                    fast_mode=fast_mode,
                    short_track=short_state["active"],
                )
                with YoutubeDL(opts) as downloader:
                    if stream_first:
                        info = downloader.extract_info(link, download=False)
                        if not info or url_filter(info):
                            return False
                        if try_stream(info, link, vid):
                            return True
                        if still_running() and prefer_studio(info):
                            # Let the studio search finish or hand off a verified stream while
                            # reusing the already-extracted direct source as a bounded fallback.
                            set_phase("prefer_studio")
                            search_done.wait(
                                timeout=min(
                                    STREAM_FILE_FALLBACK_HEAD_START_S,
                                    max(0.0, deadline_ref[0] - time.monotonic()),
                                )
                            )
                        if not still_running():
                            return False
                        set_phase(f"dl:{vid}:download")
                        downloader.process_info(info)
                    else:
                        downloader.download([link])
                audio = _find_downloaded_audio(folder)
                if audio is None:
                    record_error("Downloaded file missing or unsupported media header.")
                    return False
                meta = last_meta.get(link) or {}
                cand_title = meta.get("title", "")
                cand_channel = meta.get("channel", "")
                cand_tags = meta.get("tags", ())
                version_kind = (
                    classify_version_kind(cand_title, cand_channel, cand_tags)
                    if cand_title
                    else "unknown"
                )
                verifier = getattr(active, "verifyCandidate", None)
                if verifier is not None and not high_quality:
                    set_phase("queue:verify")
                    with verify_lock:
                        with winner_lock:
                            if not still_running():
                                return False
                            verifying_count[0] += 1
                        set_phase(f"verify:{vid}")
                        try:
                            verdict = str(
                                verifier(str(audio), link, version_kind, cand_title) or ""
                            )
                            if verdict.startswith("reject:"):
                                with winner_lock:
                                    rejected_candidates.add(link)
                                record_error(verdict)
                                return False
                            return publish(audio, link, verified=True)
                        finally:
                            with winner_lock:
                                verifying_count[0] -= 1
                                done_cond.notify_all()
                return publish(audio, link)
        except Exception as exc:
            record_error(exc)
            return False
        finally:
            if not force_retry:
                with winner_lock:
                    primary_finished.add(link)
            phase_state.link = None
            if not winner_event.is_set():
                set_phase("search" if getattr(phase_state, "worker", None) == "search" else None)

    def run_direct():
        phase_state.worker = "direct"
        try:
            with _quickjs_env(quickjs.parent, target.parent):
                direct_url = url
                if not (direct_url and CANONICAL_VIDEO.fullmatch(direct_url)):
                    set_phase("direct:lookup")
                    lookup = getattr(active, "lookupVideo", None)
                    direct_url = lookup() if lookup is not None else None
                if still_running() and direct_url and CANONICAL_VIDEO.fullmatch(direct_url):
                    if not download(direct_url) and still_running():
                        # A transport failure can use the fallback immediately. A video deferred
                        # in favor of studio audio still waits for the search.
                        if getattr(phase_state, "deferred", False) and not search_done.is_set():
                            set_phase("prefer_studio")
                            remaining_s = max(0.0, deadline_ref[0] - time.monotonic())
                            search_done.wait(timeout=remaining_s)
                        if still_running():
                            download(direct_url, force_retry=True)
        finally:
            set_phase(None)
            with winner_lock:
                remaining[0] -= 1
                done_cond.notify_all()

    def run_search():
        phase_state.worker = "search"
        try:
            with _quickjs_env(quickjs.parent, target.parent):
                set_phase("search")
                search_kwargs = {
                    "is_active": still_running,
                    "clean_only": clean_only,
                    "require_clean_tag": bool(clean_only and track_is_explicit),
                    "fast_mode": fast_mode,
                    "short_track": short_state["active"],
                }
                search_params = inspect.signature(_iter_search).parameters
                if "err_sink" in search_params:
                    search_kwargs["err_sink"] = record_error
                if "expected_duration_s" in search_params and expected_duration_s > 0:
                    search_kwargs["expected_duration_s"] = expected_duration_s
                candidates = (
                    search(title, artist, is_active=still_running)
                    if search is not _DEFAULT_SEARCH
                    else _iter_search(title, artist, **search_kwargs)
                )
                tried = []
                max_tries = 3 if (fast_mode or short_state["active"]) else 5
                for link in candidates:
                    if not still_running() or len(tried) >= max_tries:
                        break
                    if link in tried or (
                        candidate_allowed is not None and not candidate_allowed(link)
                    ):
                        continue
                    with winner_lock:
                        if link in rejected_candidates or link in access_blocked:
                            continue
                    tried.append(link)
                    if download(link):
                        return
                for link in tried:
                    if not still_running():
                        break
                    if download(link, force_retry=True):
                        return
                if (
                    clean_only
                    and strict_clean_state["active"]
                    and not winner_event.is_set()
                    and still_running()
                ):
                    strict_clean_state["active"] = False
                    fallback_kwargs = dict(search_kwargs)
                    fallback_kwargs["require_clean_tag"] = False
                    fallback_candidates = (
                        search(title, artist, is_active=still_running)
                        if search is not _DEFAULT_SEARCH
                        else _iter_search(title, artist, **fallback_kwargs)
                    )
                    for link in fallback_candidates:
                        if not still_running():
                            break
                        if download(link):
                            return
                    if url and CANONICAL_VIDEO.fullmatch(url) and still_running():
                        download(url)
        finally:
            search_done.set()
            set_phase(None)
            with winner_lock:
                remaining[0] -= 1
                done_cond.notify_all()

    if high_quality:
        if still_running() and url and CANONICAL_VIDEO.fullmatch(url):
            with _quickjs_env(quickjs.parent, target.parent):
                if download(url) or (still_running() and download(url, force_retry=True)):
                    return json.dumps({"video": url})
        return json.dumps({"error": "HQ stream unavailable."}) if active.isActive() else None

    active.stage(
        "Finding a seekable audio stream… Keep the source playing."
        if stream_first
        else "Searching for a clean version… Keep the source playing."
        if clean_only
        else "Fetching audio from both sources… Keep the source playing."
    )
    workers = (
        (("songsync-dl-search", run_search),)
        if skip_direct
        else (("songsync-dl-direct", run_direct), ("songsync-dl-search", run_search))
    )
    for worker_name, worker_fn in workers:
        threading.Thread(target=worker_fn, name=worker_name, daemon=True).start()

    with winner_lock:
        while (
            not winner_event.is_set()
            and active.isActive()
            and remaining[0] > 0
            and time.monotonic()
            < (deadline_ref[0] + (verify_grace_s if verifying_count[0] > 0 else 0.0))
        ):
            done_cond.wait(timeout=0.1)
        fetch_closed.set()
        if winner_event.is_set():
            result = winner
        elif not active.isActive():
            return None
        else:
            phase_summary = ", ".join(active_phases.values())
            timeout_note = f"timed out at {phase_summary}" if phase_summary else "timed out"
            if active_phases and time.monotonic() >= deadline_ref[0]:
                detail = timeout_note
                retryable = any(
                    phase.startswith("dl:") or phase in {"search", "direct:lookup"}
                    for phase in active_phases.values()
                )
            else:
                transport_error = next(
                    (
                        err
                        for err in reversed(last_errors)
                        if "403" in err or "sign in to confirm" in err.lower()
                    ),
                    "",
                )
                detail = transport_error or (last_errors[-1] if last_errors else "")
                retryable = bool(
                    re.search(
                        r"timed out|timeout|connection reset|connection abort|unable to resolve|"
                        r"temporary failure in name resolution|network is unreachable|stream stalled at|"
                        r"http(?: error)? (?:500|502|503|504)\b",
                        detail,
                        re.IGNORECASE,
                    )
                )
            detail_suffix = f" ({detail})" if detail else ""
            result = {
                "error": f"No matching video supplied playable audio{detail_suffix}. Try a link or file."
            }
            if retryable and not quick_recovery:
                result["retryable"] = True

    if report_timings is not None and active.isActive():
        finish_timing_report()
    return json.dumps(result)


def fetch_hq(
    url, title, artist, target, quickjs, active, clean_only=False, track_is_explicit=False
):
    """Background high-quality audio upgrade for the already-selected studio video."""
    return fetch(
        url,
        title,
        artist,
        target,
        quickjs,
        active,
        high_quality=True,
        clean_only=clean_only,
        track_is_explicit=track_is_explicit,
    )
