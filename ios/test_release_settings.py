import contextlib
import io
import json
import plistlib
import runpy
import subprocess
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch


IOS_DIR = Path(__file__).resolve().parent
preflight = runpy.run_path(str(IOS_DIR / "check-release-settings.py"))
APP, WIDGET, MESSAGES = (preflight[name] for name in ("APP", "WIDGET", "MESSAGES"))
GROUP = "group.example.stickerfiesta"
GROUP_KEY = "StickerFiestaMessagesAppGroup"


class ReleaseSettingsTests(unittest.TestCase):
    def setUp(self):
        scratch = tempfile.TemporaryDirectory()
        self.addCleanup(scratch.cleanup)
        self.plist_path = Path(scratch.name) / "Messages Info.plist"
        self.settings = {}
        for target, suffix in ((APP, ""), (WIDGET, ".ImportWidget"), (MESSAGES, ".Messages")):
            self.settings[target] = {
                "CODE_SIGNING_ALLOWED": "YES",
                "DEVELOPMENT_TEAM": "TEST123456",
                "PRODUCT_BUNDLE_IDENTIFIER": "example.stickerfiesta" + suffix,
                "SDK_NAME": "iphoneos26.0",
                "SRCROOT": str(IOS_DIR),
            }
        for target, source in ((APP, "StickerFiesta"), (MESSAGES, "StickerFiestaMessages")):
            self.settings[target].update({
                "CODE_SIGN_ENTITLEMENTS": "Shared/MessagesAppGroup.entitlements",
                "INFOPLIST_FILE": f"{source}/Info.plist",
                "INFOPLIST_EXPAND_BUILD_SETTINGS": "YES",
                "STICKER_FIESTA_MESSAGES_APP_GROUP": GROUP,
            })

    def check(self):
        # Xcode can list the same application target twice for an all-targets query.
        rows = [{"target": target, "buildSettings": values} for target, values in self.settings.items()]
        rows.append(rows[0])
        return preflight["check_release_settings"](preflight["resolved_targets"](rows))

    def test_project_plists_use_the_configured_group(self):
        self.assertEqual(self.check(), [])

    def test_requires_a_supported_iphoneos_sdk_in_resolved_settings(self):
        for sdk in ("iphoneos18.6", "iphonesimulator27.0", "iphoneos", ""):
            with self.subTest(sdk=sdk):
                self.settings[WIDGET]["SDK_NAME"] = sdk
                self.assertEqual(len(self.check()), 1)
                self.assertIn(f"{WIDGET}: use the iOS 26 SDK or later", self.check()[0])
        self.settings[WIDGET]["SDK_NAME"] = "iphoneos27.1"
        self.assertEqual(self.check(), [])

    def test_literal_group_is_valid_without_build_setting_expansion(self):
        self.plist_path.write_bytes(plistlib.dumps({GROUP_KEY: GROUP}))
        self.settings[MESSAGES]["INFOPLIST_FILE"] = str(self.plist_path)
        self.settings[MESSAGES]["INFOPLIST_EXPAND_BUILD_SETTINGS"] = "NO"
        self.assertEqual(self.check(), [])

    def test_missing_or_different_bundle_group_fails_preflight(self):
        self.settings[MESSAGES]["INFOPLIST_FILE"] = str(self.plist_path)
        for plist in ({}, {GROUP_KEY: "group.example.other"}):
            with self.subTest(plist=plist):
                self.plist_path.write_bytes(plistlib.dumps(plist))
                error = "\n".join(self.check())
                self.assertIn(MESSAGES, error)
                self.assertIn(GROUP_KEY, error)

    def test_unexpanded_app_group_setting_fails_preflight(self):
        self.settings[APP]["INFOPLIST_EXPAND_BUILD_SETTINGS"] = "NO"
        error = "\n".join(self.check())
        self.assertIn(APP, error)
        self.assertIn("INFOPLIST_EXPAND_BUILD_SETTINGS", error)

    def test_malformed_info_plist_reports_the_affected_target(self):
        self.settings[MESSAGES]["INFOPLIST_FILE"] = str(self.plist_path)
        self.plist_path.write_bytes(b'<?xml version="1.0"?><plist><dict>')
        self.assertEqual(self.check(), [f"{MESSAGES}: could not read INFOPLIST_FILE for the Messages App Group."])

    def test_unconfigured_release_reports_signing_and_app_group(self):
        for values in self.settings.values():
            values.pop("DEVELOPMENT_TEAM")
            values.pop("STICKER_FIESTA_MESSAGES_APP_GROUP", None)
        errors = self.check()
        self.assertEqual(len(errors), 5)
        self.assertEqual(sum("development team" in error for error in errors), 3)
        self.assertEqual(sum("registered iOS App Group" in error for error in errors), 2)

    def test_preflight_forwards_local_config_and_pinned_cache_to_xcode(self):
        root = self.plist_path.parent
        config = root / "Release Signing.xcconfig"
        config.write_text("DEVELOPMENT_TEAM = TEST123456\n")
        cache = root / "Pinned Packages"
        cache.mkdir()
        rows = [{"target": target, "buildSettings": values} for target, values in self.settings.items()]
        completed = subprocess.CompletedProcess("xcodebuild", 0, stdout=json.dumps(rows))
        arguments = ["check-release-settings.py", "--xcconfig", str(config), "--package-cache", str(cache)]
        with patch("sys.argv", arguments), patch("subprocess.run", return_value=completed) as command:
            with contextlib.redirect_stdout(io.StringIO()):
                self.assertEqual(preflight["main"](), 0)
        invocation = command.call_args.args[0]
        self.assertEqual(invocation[invocation.index("-xcconfig") + 1], str(config.resolve()))
        self.assertEqual(invocation[invocation.index("-clonedSourcePackagesDirPath") + 1], str(cache.resolve()))

    def test_archive_check_rejects_build_configuration_override(self):
        arguments = ["check-release-settings.py", "--archive", "release.xcarchive", "--xcconfig", "override.xcconfig"]
        output = io.StringIO()
        with patch("sys.argv", arguments), contextlib.redirect_stderr(output):
            with self.assertRaises(SystemExit) as result:
                preflight["main"]()
        self.assertEqual(result.exception.code, 2)
        self.assertIn("--xcconfig is only used for Xcode build settings", output.getvalue())


