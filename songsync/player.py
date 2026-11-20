"""Output clock, drift correction, and the microphone listening loop."""

import sqlite3
import time
from collections.abc import Callable
from dataclasses import dataclass, replace
from enum import Enum, auto
from threading import Event

import numpy as np

from songsync.align import (
    Alignment,
    align,
    align_candidates,
    align_excerpt,
    align_microphone,
    comparison_audio,
    disambiguate_candidates,
)
from songsync.audio_io import (
    AudioError,
    Recording,
    RollingCapture,
    audio_device,
    device_signature,
    load_audio,
    output_format,
)
from songsync.calibrate import OUTPUT_STREAM_LATENCY, dac_lead
from songsync.config import Settings
from songsync.database import Database, Song
from songsync.diagnostics import SessionLog, track_details
from songsync.effects import AudioMode, BiquadShelfFilter, FadeEnvelope
from songsync.recognize import (
    Match,
    RecognitionReport,
    TrackFingerprints,
    recognize_with_report,
)
from songsync.sync_state import (
    SyncState,
    SyncStateMachine,
    VerificationStatus,
    compute_alignment_error_ms,
    evaluate_signal_quality,
)
from songsync.versioning import (
    VersionCandidate,
    VersionKind,
    select_best_version,
    verify_version_audio,
)


@dataclass(frozen=True)
class Position:
    seconds: float
    at: float

    def estimate(self, when: float) -> float:
        return self.seconds + when - self.at


@dataclass(frozen=True)
class Status:
    message: str
    song: Song | None = None
    position: Position | None = None
    state: SyncState | None = None
    verification: VerificationStatus | None = None
    alignment_error_ms: float | None = None
    confidence: dict | None = None


@dataclass
class TimingAdjustment:
    advance_seconds: float = 0.0
    sync_revision: int = 0

    @property
    def sync_paused(self) -> bool:
        return bool(self.sync_revision % 2)


class LookupResult(Enum):
    RETRY = auto()


AudioLookup = Callable[[Recording], Song | LookupResult | None]


class _SampleCursor:
    """The callback owns the cursor. The listener publishes new reference positions."""

    def __init__(self, rate: int, reference: Position, threshold: float) -> None:
        self.rate = rate
        self.reference = reference
        self.threshold = round(threshold * rate)
        self.position = None
        self.index = 0.0
        self.applied = None
        self.advance = 0.0
        self.remaining = 0.0
        self.paused = False
        self.jump_from: float | None = None
        self.underflows = 0
        self.jumps = 0

    def next_block(
        self,
        presentation: float,
        frames: int,
        underflow: bool,
        advance: float = 0.0,
        *,
        paused: bool = False,
    ) -> tuple[float, float]:
        reference = self.reference
        self.jump_from = None
        if underflow:
            self.underflows += 1
        if paused and self.applied is not None:
            if not self.paused:
                self.remaining = 0.0
            self.remaining += (advance - self.advance) * self.rate
            self.applied = reference
            self.advance = advance
        elif reference is not self.applied or advance != self.advance or underflow:
            target = max(0, round((reference.estimate(presentation) + advance) * self.rate))
            error = target - self.index
            if self.applied is None or underflow or abs(error) >= 0.10 * self.rate:
                if self.applied is not None and not underflow:
                    self.jump_from = self.index
                    self.jumps += 1
                self.index = target
                self.remaining = 0.0
            elif advance != self.advance or abs(error) > self.threshold:
                self.remaining = error
            else:
                self.remaining = 0.0
            self.applied = reference
            self.advance = advance
        self.paused = paused
        correction = min(max(self.remaining, -0.015 * frames), 0.015 * frames)
        self.remaining -= correction
        start = self.index
        self.position = Position(start / self.rate, presentation)
        self.index += frames + correction
        return start, 1.0 + correction / frames


