"""Desktop prototype for discovering and syncing recordings on demand."""

import os
import queue
import subprocess
import sys
import tkinter as tk
import webbrowser
from dataclasses import replace
from pathlib import Path
from tempfile import TemporaryDirectory
from threading import Event
from tkinter import filedialog, messagebox, ttk

from songsync.audio_io import AUDIO_SUFFIXES, AudioError
from songsync.config import config_dir, load_settings
from songsync.database import Song
from songsync.diagnostics import SessionLog
from songsync.gui.app import App
from songsync.online import (
    DiscoveredTrack,
    fetch_mp3_parallel,
    find_video_parallel,
    recognize_online_details,
    recognize_online_progressive,
    video_url,
)
from songsync.player import LookupResult, Status, listen

BG = "#10151d"
PANEL = "#192330"
FIELD = "#233143"
TEXT = "#f3f6fa"
MUTED = "#bac8d7"
ACCENT = "#91e6cd"


class Prototype(App):
    def _layout(self) -> None:
        self.root.title("song-sync · Online prototype")
        self.root.minsize(590, 500)
        self.root.configure(background=BG)
        self.configure(style="Shell.TFrame")
        self.columnconfigure(0, weight=1)
        self.rowconfigure(1, weight=1)
        executable = "Scripts/python.exe" if os.name == "nt" else "bin/python"
        python = config_dir() / "online-python" / executable
        if not python.is_file():
            entry_point = Path(sys.executable if getattr(sys, "frozen", False) else __file__)
            for parent in entry_point.parents:
                helper = parent / ".venv" / "online-python" / executable
                if (parent / "songsync" / "online_worker.py").is_file() and helper.is_file():
                    python = helper
                    break
        self.python = tk.StringVar(value=os.environ.get("SONGSYNC_ONLINE_PYTHON", str(python)))
        self.converter = tk.StringVar(value="5000")
        self.online = tk.BooleanVar(value=False)
        self.save_logs = tk.BooleanVar(value=False)
        self.logging_session = False
        self.issue_marker = Event()
        self.link = tk.StringVar()
        self.choices = queue.SimpleQueue()
        self.track_result = None

        style = ttk.Style(self.root)
        style.theme_use("clam")
        style.configure("Shell.TFrame", background=BG)
        style.configure("TFrame", background=PANEL)
        style.configure("TLabel", background=PANEL, foreground=TEXT, font=("Segoe UI", 10))
        style.configure(
            "Brand.TLabel", background=BG, foreground=TEXT, font=("Segoe UI", 22, "bold")
        )
        style.configure("Track.TLabel", font=("Segoe UI", 23, "bold"))
        style.configure("Muted.TLabel", foreground=MUTED)
        style.configure(
            "TButton", background=FIELD, foreground=TEXT, borderwidth=0, padding=(10, 7)
        )
        style.configure("Primary.TButton", background=ACCENT, foreground=BG)
        style.map(
            "TButton", background=[("active", "#31445a")], foreground=[("disabled", "#8895a6")]
        )
        style.map("Primary.TButton", background=[("active", "#b2f2df")])
        style.configure("TCheckbutton", background=PANEL, foreground=TEXT)
        style.configure("TCombobox", fieldbackground=FIELD, foreground=TEXT, padding=4)
        style.map(
            "TCombobox", fieldbackground=[("readonly", FIELD)], foreground=[("readonly", TEXT)]
        )
        style.configure("TEntry", fieldbackground=FIELD, foreground=TEXT, insertcolor=TEXT)
        style.configure(
            "Horizontal.TProgressbar", background=ACCENT, troughcolor=FIELD, borderwidth=0
        )

        header = ttk.Frame(self, style="Shell.TFrame")
        header.grid(row=0, column=0, sticky="ew", pady=(0, 16))
        ttk.Label(header, text="song-sync", style="Brand.TLabel").pack(side="left")
        self.sources_button = ttk.Button(header, text="Sources…", command=self._sources)
        self.sources_button.pack(side="right")
        ttk.Button(header, text="Diagnostics…", command=self._diagnostics).pack(
            side="right", padx=(0, 8)
        )

        now = ttk.Frame(self, padding=20)
        now.grid(row=1, column=0, sticky="nsew", pady=(0, 12))
        now.columnconfigure(0, weight=1)
        self.track = ttk.Label(now, style="Track.TLabel", wraplength=490)
        self.track.grid(row=0, column=0, sticky="ew")
        self.artist = ttk.Label(now, style="Muted.TLabel")
        self.artist.grid(row=1, column=0, sticky="w")
        self.progress = ttk.Progressbar(now, maximum=1)
        self.progress.grid(row=2, column=0, sticky="ew", pady=(16, 5))
        self.position = ttk.Label(now, style="Muted.TLabel")
        self.position.grid(row=3, column=0, sticky="e")
        self.state = ttk.Label(now, wraplength=480)
        self.state.grid(row=4, column=0, sticky="w", pady=(10, 0))

        self.result_panel = ttk.Frame(now)
        self.result_panel.columnconfigure(0, weight=1)
        self.result_label = ttk.Label(self.result_panel, wraplength=470)
        self.result_label.grid(row=0, column=0, sticky="w")
        ttk.Entry(self.result_panel, textvariable=self.link).grid(
            row=1, column=0, sticky="ew", pady=6
        )
        actions = ttk.Frame(self.result_panel)
        actions.grid(row=2, column=0, sticky="ew")
        for label, callback in (
            ("Open YouTube", self._open_video),
            ("Fetch MP3", self._fetch),
            ("Choose audio…", self._choose_audio),
            ("Skip", lambda: self._select(None)),
        ):
            ttk.Button(actions, text=label, command=callback).pack(side="left", padx=(0, 6))

        controls = ttk.Frame(self, padding=16)
        controls.grid(row=2, column=0, sticky="ew")
        controls.columnconfigure(0, weight=1)
        self.microphone = ttk.Combobox(
            controls, state="readonly", postcommand=self._refresh_devices
        )
        self.microphone.grid(row=0, column=0, sticky="ew", columnspan=2)
        self._refresh_devices()
        self.level = ttk.Progressbar(controls, maximum=60)
        self.level.grid(row=1, column=0, sticky="ew", columnspan=2, pady=(6, 12))
        self.listen_button = ttk.Button(
            controls, text="Listen", style="Primary.TButton", command=self._listen
        )
        self.listen_button.grid(row=2, column=0, sticky="ew", padx=(0, 8))
        self.sync_button = ttk.Button(controls, text="Pause sync", command=self._toggle_sync)
        self.sync_button.grid(row=2, column=1, sticky="e")
        timing = ttk.Frame(controls)
        timing.grid(row=3, column=0, columnspan=2, sticky="ew", pady=(10, 0))
        ttk.Button(timing, text="Later", command=lambda: self._adjust(-10)).pack(side="left")
        self.timing_label = ttk.Label(timing, text="Timing: 0 ms", style="Muted.TLabel")
        self.timing_label.pack(side="left", padx=8)
        ttk.Button(timing, text="Earlier", command=lambda: self._adjust(10)).pack(side="left")
        self.build_button = ttk.Button(timing, text="Library…", command=self._build)
        self.build_button.pack(side="right")
        self.calibrate_button = ttk.Button(timing, text="Calibrate…", command=self._calibrate)
        self.calibrate_button.pack(side="right", padx=(0, 6))
        self.mark_button = ttk.Button(
            controls, text="Mark sync issue", command=self.issue_marker.set
        )
        self.mark_button.grid(row=4, column=0, sticky="w", pady=(8, 0))
        self.mark_button.state(["disabled"])
        self.sync_button.state(["disabled"])

    def _tick(self) -> None:
        active = self.logging_session and self.worker is not None and not self.stop.is_set()
        self.mark_button.state(["!disabled" if active else "disabled"])
        super()._tick()

    def _diagnostics(self) -> None:
        dialog = tk.Toplevel(self.root)
        dialog.title("Diagnostics")
        dialog.transient(self.root)
        dialog.grab_set()
        panel = ttk.Frame(dialog, padding=20)
        panel.pack(fill="both", expand=True)
        ttk.Checkbutton(
            panel, text="Save test logs for the next Listen session", variable=self.save_logs
        ).pack(anchor="w")
        ttk.Label(
            panel,
            text=(
                "Saves song names, timing checks, and short microphone clips when sync is off. "
                "Clips can contain nearby sound. Use Mark sync issue to save a clip yourself. "
                "Logs and clips stay on this computer."
            ),
            wraplength=410,
        ).pack(anchor="w", pady=(6, 14))
        ttk.Button(panel, text="Open logs", command=self._open_diagnostics).pack(side="left")
        ttk.Button(panel, text="Done", command=dialog.destroy).pack(side="right")

    def _open_diagnostics(self) -> None:
        folder = self.path.parent / "diagnostics"
        try:
            folder.mkdir(parents=True, exist_ok=True)
            if os.name == "nt":
                os.startfile(folder)
            else:
                subprocess.Popen(["open" if sys.platform == "darwin" else "xdg-open", str(folder)])
        except OSError as error:
            messagebox.showerror("Diagnostics", str(error), parent=self.root)

    def _sources(self) -> None:
        dialog = tk.Toplevel(self.root)
        dialog.title("Sources")
        dialog.transient(self.root)
        dialog.grab_set()
        panel = ttk.Frame(dialog, padding=20)
        panel.pack(fill="both", expand=True)
        ttk.Checkbutton(panel, text="Look up unknown songs online", variable=self.online).pack(
            anchor="w"
        )
        ttk.Label(
            panel,
            text=(
                "ShazamIO sends a fingerprint of your microphone clip to Shazam. "
                "After playback ends, song-sync can fetch audio for the next song automatically."
            ),
            wraplength=420,
        ).pack(anchor="w", pady=(6, 14))
        ttk.Label(panel, text="Python with ShazamIO installed").pack(anchor="w")
        ttk.Entry(panel, textvariable=self.python, width=54).pack(fill="x", pady=(4, 10))

        def browse() -> None:
            path = filedialog.askopenfilename(parent=dialog, title="Select Python executable")
            if path:
                self.python.set(path)

        ttk.Button(panel, text="Browse…", command=browse).pack(anchor="w")
        ttk.Label(panel, text="Local MP3 converter port").pack(anchor="w", pady=(14, 4))
        ttk.Entry(panel, textvariable=self.converter, width=8).pack(anchor="w")
        ttk.Button(panel, text="Done", command=dialog.destroy).pack(anchor="e", pady=(12, 0))

    def _listen(self) -> None:
        if self.worker is not None:
            self.stop.set()
            self.result_panel.grid_remove()
            return
        self.adjustment.sync_revision = 0
        device = self.microphone_ids[self.microphone.current()]
        python = Path(self.python.get().strip()).expanduser()
        online = self.online.get()
        if online and not python.is_file():
            self.status = Status("Select a Python with ShazamIO installed in Sources.")
            self._sources()
            return
        if online:
            try:
                port = int(self.converter.get())
                if not 1 <= port <= 65535:
                    raise ValueError
            except ValueError:
                self.status = Status("Enter a converter port between 1 and 65535 in Sources.")
                return
        self.choices = queue.SimpleQueue()
        self.track_result = None
        self.result_panel.grid_remove()
        self.logging_session = self.save_logs.get()
        self.issue_marker.clear()
        microphone_name = self.microphone.get()

        def run() -> None:
            settings = load_settings(self.path)
            rate = settings.fingerprint.sample_rate
            log = None
            if self.logging_session:
                log = SessionLog(
                    self.path.parent / "diagnostics",
                    rate,
                    lambda error: self.events.put(Status(error)),
                )
                log.write(
                    "session_started",
                    online=online,
                    microphone=microphone_name,
                    sample_rate=rate,
                    query_seconds=settings.query_seconds,
                    correction_threshold_ms=1000 * settings.correction_threshold,
                    calibrated_latency_s=settings.output_latency,
                    calibration_device=settings.calibration_device,
                )

            def report(status: Status) -> None:
                if log is not None:
                    log.status(status.message, status.song)
                self.events.put(status)

            with TemporaryDirectory(prefix="songsync-") as scratch:
                track: DiscoveredTrack | None = None

                def download(track: DiscoveredTrack, link: str | None = None) -> Song:
                    report(Status(f"Fetching audio from both sources for {track.title}…"))
                    if log is not None:
                        log.write("fetch_started", title=track.title, url=link or track.url)
                    target = Path(scratch) / "candidate.mp3"
                    try:
                        winning_link = fetch_mp3_parallel(
                            track,
                            port,
                            target,
                            self.stop,
                            direct_url=link,
                            on_stage=lambda message: report(Status(message)),
                        )
                    except AudioError as error:
                        if log is not None:
                            log.write("fetch_error", error=str(error), title=track.title)
                        raise
                    if log is not None:
                        log.write(
                            "fetch_finished",
                            title=track.title,
                            url=winning_link,
                            stopped=self.stop.is_set(),
                        )
                    return Song(-1, target, track.title, track.artist, 0)

                def choose_audio(track: DiscoveredTrack) -> Song | None:
                    while not self.stop.is_set():
                        try:
                            choice = self.choices.get(timeout=0.1)
                        except queue.Empty:
                            continue
                        if choice is None:
                            if log is not None:
                                log.write("audio_skipped", title=track.title)
                            return None
                        if isinstance(choice, Path):
                            if log is not None:
                                log.write(
                                    "local_audio_selected", title=track.title, name=choice.name
                                )
                            return Song(-1, choice, track.title, track.artist, 0)
                        try:
                            return download(track, choice or None)
                        except AudioError as error:
                            self.events.put(str(error))
                    return None

                def finish_discovery(
                    recognized: DiscoveredTrack | None, *, following: bool = False
                ):
                    nonlocal track
                    if self.stop.is_set():
                        return None
                    if recognized is None:
                        if log is not None:
                            log.write("online_no_match", following=following)
                        return LookupResult.RETRY
                    track = recognized
                    if log is not None:
                        log.write("online_match", title=track.title, artist=track.artist)
                    if following:
                        try:
                            return download(track, track.url)
                        except AudioError as error:
                            if track.url is None:
                                track = replace(track, url=find_video_parallel(track, port))
                            self.events.put(track)
                            self.events.put(str(error))
                            return choose_audio(track)
                    if track.url is None:
                        report(Status(f"Found {track.title}. Looking up a YouTube link…"))
                        track = replace(track, url=find_video_parallel(track, port))
                    if log is not None:
                        log.write("link_result", title=track.title, url=track.url)
                    if self.stop.is_set():
                        return None
                    self.events.put(track)
                    return choose_audio(track)

                def discover(recording, *, following: bool = False):
                    report(Status("Identifying the song online…"))
                    try:
                        rec = recognize_online_details(recording, rate, python, self.stop)
                    except (AudioError, OSError) as error:
                        if log is not None:
                            log.write("online_lookup_error", error=str(error))
                        if following:
                            report(Status(f"{error} Still listening for the next song."))
                            return LookupResult.RETRY
                        raise AudioError(f"{error} Check Sources, then try again.") from error
                    return finish_discovery(None if rec is None else rec.track, following=following)

                def discover_progressive(read_window, *, following: bool = False):
                    try:
                        found = recognize_online_progressive(
                            read_window,
                            rate,
                            python,
                            self.stop,
                            on_stage=lambda message: report(Status(message)),
                        )
                    except (AudioError, OSError) as error:
                        if log is not None:
                            log.write("online_lookup_error", error=str(error))
                        if following:
                            report(Status(f"{error} Still listening for the next song."))
                            return LookupResult.RETRY
                        raise AudioError(f"{error} Check Sources, then try again.") from error
                    return finish_discovery(found, following=following)

                def replace_audio() -> Song | None:
                    if track is None:
                        return None
                    name = f"{track.title} · {track.artist}" if track.artist else track.title
                    self.events.put(track)
                    self.events.put(
                        f"Identified: {name}. Try a link or audio file for the same recording "
                        "as the one playing on your phone."
                    )
                    return choose_audio(track)

                try:
                    listen(
                        settings,
                        self.stop,
                        report,
                        input_device=device,
                        report_level=self.events.put,
                        adjustment=self.adjustment,
                        find_audio=discover if online else None,
                        find_next_audio=(lambda recording: discover(recording, following=True))
                        if online
                        else None,
                        find_audio_progressive=discover_progressive if online else None,
                        find_next_audio_progressive=(
                            lambda read_window: discover_progressive(read_window, following=True)
                        )
                        if online
                        else None,
                        replace_audio=replace_audio if online else None,
                        diagnostics=log,
                        issue_marker=self.issue_marker,
                    )
                except Exception as error:
                    if log is not None:
                        log.write("session_error", error=str(error), type=type(error).__name__)
                    raise
                finally:
                    if log is not None:
                        log.write("session_finished", stopped=self.stop.is_set())

        self._start("Listening…", run)

    def _handle_event(self, event) -> None:
        if self.stop.is_set():
            return
        if isinstance(event, DiscoveredTrack):
            if event != self.track_result:
                self.link.set(event.url or "")
            self.track_result = event
            name = f"{event.title} · {event.artist}" if event.artist else event.title
            self.status = Status(name)
            self.result_label.configure(
                text=(
                    "YouTube link found. Open the video or fetch its MP3 to sync."
                    if event.url
                    else (
                        "No direct link pre-filled. Fetch MP3 searches automatically, "
                        "or paste a link."
                    )
                )
            )
        else:
            self.result_label.configure(text=str(event))
        self.result_panel.grid(row=5, column=0, sticky="ew", pady=(10, 0))

    def _select(self, choice) -> None:
        self.result_panel.grid_remove()
        self.choices.put(choice)

    def _choose_audio(self) -> None:
        patterns = tuple(f"*{suffix}" for suffix in sorted(AUDIO_SUFFIXES))
        path = filedialog.askopenfilename(parent=self.root, filetypes=[("Audio", patterns)])
        if path:
            self._select(Path(path))

    def _open_video(self) -> None:
        if self.track_result is not None:
            try:
                link = video_url(self.link.get())
            except ValueError:
                link = self.track_result.search_url
            webbrowser.open(link)

    def _fetch(self) -> None:
        raw = self.link.get().strip()
        if not raw and self.track_result is not None:
            self._select(self.track_result.url or "")
            return
        try:
            link = video_url(raw)
        except ValueError as error:
            self.result_label.configure(text=str(error))
            return
        self._select(link)


def main() -> None:
    root = tk.Tk()
    Prototype(root, config_dir() / "config.json")
    root.mainloop()


if __name__ == "__main__":
    main()
