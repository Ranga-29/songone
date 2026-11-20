"""Version-aware audio verification, romanized title folding, and candidate ranking."""

from __future__ import annotations

import re
import unicodedata
from collections.abc import Sequence
from dataclasses import dataclass
from enum import StrEnum

import numpy as np

from songsync.align import Alignment, align, align_candidates, align_microphone
from songsync.audio_io import resample

EDITION_SUFFIX = re.compile(
    r"\s*(?:\([^)]*(?:remaster(?:ed)?|version|mix|edit|mono|stereo|feat\.?|ft\.?|with\s+[^)]+|"
    r"explicit|clean|official|audio|video|lyric|lyrics|lyrical|extended|intro|live|from\s+[^)]+|\b\d{4}\b)[^)]*\)"
    r"|\[[^\]]*(?:remaster(?:ed)?|version|mix|edit|audio|video|official|lyric|explicit|clean|\b\d{4}\b)[^\]]*\]"
    r"|-\s*(?:(?:\d{4}\s+)?remaster(?:ed)?(?:\s+\d{4})?|(?:single|album|mono|stereo|original|"
    r"soundtrack|radio)\s*(?:version|mix|edit)?|mono|stereo|\d{4}))\s*$",
    re.IGNORECASE,
)
SOURCE_CREDIT = re.compile(r'\s*\(from\s+["“]([^"”]+)["”]\)\s*$', re.IGNORECASE)

_LIVE_RE = re.compile(
    r"\b(?:live|concert|concerts|tour|festival|unplugged|session|sessions|rehearsal|"
    r"soundcheck|encore|tiny desk|live lounge|bbc radio|jools holland|madison square garden|"
    r"royal albert hall|stage performance|audio launch|success meet|at the bbc|in concert|"
    r"live at|live from|official live|recorded live|coachella|glastonbury|wembley|snl|mtv)\b"
)
_REMIX_RE = re.compile(r"\b(?:remix|rework|bootleg|club mix|dj mix|extended mix)\b")
_SPEED_RE = re.compile(r"\b(?:slowed|sped up|speed up|reverb|nightcore|8d|lofi|lo fi)\b")
_COVER_RE = re.compile(r"\b(?:cover|karaoke|instrumental|tribute|mashup|reaction|making)\b")
_MOVIE_CUT_RE = re.compile(
    r"\b(?:movie version|film version|video song|full video|dialogue|promo|teaser|trailer)\b"
)
_EXTENDED_INTRO_RE = re.compile(r"\b(?:extended intro|extended version|album intro)\b")
_LYRIC_RE = re.compile(r"\b(?:lyric|lyrics|lyrical)\b")
_MUSIC_VIDEO_RE = re.compile(
    r"\b(?:official music video|official video|music video|hd video|4k video)\b"
)
_STUDIO_RE = re.compile(
    r"\b(?:official audio|full song|audio song|topic|original motion picture)\b"
)


class VersionKind(StrEnum):
    STUDIO = "studio"
    LYRIC_VIDEO = "lyric_video"
    MUSIC_VIDEO = "music_video"
    MOVIE_VERSION = "movie_version"
    EXTENDED_INTRO = "extended_intro"
    LIVE = "live"
    REMIX = "remix"
    SLOWED_SPED_UP = "slowed_sped_up"
    COVER_MASHUP = "cover_mashup"
    UNKNOWN = "unknown"


INCOMPATIBLE_BY_DEFAULT = frozenset(
    {VersionKind.LIVE, VersionKind.REMIX, VersionKind.SLOWED_SPED_UP, VersionKind.COVER_MASHUP}
)


def normalize_text(text: str) -> str:
    cleaned = re.sub(r"['’`]", "", unicodedata.normalize("NFKC", text or "").casefold())
    return " ".join(re.findall(r"[^\W_]+", cleaned))


