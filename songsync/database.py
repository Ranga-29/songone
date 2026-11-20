"""Local SQLite index and atomic library updates."""

import json
import os
import sqlite3
from collections.abc import Callable, Iterable, Iterator
from contextlib import contextmanager
from dataclasses import asdict, dataclass
from pathlib import Path
from threading import Event

from songsync.audio_io import AUDIO_SUFFIXES, AudioError, load_audio
from songsync.config import FingerprintSettings, Settings
from songsync.fingerprint import FINGERPRINT_VERSION, Landmark, fingerprint
from songsync.versioning import (
    classify_version,
    normalize_text,
    romanized_fold,
    strip_edition_text,
    title_matches_text,
)

_SCHEMA = """
CREATE TABLE IF NOT EXISTS settings (key TEXT PRIMARY KEY, value TEXT NOT NULL);
CREATE TABLE IF NOT EXISTS songs (
    id INTEGER PRIMARY KEY,
    path TEXT UNIQUE NOT NULL,
    title TEXT NOT NULL,
    artist TEXT NOT NULL,
    duration REAL NOT NULL,
    mtime_ns INTEGER NOT NULL,
    size INTEGER NOT NULL,
    version_tag TEXT NOT NULL DEFAULT 'studio',
    alt_titles_json TEXT NOT NULL DEFAULT '[]',
    film_album TEXT NOT NULL DEFAULT ''
);
CREATE TABLE IF NOT EXISTS fingerprints (
    hash INTEGER NOT NULL,
    song_id INTEGER NOT NULL REFERENCES songs(id) ON DELETE CASCADE,
    t_anchor INTEGER NOT NULL
);
CREATE INDEX IF NOT EXISTS fingerprint_hash ON fingerprints(hash, song_id, t_anchor);
CREATE INDEX IF NOT EXISTS fingerprint_song ON fingerprints(song_id);
"""


@dataclass(frozen=True)
class Song:
    id: int
    path: Path
    title: str
    artist: str
    duration: float
    version_tag: str = "studio"
    alt_titles: tuple[str, ...] = ()
    film_album: str = ""


@dataclass(frozen=True)
class BuildResult:
    indexed: int
    unchanged: int
    removed: int
    failed: int


def _signature(settings: FingerprintSettings) -> str:
    return json.dumps([FINGERPRINT_VERSION, asdict(settings)], sort_keys=True)


