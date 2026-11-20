"""Identify a track and approximate its position using landmark votes."""

from collections import Counter, defaultdict
from collections.abc import Callable, Iterable
from dataclasses import dataclass

import numpy as np

from songsync.config import Settings
from songsync.database import Database, Song
from songsync.fingerprint import fingerprint
from songsync.sync_state import SignalQuality, evaluate_signal_quality
from songsync.versioning import romanized_fold, strip_edition_text


@dataclass(frozen=True)
class Match:
    song: Song
    offset: float
    aligned_hashes: int
    runner_up: int
    confidence: float = 1.0
    position_ambiguous: bool = False
    candidate_offsets: tuple[float, ...] = ()
    candidate_songs: tuple[Song, ...] = ()

    @property
    def ratio(self) -> float:
        return self.aligned_hashes / self.runner_up if self.runner_up else float("inf")


@dataclass(frozen=True)
class RecognitionReport:
    match: Match | None
    candidate_count: int
    top_scores: tuple[tuple[int, int, float], ...]
    rejection_reason: str | None
    signal_quality: SignalQuality
    candidate_songs: tuple[Song, ...] = ()


def _compute_id_confidence(score: int, runner_up: int, min_hashes: int, min_ratio: float) -> float:
    hash_strength = min(1.0, score / max(float(min_hashes) * 2.5, 1.0))
    ratio = score / runner_up if runner_up > 0 else float(score)
    margin_strength = min(1.0, max(0.0, (ratio - 1.0) / max(min_ratio * 1.5, 1.0)))
    return round(min(1.0, 0.55 * hash_strength + 0.45 * margin_strength), 4)


def recognize_with_report(
    samples: np.ndarray, db: Database, settings: Settings
) -> RecognitionReport:
    db.check_settings(settings.fingerprint)
    quality = evaluate_signal_quality(samples, settings.fingerprint.sample_rate)
    if not quality.usable:
        reason = "silence" if quality.is_silence else "low_snr_flat_noise"
        return RecognitionReport(None, 0, (), reason, quality)

    # Amplitude-normalize low-volume signals smoothly (clamped so noise is never exploded).
    normalized = samples
    if 0.0 < quality.rms < 0.02:
        gain = min(20.0, 0.05 / quality.rms)
        normalized = np.clip(np.asarray(samples, dtype=np.float32) * gain, -1.0, 1.0)

    votes = _landmark_votes(normalized, settings, db.lookup)
    if not votes:
        return RecognitionReport(None, 0, (), "no_landmark_votes", quality)

    ranked = sorted(votes, reverse=True)
    hop_s = settings.fingerprint.hop / settings.fingerprint.sample_rate
    top_scores = tuple((sid, sc, round(fr * hop_s, 3)) for sc, _, sid, fr in ranked[:5])
    score, _, song_id, frame = ranked[0]
    song = db.song(song_id)
    if song is None:
        return RecognitionReport(None, len(ranked), top_scores, "missing_db_song", quality)

    base_fold = romanized_fold(strip_edition_text(song.title)[0])
    # Group candidate versions of the same song so multiple versions compete via audio verification
    # rather than causing false "insufficient_candidate_margin" rejections.
    version_songs: dict[int, Song] = {song.id: song}
    other_song_runner = 0
    same_song_alt_frames: list[tuple[int, float]] = [(score, round(frame * hop_s, 3))]
    for other_score, _, sid, other_frame in ranked[1:]:
        if sid == song_id:
            if abs(other_frame - frame) > 3 and other_score >= settings.min_hashes:
                same_song_alt_frames.append((other_score, round(other_frame * hop_s, 3)))
            continue
        other_song = version_songs.get(sid) or db.song(sid)
        if (
            other_song is not None
            and romanized_fold(strip_edition_text(other_song.title)[0]) == base_fold
            and base_fold
        ):
            version_songs[sid] = other_song
            continue
        if other_score > other_song_runner:
            other_song_runner = other_score

    same_song_alt_best = same_song_alt_frames[1][0] if len(same_song_alt_frames) > 1 else 0
    runner_up = max(
        other_song_runner,
        same_song_alt_best
        if len(version_songs) == 1 and other_song_runner == 0 and same_song_alt_best == 0
        else other_song_runner,
    )

    if score < settings.min_hashes:
        return RecognitionReport(None, len(ranked), top_scores, "insufficient_hashes", quality)
    if score < settings.min_ratio * other_song_runner:
        return RecognitionReport(
            None,
            len(ranked),
            top_scores,
            "insufficient_candidate_margin",
            quality,
            candidate_songs=tuple(version_songs.values()),
        )
    confidence = _compute_id_confidence(
        score, other_song_runner, settings.min_hashes, settings.min_ratio
    )
    if confidence < settings.min_id_confidence and score < settings.min_hashes * 1.35:
        return RecognitionReport(
            None,
            len(ranked),
            top_scores,
            "low_id_confidence",
            quality,
            candidate_songs=tuple(version_songs.values()),
        )

    pos_ambiguous = same_song_alt_best > 0 and score < settings.min_ratio * same_song_alt_best
    alt_offsets = tuple(off for _, off in same_song_alt_frames[:4])
    offset = frame * hop_s
    match = Match(
        song,
        offset,
        score,
        runner_up,
        confidence,
        position_ambiguous=pos_ambiguous,
        candidate_offsets=alt_offsets,
        candidate_songs=tuple(version_songs.values()),
    )
    return RecognitionReport(
        match, len(ranked), top_scores, None, quality, candidate_songs=tuple(version_songs.values())
    )


