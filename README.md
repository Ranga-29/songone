# song-sync

song-sync identifies music playing near your computer, finds the same recording in your library, and plays it through your headphones at the corresponding position. Recognition, playback, and calibration run locally, offline, and without an account.

![Animated demo of recognition and the playback position catching up to the source](docs/demo.gif)

The demo uses a simulated microphone and output with generated tones dedicated to the public domain under [CC0](https://creativecommons.org/publicdomain/zero/1.0/).

## Install

Download a build for Windows x64, Linux x64, or macOS (Apple silicon) from [GitHub Releases](https://github.com/Ranga-29/song-sync/releases), extract the archive, and keep the bundled files together. Open `song-sync.exe` on Windows, run `./song-sync` from the extracted directory on Linux, or open `song-sync.app` on macOS. The macOS bundle is not notarized.

Install [FFmpeg](https://ffmpeg.org/download.html) separately and make sure `ffmpeg -version` works in a terminal. FFmpeg handles MP3, FLAC, AAC, and other compressed formats. Standard PCM WAV files also work through SciPy. On Linux, install PortAudio with your package manager, for example `sudo apt install libportaudio2` on Debian or Ubuntu. Make sure the OS grants microphone access to the app.

To run from source, install Python 3.11 or newer and Tkinter (`python3-tk` on Debian or Ubuntu). Create a virtual environment and run:

```sh
python -m venv .venv
# Windows PowerShell: .\.venv\Scripts\Activate.ps1
# Linux/macOS: source .venv/bin/activate
python -m pip install .
songsync gui
```

## Use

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

## How it works

- A 2048-sample STFT with a 512-sample hop at 11,025 Hz locates local spectral peaks. Up to ten peak pairs per anchor are packed into integer hashes and stored in an indexed SQLite database.
- Recognition votes for a song and an offset from the difference between stored and recorded anchor times. The default match requires 15 aligned hashes and at least twice the runner-up's score.
- Normalized FFT cross-correlation refines the offset within a ±0.5 s window. The output callback advances from that offset by the time elapsed since the first recorded sample plus estimated output latency. Playback uses the output device's native rate and up to two channels.
- The microphone stays open during Listen. By default, the app checks overlapping clips about every four seconds and gradually corrects small timing errors above 12 ms. Playback continues during checks, including when a check cannot confirm a match. A confident match to a different recording switches tracks.

`config.json` and `fingerprints.db` live in `%APPDATA%\song-sync` on Windows, `~/Library/Application Support/song-sync` on macOS, or `${XDG_CONFIG_HOME:-~/.config}/song-sync` on Linux. The CLI accepts `--config /path/to/config.json` before the subcommand. You can edit the JSON to change `db_path`, `query_seconds`, `min_hashes`, `min_ratio`, `alignment_window`, `min_correlation`, `drift_interval`, or `correction_threshold`. Changes to the nested `fingerprint` settings require a library rebuild. Microphone clips are held in memory.

## Online prototype

On Windows, run the included `Enable online lookup.ps1` from PowerShell to set up the optional ShazamIO helper. It requires Python 3.11 or newer. From source, run `python -m pip install ".[online]"`, launch `python -m songsync.gui.prototype`, and point **Sources** to the Python from that environment.

Under **Sources**, enable **Look up unknown songs online**, then click **Listen**. After the local index misses, the helper sends a microphone fingerprint to Shazam. Choose an audio file from the result panel, or enter a video link for an authorized download and click **Fetch MP3**. The latter uses your separately running [yt-audio-api service](https://github.com/alperensumeroglu/yt-audio-api) on the configured local port. Keep the source song playing while song-sync checks the file against the microphone and finds the position. If several checks miss, the choices reappear so you can try another link or file for the same recording.

After a song ends, song-sync listens for a fresh clip of the next song. With online lookup enabled, it can fetch and sync the next track automatically when it finds a workable link. If it needs a different recording, it shows the file and link controls again.

If Shazam supplies no direct YouTube link, the Windows `packaging/Start local converter.ps1` launcher adds automatic search by title and artist using the converter's existing yt-dlp installation. Start that converter before listening. If it finds no suitable video, **Open YouTube** takes you to the search results.

For a listening test, open **Diagnostics…** and enable **Save test logs for the next Listen session**. Each session has an `events.jsonl` timeline and up to 60 short WAV clips saved in the local diagnostics folder. The timeline records recognized tracks, playback transitions, match confidence, and estimated timing error. Clips capture unmatched audio or timing discrepancies. Press **Mark sync issue** if you hear a problem while the app reports that it is in sync. **Open logs** opens the session folders. The clips can include nearby sound and are saved only on this device.

## Limitations

- Matching is limited to the same recordings in your indexed library. Live versions and covers won't match a studio recording. Duplicate tracks or repeated passages can be ambiguous.
- Use headphones during listening. Speaker playback feeds back into the microphone, and room echo and other noise can prevent precise alignment.
- If the app reports **No confident match**, start with a section that has at least eight seconds of audible music. Music videos can contain silence or dialogue. For libraries of up to three tracks and 15 minutes of audio, song-sync can compare the microphone clip directly against the files when fingerprinting fails.
- Check the level meter under **Microphone** while listening. If it barely moves when the phone is playing, click **Stop**, choose another microphone, and try again. The selected microphone is also used for calibration.
- Bluetooth latency can vary even after calibration. Select your computer's microphone if the headset's microphone changes the output profile. Reacquisition after a seek or song change depends on how soon the rolling clip contains enough of the new audio.
- Tracks are decoded into memory. Very long recordings or large libraries can take significant time or memory to index.

Works only on music you own. The repository contains no copyrighted audio.

## Develop and release

```sh
python -m pip install -r requirements.txt
python -m ruff check .
python -m ruff format --check .
python -m pytest
```

The tests synthesize tones in temporary files. For the acoustic check, play an indexed recording on a phone, run song-sync through headphones, and compare transients from both sources. Listen again after at least one drift check, then switch to another indexed track and check that song-sync switches. Repeat after calibrating Bluetooth output if applicable.

To build a local archive, install `.[release]` and run `python packaging/build_release.py`. The release workflow tests and builds on all three platforms, then attaches the archives when a version tag such as `v1.0` is pushed.

The app is [MIT licensed](LICENSE). SciPy handles WAV decoding to keep librosa's transitive dependencies out of the runtime. PyInstaller is a build tool with an exception for distributed bundles. FFmpeg is a separate system install. [PyInstaller license](https://www.pyinstaller.org/en/stable/license.html) · [FFmpeg license](https://ffmpeg.org/legal.html)
