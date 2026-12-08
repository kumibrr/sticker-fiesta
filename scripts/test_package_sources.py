import hashlib
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path
from zipfile import ZipFile


ROOT = Path(__file__).resolve().parents[1]
PACKAGER = ROOT / "scripts" / "package-sources.py"


class PackageSourcesTests(unittest.TestCase):
    def run_packager(self, output, cwd, *options):
        return subprocess.run(
            [sys.executable, str(PACKAGER), str(output), *options],
            cwd=cwd,
            capture_output=True,
            text=True,
        )

    def test_builds_identical_archives_with_release_and_test_inputs(self):
        with tempfile.TemporaryDirectory() as temporary:
            work = Path(temporary)
            first, second = work / "first", work / "second"
            for output in (first, second):
                result = self.run_packager(output, work)
                self.assertEqual(result.returncode, 0, result.stderr)

            expected_members = {
                "Sticker-Fiesta-Server": (
                    "package-lock.json",
                    "src/cli.ts",
                    "test/media-and-archives.test.ts",
                    "assets/privacy/PrivacyPolicy.html",
                    "deploy/compose.yaml",
                    "deploy/compose.whatsapp.yaml",
                    "deploy/Dockerfile",
                    "deploy/Dockerfile.dockerignore",
                    "deploy/Caddyfile",
                    "deploy/whatsapp.caddy",
                    "deploy/whatsapp.env.example",
                    "deploy/server.env.example",
                    "app/src/androidTest/assets/moving-circle.tgs",
                    "app/src/androidTest/assets/moving-circle.webm",
                    "app/src/androidTest/assets/still-circle.tgs",
                ),
                "Sticker-Fiesta-iOS-source": (
                    "ios/Sticker Fiesta.xcodeproj/project.pbxproj",
                    "ios/Sticker Fiesta.xcodeproj/project.xcworkspace/xcshareddata/swiftpm/Package.resolved",
                    "ios/Core/Sources/StickerFiestaCore/WhatsAppStickerArchive.swift",
                    "ios/check-release-settings.py",
                    "ios/StickerFiesta/PrivacyInfo.xcprivacy",
                    "assets/privacy/PrivacyPolicy.html",
                    "assets/release-demo/Fiesta-Tickets.stickerfiesta",
                ),
            }
            checksums = {}
            for stem, members in expected_members.items():
                filename = stem + ".zip"
                data = (first / filename).read_bytes()
                self.assertEqual(data, (second / filename).read_bytes())
                checksums[filename] = hashlib.sha256(data).hexdigest()
                prefix = "Sticker-Fiesta-iOS" if stem.endswith("-source") else stem
                with ZipFile(first / filename) as archive:
                    self.assertIsNone(archive.testzip())
                    for member in members:
                        self.assertEqual(archive.read(f"{prefix}/{member}"), (ROOT / member).read_bytes())
                    if prefix == "Sticker-Fiesta-Server":
                        self.assertTrue(archive.getinfo(f"{prefix}/src/cli.ts").external_attr >> 16 & 0o100)

            manifest = {
                filename: digest
                for digest, filename in (
                    line.split(maxsplit=1) for line in (first / "SHA256SUMS").read_text().splitlines()
                )
            }
            self.assertEqual(manifest, checksums)
            self.assertEqual((first / "SHA256SUMS").read_bytes(), (second / "SHA256SUMS").read_bytes())

    def test_includes_standalone_android_source_on_request(self):
        with tempfile.TemporaryDirectory() as temporary:
            work = Path(temporary)
            output = work / "with-android"
            result = self.run_packager(output, work, "--android")
            self.assertEqual(result.returncode, 0, result.stderr)

            bundle = output / "Sticker-Fiesta-Android-source.zip"
            digest = hashlib.sha256(bundle.read_bytes()).hexdigest()
            self.assertIn(f"{digest}  {bundle.name}\n", (output / "SHA256SUMS").read_text())
            prefix = "Sticker-Fiesta-Android/"
            with ZipFile(bundle) as archive:
                self.assertIsNone(archive.testzip())
                for member in (
                    "gradlew",
                    "gradlew.bat",
                    "gradle/wrapper/gradle-wrapper.jar",
                    "gradle/wrapper/gradle-wrapper.properties",
                    "settings.gradle",
                    "app/build.gradle",
                    "app/CheckReleaseBundle.java",
                    "app/src/main/AndroidManifest.xml",
                    "app/src/main/java/dev/stickerfiesta/stickers/MainActivity.java",
                    "app/src/main/res/values/styles.xml",
                    "app/src/main/assets/licenses/NOTICE.txt",
                    "app/src/test/java/dev/stickerfiesta/stickers/WhatsAppPackClientTest.java",
                    "app/src/androidTest/assets/moving-circle.tgs",
                    "assets/privacy/PrivacyPolicy.html",
                ):
                    self.assertEqual(archive.read(prefix + member), (ROOT / member).read_bytes())
                self.assertTrue(archive.getinfo(prefix + "gradlew").external_attr >> 16 & 0o100)
                self.assertNotIn(prefix + "local.properties", archive.namelist())
                self.assertNotIn(prefix + "app/build/outputs/bundle/release/app-release.aab", archive.namelist())
                self.assertNotIn(prefix + "src/cli.ts", archive.namelist())

    def test_preserves_an_existing_candidate(self):
        with tempfile.TemporaryDirectory() as temporary:
            output = Path(temporary)
            marker = output / "SHA256SUMS"
            marker.write_text("existing release\n")
            result = self.run_packager(output, output.parent)
            self.assertNotEqual(result.returncode, 0)
            self.assertIn("already exists", result.stderr)
            self.assertEqual(marker.read_text(), "existing release\n")


if __name__ == "__main__":
    unittest.main()
