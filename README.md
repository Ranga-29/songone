# Melodia

**Hear the music playing nearby in your own headphones, in sync with the source.** Melodia uses your microphone to find where a recording is playing and starts your copy at that position. The Android app is called **Song Sync**.

**Android preview 0.19.5** · Android 8.0+ (64-bit) · ARM64 and x86-64

[Build and install Android](#build-and-install-android) · [Android guide](android/README.md) · [Desktop](#desktop) · [MIT license](LICENSE)

![Setup diagram showing music from a nearby speaker reaching the Song Sync microphone, with aligned playback from the phone to headphones.](docs/android-setup.png)

## Get started on Android

1. [Install the preview APK](#build-and-install-android), open **Song Sync**, and connect your headphones.
2. Play a song on another device where your phone's microphone can hear it.
3. Use the option that fits what you have. Allow microphone access when prompted and keep the source playing while Song Sync finds its position.

| Start with | What to tap | Internet |
| --- | --- | --- |
| A song playing nearby | **Home → Identify & sync** to identify it with Shazam and fetch a playable recording. | Required |
| A title or artist | Search on **Home** and tap the matching result to fetch and sync it. | Required |
| An audio file on your phone | **Library → Choose audio file**, select the same recording, then tap **Listen**. Local files can be 6 seconds to 12 minutes long. | Audio sync works offline |

Tap the mini-player to open **Now Playing**. From there you can open **Lyrics**, change **Audio output**, or adjust **Sync controls**.

## What you can do on Android

| Feature | Where to find it |
| --- | --- |
| **Normal & Fast concert modes** | Toggle **Fast mode (concerts & rapid songs)** on **Home** or **Fast concert mode** in **Settings**. Fast mode targets ~20–30s total startup (~15–20s for tracks under 2:20), runs continuous background song-change detection with confident track handoff, applies concert PA sub-bass filtering (210 Hz high-pass) and ±3–5% live tempo tolerance, and speeds up audio and lyric realignment. |
| **Clean mode** | Toggle **Clean mode (only clean versions)** in **Settings → Audio output** to search, download, cache, and censor lyrics cleanly when available. |
| **Follow the lyrics** | **Now Playing → Lyrics** acoustically aligns synced lines and word/syllable timings to the playing audio, with **Original only**, **Pronunciation** (offline Tamil support), **English translation**, alternate lyric switcher (**Ver**), and a scrollable **Diag** view across current and previously played songs. |
| **Keep tracks for offline use** | **Library** saves up to 25 downloaded tracks for offline playback. Add saved tracks to the manual queue and use **Previous** and **Next** in **Now Playing**. |
| **Adjust the headphone mix** | **Now Playing → Audio output** or **Settings** lets you choose Normal, Bass Focus, Treble Focus, or Vocals Only, with stereo, single-channel, and mono routing. Settings also includes **Best audio quality**. |
| **Fine-tune playback timing** | **Now Playing → Sync controls** provides 25 ms adjustments and a zero-offset reset. Use **Settings → Calibrate speaker** in a quiet room if you are using the phone's built-in speaker. |
| **Review or report a sync issue** | Open **History** from Home. Use **Mark sync issue** in **Sync controls**, then **Settings → Export sync log** to save sync and multi-song lyric diagnostics (`song-sync-log.jsonl`). **Developer mode** shows live telemetry. |

## How Android sync works

Online recognition answers *which recording is playing*. A separate acoustic match compares the microphone input with the selected recording to find *where it is playing*. The app uses that position and accounts for output latency when starting playback.

```mermaid
flowchart TD
    mic[Phone microphone] --> identify[Identify with Shazam]
    identify --> fetch[Fetch candidate audio in the app]
    search[Search by title or artist] --> fetch
    fetch --> match[Match nearby audio to the recording]
    local[Choose a local audio file] --> match
    mic --> match
    match --> output[Play at the matching position]
    output --> verify[Check for drift or a source seek]
    verify --> match
```

![Illustrative timing diagram. A clip heard by the phone is matched to the recording, and playback begins at the corresponding current source position with output latency accounted for.](docs/android-timing.png)

With online sync, the downloader starts with a fast stream (prioritizing compact AAC for Fast mode and `< 2:20` tracks), upgrades in the background to high quality in Normal mode, and watches continuously in Fast mode to switch cleanly when a live/concert set moves to a new song. The sync engine tracks clock drift, quickly realigns after seeks or live tempo shifts (±3–5% in concert mode), and acoustically aligns timed lyrics from LRCLIB or Shazam.

### If playback is out of sync

- Start with the same version of the recording on both devices. A live performance, cover, remix, or music video with extended dialogue can prevent a match.
- Keep the source audible through a clear section of music and use headphones to reduce feedback into the microphone.
- If phone playback lags behind the source, tap **Play earlier (+25 ms)**. If it leads the source, tap **Play later (−25 ms)**. Tap the **Timing offset** button to reset it to zero. Recheck timing if you change audio devices. Bluetooth latency can vary.
- If an online result is unavailable, try another result from Home or choose an authorized copy in **Library**.

Online recognition sends an audio fingerprint to Shazam. Exported Android sync logs contain timing and event data without microphone audio. Use online downloads only for recordings you have permission to download.

## Build and install Android

The preview APK is built locally on Windows. The GitHub release workflow packages the desktop builds. See the [release workflow](.github/workflows/release.yml).

1. Install PowerShell 7, Python 3.11 or later, JDK 17 or later, and the Android SDK with **Platform 35** and **Build-Tools 35.0.1**. Set `JAVA_HOME` and `ANDROID_HOME` to the JDK and SDK directories.
2. Clone the repository and run the build from its root.

   ```powershell
   git clone https://github.com/Ranga-29/Melodia.git
   cd Melodia
   pwsh -NoProfile -File android/build.ps1
   ```

3. Copy `dist/android/song-sync-preview.apk` to a supported device and open it to install. If your device asks for permission, allow APK installation for the app used to open the file. With Android Platform-Tools and USB debugging enabled, you can also install from the repository root with `adb install -r dist/android/song-sync-preview.apk`.

The build script signs the APK with a local preview key. See the [Android guide](android/README.md#build-on-windows) for build and signing details.

## Desktop

The Windows, Linux, and macOS app includes a Tkinter GUI and a CLI for indexing local recordings, calibrating an output device, and syncing playback offline. An optional online lookup prototype is available separately.

[GitHub Releases](https://github.com/Ranga-29/Melodia/releases) · [Desktop install and usage guide](docs/desktop.md)

<details>
<summary>Watch the desktop sync demo</summary>

![Desktop demo of recognizing a recording and catching up to the source with simulated audio.](docs/demo.gif)

The demo uses a simulated microphone and output, with generated tones dedicated to the public domain under [CC0](https://creativecommons.org/publicdomain/zero/1.0/).

</details>

## Development

| Area | Source |
| --- | --- |
| Android screens, playback, and sync | [Android app source](android/src/org/songsync/mobile/) |
| Android APK packaging and dependencies | [Build script](android/build.ps1) · [Downloader packaging](android/package_downloader.py) |
| Android JVM tests | [Android test sources](android/test/org/songsync/mobile/) |
| Desktop GUI, CLI, and fingerprinting | [Python package](songsync/) · [Python tests](tests/) |

Run the desktop lint and test commands with Python 3.11 or later.

```sh
python -m pip install -r requirements.txt
python -m ruff check .
python -m ruff format --check .
python -m pytest
```

## License

The project is [MIT licensed](LICENSE). Third-party licenses for APK dependencies are in [Android notices](android/notices/).