class ReleaseArchiveTests(unittest.TestCase):
    def setUp(self):
        scratch = tempfile.TemporaryDirectory()
        self.addCleanup(scratch.cleanup)
        self.archive = Path(scratch.name) / "Sticker Fiesta.xcarchive"
        self.app = self.archive / "Products/Applications/Sticker Fiesta.app"
        self.widget = self.app / "PlugIns/StickerFiestaImportWidget.appex"
        self.messages = self.app / "PlugIns/StickerFiestaMessages.appex"
        self.identifiers = {
            self.app: "example.stickerfiesta",
            self.widget: "example.stickerfiesta.ImportWidget",
            self.messages: "example.stickerfiesta.Messages",
        }
        self.entitlements = {}
        for bundle, identifier in self.identifiers.items():
            bundle.mkdir(parents=True, exist_ok=True)
            info = {
                "CFBundleIdentifier": identifier,
                "CFBundleSupportedPlatforms": ["iPhoneOS"],
                "CFBundleShortVersionString": "1.0.1",
                "CFBundleVersion": "2",
                "DTSDKName": "iphoneos26.0",
            }
            if bundle == self.app:
                info = plistlib.loads((IOS_DIR / "StickerFiesta/Info.plist").read_bytes()) | info
            else:
                info["NSExtension"] = {"NSExtensionPointIdentifier": (
                    "com.apple.widgetkit-extension" if bundle == self.widget else "com.apple.message-payload-provider"
                )}
            if bundle == self.messages:
                info = plistlib.loads((IOS_DIR / "StickerFiestaMessages/Info.plist").read_bytes()) | info
            entitlements = {"com.apple.developer.team-identifier": "TEST123456"}
            if bundle != self.widget:
                info[GROUP_KEY] = GROUP
                entitlements["com.apple.security.application-groups"] = [GROUP]
            self.entitlements[bundle] = entitlements
            (bundle / "Info.plist").write_bytes(plistlib.dumps(info))
        self.manifest = self.app / "PrivacyInfo.xcprivacy"
        self.manifest.write_bytes((IOS_DIR / "StickerFiesta/PrivacyInfo.xcprivacy").read_bytes())
        self.policy = self.app / "PrivacyPolicy.html"
        self.policy.write_bytes((IOS_DIR.parent / "assets/privacy/PrivacyPolicy.html").read_bytes())
        self.signature_valid = True

    def codesign(self, command, **kwargs):
        self.assertEqual(command[0], "codesign")
        if command[1] == "--verify":
            self.assertEqual(command[2:], ["--deep", "--strict", str(self.app)])
            if not self.signature_valid:
                raise subprocess.CalledProcessError(1, command)
            return subprocess.CompletedProcess(command, 0, stdout=b"")
        self.assertEqual(command[1:-1], ["--display", "--entitlements", "-", "--xml"])
        return subprocess.CompletedProcess(command, 0, stdout=plistlib.dumps(self.entitlements[Path(command[-1])]))

    def check(self):
        with patch("subprocess.run", side_effect=self.codesign):
            return preflight["check_archive"](self.archive)

    def change_info(self, bundle, **fields):
        plist = bundle / "Info.plist"
        plist.write_bytes(plistlib.dumps(plistlib.loads(plist.read_bytes()) | fields))

    def test_accepts_complete_signed_ios_archive(self):
        self.assertEqual(self.check(), [])

    def test_rejects_missing_drawer_contexts_and_static_provider(self):
        self.change_info(self.messages, MSSupportedPresentationContexts=[], LSApplicationIsStickerProvider=True)
        errors = self.check()
        self.assertTrue(any("plist root" in error for error in errors))
        self.assertTrue(any("static sticker provider" in error for error in errors))

    def test_requires_whatsapp_query_and_live_activity_resume_schemes(self):
        self.change_info(self.app, LSApplicationQueriesSchemes="whatsapp", CFBundleURLTypes=[])
        errors = self.check()
        self.assertEqual(len(errors), 2)
        self.assertIn("LSApplicationQueriesSchemes", errors[0])
        self.assertIn("CFBundleURLTypes", errors[1])

    def test_requires_pack_types_and_their_filename_extensions(self):
        self.change_info(
            self.app,
            CFBundleDocumentTypes=[
                {"LSItemContentTypes": ["dev.stickerfiesta.stickers.pack"]},
                {"LSItemContentTypes": ["public.zip-archive"], "CFBundleTypeRole": "Viewer", "LSHandlerRank": "Alternate"},
            ],
            UTExportedTypeDeclarations=[{
                "UTTypeIdentifier": "dev.stickerfiesta.stickers.pack",
                "UTTypeTagSpecification": {"public.filename-extension": "zip"},
            }],
        )
        errors = self.check()
        self.assertEqual(len(errors), 2)
        self.assertIn(".stickerfiesta", errors[0])
        self.assertIn(".wastickers", errors[1])

    def test_requires_an_alternate_zip_document_viewer(self):
        types = plistlib.loads((self.app / "Info.plist").read_bytes())["CFBundleDocumentTypes"]
        handlers = [entry for entry in types if "public.zip-archive" not in entry["LSItemContentTypes"]]
        self.change_info(self.app, CFBundleDocumentTypes=handlers)
        self.assertIn("ZIP", "\n".join(self.check()))
        self.change_info(self.app, CFBundleDocumentTypes=handlers + [
            {"LSItemContentTypes": ["public.zip-archive"], "CFBundleTypeRole": "Viewer", "LSHandlerRank": "Owner"},
        ])
        self.assertIn("Alternate", "\n".join(self.check()))

    def test_requires_supported_device_sdk_metadata_for_each_archived_bundle(self):
        self.change_info(self.app, DTSDKName="iphoneos27.1")
        self.change_info(self.widget, DTSDKName="iphoneos18.6")
        self.change_info(self.messages, DTSDKName="iphonesimulator27.1")
        errors = self.check()
        self.assertEqual(len(errors), 2)
        self.assertIn(f"{WIDGET}: use the iOS 26 SDK or later", errors[0])
        self.assertIn(f"{MESSAGES}: use the iOS 26 SDK or later", errors[1])

    def test_rejects_missing_extension_and_privacy_manifest(self):
        (self.widget / "Info.plist").unlink()
        self.widget.rmdir()
        self.manifest.unlink()
        errors = "\n".join(self.check())
        self.assertIn(WIDGET, errors)
        self.assertIn("PrivacyInfo.xcprivacy", errors)

    def test_requires_the_current_bundled_privacy_manifest(self):
        manifest = plistlib.loads(self.manifest.read_bytes())
        manifest["NSPrivacyCollectedDataTypes"] = []
        self.manifest.write_bytes(plistlib.dumps(manifest))
        self.assertIn("must contain the current PrivacyInfo.xcprivacy", "\n".join(self.check()))

    def test_requires_the_current_bundled_privacy_policy(self):
        self.policy.write_text("Old privacy policy")
        self.assertIn("PrivacyPolicy.html", "\n".join(self.check()))
        self.policy.unlink()
        self.assertIn("PrivacyPolicy.html", "\n".join(self.check()))

    def test_rejects_simulator_and_extension_version_mismatch(self):
        self.change_info(self.app, CFBundleSupportedPlatforms=["iPhoneSimulator"])
        self.change_info(self.messages, CFBundleVersion="1")
        errors = "\n".join(self.check())
        self.assertIn("iPhoneOS", errors)
        self.assertIn("CFBundleVersion", errors)

    def test_rejects_signed_app_group_mismatch_and_unresolved_group(self):
        self.entitlements[self.messages]["com.apple.security.application-groups"] = ["group.example.other"]
        self.assertIn("signed App Group", "\n".join(self.check()))
        self.change_info(self.app, **{GROUP_KEY: "$(STICKER_FIESTA_MESSAGES_APP_GROUP)"})
        self.assertIn(GROUP_KEY, "\n".join(self.check()))

    def test_rejects_inconsistent_signing_team_and_failed_verification(self):
        self.entitlements[self.widget]["com.apple.developer.team-identifier"] = "OTHER12345"
        self.assertIn("same team", "\n".join(self.check()))
        self.signature_valid = False
        self.assertIn("Signature verification", "\n".join(self.check()))


if __name__ == "__main__":
    unittest.main()