class Database:
    def __init__(self, connection: sqlite3.Connection) -> None:
        self.connection = connection
        cols = {
            row[1]
            for row in self.connection.execute("PRAGMA table_info(songs)").fetchall()
        }
        self._has_v15_cols = {"version_tag", "alt_titles_json", "film_album"} <= cols

    @staticmethod
    def _ensure_v15_columns(connection: sqlite3.Connection) -> None:
        cols = {row[1] for row in connection.execute("PRAGMA table_info(songs)").fetchall()}
        if "version_tag" not in cols:
            connection.execute(
                "ALTER TABLE songs ADD COLUMN version_tag TEXT NOT NULL DEFAULT 'studio'"
            )
        if "alt_titles_json" not in cols:
            connection.execute(
                "ALTER TABLE songs ADD COLUMN alt_titles_json TEXT NOT NULL DEFAULT '[]'"
            )
        if "film_album" not in cols:
            connection.execute("ALTER TABLE songs ADD COLUMN film_album TEXT NOT NULL DEFAULT ''")

    @classmethod
    @contextmanager
    def open(cls, path: Path, *, create: bool = False) -> Iterator["Database"]:
        if create:
            path.parent.mkdir(parents=True, exist_ok=True)
        elif not path.is_file():
            raise ValueError("Music library is empty. Run songsync build-db <folder> first.")
        uri = path.resolve().as_uri() + ("?mode=rwc" if create else "?mode=ro")
        connection = sqlite3.connect(uri, uri=True, timeout=10)
        try:
            connection.execute("PRAGMA foreign_keys = ON")
            if create:
                connection.execute("PRAGMA journal_mode = WAL")
                connection.executescript(_SCHEMA)
                cls._ensure_v15_columns(connection)
            yield cls(connection)
        finally:
            connection.close()

    def setting(self, key: str) -> str | None:
        row = self.connection.execute("SELECT value FROM settings WHERE key = ?", (key,)).fetchone()
        return row[0] if row else None

    def check_settings(self, settings: FingerprintSettings) -> None:
        if self.setting("fingerprint") != _signature(settings):
            raise ValueError("Fingerprint settings changed or index is empty. Rebuild the library.")

    def add_song(
        self,
        path: Path,
        title: str,
        artist: str,
        duration: float,
        mtime_ns: int,
        size: int,
        landmarks: Iterable[Landmark],
        *,
        version_tag: str | None = None,
        alt_titles: Iterable[str] = (),
        film_album: str = "",
    ) -> int:
        vtag = version_tag or classify_version(title).value
        alts_json = json.dumps(list(dict.fromkeys(str(t).strip() for t in alt_titles if t)), ensure_ascii=False)
        if not film_album:
            _, film_album = strip_edition_text(title)
        if self._has_v15_cols:
            row = self.connection.execute(
                """INSERT INTO songs(
                       path, title, artist, duration, mtime_ns, size,
                       version_tag, alt_titles_json, film_album
                   )
                   VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                   ON CONFLICT(path) DO UPDATE SET
                     title=excluded.title, artist=excluded.artist,
                     duration=excluded.duration, mtime_ns=excluded.mtime_ns,
                     size=excluded.size, version_tag=excluded.version_tag,
                     alt_titles_json=excluded.alt_titles_json,
                     film_album=excluded.film_album
                   RETURNING id""",
                (str(path), title, artist, duration, mtime_ns, size, vtag, alts_json, film_album),
            ).fetchone()
        else:
            row = self.connection.execute(
                """INSERT INTO songs(path, title, artist, duration, mtime_ns, size)
                   VALUES (?, ?, ?, ?, ?, ?)
                   ON CONFLICT(path) DO UPDATE SET title=excluded.title, artist=excluded.artist,
                     duration=excluded.duration, mtime_ns=excluded.mtime_ns, size=excluded.size
                   RETURNING id""",
                (str(path), title, artist, duration, mtime_ns, size),
            ).fetchone()
        song_id = row[0]
        self.connection.execute("DELETE FROM fingerprints WHERE song_id = ?", (song_id,))
        self.connection.executemany(
            "INSERT INTO fingerprints VALUES (?, ?, ?)",
            ((landmark.hash, song_id, landmark.frame) for landmark in landmarks),
        )
        return song_id

    def _row_to_song(self, song_id: int, row: tuple) -> Song:
        if self._has_v15_cols and len(row) >= 7:
            alts = tuple(json.loads(row[5])) if row[5] else ()
            return Song(song_id, Path(row[0]), row[1], row[2], row[3], row[4], alts, row[6])
        return Song(song_id, Path(row[0]), *row[1:4])

    def song(self, song_id: int) -> Song | None:
        cols = (
            "path, title, artist, duration, version_tag, alt_titles_json, film_album"
            if self._has_v15_cols
            else "path, title, artist, duration"
        )
        row = self.connection.execute(
            f"SELECT {cols} FROM songs WHERE id = ?",
            (song_id,),
        ).fetchone()
        return self._row_to_song(song_id, row) if row else None

    def versions_for_song(self, title: str, artist: str = "", film: str = "") -> list[Song]:
        """Find all catalog versions matching a title (or romanized/alternate transliteration)."""
        base, parsed_film = strip_edition_text(title)
        target_film = normalize_text(film or parsed_film)
        variants = tuple(v for v in (normalize_text(base), normalize_text(title)) if v)
        artist_fold = romanized_fold(artist)
        cols = (
            "id, path, title, artist, duration, version_tag, alt_titles_json, film_album"
            if self._has_v15_cols
            else "id, path, title, artist, duration"
        )
        rows = self.connection.execute(f"SELECT {cols} FROM songs ORDER BY id").fetchall()
        matches: list[Song] = []
        for row in rows:
            candidate = self._row_to_song(row[0], row[1:])
            pool = " ".join([candidate.title, *candidate.alt_titles])
            if title_matches_text(variants, pool) is None:
                cand_base, _ = strip_edition_text(candidate.title)
                if romanized_fold(cand_base) != romanized_fold(base):
                    continue
            if artist_fold and candidate.artist:
                cand_artist = romanized_fold(candidate.artist)
                if artist_fold not in cand_artist and cand_artist not in artist_fold:
                    if not (target_film and target_film in normalize_text(candidate.film_album)):
                        continue
            matches.append(candidate)
        return matches

    def comparison_songs(self) -> list[Song]:
        rows = self.connection.execute(
            "SELECT id, path, title, artist, duration FROM songs ORDER BY id LIMIT 4"
        ).fetchall()
        if len(rows) > 3 or sum(row[4] for row in rows) > 900:
            return []
        return [
            Song(sid, Path(path), title, artist, length)
            for sid, path, title, artist, length in rows
        ]

    def lookup(self, hashes: Iterable[int]) -> Iterator[tuple[int, int, int]]:
        keys = list(dict.fromkeys(hashes))
        for start in range(0, len(keys), 900):
            chunk = keys[start : start + 900]
            placeholders = ",".join("?" for _ in chunk)
            yield from self.connection.execute(
                f"SELECT hash, song_id, t_anchor FROM fingerprints WHERE hash IN ({placeholders})",
                chunk,
            )


