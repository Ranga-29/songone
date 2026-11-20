# SPDX-License-Identifier: MIT
"""Serve song-sync's MP3 converter on the same Android phone via Termux."""

import hmac
import json
import re
import secrets
import shutil
import subprocess
import sys
from http import HTTPStatus
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from tempfile import TemporaryDirectory
from threading import Lock
from urllib.parse import parse_qs, urlsplit

PORT = 8765
MAX_AUDIO_BYTES = 32 * 1024 * 1024
VIDEO_ID = re.compile(r"[A-Za-z0-9_-]{11}")
PAIR_CODE = re.compile(r"[0-9a-f]{16}")


def video_url(raw: str) -> str:
    parsed = urlsplit(raw)
    if parsed.scheme != "https":
        raise ValueError("Expected an HTTPS YouTube link.")
    if parsed.netloc == "youtu.be":
        video = parsed.path.removeprefix("/")
    elif parsed.netloc in {"www.youtube.com", "youtube.com", "m.youtube.com"}:
        video = parse_qs(parsed.query).get("v", [""])[0] if parsed.path == "/watch" else ""
    else:
        video = ""
    if VIDEO_ID.fullmatch(video) is None:
        raise ValueError("Expected a YouTube video link.")
    return f"https://www.youtube.com/watch?v={video}"


def convert(url: str, folder: Path) -> Path:
    try:
        result = subprocess.run(
            [
                sys.executable,
                "-m",
                "yt_dlp",
                "--ignore-config",
                "--quiet",
                "--no-warnings",
                "--no-playlist",
                "--socket-timeout",
                "10",
                "--retries",
                "1",
                "--fragment-retries",
                "1",
                "--js-runtimes",
                "node",
                "--match-filter",
                "duration <= 480 & !is_live",
                "--max-filesize",
                "32M",
                "-f",
                "bestaudio",
                "--extract-audio",
                "--audio-format",
                "mp3",
                "--audio-quality",
                "5",
                "--output",
                str(folder / "track.%(ext)s"),
                "--",
                url,
            ],
            stdin=subprocess.DEVNULL,
            capture_output=True,
            text=True,
            errors="replace",
            timeout=120,
            check=False,
        )
    except subprocess.TimeoutExpired as error:
        raise ValueError("Conversion timed out. Check the phone’s connection.") from error

    audio = folder / "track.mp3"
    if result.returncode or not audio.is_file() or audio.stat().st_size == 0:
        if result.stderr.strip():
            print(result.stderr.strip(), file=sys.stderr, flush=True)
        raise ValueError("Couldn’t get an MP3 for this video. Try another link or audio file.")
    if audio.stat().st_size > MAX_AUDIO_BYTES:
        raise ValueError("The converted MP3 exceeds 32 MB.")
    return audio


class ConverterServer(ThreadingHTTPServer):
    def __init__(self, address: tuple[str, int], code: str) -> None:
        self.authorization = "Bearer " + code
        self.converting = Lock()
        super().__init__(address, ConverterRequest)


class ConverterRequest(BaseHTTPRequestHandler):
    server: ConverterServer
    timeout = 10

    def log_message(self, _format, *_args):
        pass

    def reply(self, status: HTTPStatus, payload: dict) -> None:
        raw = json.dumps(payload).encode("utf-8")
        self.send_response(status)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(raw)))
        self.send_header("Cache-Control", "no-store")
        self.end_headers()
        self.wfile.write(raw)

    def authenticated(self) -> bool:
        if self.headers.get("Origin") or self.headers.get("Sec-Fetch-Site"):
            self.reply(HTTPStatus.FORBIDDEN, {"error": "Open the converter from song-sync."})
            return False
        provided = self.headers.get("Authorization", "").encode("utf-8")
        if not hmac.compare_digest(provided, self.server.authorization.encode("ascii")):
            self.reply(
                HTTPStatus.UNAUTHORIZED, {"error": "Check the phone converter pairing code."}
            )
            return False
        return True

    def do_GET(self) -> None:
        if self.authenticated():
            if self.path == "/health":
                self.reply(HTTPStatus.OK, {"service": "song-sync", "version": 1})
            else:
                self.reply(HTTPStatus.NOT_FOUND, {"error": "Unknown converter request."})

    def do_POST(self) -> None:
        if not self.authenticated():
            return
        if self.path != "/convert":
            self.reply(HTTPStatus.NOT_FOUND, {"error": "Unknown converter request."})
            return
        try:
            length = int(self.headers.get("Content-Length", "0"))
            if not 0 < length <= 2048:
                raise ValueError
            url = video_url(json.loads(self.rfile.read(length))["url"])
        except (ValueError, KeyError, TypeError, AttributeError, TimeoutError):
            self.reply(HTTPStatus.BAD_REQUEST, {"error": "Send a valid YouTube video link."})
            return

        if not self.server.converting.acquire(blocking=False):
            self.reply(HTTPStatus.CONFLICT, {"error": "The phone converter is still busy."})
            return
        try:
            with TemporaryDirectory(prefix="song-sync-") as scratch:
                try:
                    audio = convert(url, Path(scratch))
                except (ValueError, OSError) as error:
                    self.reply(HTTPStatus.BAD_GATEWAY, {"error": str(error)})
                    return
                self.send_response(HTTPStatus.OK)
                self.send_header("Content-Type", "audio/mpeg")
                self.send_header("Content-Length", str(audio.stat().st_size))
                self.send_header("Cache-Control", "no-store")
                self.end_headers()
                with audio.open("rb") as source:
                    shutil.copyfileobj(source, self.wfile)
        except (BrokenPipeError, ConnectionResetError, TimeoutError):
            pass  # The app cancelled or closed its connection.
        finally:
            self.server.converting.release()


def pairing_code() -> str:
    folder = Path.home() / ".config" / "song-sync"
    folder.mkdir(mode=0o700, parents=True, exist_ok=True)
    path = folder / "converter-code"
    if path.is_file():
        code = path.read_text(encoding="ascii").strip()
        if PAIR_CODE.fullmatch(code):
            return code
    code = secrets.token_hex(8)
    path.write_text(code + "\n", encoding="ascii")
    path.chmod(0o600)
    return code


def main() -> None:
    missing = [name for name in ("ffmpeg", "ffprobe", "node") if not shutil.which(name)]
    if missing:
        raise SystemExit("Install the Termux tools first: pkg install ffmpeg nodejs")
    try:
        __import__("yt_dlp")
    except ImportError as error:
        raise SystemExit("Install with: python -m pip install -U yt-dlp yt-dlp-ejs") from error
    code = pairing_code()
    with ConverterServer(("127.0.0.1", PORT), code) as server:
        print(f"Pairing code: {code}", flush=True)
        print("Leave this Termux session open. Switch back to song-sync.", flush=True)
        try:
            server.serve_forever()
        except KeyboardInterrupt:
            pass


if __name__ == "__main__":
    main()
