"""Command-line entry point for building, calibrating, and listening."""

import argparse
import sqlite3
import sys
from pathlib import Path
from threading import Event

from songsync.audio_io import AudioError, record_clip
from songsync.calibrate import calibrate
from songsync.config import config_dir, load_settings
from songsync.database import build_library
from songsync.player import Status, identify, listen


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(prog="songsync", description=__doc__)
    parser.add_argument("--config", type=Path, default=config_dir() / "config.json")
    commands = parser.add_subparsers(dest="command", required=True)
    build = commands.add_parser("build-db", help="Index audio files under a folder")
    build.add_argument("folder", type=Path)
    commands.add_parser("calibrate", help="Measure delay using the current audio devices")
    listening = commands.add_parser("listen", help="Recognize and play songs in sync")
    listening.add_argument(
        "--identify-only", action="store_true", help="Identify one clip and exit"
    )
    commands.add_parser("gui", help="Open the desktop app")
    args = parser.parse_args(argv)
    path = args.config.expanduser().resolve()
    stop = Event()
    try:
        if args.command == "gui":
            from songsync.gui.app import main as open_gui

            open_gui(path)
            return 0
        settings = load_settings(path)
        if args.command == "build-db":
            result = build_library(args.folder, settings)
            print(
                f"{result.indexed} indexed, {result.unchanged} unchanged, "
                f"{result.removed} removed, {result.failed} skipped"
            )
            return int(result.failed > 0)
        if args.command == "calibrate":
            print("Hold the active speaker or headphone close to the microphone.")
            result = calibrate(settings, path, stop)
            print(f"Saved {result.latency * 1000:.1f} ms output latency to {path}")
            return 0
        if args.identify_only:
            print(f"Listening for {settings.query_seconds:g} seconds…", flush=True)
            recording = record_clip(settings.query_seconds, settings.fingerprint.sample_rate, stop)
            match = identify(recording, settings)
            if match is None:
                print("No confident match.")
                return 1
            song = match.song
            artist = f" — {song.artist}" if song.artist else ""
            print(
                f"{song.title}{artist} at {match.offset:.3f} s "
                f"({match.aligned_hashes} aligned hashes, {match.ratio:.2f}× runner-up)"
            )
            return 0

        last = None

        def report(status: Status) -> None:
            nonlocal last
            current = status.message, status.song
            if current == last or status.message == "Playing · checking sync":
                return
            last = current
            if status.song:
                artist = f" — {status.song.artist}" if status.song.artist else ""
                print(f"{status.message} · {status.song.title}{artist}", flush=True)
            else:
                print(status.message, flush=True)

        listen(settings, stop, report)
        return 0
    except KeyboardInterrupt:
        return 130
    except (AudioError, OSError, ValueError, sqlite3.Error, ImportError) as exc:
        print(f"song-sync: {exc}", file=sys.stderr)
        return 1
