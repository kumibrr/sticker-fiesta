import argparse
import json
import plistlib
from pathlib import Path
import re
import subprocess
import sys
from xml.parsers.expat import ExpatError


IOS_DIR = Path(__file__).resolve().parent
APP = "Sticker Fiesta"
WIDGET = "StickerFiestaImportWidget"
MESSAGES = "StickerFiestaMessages"
APP_GROUP_SETTING = "STICKER_FIESTA_MESSAGES_APP_GROUP"
APP_GROUP_PLIST_KEY = "StickerFiestaMessagesAppGroup"
APP_GROUP_REFERENCES = (f"$({APP_GROUP_SETTING})", f"${{{APP_GROUP_SETTING}}}")
SIGNED_APP_GROUPS = "com.apple.security.application-groups"
SIGNED_TEAM = "com.apple.developer.team-identifier"
EXTENSION_POINTS = {
    WIDGET: "com.apple.widgetkit-extension",
    MESSAGES: "com.apple.message-payload-provider",
}
VERSION_KEYS = ("CFBundleShortVersionString", "CFBundleVersion")
MIN_STORE_SDK_MAJOR = 26
CHECKED_SETTINGS = (
    "CODE_SIGNING_ALLOWED", "DEVELOPMENT_TEAM", "PRODUCT_BUNDLE_IDENTIFIER",
    APP_GROUP_SETTING, "CODE_SIGN_ENTITLEMENTS", "SRCROOT",
    "INFOPLIST_FILE", "INFOPLIST_EXPAND_BUILD_SETTINGS", "SDK_NAME",
)


def resolved_targets(rows):
    settings = {}
    for row in rows:
        target = row["target"]
        if target not in (APP, WIDGET, MESSAGES):
            continue
        values = row["buildSettings"]
        config = {name: values[name] for name in CHECKED_SETTINGS if name in values}
        if target in settings and settings[target] != config:
            raise ValueError(f"Xcode returned conflicting Release settings for {target}.")
        settings[target] = config
    return settings


def read_plist(path):
    try:
        with path.open("rb") as file:
            value = plistlib.load(file)
    except (OSError, ValueError, plistlib.InvalidFileException, ExpatError):
        return None
    return value if isinstance(value, dict) else None


def load_plist(config, setting):
    filename = config.get(setting)
    if not filename:
        return None
    return read_plist(Path(config.get("SRCROOT", IOS_DIR)) / filename)


def check_device_sdk(target, field, value):
    sdk = value if isinstance(value, str) else ""
    match = re.fullmatch(r"iphoneos([0-9]{1,3})(?:\.[0-9]+){0,2}", sdk)
    if match is not None and int(match[1]) >= MIN_STORE_SDK_MAJOR:
        return []
    return [f"{target}: use the iOS {MIN_STORE_SDK_MAJOR} SDK or later "
            f"({field}: {sdk or 'missing'})."]


