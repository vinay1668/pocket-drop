#!/usr/bin/env python3
"""Fetch pinned build/runtime dependencies into the ignored .local directory."""
import argparse
import hashlib
import json
from pathlib import Path
import shutil
import stat
import tarfile
import tempfile
import urllib.request
import zipfile

ROOT = Path(__file__).resolve().parents[1]


def digest(path):
    result = hashlib.sha256()
    with path.open("rb") as source:
        while chunk := source.read(1024 * 1024):
            result.update(chunk)
    return result.hexdigest()


def unzip(archive, destination):
    with zipfile.ZipFile(archive) as package:
        for info in package.infolist():
            relative = Path(info.filename)
            if relative.is_absolute() or ".." in relative.parts:
                raise ValueError("Unsafe archive path")
            mode = info.external_attr >> 16
            if stat.S_ISLNK(mode):
                raise ValueError("Unexpected archive symlink")
            package.extract(info, destination)
            path = destination / relative
            if path.is_file() and mode & 0o111:
                path.chmod(path.stat().st_mode | 0o111)


def install(item):
    destination = ROOT / item["destination"]
    cache = ROOT / ".local/downloads"
    cache.mkdir(parents=True, exist_ok=True)
    filename = item["url"].rsplit("/", 1)[-1]
    archive = cache / filename
    if not archive.is_file() or digest(archive) != item["sha256"]:
        temporary = archive.with_suffix(archive.suffix + ".part")
        print("Downloading", filename, flush=True)
        try:
            with urllib.request.urlopen(item["url"], timeout=60) as source, temporary.open("wb") as output:
                shutil.copyfileobj(source, output, 1024 * 1024)
            if digest(temporary) != item["sha256"]:
                raise ValueError("Checksum mismatch for " + filename)
            temporary.replace(archive)
        finally:
            temporary.unlink(missing_ok=True)
    if item["kind"] == "file":
        destination.parent.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(archive, destination)
    elif item["kind"] == "build-tools":
        with tempfile.TemporaryDirectory(dir=cache) as temporary:
            extracted = Path(temporary)
            unzip(archive, extracted)
            source = next(extracted.iterdir())
            destination.mkdir(parents=True, exist_ok=True)
            shutil.copytree(source, destination, dirs_exist_ok=True)
    else:
        destination.mkdir(parents=True, exist_ok=True)
        if item["kind"] == "tar":
            with tarfile.open(archive) as package:
                package.extractall(destination, filter="data")
        else:
            unzip(archive, destination)
    print("Ready:", item["destination"], flush=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--android", action="store_true",
                        help="also download the Linux x86-64 JDK, Android SDK, Kotlin, and ZXing build dependencies")
    args = parser.parse_args()
    manifest = json.loads((ROOT / "tools/dependencies.json").read_text())
    for item in manifest:
        if item["group"] == "desktop" or args.android:
            install(item)
    print("Dependencies ready. Android SDK downloads are subject to Google's SDK license terms.")


if __name__ == "__main__":
    main()
