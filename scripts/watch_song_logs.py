"""Auto-save per-song debugging logs to the PC whenever a song session ends on the device."""

from __future__ import annotations

import argparse
import datetime as dt
import json
import os
import re
import shutil
import subprocess
import sys
import time
from pathlib import Path


def find_adb(explicit: str | None = None) -> str:
    if explicit:
        return explicit
    on_path = shutil.which("adb.exe") or shutil.which("adb")
    if on_path:
        return on_path
    local_app = os.environ.get("LOCALAPPDATA", "")
    candidates = [
        Path(local_app) / "Android" / "Sdk" / "platform-tools" / "adb.exe",
        *Path(local_app).glob("Microsoft/WinGet/Packages/**/adb.exe"),
    ]
    for cand in candidates:
        if cand.is_file():
            return str(cand)
    raise FileNotFoundError("adb.exe not found on PATH or standard Android/WinGet locations")


def _adb_read_file(adb: str, serial: str | None, remote_path: str) -> str:
    cmd = [adb]
    if serial:
        cmd.extend(["-s", serial])
    cmd.extend(["shell", f"run-as org.songsync.mobile cat {remote_path} 2>/dev/null || true"])
    res = subprocess.run(cmd, capture_output=True, text=True, encoding="utf-8", errors="replace")
    return res.stdout


def _slugify(text: str, limit: int = 48) -> str:
    cleaned = re.sub(r"[^A-Za-z0-9._-]+", "_", text or "unknown").strip("_")
    return (cleaned[:limit] or "unknown").rstrip("_")


def export_completed_sessions(
    sync_raw: str,
    lyrics_raw: str,
    out_dir: Path,
    seen_sessions: set[int],
) -> list[Path]:
    sync_by_session: dict[int, list[str]] = {}
    summaries: list[tuple[int, dict]] = []

    for line in sync_raw.splitlines():
        line = line.strip()
        if not line:
            continue
        try:
            obj = json.loads(line)
        except json.JSONDecodeError:
            continue
        sid = obj.get("session_id")
        if sid is None:
            continue
        sid_int = int(sid)
        sync_by_session.setdefault(sid_int, []).append(line)
        if obj.get("event") == "session_summary" and sid_int not in seen_sessions:
            summaries.append((sid_int, obj))

    lyrics_by_session: dict[int, list[str]] = {}
    for line in lyrics_raw.splitlines():
        line = line.strip()
        if not line:
            continue
        try:
            obj = json.loads(line)
        except json.JSONDecodeError:
            continue
        sid = obj.get("session_id")
        if sid is not None:
            lyrics_by_session.setdefault(int(sid), []).append(line)

    out_dir.mkdir(parents=True, exist_ok=True)
    written: list[Path] = []
    for sid_int, summary in summaries:
        seen_sessions.add(sid_int)
        ts_ms = int(summary.get("ended_at_unix_ms") or time.time() * 1000)
        stamp = dt.datetime.fromtimestamp(ts_ms / 1000.0).strftime("%Y%m%d_%H%M%S")
        track_slug = _slugify(str(summary.get("track", "unknown")))
        dest = out_dir / f"{stamp}_{sid_int}_{track_slug}.jsonl"
        lines = list(sync_by_session.get(sid_int, []))
        lines.extend(lyrics_by_session.get(sid_int, []))
        dest.write_text("\n".join(lines) + "\n", encoding="utf-8")
        written.append(dest)
    return written


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="Save Song Sync per-song logs to PC on song end.")
    parser.add_argument("--serial", default=None, help="Optional ADB device serial.")
    parser.add_argument("--adb", default=None, help="Explicit path to adb executable.")
    parser.add_argument("--out", default="logs/songs", help="Directory to store per-song logs.")
    parser.add_argument("--interval", type=float, default=2.0, help="Poll interval in seconds.")
    parser.add_argument("--once", action="store_true", help="Export once and exit.")
    args = parser.parse_args(argv)

    adb = find_adb(args.adb)
    out_dir = Path(args.out)
    seen: set[int] = set()

    print(f"Watching device logs via {adb} -> {out_dir.resolve()}")
    while True:
        try:
            sync_raw = _adb_read_file(adb, args.serial, "files/sync-log.jsonl")
            lyrics_raw = _adb_read_file(adb, args.serial, "files/lyrics-diag.jsonl")
            saved = export_completed_sessions(sync_raw, lyrics_raw, out_dir, seen)
            for path in saved:
                print(f"[saved] {path}")
        except KeyboardInterrupt:
            return 0
        except Exception as exc:
            print(f"[warn] {exc}", file=sys.stderr)
        if args.once:
            return 0
        time.sleep(max(0.5, args.interval))


if __name__ == "__main__":
    raise SystemExit(main())
