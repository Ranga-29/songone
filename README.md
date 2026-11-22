# Melodia (`song-sync`)

Melodia (`song-sync`) identifies music playing near your device, matches or fetches the same recording, and plays it through your headphones or speakers in real-time synchronization.

- **Desktop (Windows, Linux, macOS):** Offline acoustic fingerprinting, calibration, and synced playback via a Tkinter GUI and CLI, plus an optional online-lookup prototype.
- **Android (`android/`, v0.19.5):** Standalone Android 8.0+ app with Shazam recognition, built-in `yt-dlp` streaming downloader, offline library & manual queue, real-time synced lyrics with translations and transliteration, audio profiles & channel routing, per-device calibration, and sync diagnostics.

![Animated demo of recognition and the playback position catching up to the source](docs/demo.gif)

The demo uses a simulated microphone and output with generated tones dedicated to the public domain under [CC0](https://creativecommons.org/publicdomain/zero/1.0/).

## Desktop: Install

Download a build for Windows x64, Linux x64, or macOS (Apple silicon) from [GitHub Releases](https://github.com/Ranga-29/Melodia/releases), extract the archive, and keep the bundled files together. Open `song-sync.exe` on Windows, run `./song-sync` from the extracted directory on Linux, or open `song-sync.app` on macOS. The macOS bundle is not notarized.

Install [FFmpeg](https://ffmpeg.org/download.html) separately and make sure `ffmpeg -version` works in a terminal. FFmpeg handles MP3, FLAC, AAC, and other compressed formats. Standard PCM WAV files also work through SciPy. On Linux, install PortAudio with your package manager, for example `sudo apt install libportaudio2` on Debian or Ubuntu. Make sure the OS grants microphone access to the app.

To run from source, install Python 3.11 or newer and Tkinter (`python3-tk` on Debian or Ubuntu). Create a virtual environment and run:

```sh
python -m venv .venv
# Windows PowerShell: .\.venv\Scripts\Activate.ps1
# Linux/macOS: source .venv/bin/activate
python -m pip install .
songsync gui
```

## Desktop: Use

1. Open **Rebuild library…** and select your music folder. The app scans subdirectories and reuses fingerprints for unchanged tracks.
2. Open **Calibrate…**, hold the active speaker or headphone close to the microphone, and let the app record the three clicks. Recalibrate after switching to Bluetooth or changing audio devices. Without calibration, playback uses the audio driver's timing estimate.
3. Start a track from the library on a second device. Put on headphones, then click **Listen**. The app needs about eight seconds of audible music to acquire a match. The position bar follows your computer's output. Click **Stop** to end the session.
4. If the headphones lag behind the source, click **Earlier**. If they lead it, click **Later**. Each click adjusts playback by 10 ms for the current app session. Give the playback a moment to settle between changes.
5. Once the timing sounds right, click **Pause sync** to suspend checks while the current track keeps playing. **Resume sync** starts checking again, including after the track ends.

The CLI uses the same library and playback code:

```sh
songsync build-db /path/to/music
songsync calibrate
songsync listen
songsync listen --identify-only
```

`Ctrl+C` stops the CLI. `--identify-only` listens for one clip, prints its rough offset and match confidence, and exits.

## Desktop: How it works

- A 2048-sample STFT with a 512-sample hop at 11,025 Hz locates local spectral peaks. Up to ten peak pairs per anchor are packed into integer hashes and stored in an indexed SQLite database.
- Recognition votes for a song and an offset from the difference between stored and recorded anchor times. The default match requires 15 aligned hashes and at least twice the runner-up's score.
- Normalized FFT cross-correlation refines the offset within a ±0.5 s window. The output callback advances from that offset by the time elapsed since the first recorded sample plus estimated output latency. Playback uses the output device's native rate and up to two channels, with raised-cosine fade envelopes and real-time EQ modes (`songsync/effects.py`).
- The microphone stays open during Listen. Signal-quality gating (`songsync/sync_state.py`), verification observations, and rolling checks monitor drift and apply smooth corrections without interrupting playback. A confident match to a different recording switches tracks.

`config.json` and `fingerprints.db` live in `%APPDATA%\song-sync` on Windows, `~/Library/Application Support/song-sync` on macOS, or `${XDG_CONFIG_HOME:-~/.config}/song-sync` on Linux. The CLI accepts `--config /path/to/config.json` before the subcommand. You can edit `config.json` to adjust settings such as `db_path`, `query_seconds`, `min_hashes`, `min_ratio`, `alignment_window`, `min_correlation`, `drift_interval`, `correction_threshold`, `sync_tolerance_ms`, `drift_trigger_ms`, `verification_observations`, `max_verified_age_s`, `correction_cooldown_s`, `fast_check_interval_s`, `stable_check_interval_s`, `silence_check_interval_s`, `min_id_confidence`, `output_latency`, `calibration_stream_latency`, and `calibration_device`. Changes to the nested `fingerprint` settings require a library rebuild. Microphone clips are held in memory.

## Desktop: Online prototype

On Windows, run `packaging/Enable online lookup.ps1` from PowerShell to set up the optional ShazamIO helper. It requires Python 3.11 or newer. From source, run `python -m pip install ".[online]"`, launch `python -m songsync.gui.prototype`, and point **Sources…** to the Python from that environment.

Under **Sources…**, enable **Look up unknown songs online**, then click **Listen**. After the local index misses, the helper sends a microphone fingerprint to Shazam. Choose an audio file from the result panel, or enter a video link for an authorized download and click **Fetch MP3**. The latter uses your separately running [yt-audio-api service](https://github.com/alperensumeroglu/yt-audio-api) on the configured local port. Keep the source song playing while song-sync checks the file against the microphone and finds the position. If several checks miss, the choices reappear so you can try another link or file for the same recording.

After a song ends, song-sync listens for a fresh clip of the next song. With online lookup enabled, it can fetch and sync the next track automatically when it finds a workable link. If it needs a different recording, it shows the file and link controls again.

If Shazam supplies no direct YouTube link, the Windows `packaging/Start local converter.ps1` launcher adds automatic search by title and artist using the converter's existing `yt-dlp` installation. Start that converter before listening. If it finds no suitable video, **Open YouTube** takes you to the search results.

For a listening test, open **Diagnostics…** and enable **Save test logs for the next Listen session**. Each session has an `events.jsonl` timeline and up to 60 short WAV clips saved in the local diagnostics folder. The timeline records recognized tracks, playback transitions, match confidence, and estimated timing error. Clips capture unmatched audio or timing discrepancies. Press **Mark sync issue** if you hear a problem while the app reports that it is in sync. **Open logs** opens the session folders. The clips can include nearby sound and are saved only on this device.

## Android (`Song Sync 0.19.5`)

The Android app lives under [`android/`](android/) and targets 64-bit Android 8.0 (API 26) or later. See [android/README.md](android/README.md) for the full mobile guide.

### Features

- **Home & Search:** Search by song title or artist at the top of **Home** to download and sync directly, tap **Identify & sync** to fingerprint nearby audio, or use quick actions for **Choose audio file**, **History**, and **Audio setup**.
- **Now Playing:** Expandable mini-player with full-screen cover art, drag-down dismiss, **Listen**, **Identify & sync**, **Previous**/**Next** manual queue controls, **Lyrics**, **Audio output**, and **Sync controls** (`+25 ms` earlier / `−25 ms` later, `0 ms` reset, **Pause sync**, and **Mark sync issue**).
- **Online Recognition & Embedded Downloader:** Sends an anti-aliased fingerprint to Shazam, filters out live/concert/remix/cover versions in favor of studio recordings (`OnlineService.java`), and downloads streams directly inside the APK using Chaquopy, QuickJS-ng, `yt-dlp`, and `yt-dlp-ejs` — no extra app, PC, account, or API key required. It starts playback on a fast stream and can upgrade in the background to high quality, with automatic retry recovery (`DownloadRetry.java`), silence holding, seek re-locking, and automatic next-song scanning.
- **Synced Lyrics & Reading Guides:** Fetches time-synced (`.lrc`, including inline word timestamps) and plain lyrics from LRCLIB (with Shazam fallback), renders live progressive fill animation (`LyricSweepView`), auto-aligns intro and duration offsets, includes an alternate lyric switcher (`Ver 1/N`) and live lyrics diagnostics (`Diag`), and supports **Original only**, **Pronunciation** (offline Tamil transliteration plus Android 10+ transliteration), and **English translation** guides.
- **Offline Library & Queue:** Sync local recordings (6 seconds to 8 minutes), browse and filter up to 25 saved tracks in **Saved offline library (max 25)**, and manage a **Manual playback queue**.
- **Audio Output, DSP & Calibration:** Choose **Sound profile** (**Normal**, **Bass Focus**, **Treble Focus**, **Vocals Only**), **Output channels** (**Stereo (L/R)**, **Left channel only**, **Right channel only**, **Mono (Left -> Both)**, **Mono (Right -> Both)**), and **Best audio quality** in **Settings**, plus **Calibrate speaker** and per-device latency calibration profiles.
- **History & Diagnostics:** View searchable, filterable recognition and sync history (**History**), toggle **Developer mode** for live sync logs, and export `song-sync-log.jsonl`.

### Build the Android APK (Windows)

Install Python 3.11 or later, set `JAVA_HOME` to JDK 17+, and set `ANDROID_HOME` to an Android SDK with Platform 35 and Build-Tools `35.0.1`. From the repository root, run:

```powershell
pwsh -NoProfile -File android/build.ps1
```

The script packages dependencies and writes a locally signed preview APK to `dist/android/song-sync-preview.apk`.

## Limitations

- Matching is limited to the same recordings in your indexed library (or matching studio stream online). Live versions and covers won't match a studio recording, and duplicate tracks or repeated passages can be ambiguous.
- Use headphones during listening. Speaker playback feeds back into the microphone, and room echo and other noise can prevent precise alignment.
- If the app reports **No confident match**, start with a section that has at least eight seconds of audible music. Music videos can contain silence or dialogue. For desktop libraries of up to three tracks and 15 minutes of audio, song-sync can compare the microphone clip directly against the files when fingerprinting fails.
- Check the level meter under **Microphone** while listening on desktop. If it barely moves when the source is playing, click **Stop**, choose another microphone, and try again. The selected microphone is also used for calibration.
- Bluetooth latency can vary even after calibration. Select your computer's microphone if a headset's microphone changes the output profile. Reacquisition after a seek or song change depends on how soon the rolling clip contains enough of the new audio.
- On desktop, tracks are decoded into memory. Very long recordings or large libraries can take significant time or memory to index.

Works only on music you own or have permission to access. The repository contains no copyrighted audio.

## Develop and release

```sh
python -m pip install -r requirements.txt
python -m ruff check .
python -m ruff format --check .
python -m pytest
```

The Python tests synthesize tones in temporary files. Android unit tests live under `android/test/org/songsync/mobile/`. For an acoustic check, play an indexed recording on a second device, run song-sync through headphones, and compare transients from both sources. Listen again after drift checks and track changes, and repeat after calibrating Bluetooth output if applicable.

To build a local desktop archive, install `.[release]` and run `python packaging/build_release.py`. The GitHub Actions workflows (`.github/workflows/ci.yml` and `.github/workflows/release.yml`) test across Linux, Windows, and macOS and attach release archives when a version tag such as `v1.0` is pushed.

## License and notices

This project is [MIT licensed](LICENSE). SciPy handles WAV decoding to keep librosa's transitive dependencies out of the runtime. PyInstaller is a build tool with an exception for distributed bundles. FFmpeg is a separate system install on desktop. Android third-party notices (Chaquopy, CPython, OpenSSL, `yt-dlp` / `yt-dlp-ejs`, `shazamio-core`, and `ShazamIO`) live under [`android/notices/`](android/notices/).

[PyInstaller license](https://www.pyinstaller.org/en/stable/license.html) · [FFmpeg license](https://ffmpeg.org/legal.html)