class _BuildCancelled(Exception):
    pass


def _music_files(folder: Path) -> Iterator[Path]:
    def fail(error: OSError) -> None:
        raise error

    for directory, subdirs, filenames in os.walk(folder, onerror=fail):
        subdirs.sort()
        for name in sorted(filenames):
            path = Path(directory) / name
            if path.suffix.lower() in AUDIO_SUFFIXES and path.is_file():
                yield path


def _metadata(path: Path) -> tuple[str, str]:
    from tinytag import TinyTag, TinyTagException

    try:
        tag = TinyTag.get(path)
    except (OSError, TinyTagException):
        return path.stem, ""
    return tag.title or path.stem, tag.artist or ""


def build_library(
    folder: Path,
    settings: Settings,
    *,
    report: Callable[[str], None] = print,
    stop: Event | None = None,
) -> BuildResult | None:
    folder = folder.expanduser().resolve(strict=True)
    if not folder.is_dir():
        raise ValueError(f"Expected a music folder, got {folder}")
    files = []
    for path in _music_files(folder):
        if stop is not None and stop.is_set():
            return None
        files.append(path)
    indexed = unchanged = removed = failed = 0
    signature = _signature(settings.fingerprint)
    try:
        with Database.open(settings.db_path, create=True) as db, db.connection:
            db.connection.execute("BEGIN IMMEDIATE")
            if (db.setting("fingerprint"), db.setting("folder")) != (signature, str(folder)):
                removed += db.connection.execute("DELETE FROM songs").rowcount
            existing = {
                path: (mtime, size)
                for path, mtime, size in db.connection.execute(
                    "SELECT path, mtime_ns, size FROM songs"
                )
            }
            for index, path in enumerate(files, 1):
                if stop is not None and stop.is_set():
                    raise _BuildCancelled
                previous = existing.pop(str(path), None)
                try:
                    stat = path.stat()
                    stamp = stat.st_mtime_ns, stat.st_size
                    if stamp == previous:
                        unchanged += 1
                        continue
                    report(f"Indexing {index}/{len(files)}  {path.name}")
                    rate = settings.fingerprint.sample_rate
                    samples = load_audio(path, rate)
                    landmarks = fingerprint(samples, settings.fingerprint)
                    if not landmarks:
                        raise AudioError("No fingerprint landmarks found")
                    title, artist = _metadata(path)
                    current = path.stat()
                    if (current.st_mtime_ns, current.st_size) != stamp:
                        raise AudioError("File changed during indexing. Rebuild to retry it.")
                except (AudioError, OSError) as exc:
                    failed += 1
                    if previous is not None:
                        removed += db.connection.execute(
                            "DELETE FROM songs WHERE path = ?",
                            (str(path),),
                        ).rowcount
                    report(f"Skipped {path.name}: {exc}")
                    continue
                db.add_song(path, title, artist, len(samples) / rate, *stamp, landmarks)
                indexed += 1
            if stop is not None and stop.is_set():
                raise _BuildCancelled
            db.connection.executemany("DELETE FROM songs WHERE path = ?", ((p,) for p in existing))
            removed += len(existing)
            db.connection.executemany(
                "INSERT OR REPLACE INTO settings VALUES (?, ?)",
                [("folder", str(folder)), ("fingerprint", signature)],
            )
    except _BuildCancelled:
        return None
    return BuildResult(indexed, unchanged, removed, failed)
