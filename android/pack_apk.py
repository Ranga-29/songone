"""Assemble and verify APK entries with Android-compatible archive paths."""

import argparse
import struct
from pathlib import Path
from zipfile import ZIP_STORED, ZipFile


def pack(compiled: Path, stage: Path, output: Path) -> None:
    """Use POSIX names in both ZIP headers, independent of the build host."""
    with ZipFile(compiled) as source, ZipFile(output, "w") as apk:
        for entry in source.infolist():
            if not entry.is_dir():
                name = entry.filename.replace("\\", "/")
                apk.writestr(name, source.read(entry), compress_type=entry.compress_type)
        for root, prefix in (("assets", "assets/"), ("payload/lib", "lib/"), ("dex", "")):
            directory = stage / root
            for file in sorted(directory.rglob("*")):
                if file.is_file():
                    name = prefix + file.relative_to(directory).as_posix()
                    apk.write(file, name, compress_type=ZIP_STORED)


def verify(path: Path) -> None:
    with ZipFile(path) as apk, path.open("rb") as file:
        if apk.testzip() is not None:
            raise ValueError("The APK contains a corrupt entry.")
        entries = apk.infolist()
        names = {entry.filename for entry in entries}
        if len(names) != len(entries):
            raise ValueError("The APK contains duplicate entries.")
        required = {"AndroidManifest.xml", "classes.dex", "assets/chaquopy/build.json"}
        if missing := required - names:
            raise ValueError(f"Missing APK entries: {', '.join(sorted(missing))}")
        for entry in entries:
            file.seek(entry.header_offset)
            header = file.read(30)
            if len(header) != 30 or header[:4] != b"PK\x03\x04":
                raise ValueError(f"Invalid local ZIP header: {entry.filename}")
            length = struct.unpack_from("<H", header, 26)[0]
            raw_name = file.read(length)
            if b"\\" in raw_name or raw_name != entry.filename.encode("utf-8"):
                raise ValueError(f"Android cannot read the ZIP path for {entry.filename}.")
        print("Verified APK asset paths in both local and directory ZIP headers.")


def main() -> None:
    parser = argparse.ArgumentParser()
    commands = parser.add_subparsers(dest="command", required=True)
    build = commands.add_parser("pack")
    build.add_argument("compiled", type=Path)
    build.add_argument("stage", type=Path)
    build.add_argument("output", type=Path)
    check = commands.add_parser("verify")
    check.add_argument("apk", type=Path)
    args = parser.parse_args()
    if args.command == "pack":
        pack(args.compiled, args.stage, args.output)
    else:
        verify(args.apk)


if __name__ == "__main__":
    main()
