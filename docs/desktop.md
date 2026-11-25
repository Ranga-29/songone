# Melodia / Song Sync Desktop Guide (v0.24.0)

[Back to the project README](../README.md)

## Download & Run (Zero Setup)

The Windows desktop app is a **single standalone C++20 executable (`song-sync.exe`)** with **zero external runtime dependencies** (no Python, no FFmpeg, no Visual C++ redistributable, and no installer required).

1. Download `song-sync.exe` from [GitHub Releases](https://github.com/Ranga-29/Melodia/releases).
2. Double-click `song-sync.exe`.
   - Audio decoding (MP3, M4A, AAC, FLAC, WAV, OGG) uses built-in Windows Media Foundation + `miniaudio`.
   - Microphone capture and low-latency playback use native WASAPI via `miniaudio`.
   - On the first online song download, `song-sync.exe` automatically fetches `yt-dlp.exe` into `%APPDATA%\song-sync\bin\` if not already present.

## Features (Full Parity with Android v0.23.0 build 37)

- **Home**: **Identify & sync**, **Upload audio file**, **Settings** shortcut, top-right **⋮** menu, and debounced online song search.
- **Now Playing**: Apple Music-inspired dark frosted UI with full-color album artwork (click to toggle lyrics), **Lyrics** button above **Listen / Pause** and **Identify & sync**, **⋮** popover with **Sync timing** (`±25 ms`), **Track details**, **Mark sync issue**, and a **vertical volume slider**.
- **Library**: Local Library search, **Uploaded songs**, **Playlists** (create, add/remove songs, play, delete), and **Past songs played**.
- **Engine**: Fast Mode (`2/4/6/9/13/17s` checks + smart sub-bass lookup), Clean Mode, internal 3-song LRU cache (`cache_recent_songs`), Build 37 low-volume rumble-filtered matching (`high_pass_rumble` + `correlate_range_filtered`), adaptive echo cancellation, and live synced LRCLIB lyrics with Tamil transliteration.

## Build from Source (Windows MinGW-w64 / CMake + Ninja)

```powershell
cmake -S songsync -B build/desktop -G Ninja -DCMAKE_BUILD_TYPE=Release
cmake --build build/desktop
.\build\desktop\song_sync_tests.exe
```

The standalone binary is produced at `build/desktop/song-sync.exe`.