def strip_edition_text(title: str) -> tuple[str, str]:
    match = SOURCE_CREDIT.search(title or "")
    without_album, album = (title[: match.start()], match.group(1)) if match else (title or "", "")
    cleaned = without_album.strip()
    while True:
        updated = EDITION_SUFFIX.sub("", cleaned).strip()
        if updated == cleaned or not updated:
            return cleaned, album.strip()
        cleaned = updated


def romanized_fold(text: str) -> str:
    """Fold common Romanized transliteration variants (e.g. dh->d, th->t, aa->a, ey->e)."""
    norm = normalize_text(text)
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


def title_matches_text(title_variants: Sequence[str], candidate_text: str) -> str | None:
    """Match normalized title first, falling back to romanized transliteration folding."""
    padded = f" {normalize_text(candidate_text)} "
    for variant in title_variants:
        if variant and f" {variant} " in padded:
            return variant
    folded_padded = f" {romanized_fold(candidate_text)} "
    for variant in title_variants:
        folded_v = romanized_fold(variant)
        if len(folded_v) >= 4 and f" {folded_v} " in folded_padded:
            return variant
    return None


def classify_version(
    title: str,
    channel: str = "",
    description: str = "",
    tags: Sequence[str] = (),
) -> VersionKind:
    text = normalize_text(" ".join([title, channel, description[:400], *tags[:20]]))
    if _SPEED_RE.search(text):
        return VersionKind.SLOWED_SPED_UP
    if _COVER_RE.search(text):
        return VersionKind.COVER_MASHUP
    if _LIVE_RE.search(text):
        return VersionKind.LIVE
    if _REMIX_RE.search(text):
        return VersionKind.REMIX
    if _EXTENDED_INTRO_RE.search(text):
        return VersionKind.EXTENDED_INTRO
    if _MOVIE_CUT_RE.search(text):
        return VersionKind.MOVIE_VERSION
    if _LYRIC_RE.search(text):
        return VersionKind.LYRIC_VIDEO
    if _MUSIC_VIDEO_RE.search(text):
        return VersionKind.MUSIC_VIDEO
    if _STUDIO_RE.search(text) or channel.casefold().endswith("- topic"):
        return VersionKind.STUDIO
    return VersionKind.UNKNOWN


@dataclass(frozen=True)
class VersionVerification:
    compatible: bool
    version_kind: VersionKind
    offset_s: float | None
    alignment_confidence: float
    section_consistency_ms: float
    tempo_ratio: float
    status: str  # VERSION_VERIFIED | VERSION_MISMATCH_AUDIO | VERSION_MISMATCH_TEMPO | etc.
    reason: str
    ambiguous: bool = False
    candidate_offsets: tuple[float, ...] = ()


def _best_section_match(
    reference: np.ndarray,
    slice_audio: np.ndarray,
    sample_rate: int,
    *,
    hint_s: float | None,
    min_correlation: float,
) -> list[Alignment]:
    if hint_s is not None:
        # Handle 0..35s studio/dialogue bumpers on music videos/movie uploads.
        low_s = max(0.0, hint_s - 12.0)
        span_s = max(
            0.0,
            min(len(reference) - len(slice_audio), round((hint_s + 40.0) * sample_rate))
            / sample_rate
            - low_s,
        )
        if span_s >= 1.0:
            center = low_s + span_s / 2.0
            local = align_microphone(
                reference, slice_audio, sample_rate, center, span_s / 2.0, min_correlation
            )
            if local is not None:
                return [local]
    cands = align_candidates(
        reference,
        slice_audio,
        sample_rate,
        min_correlation=min_correlation,
        max_candidates=6,
    )
    if not cands:
        span = (len(reference) - len(slice_audio)) / sample_rate
        if span >= 0:
            single = align_microphone(
                reference, slice_audio, sample_rate, span / 2.0, span / 2.0, min_correlation
            )
            if single is not None:
                return [single]
    return cands