def check_release_settings(settings):
    errors = []
    teams = set()
    bundle_ids = {}
    app_groups = {}

    for target in (APP, WIDGET, MESSAGES):
        config = settings.get(target)
        if config is None:
            errors.append(f"{target}: missing from Xcode's build settings.")
            continue

        errors.extend(check_device_sdk(target, "SDK_NAME", config.get("SDK_NAME")))
        if config.get("CODE_SIGNING_ALLOWED") != "YES":
            errors.append(f"{target}: enable code signing for the device build.")
        team = config.get("DEVELOPMENT_TEAM", "").strip()
        if not team:
            errors.append(f"{target}: select a development team under Signing & Capabilities.")
        else:
            teams.add(team)

        bundle_id = config.get("PRODUCT_BUNDLE_IDENTIFIER", "").strip()
        if not bundle_id or "$(" in bundle_id:
            errors.append(f"{target}: set a resolved product bundle identifier.")
        else:
            bundle_ids[target] = bundle_id

        if target == WIDGET:
            continue
        group = config.get(APP_GROUP_SETTING, "").strip()
        if not group.startswith("group.") or len(group) == len("group.") or "$(" in group:
            errors.append(f"{target}: set {APP_GROUP_SETTING} to the registered iOS App Group.")
            continue
        app_groups[target] = group

        info = load_plist(config, "INFOPLIST_FILE")
        if info is None:
            errors.append(f"{target}: could not read INFOPLIST_FILE for the Messages App Group.")
        else:
            runtime_group = info.get(APP_GROUP_PLIST_KEY)
            if runtime_group in APP_GROUP_REFERENCES:
                if config.get("INFOPLIST_EXPAND_BUILD_SETTINGS", "YES") != "YES":
                    errors.append(f"{target}: enable INFOPLIST_EXPAND_BUILD_SETTINGS to resolve {APP_GROUP_PLIST_KEY}.")
            elif runtime_group != group:
                errors.append(f"{target}: {APP_GROUP_PLIST_KEY} in Info.plist must match {APP_GROUP_SETTING}.")

        if not config.get("CODE_SIGN_ENTITLEMENTS"):
            errors.append(f"{target}: set STICKER_FIESTA_MESSAGES_ENTITLEMENTS for Release.")
            continue
        entitlements = load_plist(config, "CODE_SIGN_ENTITLEMENTS")
        if entitlements is None:
            errors.append(f"{target}: could not read CODE_SIGN_ENTITLEMENTS.")
            continue
        groups = entitlements.get(SIGNED_APP_GROUPS, [])
        if not isinstance(groups, list) or not any(item in (group, *APP_GROUP_REFERENCES) for item in groups):
            errors.append(f"{target}: its entitlements must include the configured Messages App Group.")

    if len(teams) > 1:
        errors.append("Use the same development team for all three targets.")
    if len(set(bundle_ids.values())) != len(bundle_ids):
        errors.append("Use a unique bundle identifier for each target.")
    if APP in bundle_ids:
        for target in (WIDGET, MESSAGES):
            if target in bundle_ids and not bundle_ids[target].startswith(bundle_ids[APP] + "."):
                errors.append(f"{target}: its bundle identifier must start with the app's bundle identifier.")
    if len(set(app_groups.values())) > 1:
        errors.append("Use the same Messages App Group for the app and the Messages extension.")
    return errors


def plist_array(value):
    return value if isinstance(value, list) else []


def app_handoff_errors(info):
    errors = []
    if "whatsapp" not in plist_array(info.get("LSApplicationQueriesSchemes")):
        errors.append(f"{APP}: LSApplicationQueriesSchemes must include whatsapp for the WhatsApp handoff.")
    if not any(
        "stickerfiesta" in plist_array(entry.get("CFBundleURLSchemes"))
        for entry in plist_array(info.get("CFBundleURLTypes")) if isinstance(entry, dict)
    ):
        errors.append(f"{APP}: CFBundleURLTypes must register stickerfiesta for Live Activity resume links.")

    document_entries = [
        entry for entry in plist_array(info.get("CFBundleDocumentTypes")) if isinstance(entry, dict)
    ]
    document_types = [
        identifier
        for entry in document_entries
        for identifier in plist_array(entry.get("LSItemContentTypes"))
    ]
    for extension, identifier, key in (
        ("stickerfiesta", "dev.stickerfiesta.stickers.pack", "UTExportedTypeDeclarations"),
        ("wastickers", "dev.stickerfiesta.stickers.wastickers", "UTImportedTypeDeclarations"),
    ):
        declaration = next((
            entry for entry in plist_array(info.get(key))
            if isinstance(entry, dict) and entry.get("UTTypeIdentifier") == identifier
        ), {})
        tags = declaration.get("UTTypeTagSpecification")
        filename = tags.get("public.filename-extension") if isinstance(tags, dict) else None
        extensions = [filename] if isinstance(filename, str) else plist_array(filename)
        if identifier not in document_types or extension not in extensions:
            errors.append(f"{APP}: register .{extension} in CFBundleDocumentTypes and {key}.")
    zip_handlers = [
        entry for entry in document_entries if "public.zip-archive" in plist_array(entry.get("LSItemContentTypes"))
    ]
    if not zip_handlers or any(
        entry.get("CFBundleTypeRole") != "Viewer" or entry.get("LSHandlerRank") != "Alternate"
        for entry in zip_handlers
    ):
        errors.append(f"{APP}: register ZIP archives as an Alternate document Viewer.")
    return errors


