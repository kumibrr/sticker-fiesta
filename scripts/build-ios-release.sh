#!/usr/bin/env bash
set -euo pipefail
umask 077

version=$1
output=$2
: "${RUNNER_TEMP:?Runner scratch directory is required}"
: "${APPLE_TEAM_ID:?Set APPLE_TEAM_ID}"
: "${APPLE_BUNDLE_ID:?Set APPLE_BUNDLE_ID}"
: "${APPLE_MESSAGES_APP_GROUP:?Set APPLE_MESSAGES_APP_GROUP}"
: "${APPLE_DISTRIBUTION_P12_BASE64:?Set APPLE_DISTRIBUTION_P12_BASE64}"
: "${APPLE_DISTRIBUTION_P12_PASSWORD:?Set APPLE_DISTRIBUTION_P12_PASSWORD}"
: "${APPLE_APP_PROFILE_BASE64:?Set APPLE_APP_PROFILE_BASE64}"
: "${APPLE_WIDGET_PROFILE_BASE64:?Set APPLE_WIDGET_PROFILE_BASE64}"
: "${APPLE_MESSAGES_PROFILE_BASE64:?Set APPLE_MESSAGES_PROFILE_BASE64}"
: "${STICKER_FIESTA_IOS_GLITCHTIP_DSN:?Set STICKER_FIESTA_IOS_GLITCHTIP_DSN}"