class Playback:
    def __init__(
        self,
        song: Song,
        reference: Position,
        settings: Settings,
        *,
        input_device: int | None = None,
        adjustment: TimingAdjustment | None = None,
        audio_mode: AudioMode = AudioMode.NORMAL,
    ) -> None:
        self.song = song
        self.sd = audio_device()
        self.rate, channels = output_format()
        correction = 0.0
        if settings.output_latency is not None and (
            settings.calibration_device is None
            or settings.calibration_device == device_signature(input_device)
        ):
            correction = settings.output_latency - settings.calibration_stream_latency
        self.samples = load_audio(song.path, self.rate, channels=channels)
        if channels == 1:
            self.samples = self.samples[:, None]
        self.cursor = _SampleCursor(self.rate, reference, settings.correction_threshold)
        self.adjustment = adjustment
        self.done = Event()
        self.source_paused = False
        self._fade = FadeEnvelope(self.rate, fade_in_ms=180.0, fade_out_ms=120.0)
        self._eq = BiquadShelfFilter(audio_mode, self.rate, channels)
        self._was_paused = False
        self._fallback_latency = 0.0
        self._correction = correction
        try:
            self.stream = self.sd.OutputStream(
                samplerate=self.rate,
                channels=channels,
                dtype="float32",
                latency=OUTPUT_STREAM_LATENCY,
                callback=self._callback,
                finished_callback=self.done.set,
            )
            try:
                self._fallback_latency = self.stream.latency
                self.stream.start()
            except BaseException:
                self.stream.close()
                raise
        except self.sd.PortAudioError as exc:
            raise AudioError(f"Playback failed: {exc}") from exc

    def _callback(self, outdata, frames, timing, status):
        delay = dac_lead(timing, self._fallback_latency) + self._correction
        presentation = time.perf_counter() + max(0.0, delay)
        advance = self.adjustment.advance_seconds if self.adjustment is not None else 0.0
        paused = getattr(self, "source_paused", False) or (
            self.adjustment is not None and self.adjustment.sync_paused
        )
        fade_env = getattr(self, "_fade", None)
        eq_filter = getattr(self, "_eq", None)
        was_paused = getattr(self, "_was_paused", False)
        if fade_env is not None:
            if paused and not was_paused:
                fade_env.start_fade_out(duration_ms=90.0)
            elif not paused and was_paused:
                fade_env.start_fade_in(duration_ms=160.0)
            self._was_paused = paused
        start, step = self.cursor.next_block(
            presentation, frames, status.output_underflow, advance, paused=paused
        )
        if step == 1 and start == int(start):
            index = int(start)
            count = max(0, min(frames, len(self.samples) - index))
            outdata[:count] = self.samples[index : index + count]
            outdata[count:] = 0
        else:
            positions = start + step * np.arange(frames)
            indices = positions.astype(np.intp)
            count = int(np.searchsorted(indices, len(self.samples)))
            left = indices[:count]
            fraction = positions[:count] - left
            right = np.minimum(left + 1, len(self.samples) - 1)
            for channel in range(outdata.shape[1]):
                # Interpolate between adjacent samples while the cursor catches up or slows down.
                signal = self.samples[:, channel]
                outdata[:count, channel] = signal[left] + (signal[right] - signal[left]) * fraction
                outdata[count:, channel] = 0
        if self.cursor.jump_from is not None:
            # Blend the old and new output for up to 8 ms to avoid an abrupt cut without shifting timing.
            previous = round(self.cursor.jump_from)
            blend = min(frames, round(0.008 * self.rate), len(self.samples) - previous)
            if blend > 1:
                fade = np.linspace(0, 1, blend, dtype=np.float32)[:, None]
                outdata[:blend] = (1 - fade) * self.samples[
                    previous : previous + blend
                ] + fade * outdata[:blend]
        if eq_filter is not None:
            eq_filter.process_block(outdata)
        if fade_env is not None:
            fade_env.process_block(outdata)
        if self.cursor.index >= len(self.samples):
            raise self.sd.CallbackStop

    def set_audio_mode(self, mode: AudioMode) -> None:
        self._eq.set_mode(mode)

    def close(self) -> None:
        self._fade.start_fade_out(duration_ms=90.0)
        time.sleep(0.095)
        try:
            self.stream.close()
        except self.sd.PortAudioError as exc:
            raise AudioError(f"Could not close playback: {exc}") from exc


def identify(recording: Recording, settings: Settings) -> Match | None:
    return identify_with_report(recording, settings).match


def identify_with_report(recording: Recording, settings: Settings) -> RecognitionReport:
    with Database.open(settings.db_path) as db, db.connection:
        db.connection.execute("BEGIN")
        return recognize_with_report(recording.samples, db, settings)


def _compare_library(
    recording: Recording, settings: Settings, stop: Event
) -> tuple[Song, Alignment, np.ndarray] | None:
    """Search audio directly when the index is small enough to scan interactively."""
    with Database.open(settings.db_path) as db:
        songs = db.comparison_songs()
    if not songs:
        return None
    rate = settings.fingerprint.sample_rate
    comparison_rate = min(6000, rate)
    query = comparison_audio(recording.samples, rate)
    candidates = []
    for song in songs:
        if stop.is_set():
            return None
        try:
            reference = load_audio(song.path, rate)
        except FileNotFoundError:
            continue
        filtered = comparison_audio(reference, rate)
        result = align_excerpt(filtered, query, comparison_rate, settings.min_correlation)
        if result is not None:
            candidates.append((song, result, reference))
    candidates.sort(key=lambda entry: entry[1].correlation, reverse=True)
    if not candidates or (
        len(candidates) > 1 and candidates[0][1].correlation < 1.25 * candidates[1][1].correlation
    ):
        return None
    return candidates[0]