def check_archive(archive):
    apps = [path for path in (archive / "Products/Applications").glob("*.app") if path.is_dir()]
    if len(apps) != 1:
        return ["Expected one iOS app in the archive's Products/Applications directory."]
    app = apps[0]
    bundles = {APP: app, **{name: app / "PlugIns" / f"{name}.appex" for name in EXTENSION_POINTS}}
    info = {target: read_plist(bundle / "Info.plist") for target, bundle in bundles.items()}
    errors = []
    identifiers = {}
    for target, plist in info.items():
        if plist is None:
            errors.append(f"{target}: the archive is missing a readable bundle Info.plist.")
            continue
        platforms = plist.get("CFBundleSupportedPlatforms")
        if not isinstance(platforms, list) or "iPhoneOS" not in platforms:
            errors.append(f"{target}: expected an iPhoneOS device bundle.")
        errors.extend(check_device_sdk(target, "DTSDKName", plist.get("DTSDKName")))
        identifier = plist.get("CFBundleIdentifier")
        if not isinstance(identifier, str) or not identifier.strip() or "$" in identifier:
            errors.append(f"{target}: missing a resolved CFBundleIdentifier in the archive.")
        else:
            identifiers[target] = identifier
        if target != APP:
            extension = plist.get("NSExtension")
            if not isinstance(extension, dict) or extension.get("NSExtensionPointIdentifier") != EXTENSION_POINTS[target]:
                errors.append(f"{target}: unexpected extension point in the archive.")
        if target == MESSAGES:
            contexts = plist.get("MSSupportedPresentationContexts")
            if not isinstance(contexts, list) or sorted(map(str, contexts)) != [
                "MSMessagesAppPresentationContextMedia",
                "MSMessagesAppPresentationContextMessages",
            ]:
                errors.append(f"{target}: declare both presentation contexts at the plist root.")
            if plist.get("LSApplicationIsStickerProvider"):
                errors.append(f"{target}: the dynamic extension cannot use the static sticker provider flag.")

    if len(set(identifiers.values())) != len(identifiers):
        errors.append("The archived app and extensions must have unique bundle identifiers.")
    if APP in identifiers:
        for target in EXTENSION_POINTS:
            if target in identifiers and not identifiers[target].startswith(identifiers[APP] + "."):
                errors.append(f"{target}: the archived bundle identifier must start with the app's identifier.")

    group = None
    if info[APP] is not None:
        for key in VERSION_KEYS:
            version = info[APP].get(key)
            if not isinstance(version, str) or not version.strip() or "$" in version:
                errors.append(f"{APP}: missing a resolved {key} in the archive.")
            else:
                for target in EXTENSION_POINTS:
                    if info[target] is not None and info[target].get(key) != version:
                        errors.append(f"{target}: {key} must match the archived app.")
        if info[APP].get("NSSupportsLiveActivities") is not True:
            errors.append(f"{APP}: NSSupportsLiveActivities must be enabled in the archived app.")
        errors.extend(app_handoff_errors(info[APP]))
        group = info[APP].get(APP_GROUP_PLIST_KEY)
        if not isinstance(group, str) or not group.startswith("group.") or len(group) == len("group.") or "$" in group:
            errors.append(f"{APP}: {APP_GROUP_PLIST_KEY} must resolve to the registered App Group.")
        elif info[MESSAGES] is not None and info[MESSAGES].get(APP_GROUP_PLIST_KEY) != group:
            errors.append(f"{MESSAGES}: {APP_GROUP_PLIST_KEY} must match the archived app.")

    manifest = read_plist(app / "PrivacyInfo.xcprivacy")
    if manifest is None:
        errors.append(f"{APP}: the archive is missing a readable PrivacyInfo.xcprivacy.")
    elif manifest != read_plist(IOS_DIR / "StickerFiesta/PrivacyInfo.xcprivacy"):
        errors.append(f"{APP}: the archive must contain the current PrivacyInfo.xcprivacy.")
    source_policy = IOS_DIR.parent / "assets/privacy/PrivacyPolicy.html"
    try:
        policy_matches = (app / source_policy.name).read_bytes() == source_policy.read_bytes()
    except OSError:
        policy_matches = False
    if not policy_matches:
        errors.append(f"{APP}: the archive must contain the current {source_policy.name}.")
    if errors:
        return errors
    return check_archive_signatures(bundles, group)