scratch=$(mktemp -d "$RUNNER_TEMP/sticker-fiesta-ios.XXXXXX")
keychain="$scratch/build.keychain-db"
profiles_dir="$HOME/Library/Developer/Xcode/UserData/Provisioning Profiles"
installed_profiles=()
original_keychains=()
while IFS= read -r line; do
  path=${line#*\"}
  original_keychains+=("${path%\"}")
done < <(security list-keychains -d user)

cleanup() {
  security list-keychains -d user -s ${original_keychains[@]+"${original_keychains[@]}"} || true
  security delete-keychain "$keychain" 2>/dev/null || true
  for profile in ${installed_profiles[@]+"${installed_profiles[@]}"}; do
    rm -f -- "$profile"
  done
  rm -rf -- "$scratch"
}
trap cleanup EXIT

keychain_password=$(openssl rand -hex 32)
security create-keychain -p "$keychain_password" "$keychain"
security set-keychain-settings -l -u -t 21600 "$keychain"
security unlock-keychain -p "$keychain_password" "$keychain"
printf '%s' "$APPLE_DISTRIBUTION_P12_BASE64" | base64 -D > "$scratch/distribution.p12"
security import "$scratch/distribution.p12" -k "$keychain" -P "$APPLE_DISTRIBUTION_P12_PASSWORD" -T /usr/bin/codesign -T /usr/bin/security
security set-key-partition-list -S apple-tool:,apple: -s -k "$keychain_password" "$keychain" >/dev/null
security list-keychains -d user -s "$keychain" ${original_keychains[@]+"${original_keychains[@]}"}

mkdir -p "$profiles_dir"
install_profile() {
  local name=$1 bundle_id=$2 encoded=$3 profile_uuid profile_team application_identifier
  printf '%s' "$encoded" | base64 -D > "$scratch/$name.mobileprovision"
  security cms -D -i "$scratch/$name.mobileprovision" -o "$scratch/$name.plist"
  profile_uuid=$(plutil -extract UUID raw "$scratch/$name.plist")
  profile_team=$(plutil -extract TeamIdentifier.0 raw "$scratch/$name.plist")
  application_identifier=$(plutil -extract Entitlements.application-identifier raw "$scratch/$name.plist")
  if [[ ! "$profile_uuid" =~ ^[[:xdigit:]-]{36}$ ]] ||
     [[ "$profile_team" != "$APPLE_TEAM_ID" || "${application_identifier#*.}" != "$bundle_id" ]]; then
    echo "The $name profile must match team $APPLE_TEAM_ID and bundle $bundle_id." >&2
    exit 1
  fi
  local destination="$profiles_dir/$profile_uuid.mobileprovision"
  if [[ ! -e "$destination" ]]; then
    cp "$scratch/$name.mobileprovision" "$destination"
    installed_profiles+=("$destination")
  elif ! cmp -s "$scratch/$name.mobileprovision" "$destination"; then
    echo "An installed $name profile has the same UUID but different contents." >&2
    exit 1
  fi
  RELEASE_PROFILE_UUID=$profile_uuid
}

install_profile app "$APPLE_BUNDLE_ID" "$APPLE_APP_PROFILE_BASE64"
app_profile=$RELEASE_PROFILE_UUID
install_profile widget "$APPLE_BUNDLE_ID.ImportWidget" "$APPLE_WIDGET_PROFILE_BASE64"
widget_profile=$RELEASE_PROFILE_UUID
install_profile messages "$APPLE_BUNDLE_ID.Messages" "$APPLE_MESSAGES_PROFILE_BASE64"
messages_profile=$RELEASE_PROFILE_UUID

if [[ "$STICKER_FIESTA_IOS_GLITCHTIP_DSN" != https://* ]]; then
  echo "The iOS GlitchTip DSN must use HTTPS." >&2
  exit 1
fi

cat > "$scratch/Release.xcconfig" <<EOF
CODE_SIGN_STYLE = Manual
CODE_SIGN_IDENTITY = Apple Distribution
DEVELOPMENT_TEAM = $APPLE_TEAM_ID
MARKETING_VERSION = $version
STICKER_FIESTA_BUNDLE_IDENTIFIER = $APPLE_BUNDLE_ID
STICKER_FIESTA_MESSAGES_APP_GROUP = $APPLE_MESSAGES_APP_GROUP
STICKER_FIESTA_MESSAGES_ENTITLEMENTS = Shared/MessagesAppGroup.entitlements
STICKER_FIESTA_APP_PROFILE = $app_profile
STICKER_FIESTA_WIDGET_PROFILE = $widget_profile
STICKER_FIESTA_MESSAGES_PROFILE = $messages_profile
EOF
printf 'STICKER_FIESTA_IOS_GLITCHTIP_DSN = https:/$()/%s\n' \
  "${STICKER_FIESTA_IOS_GLITCHTIP_DSN#https://}" >> "$scratch/Release.xcconfig"

python3 - "$scratch/ExportOptions.plist" "$app_profile" "$widget_profile" "$messages_profile" <<'PY'
import os
import plistlib
import sys

path, app_profile, widget_profile, messages_profile = sys.argv[1:]
bundle_id = os.environ["APPLE_BUNDLE_ID"]
with open(path, "wb") as file:
    plistlib.dump({
        "method": "app-store-connect",
        "destination": "export",
        "signingStyle": "manual",
        "signingCertificate": "Apple Distribution",
        "teamID": os.environ["APPLE_TEAM_ID"],
        "manageAppVersionAndBuildNumber": False,
        "provisioningProfiles": {
            bundle_id: app_profile,
            f"{bundle_id}.ImportWidget": widget_profile,
            f"{bundle_id}.Messages": messages_profile,
        },
    }, file)
PY

python3 ios/check-release-settings.py --xcconfig "$scratch/Release.xcconfig"
xcodebuild -project 'ios/Sticker Fiesta.xcodeproj' -scheme 'Sticker Fiesta' \
  -configuration Release -destination 'generic/platform=iOS' \
  -xcconfig "$scratch/Release.xcconfig" -archivePath "$scratch/StickerFiesta.xcarchive" archive
python3 ios/check-release-settings.py --archive "$scratch/StickerFiesta.xcarchive"
xcodebuild -exportArchive -archivePath "$scratch/StickerFiesta.xcarchive" \
  -exportOptionsPlist "$scratch/ExportOptions.plist" -exportPath "$scratch/export"

ipa=("$scratch/export/"*.ipa)
if [[ ${#ipa[@]} -ne 1 || ! -f "${ipa[0]}" ]]; then
  echo "Expected exactly one exported iOS IPA." >&2
  exit 1
fi
mkdir -p "$(dirname "$output")"
mv "${ipa[0]}" "$output"
