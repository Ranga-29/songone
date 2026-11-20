$ErrorActionPreference = 'Stop'
$songSyncRoot = Split-Path -Parent $PSScriptRoot
$songSyncConverter = Join-Path $songSyncRoot '.venv/yt-audio-api'
$songSyncInterpreter = Join-Path $songSyncRoot '.venv/converter-python/Scripts/python.exe'
if (-not (Test-Path -LiteralPath $songSyncInterpreter) -or
    -not (Test-Path -LiteralPath (Join-Path $songSyncConverter 'main.py'))) {
    throw 'The local converter and its Python environment must be installed under .venv.'
}

Push-Location -LiteralPath $songSyncConverter
try {
    @'
from pathlib import Path
from threading import Thread

from flask import request
from waitress import serve
from yt_dlp import YoutubeDL
from yt_dlp.utils import DownloadError

from main import ABS_DOWNLOADS_PATH, access_manager, app


@app.before_request
def reject_browser_requests():
    if request.headers.get("Origin") or request.headers.get("Sec-Fetch-Site"):
        return {"error": "Use Fetch MP3 from the song-sync desktop app."}, 403


@app.get("/search")
def search_videos():
    query = " ".join(request.args.get("q", "").split())
    if not query or len(query) > 400:
        return {"error": "Enter a song title and artist."}, 400
    options = {
        "extract_flat": True,
        "quiet": True,
        "no_warnings": True,
        "socket_timeout": 4,
        "retries": 0,
        "extractor_retries": 0,
    }
    try:
        with YoutubeDL(options) as ydl:
            results = ydl.extract_info(f"ytsearch8:{query}", download=False)
    except DownloadError:
        return {"error": "YouTube search is unavailable."}, 502
    entries = results.get("entries") or []
    return {
        "videos": [
            {key: str(entry.get(key) or "")[:300] for key in ("id", "title", "channel")}
            for entry in entries
            if entry
        ]
    }


Path(ABS_DOWNLOADS_PATH).mkdir(exist_ok=True)
Thread(target=access_manager.manage_tokens, daemon=True).start()
print("song-sync converter listening on 127.0.0.1:5000", flush=True)
serve(app, host="127.0.0.1", port=5000, threads=1)
'@ | & $songSyncInterpreter -u -
    if ($LASTEXITCODE -ne 0) { throw 'The local converter stopped with an error.' }
} finally {
    Pop-Location
}
