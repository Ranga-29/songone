import platform
import os
import sys
from pathlib import Path

root = Path(SPECPATH).parent
prototype = os.environ.get("SONGSYNC_PROTOTYPE") == "1"
analysis = Analysis(
    [str(root / ("songsync/gui/prototype.py" if prototype else "packaging/gui.py"))],
    pathex=[str(root)],
    datas=[(str(root / "songsync" / "online_worker.py"), "songsync")] if prototype else [],
    excludes=["IPython", "matplotlib", "pandas", "pytest"],
)


def keep_portaudio(entry):
    path = Path(entry[0])
    if "portaudio-binaries" not in path.parts or path.suffix not in {".dll", ".dylib"}:
        return True
    if sys.platform == "win32":
        # sounddevice wheels carry several architectures and optional ASIO builds.
        arch = "arm64" if platform.machine().lower() == "arm64" else "64bit"
        return path.name == f"libportaudio{arch}.dll"
    return sys.platform == "darwin" and path.name == "libportaudio.dylib"


analysis.binaries = [entry for entry in analysis.binaries if keep_portaudio(entry)]
analysis.datas = [entry for entry in analysis.datas if keep_portaudio(entry)]
archive = PYZ(analysis.pure)
executable = EXE(archive, analysis.scripts, exclude_binaries=True, name="song-sync", console=False)
distribution = COLLECT(executable, analysis.binaries, analysis.datas, name="song-sync")
if sys.platform == "darwin":
    app = BUNDLE(
        distribution,
        name="song-sync.app",
        bundle_identifier="org.songsync.desktop",
        info_plist={
            "NSMicrophoneUsageDescription": "Identify music playing nearby and synchronize it."
        },
    )
