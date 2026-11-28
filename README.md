# Melodia

Melodia, also called **Song Sync**, plays a recording through your headphones in time with music playing nearby. It uses your microphone to find the current position in the recording, then starts playback at that point.

## Android

The Android preview runs on Android 8.0 or later on ARM64 and x86-64 devices. [Build and install the preview APK](#build-and-install-android), then open **Song Sync** and connect your headphones.

Play a song on another device within microphone range. Allow microphone access and keep the source playing while Song Sync finds its position.

| What you have | What to do | Internet needed |
| --- | --- | --- |
| A song playing nearby | Tap **Identify & sync** on **Home**. Song Sync uses Shazam to identify the track and looks for a playable recording. | Yes |
| A song title or artist | Search on **Home** and select the matching recording. | Yes |
| An audio file on your phone | Open **Library**, tap **+ Upload audio**, and choose the same recording. In **Now Playing**, tap **Listen**. Files can be 6 seconds to 12 minutes long. | No |

Tap the mini-player to open **Now Playing**. Use **Lyrics** for timed lyrics, with pronunciation or English translation where available. Open the three-dot menu for **Audio output** and **Sync timing**.

Use **Library** to organize imported tracks and playlists or review play history. **Fast concert mode** in **Settings** checks more frequently for song changes.

![A nearby speaker plays music, the phone microphone picks it up, and Song Sync plays the same moment through headphones.](docs/android-setup.png)

See the [Android guide](android/README.md) for playback settings, lyrics options, and diagnostics.

### Build and install Android

On Windows, install PowerShell 7, Python 3.11 or later, JDK 17 or later, and Android SDK **Platform 35** with **Build-Tools 35.0.1**. Set `JAVA_HOME` and `ANDROID_HOME` to the JDK and SDK directories.

```powershell
git clone https://github.com/Ranga-29/Melodia.git
cd Melodia
pwsh -NoProfile -File android/build.ps1
```

The script creates a locally signed APK at `dist/android/song-sync-preview.apk`. Copy it to your device, open it, and follow the installation prompts. If you have Android Platform-Tools and USB debugging enabled, you can install it from the repository root with `adb install -r dist/android/song-sync-preview.apk`. See the [Android build guide](android/README.md#build-on-windows) for signing details.

## Desktop

Download `song-sync.exe` from [GitHub Releases](https://github.com/Ranga-29/Melodia/releases) and run it on Windows. Song Sync opens in a dedicated Edge app window or falls back to your default browser. The interface connects to the app running on your PC.

With music playing nearby, use **Identify & sync** or search by title or artist on **Home**. To sync offline, use **Add audio file**, then select the recording from **Library** while the same recording plays nearby. **Now Playing** includes lyrics and timing controls.

See the [Windows desktop guide](docs/desktop.md) for audio formats, launch troubleshooting, and source builds.

## How sync works

Online recognition identifies the track. A separate acoustic match compares microphone input with the selected recording to find the current position. Song Sync accounts for output latency when starting playback and can realign if playback drifts or the source jumps to a different position. When you supply a local file, matching works offline.

Online identification sends an audio fingerprint to Shazam. Android sync logs record timing and events without microphone audio. Only download recordings you have permission to use.

### If playback is out of sync

- Use the same version on both devices. A live performance, remix, or music video with a different edit can prevent a match.
- Keep the source audible and wear headphones so your microphone mostly hears the source.
- If your playback lags, use **Sync timing** to move it earlier by 25 ms at a time. If it leads, move it later. Recheck the offset after switching audio devices.
- On Android, use **Calibrate speaker** in **Settings** if you play through the phone's built-in speaker.
- To report an Android issue, select **Mark sync issue** in **Now Playing** and then **Export sync log** in **Settings**.

## Development

The [Android app](android/) uses Java and packages an embedded Python downloader. The [Windows app](songsync/) uses C++20 and an embedded web interface. See the [desktop build instructions](docs/desktop.md#build-from-source-windows-mingw-w64--cmake--ninja) for native builds and tests.

Run the Python lint and test checks from the repository root with Python 3.11 or later.

```sh
python -m pip install -r requirements.txt
python -m ruff check .
python -m ruff format --check .
python -m pytest
```

## License

Melodia is [MIT licensed](LICENSE). See the [Android third-party notices](android/notices/) for APK dependencies.
