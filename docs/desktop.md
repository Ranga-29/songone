# Melodia / Song Sync Desktop Guide (v0.24.0)

[Back to the project README](../README.md)

## Download & Run (Zero Setup)

The Windows desktop app ships as one executable (`song-sync.exe`). It opens in a dedicated Microsoft Edge app window, or in your default browser if the Edge window cannot open. The interface connects to Song Sync on your own PC.

1. Download `song-sync.exe` from [GitHub Releases](https://github.com/Ranga-29/Melodia/releases).
2. Double-click `song-sync.exe`.
   - Audio decoding (MP3, M4A, AAC, FLAC, WAV, OGG) uses built-in Windows Media Foundation + `miniaudio`.
   - Microphone capture and low-latency playback use native WASAPI via `miniaudio`.
   - On the first online song download, `song-sync.exe` automatically fetches `yt-dlp.exe` into `%APPDATA%\song-sync\bin\` if not already present.

## Windows launch prompts

**Windows protected your PC** is a Microsoft Defender SmartScreen prompt. Windows checks the publisher signature and the downloaded file's reputation. Unsigned downloads can trigger the prompt, and new signed releases can still need time to build reputation. [Microsoft Learn](https://learn.microsoft.com/windows/apps/package-and-deploy/smartscreen-reputation)

If Windows reports a named threat, open **Windows Security → Virus & threat protection → Protection history** to see the detection name and which file triggered it. Include both details when reporting the issue. [Microsoft Support](https://support.microsoft.com/en-us/windows/security/windows-security/protection-history-in-the-windows-security-app)

## Features

- **Home** — Identify nearby music, search for a song by title or artist, add a local audio file, or open Settings.
- **Now Playing** — Pause, resume or stop playback, switch between lyrics and artwork, and adjust sync timing in `25 ms` steps. Open **Volume & options** for volume, track details and audio settings.
- **Library** — Add audio files from your PC, search songs and playlists, and review play history.
- **Engine**: Fast Mode (`2/4/6/9/13/17s` checks + smart sub-bass lookup), Clean Mode, internal 3-song LRU cache (`cache_recent_songs`), Build 37 low-volume rumble-filtered matching (`high_pass_rumble` + `correlate_range_filtered`), adaptive echo cancellation, and live synced LRCLIB lyrics with Tamil transliteration.

## Build from Source (Windows MinGW-w64 / CMake + Ninja)

```powershell
cmake -S songsync -B build/desktop -G Ninja -DCMAKE_BUILD_TYPE=Release
cmake --build build/desktop
.\build\desktop\song_sync_tests.exe
```

The standalone binary is produced at `build/desktop/song-sync.exe`.

## Signing Windows releases

The tag release workflow can sign `song-sync.exe` through Microsoft Artifact Signing. Set up a Public Trust certificate profile and a GitHub OIDC identity with the **Artifact Signing Certificate Profile Signer** role on that profile. Configure its federated credential for the `windows-release` GitHub environment, and restrict that environment to release tags. [Microsoft setup guide](https://learn.microsoft.com/en-us/azure/artifact-signing/quickstart) · [GitHub OIDC setup](https://github.com/Azure/artifact-signing-action/blob/main/docs/OIDC.md)

In the `windows-release` environment, set `AZURE_CLIENT_ID`, `AZURE_TENANT_ID` and `AZURE_SUBSCRIPTION_ID` as secrets. Set `ARTIFACT_SIGNING_ENDPOINT`, `ARTIFACT_SIGNING_ACCOUNT`, `ARTIFACT_SIGNING_PROFILE` and `WINDOWS_SIGNING_ENABLED=true` as variables. When enabled, the workflow publishes only after verifying the timestamped Authenticode signature. The manual build artifact is a test build.
