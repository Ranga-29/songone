"""Build a native PyInstaller archive for the current platform."""

import platform
import shutil
import subprocess
import sys
from importlib.metadata import distribution
from pathlib import Path
from tempfile import TemporaryDirectory


def copy_notices(destination: Path) -> None:
    for name in ("numpy", "scipy", "sounddevice", "tinytag", "cffi", "pycparser"):
        package = distribution(name)
        for entry in package.files or ():
            if not any(
                part.startswith(("license", "copying", "notice"))
                for part in str(entry).lower().split("/")
            ):
                continue
            source = package.locate_file(entry)
            if source.is_file():
                target = destination / name / entry
                target.parent.mkdir(parents=True, exist_ok=True)
                shutil.copy2(source, target)


def copy_docs(root: Path, destination: Path) -> None:
    shutil.copy2(root / "LICENSE", destination)
    shutil.copy2(root / "README.md", destination)
    (destination / "docs").mkdir(exist_ok=True)
    shutil.copy2(root / "docs" / "demo.gif", destination / "docs")
    copy_notices(destination / "third-party")
    python_license = Path(sys.base_prefix) / "LICENSE.txt"
    if python_license.is_file():
        shutil.copy2(python_license, destination / "third-party" / "CPython-LICENSE.txt")


def main() -> None:
    root = Path(__file__).resolve().parents[1]
    output = root / "dist"
    subprocess.run(
        [sys.executable, "-m", "PyInstaller", "--noconfirm", "packaging/song-sync.spec"],
        cwd=root,
        check=True,
    )
    machine = platform.machine().lower().replace("amd64", "x86_64")
    archive = output / f"song-sync-{platform.system().lower()}-{machine}"
    if sys.platform == "darwin":
        with TemporaryDirectory(dir=output) as staging:
            folder = Path(staging) / "song-sync"
            folder.mkdir()
            app = "song-sync.app"
            subprocess.run(["ditto", output / app, folder / app], check=True)
            copy_docs(root, folder)
            # ditto preserves the symlinks and signature in the application bundle.
            subprocess.run(
                ["ditto", "-c", "-k", "--keepParent", folder, archive.with_suffix(".zip")],
                check=True,
            )
    else:
        copy_docs(root, output / "song-sync")
        shutil.make_archive(str(archive), "zip", root_dir=output, base_dir="song-sync")


if __name__ == "__main__":
    main()
