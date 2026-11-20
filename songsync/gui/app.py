"""Desktop interface for the library, calibration, and listening loop."""

import math
import queue
import sqlite3
import time
import tkinter as tk
from collections.abc import Callable
from pathlib import Path
from threading import Event, Thread
from tkinter import filedialog, font, messagebox, ttk

from songsync.audio_io import AudioError, device_info, input_devices
from songsync.calibrate import calibrate
from songsync.config import config_dir, load_settings
from songsync.database import build_library
from songsync.player import Status, TimingAdjustment, listen


def _clock(seconds: float) -> str:
    minutes, seconds = divmod(max(0, int(seconds)), 60)
    return f"{minutes}:{seconds:02d}"


class App(ttk.Frame):
    def __init__(self, root: tk.Tk, config_path: Path) -> None:
        super().__init__(root, padding=24)
        self.root = root
        self.path = config_path
        self.events = queue.SimpleQueue()
        self.worker = None
        self.stop = Event()
        self.closing = False
        self.status = Status("Ready")
        self.microphone_ids = [None]
        self.adjustment = TimingAdjustment()
        self.timing_ms = 0

        root.title("song-sync")
        root.protocol("WM_DELETE_WINDOW", self._close)
        self.pack(fill="both", expand=True)
        self._layout()
        root.after(100, self._tick)

    def _layout(self) -> None:
        self.root.minsize(440, 425)
        self.columnconfigure(0, weight=1)
        self.rowconfigure(7, weight=1)

        title_font = font.nametofont("TkDefaultFont").copy()
        title_font.configure(size=20, weight="bold")
        self.title_font = title_font
        self.track = ttk.Label(self, text="No song playing", font=title_font, wraplength=355)
        self.track.grid(row=0, column=0, sticky="ew")
        self.artist = ttk.Label(self)
        self.artist.grid(row=1, column=0, sticky="ew", pady=(3, 14))
        self.progress = ttk.Progressbar(self, maximum=1)
        self.progress.grid(row=2, column=0, sticky="ew")
        self.position = ttk.Label(self, text="0:00 / 0:00")
        self.position.grid(row=3, column=0, sticky="e", pady=(4, 0))
        self.state = ttk.Label(self, text=self.status.message, wraplength=355)
        self.state.grid(row=4, column=0, sticky="ew", pady=(4, 14))

        ttk.Label(self, text="Microphone").grid(row=5, column=0, sticky="w")
        self.microphone = ttk.Combobox(self, state="readonly", postcommand=self._refresh_devices)
        self.microphone.configure(values=["System default"])
        self.microphone.current(0)
        self.microphone.grid(row=6, column=0, sticky="ew", pady=(4, 6))
        self.level = ttk.Progressbar(self, maximum=60)
        self.level.grid(row=7, column=0, sticky="new", pady=(0, 16))
        self._refresh_devices()

        timing = ttk.Frame(self)
        timing.grid(row=8, column=0, sticky="ew", pady=(0, 12))
        ttk.Button(timing, text="Later", command=lambda: self._adjust(-10)).pack(side="left")
        ttk.Button(timing, text="Earlier", command=lambda: self._adjust(10)).pack(side="right")
        self.timing_label = ttk.Label(timing, text="Timing: 0 ms")
        self.timing_label.pack(expand=True)

        self.sync_button = ttk.Button(self, text="Pause sync", command=self._toggle_sync)
        self.sync_button.grid(row=9, column=0, sticky="w", pady=(0, 12))
        self.sync_button.state(["disabled"])

        actions = ttk.Frame(self)
        actions.grid(row=10, column=0, sticky="ew")
        self.listen_button = ttk.Button(actions, text="Listen", command=self._listen)
        self.listen_button.pack(side="left")
        self.build_button = ttk.Button(actions, text="Rebuild library…", command=self._build)
        self.build_button.pack(side="right")
        self.calibrate_button = ttk.Button(actions, text="Calibrate…", command=self._calibrate)
        self.calibrate_button.pack(side="right", padx=(0, 8))

    def _toggle_sync(self) -> None:
        self.adjustment.sync_revision += 1
        self.level.configure(value=0)

    def _adjust(self, change: int) -> None:
        self.timing_ms = min(200, max(-200, self.timing_ms + change))
        self.adjustment.advance_seconds = self.timing_ms / 1000
        direction = " earlier" if self.timing_ms > 0 else " later" if self.timing_ms < 0 else ""
        self.timing_label.configure(text=f"Timing: {abs(self.timing_ms)} ms{direction}")

    def _refresh_devices(self) -> None:
        choice = self.microphone.get()
        try:
            devices = input_devices()
            default = f"System default · {device_info('input')['name']}"
        except AudioError:
            devices, default = [], "System default"
        names = [default, *(name for _, name in devices)]
        self.microphone_ids = [None, *(index for index, _ in devices)]
        self.microphone.configure(values=names)
        self.microphone.current(names.index(choice) if choice in names else 0)

    def _start(self, message: str, task: Callable[[], None]) -> None:
        if self.worker is not None:
            return
        self.stop = Event()
        self.status = Status(message)
        self.listen_button.configure(text="Stop")
        self.microphone.state(["disabled"])
        self.build_button.state(["disabled"])
        self.calibrate_button.state(["disabled"])

        def run() -> None:
            try:
                task()
            except (AudioError, OSError, ValueError, sqlite3.Error, ImportError) as exc:
                self.events.put(Status(str(exc)))
            finally:
                self.events.put(None)

        self.worker = Thread(target=run, daemon=True)
        self.worker.start()

    def _listen(self) -> None:
        if self.worker is not None:
            self.stop.set()
            return
        self.adjustment.sync_revision = 0
        device = self.microphone_ids[self.microphone.current()]
        description = self.microphone.get()

        def report(status: Status) -> None:
            if status.message == "Listening":
                status = Status(f"Listening on {description}. Play the song on your phone.")
            self.events.put(status)

        self._start(
            "Listening",
            lambda: listen(
                load_settings(self.path),
                self.stop,
                report,
                input_device=device,
                report_level=self.events.put,
                adjustment=self.adjustment,
            ),
        )

    def _build(self) -> None:
        folder = filedialog.askdirectory(parent=self.root, title="Choose your music folder")
        if not folder:
            return

        def run() -> None:
            def report(message: str) -> None:
                self.events.put(Status(message))

            result = build_library(
                Path(folder),
                load_settings(self.path),
                report=report,
                stop=self.stop,
            )
            if result is not None:
                report(
                    f"Library ready · {result.indexed + result.unchanged} tracks, "
                    f"{result.failed} skipped"
                )

        self._start("Scanning library", run)

    def _calibrate(self) -> None:
        if not messagebox.askokcancel(
            "Calibrate output",
            "Hold the active speaker or headphone close to the microphone. "
            "The app will play three clicks and measure their delay.",
            parent=self.root,
        ):
            return

        device = self.microphone_ids[self.microphone.current()]

        def run() -> None:
            result = calibrate(load_settings(self.path), self.path, self.stop, input_device=device)
            if result is not None:
                self.events.put(Status(f"Calibration saved · {result.latency * 1000:.1f} ms"))

        self._start("Measuring output latency", run)

    def _close(self) -> None:
        self.closing = True
        self.stop.set()

    def _tick(self) -> None:
        while True:
            try:
                event = self.events.get_nowait()
            except queue.Empty:
                break
            if event is None:
                self.worker = None
                if self.stop.is_set():
                    self.status = Status("Stopped")
                self.listen_button.configure(text="Listen")
                self.microphone.state(["!disabled"])
                self.level.configure(value=0)
                self.build_button.state(["!disabled"])
                self.calibrate_button.state(["!disabled"])
            elif isinstance(event, float):
                dbfs = 20 * math.log10(max(event, 0.001))
                self.level.configure(value=max(0, 60 + dbfs))
            elif isinstance(event, Status):
                self.status = event
            else:
                self._handle_event(event)
        if self.closing and self.worker is None:
            self.root.destroy()
            return
        song = self.status.song
        paused = self.worker is not None and self.adjustment.sync_paused
        self.sync_button.configure(text="Resume sync" if paused else "Pause sync")
        can_toggle = self.worker is not None and not self.stop.is_set() and (song or paused)
        self.sync_button.state(["!disabled" if can_toggle else "disabled"])
        self.track.configure(text=song.title if song else "No song playing")
        self.artist.configure(text=song.artist if song else "")
        self.state.configure(text=self.status.message)
        duration = song.duration if song else 0
        position = self.status.position
        elapsed = min(duration, max(0.0, position.estimate(time.perf_counter()))) if position else 0
        self.progress.configure(maximum=duration or 1, value=elapsed)
        self.position.configure(text=f"{_clock(elapsed)} / {_clock(duration)}")
        self.root.after(100, self._tick)

    def _handle_event(self, event) -> None:
        raise TypeError(f"Unsupported UI event: {type(event).__name__}")


def main(path: Path | None = None) -> None:
    root = tk.Tk()
    App(root, path or config_dir() / "config.json")
    root.mainloop()