def recognize(samples: np.ndarray, db: Database, settings: Settings) -> Match | None:
    return recognize_with_report(samples, db, settings).match


class TrackFingerprints:
    """Index a single candidate for this listening session without saving it to the library."""

    def __init__(self, song: Song, audio: np.ndarray, settings: Settings) -> None:
        self.song = song
        self.settings = settings
        self._frames: dict[int, list[int]] = defaultdict(list)
        for landmark in fingerprint(audio, settings.fingerprint):
            self._frames[landmark.hash].append(landmark.frame)

    def _lookup(self, keys: Iterable[int]) -> Iterable[tuple[int, int, int]]:
        for key in keys:
            for frame in self._frames.get(key, ()):
                yield key, self.song.id, frame

    def offsets(self, samples: np.ndarray) -> list[float]:
        """Keep plausible positions so repeated sections can be compared in the waveform."""
        votes = _landmark_votes(samples, self.settings, self._lookup)
        frame_seconds = self.settings.fingerprint.hop / self.settings.fingerprint.sample_rate
        separation = max(3 * frame_seconds, self.settings.alignment_window)
        offsets: list[float] = []
        for score, _, _, frame in sorted(votes, reverse=True):
            if score < self.settings.min_hashes:
                break
            offset = frame * frame_seconds
            if all(abs(offset - previous) > separation for previous in offsets):
                offsets.append(offset)
                if len(offsets) == 8:
                    break
        return offsets


def _landmark_votes(
    samples: np.ndarray,
    settings: Settings,
    lookup: Callable[[Iterable[int]], Iterable[tuple[int, int, int]]],
) -> list[tuple[int, int, int, int]]:
    landmarks = fingerprint(samples, settings.fingerprint)
    by_hash = defaultdict(list)
    for landmark in landmarks:
        by_hash[landmark.hash].append(landmark.frame)

    histograms = defaultdict(Counter)
    for key, song_id, db_frame in lookup(by_hash):
        histograms[song_id].update(db_frame - frame for frame in by_hash[key])

    # Combine adjacent bins to tolerate a peak moving by one STFT frame.
    candidates = []
    for song_id, counts in histograms.items():
        for frame, votes in counts.items():
            if votes < counts[frame - 1] or votes < counts[frame + 1]:
                continue
            score = counts[frame - 1] + votes + counts[frame + 1]
            candidates.append((score, votes, song_id, frame))
    return candidates