def _detect_tempo_mismatch(
    reference: np.ndarray,
    query: np.ndarray,
    sample_rate: int,
    min_correlation: float,
) -> tuple[float, float] | None:
    core = query[: min(len(query), round(2.8 * sample_rate))]
    best_ratio = 1.0
    best_corr = 0.0
    for ratio in (0.84, 0.88, 0.90, 0.94, 1.06, 1.10, 1.14, 1.18):
        # Playback slowed at `ratio` stretches reference length by `1 / ratio`.
        target_rate = max(2000, round(sample_rate / ratio))
        warped = resample(core, sample_rate, target_rate).astype(np.float32)
        if len(warped) < round(1.2 * sample_rate) or len(warped) > len(reference):
            continue
        span = (len(reference) - len(warped)) / sample_rate
        hit = align(reference, warped, sample_rate, span / 2.0, span / 2.0)
        if hit is not None and hit.correlation > best_corr:
            best_corr = hit.correlation
            best_ratio = ratio
    if best_corr >= max(0.32, min_correlation):
        return best_ratio, best_corr
    return None


def verify_version_audio(
    reference: np.ndarray,
    query: np.ndarray,
    sample_rate: int,
    *,
    version_kind: VersionKind = VersionKind.UNKNOWN,
    rough_offset_s: float | None = None,
    min_correlation: float = 0.25,
) -> VersionVerification:
    """Verify via split-section audio alignment that query belongs strictly to this recording."""
    if len(query) < round(2.0 * sample_rate) or len(reference) < len(query):
        return VersionVerification(
            False,
            version_kind,
            None,
            0.0,
            float("inf"),
            1.0,
            "VERSION_UNVERIFIED",
            "insufficient_audio_length",
        )

    half = len(query) // 2
    if half >= round(2.0 * sample_rate):
        dt = half / sample_rate
        cands_a = _best_section_match(
            reference,
            query[:half],
            sample_rate,
            hint_s=rough_offset_s,
            min_correlation=min_correlation,
        )
        cands_b = _best_section_match(
            reference,
            query[half:],
            sample_rate,
            hint_s=None if rough_offset_s is None else rough_offset_s + dt,
            min_correlation=min_correlation,
        )
        consistent_pairs: list[tuple[float, float, float]] = []
        for a in cands_a:
            for b in cands_b:
                err_ms = abs((b.offset - a.offset) - dt) * 1000.0
                if err_ms <= 140.0:
                    score = min(a.correlation, b.correlation)
                    consistent_pairs.append((score, a.offset, err_ms))

        if consistent_pairs:
            consistent_pairs.sort(key=lambda item: item[0], reverse=True)
            best_score, best_offset, err_ms = consistent_pairs[0]
            runner = consistent_pairs[1][0] if len(consistent_pairs) > 1 else 0.0
            ambiguous = len(consistent_pairs) > 1 and best_score < 1.18 * runner
            offsets = tuple(round(item[1], 3) for item in consistent_pairs[:4])
            if ambiguous:
                return VersionVerification(
                    True,
                    version_kind,
                    best_offset,
                    round(best_score, 4),
                    round(err_ms, 2),
                    1.0,
                    "VERSION_VERIFIED",
                    "repeated_section_candidates",
                    True,
                    offsets,
                )
            return VersionVerification(
                True,
                version_kind,
                best_offset,
                round(best_score, 4),
                round(err_ms, 2),
                1.0,
                "VERSION_VERIFIED",
                "multi_section_aligned",
                False,
                offsets,
            )

        if cands_a and cands_b:
            best_pair_err = min(
                abs((b.offset - a.offset) - dt) * 1000.0 for a in cands_a for b in cands_b
            )
            return VersionVerification(
                False,
                version_kind,
                None,
                round(max(a.correlation for a in cands_a), 4),
                round(best_pair_err, 2),
                1.0,
                "VERSION_MISMATCH_SECTION",
                "inconsistent_cut_or_inserted_section",
            )

    # Single-window fallback + tempo probe before rejecting
    span = (len(reference) - len(query)) / sample_rate
    full_hit = align_microphone(
        reference, query, sample_rate, span / 2.0, span / 2.0, max(0.32, min_correlation)
    )
    if full_hit is not None:
        return VersionVerification(
            True,
            version_kind,
            full_hit.offset,
            round(full_hit.correlation, 4),
            0.0,
            1.0,
            "VERSION_VERIFIED",
            "full_window_aligned",
        )

    tempo_hit = _detect_tempo_mismatch(reference, query, sample_rate, min_correlation)
    if tempo_hit is not None:
        ratio, corr = tempo_hit
        return VersionVerification(
            False,
            VersionKind.SLOWED_SPED_UP,
            None,
            round(corr, 4),
            float("inf"),
            round(ratio, 3),
            "VERSION_MISMATCH_TEMPO",
            f"tempo_ratio_{ratio:.2f}x",
        )

    return VersionVerification(
        False,
        version_kind,
        None,
        0.0,
        float("inf"),
        1.0,
        "VERSION_MISMATCH_AUDIO",
        "no_matching_audio_section",
    )


