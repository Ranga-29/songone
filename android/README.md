# Song Sync for Android

Preview 0.19.5 runs on Android 8.0 or later on ARM64 and x86-64 devices. See the [project README](../README.md) for a quick start and sync diagrams.

- **Home** has a search field at the top. Type a song title or artist and tap a result to download and sync it. You can also identify nearby music, choose an audio file, or open audio setup.
- **Now Playing** opens from the mini-player. It uses full-screen cover art when available from the file or online match. Drag down from the artwork or top bar, or tap the top chevron, to return to your previous tab. You can identify and sync another song from this screen. Doing so ends the current sync session. The bottom row opens **Lyrics**, **Audio output**, and **Sync controls**.
- **Library** shows the currently loaded recording and lets you choose a local file or search for a song.
- **Settings** contains audio output, speaker calibration, and diagnostics.

Swipe left or right across the content to move between **Home**, **Library**, and **Settings**, or tap a tab at the bottom. In Now Playing, **Listen** and **Identify & sync** stay above the bottom row while you scroll.

Android Back first closes **Lyrics** or **Sync controls** when either is open. Press it again to minimize Now Playing.

## Lyrics & Alignment

Tap **Lyrics** in Now Playing. Song Sync performs acoustic and speech-rate forced alignment against the downloaded or local audio track to refine line and word/syllable timings automatically. Untimed lyrics auto-align when vocal activity permits or remain readable as plain text. Tap **Ver** to cycle alternate lyric timings, or **Diag** to inspect alignment telemetry for both the current track and all previously played songs (saved persistently across sessions and included in **Export sync log**).

For supported scripts, tap the guide above the lyrics and choose **Pronunciation**, **English translation** when available, or **Original only**. Song Sync remembers your preference. Tamil pronunciation works offline. Additional script readings use Android’s transliterator on Android 10 and later.

## Normal, Fast Concert & Clean Modes

- **Normal mode (default):** Balanced Shazam lookup, background high-quality audio upgrade after initial lock, fast drift recovery, and automatic next-song scan when sync stays lost.
- **Fast concert mode (`Home` or `Settings`):** Built for live concerts, DJ sets, and rapid song transitions. Targets **~20–30s** total end-to-end startup (**~15–20s** for shorter tracks under **2:20**), runs continuous background Shazam recognition every ~5s (accelerating on candidate matches or short tracks and handing confirmed songs directly into download), applies a 2nd-order 210 Hz high-pass concert bass filter before fingerprinting, supports ±3–5% live tempo tolerance in matching, and accelerates both audio cursor and lyric realignment.
- **Clean mode (`Settings → Audio output`):** Filters search, downloads, local cache reuse, and displayed lyrics to prefer clean (non-explicit) versions and censor profanity when clean edits are available.

## Identify and sync online

1. While a song is playing nearby, tap **Identify & sync** from **Home** or **Now Playing** and allow microphone access.
2. Keep the source playing. Song-sync starts listening immediately (and keeps recording continuously during lookup/download for faster lock), sends an anti-aliased fingerprint to the unofficial Shazam service, and finds a studio video link while filtering out live/concert versions.
3. The built-in downloader fetches a fast playable stream first so sync starts right away (filtering out live/concert versions and retrying cleaned titles for older tracks), then upgrades in the background to high-quality audio seamlessly synced to playback.
4. Keep the app open while listening: song-sync pauses automatically if the music stops, re-locks if you seek to another part of the song, reuses already-downloaded audio if the same track is identified again, and scans for the next song automatically when the track ends or sync stays lost for 20–28 seconds. Tap **Lyrics** in Now Playing for synced lyrics from LRCLIB or Shazam.

The app needs an internet connection for lookup and downloads. The downloader runs inside the APK with no extra app, PC, account, or API key. Use it with recordings you are allowed to download. Sync depends on a matching recording with a playable stream. If a download is unavailable, you can open the suggested video, choose a local file, or use the search field at the top of Home. The offline library can keep up to 25 downloaded tracks for manual playback.

## Sync a recording offline

1. Install `song-sync-preview.apk` on your Android device.
2. Open **Library**, tap **Choose audio file**, and select a local recording between 6 seconds and 12 minutes.
3. Play the same recording on another device. Tap **Listen** and allow microphone access.
4. Use headphones for best results, or open **Settings** and tap **Calibrate speaker** once in a quiet room when syncing through the phone's built-in speakers. Keep Song Sync open. In **Sync controls**, **Play earlier (+25 ms)** and **Play later (−25 ms)** change the manual offset. Tap **Timing offset** to return to 0 ms.

Microphone and playback timing still need testing on physical Android devices, especially with Bluetooth headphones.

## Log a sync issue & Developer mode

In **Now Playing**, open **Sync controls** or **More options** and tap **Mark sync issue** when playback sounds out of sync. In **Settings**, toggle **Developer mode** to record sync and unsync timings (`unsync_duration_ms`), auto-pauses, seeks, and download or lookup events live on screen and in the log. Use **Export sync log** to save `song-sync-log.jsonl` or **Clear logs** in Developer mode. The log contains track positions and timing errors and contains no audio.

## Adding mobile features

`MobileUi.java` provides the tabs, layout, and shared controls. `MainActivity.java` builds each screen in its own `build...Screen` method and connects controls to the existing audio and sync actions. New controls can be added to the relevant screen using the shared layouts and styles. A new top-level screen can be added through `MobileUi.Tab` and `MobileUi.screen`.

## Build on Windows

Install PowerShell 7 and Python 3.11 or later. Set `JAVA_HOME` to a JDK (17 or later) and `ANDROID_HOME` to an Android SDK with Platform 35 and Build-Tools 35.0.1. From the repository root run:

```powershell
pwsh -NoProfile -File android/build.ps1
```

The script downloads checksum-pinned dependencies and builds a locally signed APK at `dist/android/song-sync-preview.apk`. Its signing key is for local preview builds and lives in the ignored `build/android` folder.

The mobile fingerprint implementation is adapted from the MIT-licensed [shazamio-core](https://github.com/shazamio/shazamio-core). The lookup uses the same request format as [ShazamIO](https://github.com/shazamio/ShazamIO).

The standalone downloader uses [yt-dlp](https://github.com/yt-dlp/yt-dlp), [yt-dlp-ejs](https://github.com/yt-dlp/ejs), [Chaquopy](https://github.com/chaquo/chaquopy), and [QuickJS-ng](https://github.com/quickjs-ng/quickjs). It selects an existing audio stream and performs no recompression. FFmpeg is not bundled.