def check_archive_signatures(bundles, group):
    try:
        subprocess.run(["codesign", "--verify", "--deep", "--strict", str(bundles[APP])],
                       check=True, capture_output=True)
    except FileNotFoundError:
        return ["Archive signature verification requires codesign on macOS."]
    except (OSError, subprocess.CalledProcessError):
        return ["Signature verification failed for the archived app or its embedded code."]

    errors = []
    teams = set()
    for target, bundle in bundles.items():
        try:
            signed = subprocess.run(["codesign", "--display", "--entitlements", "-", "--xml", str(bundle)],
                                    check=True, capture_output=True)
            entitlements = plistlib.loads(signed.stdout)
            if not isinstance(entitlements, dict):
                raise ValueError("Invalid signed entitlements")
        except (OSError, subprocess.CalledProcessError, ValueError, plistlib.InvalidFileException, ExpatError):
            errors.append(f"{target}: could not read entitlements from its code signature.")
            continue
        team = entitlements.get(SIGNED_TEAM)
        if isinstance(team, str) and team.strip():
            teams.add(team)
        else:
            errors.append(f"{target}: its code signature is missing a team identifier.")
        if target in (APP, MESSAGES):
            groups = entitlements.get(SIGNED_APP_GROUPS)
            if not isinstance(groups, list) or group not in groups:
                errors.append(f"{target}: the signed App Group must include the group from Info.plist.")
    if len(teams) > 1:
        errors.append("The archived app and extensions must be signed by the same team.")
    return errors


def main():
    parser = argparse.ArgumentParser(description="Check Sticker Fiesta's iOS Release settings or finished archive.")
    options = parser.add_mutually_exclusive_group()
    options.add_argument("--package-cache", type=Path, help="path to a prepared Xcode SourcePackages directory")
    options.add_argument("--archive", type=Path, help="check a signed iPhoneOS .xcarchive")
    parser.add_argument("--xcconfig", type=Path, help="apply the local Xcode configuration used for archive builds")
    args = parser.parse_args()
    if args.xcconfig and args.archive:
        parser.error("--xcconfig is only used for Xcode build settings")
    if args.xcconfig and not args.xcconfig.is_file():
        parser.error(f"Xcode configuration file does not exist: {args.xcconfig}")
    if args.archive:
        errors = check_archive(args.archive)
        if errors:
            for error in errors:
                print(error, file=sys.stderr)
            return 1
        print("The archived iOS SDK, app, embedded extensions, privacy files, and signatures passed verification.")
        return 0

    command = [
        "xcodebuild", "-project", str(IOS_DIR / "Sticker Fiesta.xcodeproj"),
        "-alltargets", "-configuration", "Release", "-sdk", "iphoneos",
        "-showBuildSettings", "-json",
    ]
    if args.xcconfig:
        command.extend(["-xcconfig", str(args.xcconfig.resolve())])
    if args.package_cache:
        command.extend([
            "-clonedSourcePackagesDirPath", str(args.package_cache.resolve()),
            "-onlyUsePackageVersionsFromResolvedFile", "-skipPackageUpdates", "-disablePackageRepositoryCache",
        ])
    try:
        result = subprocess.run(command, check=True, stdout=subprocess.PIPE, text=True)
        settings = resolved_targets(json.loads(result.stdout))
    except (OSError, subprocess.CalledProcessError, ValueError, TypeError, KeyError) as error:
        print(f"Could not read Xcode's Release build settings: {error}", file=sys.stderr)
        return 2

    errors = check_release_settings(settings)
    if errors:
        for error in errors:
            print(error, file=sys.stderr)
        return 1
    print("The Release SDK, signing settings, and Messages App Group passed preflight. Xcode will verify signing during archive.")
    return 0


if __name__ == "__main__":
    sys.exit(main())
