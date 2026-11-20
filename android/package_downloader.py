"""Prepare pinned Python and JavaScript runtimes for the standalone Android APK."""

import argparse
import hashlib
import io
import json
import shutil
import tarfile
from pathlib import Path
from urllib.request import urlopen
from zipfile import ZIP_DEFLATED, ZipFile

MAVEN = "https://repo.maven.apache.org/maven2/dev/ffmpegkit-maintained/yt-dlp-android/2.0.2"
TERMUX = "https://packages.termux.dev/apt/termux-main/pool/main/q/quickjs-ng"
PINS = {
    "ytdlp.aar": (
        f"{MAVEN}/yt-dlp-android-2.0.2.aar",
        "d2e71858f4c144f021534e658b94d0c3616818b662c848903f1f2fe9dec4a7d0",
    ),
    "quickjs-ng_0.18.0_aarch64.deb": (
        f"{TERMUX}/quickjs-ng_0.18.0_aarch64.deb",
        "702934a6aba690583b298e7064cb070cc9e454cc57c4b72e8015273583c587b9",
    ),
    "quickjs-ng_0.18.0_x86_64.deb": (
        f"{TERMUX}/quickjs-ng_0.18.0_x86_64.deb",
        "a0c564bd7173c8d6a4b17120afe478e21e1a7afbfc58261337f89cd991a7c259",
    ),
    "yt_dlp-2026.10.26-py3-none-any.whl": (
        "https://files.pythonhosted.org/packages/7f/3d/"
        "16ea7d5638cf585991f2c5705e8083688dde633d32d0871f2404e0f4d827/"
        "yt_dlp-2026.10.26-py3-none-any.whl",
        "a05c5b5d8562f7e8a62f5334348b406af4930d56d3a65f8021d14af0e22339ae",
    ),
    "yt_dlp_ejs-0.8.0-py3-none-any.whl": (
        "https://files.pythonhosted.org/packages/e3/bd/"
        "520769863744b669440a924271a6159ddd82ad5ae26b4ac4d4b69e9f8d44/"
        "yt_dlp_ejs-0.8.0-py3-none-any.whl",
        "79300e5fca7f937a1eeede11f0456862c1b41107ce1d726871e0207424f4bdb4",
    ),
}


def sha256(path: Path) -> str:
    with path.open("rb") as source:
        return hashlib.file_digest(source, "sha256").hexdigest()


def prepare(cache: Path) -> None:
    cache.mkdir(parents=True, exist_ok=True)
    for name, (url, expected) in PINS.items():
        target = cache / name
        if target.is_file() and sha256(target) == expected:
            continue
        partial = target.with_suffix(target.suffix + ".part")
        print(f"Downloading {name}", flush=True)
        try:
            with urlopen(url, timeout=60) as response, partial.open("wb") as output:
                shutil.copyfileobj(response, output)
            if sha256(partial) != expected:
                raise ValueError(f"Unexpected checksum for {name}.")
            partial.replace(target)
        finally:
            partial.unlink(missing_ok=True)


def quickjs_files(package: Path) -> dict[str, bytes]:
    ar = package.read_bytes()
    if not ar.startswith(b"!<arch>\n"):
        raise ValueError("Invalid QuickJS package.")
    position = 8
    while position < len(ar):
        header = ar[position : position + 60]
        size = int(header[48:58])
        name = header[:16].decode("ascii").strip().rstrip("/")
        position += 60
        if name == "data.tar.xz":
            contents = ar[position : position + size]
            prefix = "./data/data/com.termux/files/usr/"
            with tarfile.open(fileobj=io.BytesIO(contents), mode="r:xz") as data:
                members = {}
                for target, source in {
                    "libsongsync_quickjs.so": "bin/qjs",
                    "libqjs.so": "lib/libqjs.so",
                    "QuickJS.txt": "share/doc/quickjs-ng/copyright",
                }.items():
                    stream = data.extractfile(prefix + source)
                    if stream is None:
                        raise ValueError(f"Missing {source} in {package.name}.")
                    with stream:
                        members[target] = stream.read()
                return members
        position += size + size % 2
    raise ValueError("QuickJS package contains no runtime files.")


def write(path: Path, data: bytes) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_bytes(data)


def assemble(cache: Path, stage: Path) -> None:
    assets = stage / "assets"
    runtime = assets / "chaquopy"
    android = Path(__file__).resolve().parent
    with ZipFile(cache / "ytdlp.aar") as archive:
        for entry in archive.infolist():
            if entry.is_dir():
                continue
            if entry.filename.startswith("assets/chaquopy/"):
                write(stage / entry.filename, archive.read(entry))
            elif entry.filename.startswith("jni/"):
                relative = entry.filename.removeprefix("jni/")
                write(stage / "payload" / "lib" / relative, archive.read(entry))
        write(stage / "chaquopy.jar", archive.read("libs/chaquopy_java-17.0.0.jar"))

    for platform, abi in (("aarch64", "arm64-v8a"), ("x86_64", "x86_64")):
        files = quickjs_files(cache / f"quickjs-ng_0.18.0_{platform}.deb")
        write(assets / "notices" / "QuickJS.txt", files.pop("QuickJS.txt"))
        for name, data in files.items():
            write(stage / "payload" / "lib" / abi / name, data)

    with ZipFile(runtime / "app.imy", "w", ZIP_DEFLATED) as archive:
        archive.write(android / "embedded_downloader.py", "embedded_downloader.py")
    with ZipFile(runtime / "requirements-common.imy", "w", ZIP_DEFLATED) as archive:
        for name in PINS:
            if not name.endswith(".whl"):
                continue
            with ZipFile(cache / name) as wheel:
                for entry in wheel.infolist():
                    if not entry.is_dir():
                        archive.writestr(entry.filename, wheel.read(entry))

    build_file = runtime / "build.json"
    build = json.loads(build_file.read_text(encoding="utf-8"))
    for name in ("app.imy", "requirements-common.imy"):
        build["assets"][name] = hashlib.sha1((runtime / name).read_bytes()).hexdigest()
    # Let importlib.resources access the bundled JS solver on the filesystem.
    build["extract_packages"] = ["yt_dlp_ejs"]
    build_file.write_text(json.dumps(build), encoding="utf-8")


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("cache", type=Path)
    parser.add_argument("--stage", type=Path)
    args = parser.parse_args()
    prepare(args.cache)
    if args.stage is not None:
        assemble(args.cache, args.stage)


if __name__ == "__main__":
    main()