def _track_position(
    reference: np.ndarray,
    recording: Recording,
    expected: Position,
    settings: Settings,
    *,
    wide: bool = False,
) -> Alignment | None:
    """Use recent audio near expected position, widening locally before restarting ID."""
    rate = settings.fingerprint.sample_rate
    clip_seconds = 5 if wide else 3
    start = max(0, len(recording.samples) - clip_seconds * rate)
    elapsed = start / rate
    center = expected.estimate(recording.started_at + elapsed)
    window = max(2.6, settings.alignment_window) if wide else min(0.35, settings.alignment_window)
    result = align_microphone(
        reference,
        recording.samples[start:],
        rate,
        center,
        window,
        max(0.22, settings.min_correlation),
    )
    if result is not None:
        return Alignment(result.offset - elapsed, result.correlation)
    return None


class _AudioCandidate:
    def __init__(self, song: Song, settings: Settings) -> None:
        self.settings = settings
        self.rate = settings.fingerprint.sample_rate
        self.audio = load_audio(song.path, self.rate)
        self.song = replace(song, duration=len(self.audio) / self.rate)
        self.fingerprints = TrackFingerprints(self.song, self.audio, settings)
        self.filtered = comparison_audio(self.audio, self.rate)

    def align(self, recording: Recording) -> Alignment | None:
        query = recording.samples
        filtered_query = comparison_audio(query, self.rate)
        comparison_rate = min(6000, self.rate)
        window = self.settings.alignment_window
        threshold = self.settings.min_correlation
        results = []
        for offset in self.fingerprints.offsets(query):
            raw = align(self.audio, query, self.rate, offset, window)
            filtered = align(self.filtered, filtered_query, comparison_rate, offset, window)
            choices = [result for result in (raw, filtered) if result is not None]
            if choices:
                results.append(max(choices, key=lambda result: result.correlation))
        if results:
            best = max(results, key=lambda result: result.correlation)
            runner_up = max(
                (other.correlation for other in results if abs(other.offset - best.offset) > 0.35),
                default=0.0,
            )
            if best.correlation >= threshold and best.correlation >= 1.25 * runner_up:
                return best
        return align_excerpt(self.filtered, filtered_query, comparison_rate, threshold)


ProgressiveAudioLookup = Callable[[Callable[[float], Recording | None]], Song | LookupResult | None]


def listen(
    settings: Settings,
    stop: Event,
    report: Callable[[Status], None],
    *,
    input_device: int | None = None,
    report_level: Callable[[float], None] | None = None,
    adjustment: TimingAdjustment | None = None,
    find_audio: AudioLookup | None = None,
    find_next_audio: AudioLookup | None = None,
    find_audio_progressive: ProgressiveAudioLookup | None = None,
    find_next_audio_progressive: ProgressiveAudioLookup | None = None,
    replace_audio: Callable[[], Song | None] | None = None,
    diagnostics: SessionLog | None = None,
    issue_marker: Event | None = None,
) -> None:
    """Identify, play, and recheck the source until stopped."""
    indexed = False
    has_online = find_audio is not None or find_audio_progressive is not None
    if settings.db_path.is_file() or not has_online:
        with Database.open(settings.db_path) as db:
            if db.setting("fingerprint") is not None or not has_online:
                db.check_settings(settings.fingerprint)
            indexed = db.connection.execute("SELECT 1 FROM songs LIMIT 1").fetchone() is not None
    if not indexed and not has_online:
        raise ValueError("No tracks are indexed. Rebuild the library from your music folder.")

    rate = settings.fingerprint.sample_rate
    try:
        with RollingCapture(settings.query_seconds, rate, input_device) as microphone:
            _listen_while_capturing(
                settings,
                stop,
                report,
                microphone,
                input_device,
                report_level,
                adjustment,
                indexed=indexed,
                find_audio=find_audio,
                find_next_audio=find_next_audio,
                find_audio_progressive=find_audio_progressive,
                find_next_audio_progressive=find_next_audio_progressive,
                replace_audio=replace_audio,
                diagnostics=diagnostics,
                issue_marker=issue_marker,
            )
    except sqlite3.Error as exc:
        raise AudioError(f"Could not read the music index: {exc}") from exc


def _status_for_state(sm: SyncStateMachine, *, uncertain: bool, source_paused: bool) -> str:
    if source_paused:
        return "Source paused · waiting"
    if sm.state == SyncState.SYNCED:
        return "In sync"
    if sm.state == SyncState.VERIFYING:
        return "Verifying sync…"
    if sm.state in (SyncState.DRIFT_DETECTED, SyncState.RESYNCING):
        return "Resyncing…"
    if sm.state == SyncState.NO_MATCH:
        return "Sync lost · no match"
    return "Sync uncertain · playing" if uncertain else "Verifying sync…"


