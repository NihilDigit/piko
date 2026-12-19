"""Prepare the pinned MobileVLCKit SDK for the iOS compatibility player."""

import argparse
import hashlib
from pathlib import Path
import plistlib
import shutil
import tarfile
from tempfile import TemporaryDirectory
from urllib.request import urlopen


ARCHIVE_URL = "https://download.videolan.org/pub/cocoapods/prod/MobileVLCKit-3.7.3-319ed2c0-79128878.tar.xz"
ARCHIVE_SHA256 = "0d04059906962ddc9a7bd1ebaa12e1f9ae85eb2466116a97a2f46886dd27a0a9"
FRAMEWORK = "MobileVLCKit.xcframework"


def archive_digest(path):
    digest = hashlib.sha256()
    with path.open("rb") as source:
        for chunk in iter(lambda: source.read(1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest()


def validate_slices(framework):
    with (framework / "Info.plist").open("rb") as source:
        libraries = plistlib.load(source)["AvailableLibraries"]
    for variant in ("", "simulator"):
        if not any(
            item.get("SupportedPlatform") == "ios"
            and item.get("SupportedPlatformVariant", "") == variant
            and "arm64" in item.get("SupportedArchitectures", [])
            and (framework / item["LibraryIdentifier"] / item["LibraryPath"]).exists()
            for item in libraries
        ):
            raise ValueError(f"MobileVLCKit is missing its arm64 iOS {variant or 'device'} slice")


def prepare(archive, output):
    if not hasattr(tarfile, "data_filter"):
        raise ValueError("SDK preparation requires Python 3.12 or newer")
    if output.exists():
        raise FileExistsError(f"SDK output already exists: {output}")
    output.parent.mkdir(parents=True, exist_ok=True)
    with TemporaryDirectory(prefix="mobilevlckit-", dir=output.parent) as scratch:
        staging = Path(scratch)
        if archive is None:
            archive = staging / "MobileVLCKit.tar.xz"
            with urlopen(ARCHIVE_URL, timeout=30) as source, archive.open("wb") as destination:
                shutil.copyfileobj(source, destination)
        if archive_digest(archive) != ARCHIVE_SHA256:
            raise ValueError("MobileVLCKit archive does not match the published SHA-256")
        unpacked = staging / "unpacked"
        unpacked.mkdir()
        with tarfile.open(archive, "r:xz") as source:
            source.extractall(unpacked, filter="data")
        frameworks = list(unpacked.rglob(FRAMEWORK))
        if len(frameworks) != 1:
            raise ValueError("expected exactly one MobileVLCKit XCFramework in the archive")
        framework = frameworks[0]
        validate_slices(framework)
        # Preserve the upstream license alongside the SDK staged for the build.
        license_path = framework.parent / "COPYING.txt"
        if not license_path.is_file():
            raise ValueError("MobileVLCKit archive is missing COPYING.txt")
        ready = staging / "ready"
        ready.mkdir()
        framework.rename(ready / FRAMEWORK)
        shutil.copyfile(license_path, ready / "COPYING.txt")
        ready.rename(output)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("output", type=Path, help="new directory for the verified SDK")
    parser.add_argument("--archive", type=Path, help="use an existing copy of the official archive")
    args = parser.parse_args()
    try:
        prepare(args.archive, args.output)
    except (OSError, ValueError, tarfile.TarError) as error:
        parser.exit(1, f"{error}\n")
    print(args.output / FRAMEWORK)


if __name__ == "__main__":
    main()
