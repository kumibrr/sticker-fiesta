import argparse
import hashlib
import os
import stat
import subprocess
from pathlib import Path, PurePosixPath
from tempfile import TemporaryDirectory
from zipfile import ZIP_DEFLATED, ZipFile, ZipInfo


ROOT = Path(__file__).resolve().parents[1]
DEMO_FILES = {
    PurePosixPath("assets/release-demo/Fiesta-Tickets.stickerfiesta"),
    PurePosixPath("assets/release-demo/Fiesta-Tickets-Part-1.wastickers"),
}
PRIVACY_FILE = PurePosixPath("assets/privacy/PrivacyPolicy.html")
SERVER_FILES = {
    PurePosixPath(name)
    for name in (
        "package.json",
        "package-lock.json",
        "tsconfig.json",
        "deploy/compose.yaml",
        "deploy/compose.whatsapp.yaml",
        "deploy/Dockerfile",
        "deploy/Dockerfile.dockerignore",
        "deploy/Caddy.Dockerfile",
        "deploy/Caddy.Dockerfile.dockerignore",
        "deploy/Caddyfile",
        "deploy/server.env.example",
        "deploy/whatsapp.caddy",
        "deploy/whatsapp.env.example",
        "app/src/androidTest/assets/moving-circle.tgs",
        "app/src/androidTest/assets/moving-circle.webm",
        "app/src/androidTest/assets/still-circle.tgs",
    )
}
IOS_ROOTS = {
    "Core", "FFmpegKitVideo", "Shared", "Sticker Fiesta.xcodeproj",
    "StickerFiesta", "StickerFiestaImportWidget", "StickerFiestaMessages",
}
IOS_SUFFIXES = {
    ".entitlements", ".h", ".json", ".m", ".md", ".modulemap", ".pbxproj",
    ".plist", ".png", ".resolved", ".swift", ".txt", ".xcprivacy", ".xcscheme",
}
IOS_FILES = {
    PurePosixPath("ios/README.md"),
    PurePosixPath("ios/check-release-settings.py"),
    PurePosixPath("ios/test_release_settings.py"),
}
ANDROID_FILES = {
    PurePosixPath(name)
    for name in (
        "build.gradle",
        "settings.gradle",
        "gradle.properties",
        "gradlew",
        "gradlew.bat",
        "gradle/wrapper/gradle-wrapper.jar",
        "gradle/wrapper/gradle-wrapper.properties",
        "app/build.gradle",
        "app/CheckReleaseBundle.java",
    )
}
ANDROID_SOURCE_SUFFIXES = {".java", ".png", ".tgs", ".txt", ".webm", ".webp", ".xml"}
REQUIRED_FILES = {
    "Sticker-Fiesta-Server": SERVER_FILES | {PurePosixPath("src/cli.ts")},
    "Sticker-Fiesta-iOS-source": IOS_FILES | {
        PurePosixPath("ios/Core/Package.swift"),
        PurePosixPath("ios/Sticker Fiesta.xcodeproj/project.pbxproj"),
        PurePosixPath("ios/Sticker Fiesta.xcodeproj/project.xcworkspace/xcshareddata/swiftpm/Package.resolved"),
    },
    "Sticker-Fiesta-Android-source": ANDROID_FILES | {
        PurePosixPath("app/src/main/AndroidManifest.xml"),
    },
}


def release_files():
    paths = subprocess.check_output(
        ["git", "-C", str(ROOT), "ls-files", "--cached", "--others", "--exclude-standard", "-z"]
    )
    return sorted({
        PurePosixPath(os.fsdecode(path))
        for path in paths.split(b"\x00")
        if path and not any(part.startswith(b".") for part in path.split(b"/"))
    })


def source_file(path, distribution):
    if path in {PurePosixPath("README.md"), PRIVACY_FILE} or path in DEMO_FILES:
        return True
    if path.parent == PurePosixPath("docs") and path.suffix == ".md":
        return True
    if distribution == "Sticker-Fiesta-Server":
        return path in SERVER_FILES or (path.parts[0] in {"src", "test"} and path.suffix == ".ts")
    if distribution == "Sticker-Fiesta-Android-source":
        return path in ANDROID_FILES or (
            path.parts[:2] == ("app", "src") and path.suffix in ANDROID_SOURCE_SUFFIXES
        )
    return path in IOS_FILES or (
        len(path.parts) >= 3 and path.parts[0] == "ios" and path.parts[1] in IOS_ROOTS
        and path.suffix in IOS_SUFFIXES
    )


def write_archive(output, distribution, prefix, paths):
    members = []
    for path in paths:
        if not source_file(path, distribution):
            continue
        file = ROOT / path
        if file.resolve() != file:
            raise ValueError(f"Release source contains a symbolic link at {path}")
        if file.is_file():
            members.append(path)
    required = REQUIRED_FILES[distribution] | DEMO_FILES | {PurePosixPath("README.md"), PRIVACY_FILE}
    missing = required.difference(members)
    if missing:
        raise ValueError("Missing release files: " + ", ".join(map(str, sorted(missing))))

    with ZipFile(output, "x") as archive:
        for path in members:
            file = ROOT / path
            mode = 0o755 if file.stat().st_mode & stat.S_IXUSR else 0o644
            # Use a fixed ZIP timestamp and preserve executable scripts across machines.
            entry = ZipInfo(f"{prefix}/{path.as_posix()}", date_time=(1980, 1, 1, 0, 0, 0))
            entry.create_system = 3
            entry.external_attr = (stat.S_IFREG | mode) << 16
            archive.writestr(entry, file.read_bytes(), compress_type=ZIP_DEFLATED, compresslevel=9)


def package(output, include_android=False):
    if output.exists() or output.is_symlink():
        raise FileExistsError(f"Output directory already exists: {output}")
    output.parent.mkdir(parents=True, exist_ok=True)
    paths = release_files()
    distributions = {
        "Sticker-Fiesta-Server": "Sticker-Fiesta-Server",
        "Sticker-Fiesta-iOS-source": "Sticker-Fiesta-iOS",
    }
    if include_android:
        distributions["Sticker-Fiesta-Android-source"] = "Sticker-Fiesta-Android"

    with TemporaryDirectory(prefix=".sticker-fiesta-", dir=output.parent) as temp:
        staging = Path(temp)
        checksums = []
        for distribution, prefix in distributions.items():
            archive = staging / f"{distribution}.zip"
            write_archive(archive, distribution, prefix, paths)
            digest = hashlib.sha256(archive.read_bytes()).hexdigest()
            checksums.append(f"{digest}  {archive.name}\n")
        (staging / "SHA256SUMS").write_bytes("".join(checksums).encode("ascii"))

        # Claim a new directory exclusively and publish the checksum manifest last.
        output.mkdir()
        for distribution in distributions:
            name = f"{distribution}.zip"
            (staging / name).rename(output / name)
        (staging / "SHA256SUMS").rename(output / "SHA256SUMS")


def main():
    parser = argparse.ArgumentParser(description="Package the current Sticker Fiesta release source.")
    parser.add_argument("output", type=Path, help="A new directory for the source ZIPs and SHA256SUMS.")
    parser.add_argument("--android", action="store_true", help="Include standalone Android build source.")
    args = parser.parse_args()
    output = args.output.absolute()
    try:
        package(output, include_android=args.android)
    except (OSError, RuntimeError, subprocess.CalledProcessError, ValueError) as error:
        parser.exit(1, f"{error}\n")
    print(output)


if __name__ == "__main__":
    main()