def _listen_while_capturing(
    settings: Settings,
    stop: Event,
    report: Callable[[Status], None],
    microphone: RollingCapture,
    input_device: int | None,
    report_level: Callable[[float], None] | None,
    adjustment: TimingAdjustment | None,
    *,
    indexed: bool,
    find_audio: AudioLookup | None,
    find_next_audio: AudioLookup | None,
    find_audio_progressive: ProgressiveAudioLookup | None,
    find_next_audio_progressive: ProgressiveAudioLookup | None,
    replace_audio: Callable[[], Song | None] | None,
    diagnostics: SessionLog | None,
    issue_marker: Event | None,
) -> None:
    rate = settings.fingerprint.sample_rate
    sm = SyncStateMachine(
        sync_tolerance_ms=settings.sync_tolerance_ms,
        drift_trigger_ms=settings.drift_trigger_ms,
        verification_observations=settings.verification_observations,
        max_verified_age_s=settings.max_verified_age_s,
        correction_cooldown_s=settings.correction_cooldown_s,
        fast_check_interval_s=settings.fast_check_interval_s,
        stable_check_interval_s=settings.stable_check_interval_s,
        silence_check_interval_s=settings.silence_check_interval_s,
        min_correlation=settings.min_correlation,
        min_id_confidence=settings.min_id_confidence,
    )
    sm.start_listening()
    playback = None
    reference_audio: np.ndarray | None = None
    next_check = 0.0
    uncertain = False
    previous_revision = 0
    candidate = None
    candidate_misses = 0
    pending_seek: Position | None = None
    pending_id_song: Song | None = None
    pending_chorus: tuple[Song, np.ndarray, list[Alignment], float] | None = None
    version_unverified = False
    finished_at: float | None = None
    lookup = find_audio
    progressive_lookup = find_audio_progressive
    next_lookup = 0.0
    previous_advance = None
    try:
        while not stop.is_set():
            if playback and playback.done.is_set():
                if diagnostics is not None:
                    diagnostics.write("song_ended", track=track_details(playback.song))
                playback.close()
                playback = None
                reference_audio = None
                candidate = None
                candidate_misses = 0
                pending_seek = None
                pending_id_song = None
                pending_chorus = None
                version_unverified = False
                finished_at = time.perf_counter()
                sm.start_listening()
                lookup = find_next_audio or find_audio
                progressive_lookup = find_next_audio_progressive or find_audio_progressive
                can_progressive = (
                    not indexed
                    and progressive_lookup is not None
                    and hasattr(microphone, "read_window")
                )
                delay = 0.0 if can_progressive else settings.query_seconds
                next_check = finished_at + delay
                next_lookup = next_check
                if adjustment is not None and adjustment.sync_paused:
                    adjustment.sync_revision += 1
                previous_revision = adjustment.sync_revision if adjustment is not None else 0
                report(Status("Song ended · listening for the next song", state=sm.state))
            revision = adjustment.sync_revision if adjustment is not None else 0
            if diagnostics is not None:
                advance = adjustment.advance_seconds if adjustment is not None else 0.0
                if advance != previous_advance:
                    diagnostics.write("timing_adjustment", advance_ms=round(advance * 1000, 2))
                    previous_advance = advance
                if issue_marker is not None and issue_marker.is_set():
                    issue_marker.clear()
                    marked_song = playback.song if playback is not None else None
                    position = playback.cursor.position if playback is not None else None
                    diagnostics.write(
                        "issue_marked",
                        track=track_details(marked_song),
                        output_position_s=position.estimate(time.perf_counter())
                        if position
                        else None,
                    )
                    marked = microphone.read(stop, report_level)
                    if marked is not None:
                        diagnostics.clip(marked, "manual", marked_song)
            if revision != previous_revision:
                next_check = 0.0
                previous_revision = revision
                pending_seek = None
            if revision % 2:
                report(
                    Status(
                        "Sync paused · playing",
                        playback.song,
                        playback.cursor.position,
                        state=sm.state,
                        verification=sm.verification_status,
                    )
                    if playback
                    else Status("Sync paused", state=sm.state)
                )
                stop.wait(0.2)
                continue
            now_wall = time.perf_counter()
            if now_wall < next_check:
                if report_level is not None:
                    report_level(microphone.level)
                if playback:
                    if (
                        sm.state == SyncState.SYNCED
                        and sm.last_verified_at is not None
                        and (now_wall - sm.last_verified_at) > settings.max_verified_age_s
                    ):
                        sm.observe_miss(now=now_wall, quiet=False)
                        uncertain = True
                    msg = _status_for_state(
                        sm,
                        uncertain=uncertain,
                        source_paused=bool(getattr(playback, "source_paused", False)),
                    )
                    report(
                        Status(
                            msg,
                            playback.song,
                            playback.cursor.position,
                            state=sm.state,
                            verification=sm.verification_status,
                            alignment_error_ms=sm.last_alignment_error_ms,
                        )
                    )
                stop.wait(0.2)
                continue

            if (
                playback is None
                and candidate is None
                and not indexed
                and progressive_lookup is not None
                and time.perf_counter() >= next_lookup
                and hasattr(microphone, "read_window")
            ):
                attempt_id = sm.next_attempt()
                sm.transition(SyncState.IDENTIFYING)
                selected = progressive_lookup(
                    lambda seconds, after=finished_at: microphone.read_window(
                        seconds, stop, report_level, min_started_at=after
                    )
                )
                if stop.is_set():
                    break
                if attempt_id != sm.attempt_id:
                    continue
                if selected is LookupResult.RETRY:
                    next_lookup = time.perf_counter() + max(settings.query_seconds, 4.0)
                    next_check = next_lookup
                    sm.transition(SyncState.LISTENING)
                    report(Status("No match yet · still listening", state=sm.state))
                    continue
                lookup = None
                progressive_lookup = None
                if not isinstance(selected, Song):
                    sm.transition(SyncState.NO_MATCH)
                    report(
                        Status(
                            "No confident match. Stop and listen again for a new lookup.",
                            state=sm.state,
                            verification=VerificationStatus.INSUFFICIENT_EVIDENCE,
                        )
                    )
                    next_check = time.perf_counter() + min(settings.drift_interval, 2.0)
                    continue
                sm.transition(SyncState.VERIFYING)
                report(Status("Verifying the recording against your microphone…", state=sm.state))
                candidate = _AudioCandidate(selected, settings)
            elif playback:
                report(
                    Status(
                        "Playing · checking sync",
                        playback.song,
                        playback.cursor.position,
                        state=sm.state,
                        verification=sm.verification_status,
                    )
                )
            else:
                report(
                    Status(
                        "Listening for the next song" if finished_at is not None else "Listening",
                        state=sm.state,
                    )
                )
            recording = microphone.read(stop, report_level)
            if recording is None:
                break
            if adjustment is not None and adjustment.sync_revision != revision:
                continue
            now_wall = time.perf_counter()
            if finished_at is not None and recording.started_at < finished_at:
                next_check = now_wall + 0.25
                continue
            quality = evaluate_signal_quality(recording.samples, rate)
            quiet = not quality.usable
            id_report: RecognitionReport | None = (
                identify_with_report(recording, settings) if indexed and not quiet else None
            )
            match = id_report.match if id_report is not None else None
            if (
                match is not None
                and playback is None
                and match.confidence < 0.72
                and pending_id_song != match.song
            ):
                # Require temporal corroboration on borderline ID confidence before accepting.
                pending_id_song = match.song
                sm.transition(SyncState.MATCH_CANDIDATE)
                if diagnostics is not None:
                    diagnostics.log_structured(
                        "SONG_ID_CANDIDATE",
                        severity="DEBUG",
                        current_state=sm.state.value,
                        track_id=match.song.title,
                        confidence=match.confidence,
                        reason="awaiting_second_observation",
                    )
                next_check = now_wall + sm.next_interval_s(
                    has_playback=False, max_interval_s=settings.drift_interval
                )
                continue
            pending_id_song = None

            song = match.song if match else None
            reference = None
            result: Alignment | None = None
            method = None
            if (
                playback is not None
                and reference_audio is not None
                and not quiet
                and (song is None or song == playback.song)
            ):
                result = _track_position(
                    reference_audio, recording, playback.cursor.reference, settings, wide=False
                )
                if result is not None:
                    song, reference = playback.song, reference_audio
                    method = "near_expected_position"
                else:
                    # Widened local recovery (~±2.6s) recovers 250ms–2s delays without re-ID.
                    result = _track_position(
                        reference_audio, recording, playback.cursor.reference, settings, wide=True
                    )
                    if result is not None:
                        song, reference = playback.song, reference_audio
                        method = "wide_local_recovery"
            if result is None and pending_chorus is not None and not quiet:
                c_song, c_ref, c_list, c_at = pending_chorus
                delta_s = recording.started_at - c_at
                if 0.0 < delta_s <= 15.0:
                    resolved = disambiguate_candidates(
                        c_ref, recording.samples, rate, c_list, delta_s, settings.min_correlation
                    )
                    if resolved is not None:
                        song, reference, result = c_song, c_ref, resolved
                        method = "chorus_disambiguated"
                        pending_chorus = None
                else:
                    pending_chorus = None
            if result is None and match is not None:
                version_unverified = False
                cand_songs = match.candidate_songs or (match.song,)
                if playback is not None and song == playback.song:
                    reference = reference_audio
                    result = align_microphone(
                        reference,
                        recording.samples,
                        rate,
                        match.offset,
                        settings.alignment_window,
                        settings.min_correlation,
                    )
                    method = "library_fingerprint"
                elif len(cand_songs) > 1:
                    ver_cands: list[VersionCandidate] = []
                    loaded_refs: dict[int, np.ndarray] = {}
                    for cs in cand_songs:
                        try:
                            ref_arr = load_audio(cs.path, rate)
                        except FileNotFoundError:
                            continue
                        loaded_refs[cs.id] = ref_arr
                        vkind = (
                            VersionKind(cs.version_tag)
                            if cs.version_tag in VersionKind._value2member_map_
                            else VersionKind.UNKNOWN
                        )
                        ver_cands.append(
                            VersionCandidate(
                                identifier=str(cs.id),
                                title=cs.title,
                                reference=ref_arr,
                                version_kind=vkind,
                                rough_offset_s=match.offset,
                            )
                        )
                    if ver_cands:
                        vsel = select_best_version(
                            recording.samples,
                            ver_cands,
                            rate,
                            expected_title=match.song.title,
                            min_correlation=settings.min_correlation,
                        )
                        if vsel.selected is not None and vsel.verification is not None:
                            chosen_id = int(vsel.selected.identifier)
                            song = next((s for s in cand_songs if s.id == chosen_id), match.song)
                            reference = loaded_refs.get(chosen_id)
                            if vsel.status == "VERIFIED" and vsel.verification.offset_s is not None:
                                result = Alignment(
                                    vsel.verification.offset_s,
                                    vsel.verification.alignment_confidence,
                                )
                                method = "version_verified"
                            else:
                                version_unverified = True
                        else:
                            version_unverified = True
                else:
                    reference = load_audio(match.song.path, rate)
                    result = align_microphone(
                        reference,
                        recording.samples,
                        rate,
                        match.offset,
                        settings.alignment_window,
                        settings.min_correlation,
                    )
                    method = "library_fingerprint"
                    if result is None:
                        ver = verify_version_audio(
                            reference,
                            recording.samples,
                            rate,
                            rough_offset_s=match.offset,
                            min_correlation=settings.min_correlation,
                        )
                        if ver.compatible and ver.offset_s is not None:
                            result = Alignment(ver.offset_s, ver.alignment_confidence)
                            method = "library_fingerprint"
                            if ver.ambiguous and len(ver.candidate_offsets) > 1:
                                pending_chorus = (
                                    match.song,
                                    reference,
                                    [
                                        Alignment(o, ver.alignment_confidence)
                                        for o in ver.candidate_offsets
                                    ],
                                    recording.started_at,
                                )
                                result = None
                        elif not ver.compatible and ver.status in (
                            "VERSION_MISMATCH_TEMPO",
                            "VERSION_MISMATCH_SECTION",
                        ):
                            version_unverified = True
                            if diagnostics is not None:
                                diagnostics.log_structured(
                                    "VERSION_MISMATCH",
                                    severity="WARNING",
                                    attempt_id=sm.attempt_id,
                                    track_id=match.song.title,
                                    reason=ver.reason,
                                    current_state=SyncState.VERIFYING.value,
                                )
                if result is None and match.position_ambiguous and reference is not None:
                    cands = align_candidates(
                        reference,
                        recording.samples,
                        rate,
                        min_correlation=max(0.24, settings.min_correlation),
                    )
                    if len(cands) > 1:
                        pending_chorus = (match.song, reference, cands, recording.started_at)
                        sm.transition(SyncState.MATCH_CANDIDATE)
            if (
                result is None
                and indexed
                and not quiet
                and not version_unverified
                and pending_chorus is None
            ):
                comparison = _compare_library(recording, settings, stop)
                song, result, reference = comparison or (None, None, None)
                if comparison is not None:
                    method = "library_waveform"
            if (
                result is None
                and not quiet
                and lookup is not None
                and (time.perf_counter() >= next_lookup)
            ):
                attempt_id = sm.next_attempt()
                sm.transition(SyncState.IDENTIFYING)
                selected = lookup(recording)
                if selected is LookupResult.RETRY:
                    next_lookup = time.perf_counter() + max(settings.query_seconds, 4.0)
                    sm.transition(SyncState.LISTENING)
                else:
                    lookup = None
                if isinstance(selected, Song) and not stop.is_set() and attempt_id == sm.attempt_id:
                    sm.transition(SyncState.VERIFYING)
                    report(
                        Status(
                            "Verifying the recording against your microphone…",
                            selected,
                            state=sm.state,
                        )
                    )
                    candidate = _AudioCandidate(selected, settings)
                    recording = microphone.read(stop, report_level)
                    if recording is None:
                        break
                    quality = evaluate_signal_quality(recording.samples, rate)
                    quiet = not quality.usable
            if result is None and candidate is not None and not quiet:
                result = candidate.align(recording)
                if result is not None:
                    song, reference = candidate.song, candidate.audio
                    method = "selected_audio"
            if adjustment is not None and adjustment.sync_revision != revision:
                continue
            if song is None or result is None:
                prev_state = sm.state
                sm.observe_miss(now=now_wall, quiet=quality.is_silence)
                if playback is not None and quality.is_silence and sm.quiet_streak >= 2:
                    playback.source_paused = True
                if diagnostics is not None:
                    current = playback.song if playback is not None else None
                    selected_song = candidate.song if candidate is not None else song
                    output = playback.cursor.position if playback is not None else None
                    diagnostics.write(
                        "sync_check",
                        outcome="quiet" if quiet else "no_match",
                        track=track_details(current),
                        candidate=track_details(selected_song),
                        output_position_s=output.estimate(time.perf_counter()) if output else None,
                        mic_dbfs=round(quality.dbfs, 1),
                        snr_db=round(quality.snr_db, 1),
                        aligned_hashes=match.aligned_hashes if match is not None else None,
                        runner_up_hashes=match.runner_up if match is not None else None,
                        id_rejection=id_report.rejection_reason if id_report is not None else None,
                        current_state=sm.state.value,
                        previous_state=prev_state.value,
                    )
                    if not quiet or current is not None:
                        reason = "quiet" if quiet else "no-match"
                        diagnostics.clip(recording, reason, current or selected_song)
                pending_seek = None
                uncertain = True
                next_check = time.perf_counter() + sm.next_interval_s(
                    has_playback=playback is not None, max_interval_s=settings.drift_interval
                )
                if playback is None:
                    if version_unverified and match is not None:
                        message = f"{match.song.title} · song recognized, version unverified"
                    elif pending_chorus is not None:
                        message = f"{pending_chorus[0].title} · resolving repeated chorus position…"
                    elif quiet and finished_at is not None:
                        message = "Listening for the next song"
                    elif quality.is_silence:
                        message = "Microphone too quiet. Move the phone closer or try another mic."
                    elif not quality.usable:
                        message = "No confident match · background noise unclear"
                    elif candidate is not None:
                        candidate_misses += 1
                        if candidate_misses >= 3 and replace_audio is not None:
                            report(
                                Status(
                                    "The selected audio didn’t match the microphone.",
                                    state=sm.state,
                                )
                            )
                            selected = replace_audio()
                            candidate = None
                            candidate_misses = 0
                            if selected is not None and not stop.is_set():
                                report(
                                    Status(
                                        "Verifying the recording against your microphone…",
                                        state=SyncState.VERIFYING,
                                    )
                                )
                                candidate = _AudioCandidate(selected, settings)
                            next_check = 0.0
                            continue
                        message = "Checking the selected recording. Keep the source playing…"
                    elif lookup is not None:
                        message = "No match yet · still listening"
                    elif indexed:
                        message = (
                            f"No confident match ({quality.dbfs:.0f} dBFS). "
                            "Try the same audio file on your phone as the one indexed here."
                        )
                    else:
                        message = "No confident match. Stop and listen again for a new lookup."
                    ver_stat = (
                        VerificationStatus.UNVERIFIED_SYNC
                        if (version_unverified or pending_chorus is not None)
                        else sm.verification_status
                    )
                    report(
                        Status(
                            message,
                            match.song if (version_unverified and match is not None) else None,
                            state=sm.state,
                            verification=ver_stat,
                        )
                    )
                else:
                    report(
                        Status(
                            _status_for_state(
                                sm,
                                uncertain=True,
                                source_paused=bool(getattr(playback, "source_paused", False)),
                            ),
                            playback.song,
                            playback.cursor.position,
                            state=sm.state,
                            verification=sm.verification_status,
                        )
                    )
                continue

            candidate_misses = 0
            position = Position(result.offset, recording.started_at)
            id_conf = match.confidence if match is not None else 0.9
            if diagnostics is not None:
                cursor = playback.cursor if playback is not None and playback.song == song else None
                output = cursor.position if cursor is not None else None
                source_position = position.estimate(output.at) if output is not None else None
                lag = None
                if output is not None:
                    advance = adjustment.advance_seconds if adjustment is not None else 0.0
                    lag = (source_position + advance - output.seconds) * 1000
                diagnostics.write(
                    "sync_check",
                    outcome="timing_error" if lag is not None and abs(lag) >= 20 else "matched",
                    track=track_details(song),
                    method=method,
                    match_offset_s=round(result.offset, 5),
                    correlation=round(result.correlation, 4),
                    source_position_s=source_position,
                    output_position_s=output.seconds if output is not None else None,
                    lag_ms=round(lag, 2) if lag is not None else None,
                    mic_dbfs=round(quality.dbfs, 1),
                    snr_db=round(quality.snr_db, 1),
                    output_underflows=cursor.underflows if cursor is not None else None,
                    output_jumps=cursor.jumps if cursor is not None else None,
                )
                if lag is not None and abs(lag) >= 20:
                    diagnostics.clip(recording, "timing-error", song)
            if position.estimate(time.perf_counter()) >= song.duration:
                continue
            if stop.is_set():
                break
            if playback is not None and playback.done.is_set():
                continue
            if playback is None or song != playback.song:
                if playback:
                    if diagnostics is not None:
                        diagnostics.write("song_switched", previous=track_details(playback.song))
                    playback.close()
                    playback = None
                sm.on_playback_started(song.title, now_wall, live_link=False)
                playback = Playback(
                    song, position, settings, input_device=input_device, adjustment=adjustment
                )
                reference_audio = reference
                finished_at = None
                lookup = None
                if diagnostics is not None:
                    diagnostics.write(
                        "playback_started",
                        track=track_details(song),
                        position_s=round(position.estimate(time.perf_counter()), 5),
                        current_state=sm.state.value,
                    )
                pending_seek = None
                uncertain = sm.state != SyncState.SYNCED
                next_check = time.perf_counter() + sm.next_interval_s(
                    has_playback=True, max_interval_s=settings.drift_interval
                )
                report(
                    Status(
                        _status_for_state(sm, uncertain=uncertain, source_paused=False),
                        playback.song,
                        playback.cursor.position,
                        state=sm.state,
                        verification=sm.verification_status,
                        alignment_error_ms=0.0,
                        confidence={
                            "id_confidence": round(id_conf, 3),
                            "alignment_confidence": round(result.correlation, 3),
                            "signal_quality": quality.normalized_score,
                        },
                    )
                )
                continue

            # Existing playback: evaluate signed alignment error and apply drift recovery.
            expected = playback.cursor.reference.estimate(position.at)
            alignment_error_ms = compute_alignment_error_ms(position.seconds, expected)
            was_paused_source = bool(getattr(playback, "source_paused", False))
            playback.source_paused = False
            seek_applied = False
            abs_err_s = abs(position.seconds - expected)
            # Protect against sudden large backward jumps onto earlier repeated choruses unless
            # strongly corroborated or resuming from a genuine source pause.
            if (
                (position.seconds - expected) < -5.0
                and not was_paused_source
                and expected < (song.duration - 10.0 if song.duration > 15.0 else float("inf"))
                and result.correlation < 0.50
            ):
                continue
            if abs_err_s > 0.20 and not was_paused_source:
                # Guard against outliers; medium buffering shifts (<= 2.6s) confirm faster.
                confirm_wait_s = (
                    min(1.0, settings.query_seconds / 4)
                    if abs_err_s > 2.6
                    else min(0.45, settings.query_seconds / 8)
                )
                if (
                    pending_seek is None
                    or abs(position.seconds - pending_seek.estimate(position.at)) > 0.04
                ):
                    pending_seek = position
                    uncertain = True
                    sm.transition(SyncState.DRIFT_DETECTED)
                    if diagnostics is not None:
                        diagnostics.write(
                            "seek_unconfirmed",
                            track=track_details(song),
                            offset_error_s=round(position.seconds - expected, 4),
                            current_state=sm.state.value,
                        )
                        diagnostics.clip(recording, "unconfirmed-seek", song)
                    next_check = time.perf_counter() + sm.next_interval_s(
                        has_playback=True, max_interval_s=settings.drift_interval
                    )
                    report(
                        Status(
                            _status_for_state(sm, uncertain=True, source_paused=False),
                            song,
                            playback.cursor.position,
                            state=sm.state,
                            verification=sm.verification_status,
                            alignment_error_ms=alignment_error_ms,
                        )
                    )
                    continue
                if position.at - pending_seek.at < confirm_wait_s:
                    continue
                if not sm.can_correct(now_wall, alignment_error_ms):
                    continue
                playback.cursor.reference = position
                seek_applied = True
                sm.record_correction(now_wall, alignment_error_ms, large_seek=True)
            else:
                if abs_err_s > settings.correction_threshold and sm.can_correct(
                    now_wall, alignment_error_ms
                ):
                    sm.record_correction(
                        now_wall,
                        alignment_error_ms,
                        large_seek=(was_paused_source and abs_err_s > 0.10),
                    )
                playback.cursor.reference = position
                seek_applied = was_paused_source and abs_err_s > 0.10

            metrics = sm.observe_match(
                now=now_wall,
                track_id=song.title,
                alignment_error_ms=alignment_error_ms,
                id_confidence=id_conf,
                alignment_confidence=result.correlation,
                signal_quality=quality,
                seek_applied=seek_applied,
            )
            pending_seek = None
            uncertain = sm.state != SyncState.SYNCED
            next_check = time.perf_counter() + sm.next_interval_s(
                has_playback=True, max_interval_s=settings.drift_interval
            )
            report(
                Status(
                    _status_for_state(sm, uncertain=uncertain, source_paused=False),
                    playback.song,
                    playback.cursor.position,
                    state=sm.state,
                    verification=sm.verification_status,
                    alignment_error_ms=round(alignment_error_ms, 2),
                    confidence={
                        "id_confidence": metrics.id_confidence,
                        "alignment_confidence": metrics.alignment_confidence,
                        "signal_quality": metrics.signal_quality,
                        "stability_count": metrics.stability_count,
                        "offset_spread_ms": metrics.offset_spread_ms,
                    },
                )
            )
    finally:
        if playback is not None:
            playback.close()