@dataclass(frozen=True)
class VersionCandidate:
    identifier: str
    title: str
    reference: np.ndarray
    version_kind: VersionKind
    channel: str = ""
    rough_offset_s: float | None = None


@dataclass(frozen=True)
class VersionSelectionResult:
    selected: VersionCandidate | None
    verification: VersionVerification | None
    rejected: tuple[tuple[str, str], ...]
    status: str  # VERIFIED | AMBIGUOUS | NO_COMPATIBLE_VERSION


def select_best_version(
    query: np.ndarray,
    candidates: Sequence[VersionCandidate],
    sample_rate: int,
    *,
    expected_title: str = "",
    min_correlation: float = 0.25,
) -> VersionSelectionResult:
    """Rank version candidates using audio verification first, rejecting incompatible live/cuts."""
    expected_norm = normalize_text(expected_title)
    expected_allows_live = "live" in expected_norm
    rejected: list[tuple[str, str]] = []
    scored: list[tuple[float, VersionCandidate, VersionVerification]] = []

    for cand in candidates:
        kind = (
            cand.version_kind
            if cand.version_kind != VersionKind.UNKNOWN
            else classify_version(cand.title, cand.channel)
        )
        if kind == VersionKind.LIVE and not expected_allows_live:
            rejected.append((cand.identifier, "live_metadata_excluded"))
            continue
        ver = verify_version_audio(
            cand.reference,
            query,
            sample_rate,
            version_kind=kind,
            rough_offset_s=cand.rough_offset_s,
            min_correlation=min_correlation,
        )
        if not ver.compatible:
            rejected.append((cand.identifier, ver.reason))
            continue
        meta_bonus = (
            0.08
            if kind == VersionKind.STUDIO
            else (-0.04 if kind == VersionKind.MUSIC_VIDEO else 0.0)
        )
        consistency_bonus = max(0.0, 0.05 * (1.0 - min(1.0, ver.section_consistency_ms / 140.0)))
        rank_score = ver.alignment_confidence + meta_bonus + consistency_bonus
        scored.append((rank_score, cand, ver))

    if not scored:
        return VersionSelectionResult(None, None, tuple(rejected), "NO_COMPATIBLE_VERSION")

    scored.sort(key=lambda item: item[0], reverse=True)
    top_score, top_cand, top_ver = scored[0]
    if len(scored) > 1 and (top_score - scored[1][0]) < 0.03 and top_ver.ambiguous:
        return VersionSelectionResult(top_cand, top_ver, tuple(rejected), "AMBIGUOUS")
    return VersionSelectionResult(top_cand, top_ver, tuple(rejected), "VERIFIED")
