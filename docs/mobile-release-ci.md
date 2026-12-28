# Mobile releases from GitHub

Publish a GitHub Release from the intended commit with a tag such as `v1.0.2`. The tag sets the app version. Before tagging, increase iOS's Release `CURRENT_PROJECT_VERSION` in the Xcode project to a number greater than the builds already uploaded to App Store Connect. When enabling Android releases, also increase `versionCode` in [app/build.gradle](../app/build.gradle) above the last upload to Google Play.

iOS release CI uses GitHub's Xcode 27 runner and checks for the iOS 27 SDK or later before building. The app still supports iOS 17 and later. [Apple submission requirements](https://developer.apple.com/app-store/submitting/)

The workflow builds and verifies a signed iOS `.ipa`, attaches it to the GitHub Release, and uploads it to App Store Connect for TestFlight processing. Android releases are off by default. Set `RELEASE_ANDROID=true` to also build and attach an `.aab` and upload it as a draft on Google Play's internal track. Set `GOOGLE_PLAY_RELEASE_STATUS=completed` to make accepted releases available to internal testers. Store review and public rollout are separate steps. [Mobile Release workflow](../.github/workflows/mobile-release.yml)

## GitHub Actions secrets

Add these under **Settings → Secrets and variables → Actions → Secrets**. The first six entries are only needed when Android releases are enabled. Base64 fields take the entire encoded file as one line. For example, run `base64 < upload.jks | tr -d '\n'` and put its output in the keystore secret.

| Secret | Value |
|---|---|
| `STICKER_FIESTA_ANDROID_KEYSTORE_BASE64` | Base64-encoded Play upload keystore |
| `STICKER_FIESTA_ANDROID_STORE_PASSWORD` | Keystore password |
| `STICKER_FIESTA_ANDROID_KEY_ALIAS` | Upload key alias |
| `STICKER_FIESTA_ANDROID_KEY_PASSWORD` | Upload key password |
| `STICKER_FIESTA_ANDROID_GLITCHTIP_DSN` | Android GlitchTip project DSN |
| `GOOGLE_PLAY_SERVICE_ACCOUNT_JSON` | Raw service account credentials JSON, with access to release builds on the app's testing tracks |
| `APPLE_DISTRIBUTION_P12_BASE64` | Base64-encoded Apple Distribution certificate and private key exported as a `.p12` |
| `APPLE_DISTRIBUTION_P12_PASSWORD` | Password for the `.p12` export |
| `APPLE_APP_PROFILE_BASE64` | Base64-encoded App Store provisioning profile for the main iOS app |
| `APPLE_WIDGET_PROFILE_BASE64` | Base64-encoded App Store provisioning profile for the Import Widget |
| `APPLE_MESSAGES_PROFILE_BASE64` | Base64-encoded App Store provisioning profile for the Messages extension |
| `STICKER_FIESTA_IOS_GLITCHTIP_DSN` | iOS GlitchTip project DSN, using its original `https://` scheme |
| `APPLE_API_KEY_ID` | App Store Connect team API key ID |
| `APPLE_API_ISSUER_ID` | Issuer ID for the App Store Connect API key |
| `APPLE_API_PRIVATE_KEY` | Entire contents of the team's App Store Connect `.p8` key, including the header and footer |

Use the upload certificate from the Play Console app for `com.kumibrr.stickerfiesta`. Create the app and grant the service account access in Play Console before the first CI run. Google Play may require the first bundle upload through the console. For Apple, set up the app record and all three App IDs. Use one Apple Distribution certificate for the three profiles and enable the same App Group on the main app and Messages profiles. [Play Developer API setup](https://developers.google.com/android-publisher/getting_started) · [Apple signing setup](app-store-release.md) · [App Store Connect upload](https://developer.apple.com/help/app-store-connect/manage-builds/upload-builds/)

## GitHub Actions variables

Add these in the **Variables** tab on the same settings page.

| Variable | Value |
|---|---|
| `ANDROID_UPLOAD_CERT_SHA256` | SHA-256 fingerprint of the **upload key certificate** from Play Console |
| `APPLE_TEAM_ID` | Apple Developer Team ID |
| `APPLE_BUNDLE_ID` | `com.kumibrr.stickerfiesta`. The widget and Messages IDs append `.ImportWidget` and `.Messages`. |
| `APPLE_MESSAGES_APP_GROUP` | `group.com.kumibrr.stickerfiesta`, once registered on the app and Messages extension |
| `RELEASE_ANDROID` | Optional. Set to `true` to build and upload Android releases. |
| `GOOGLE_PLAY_RELEASE_STATUS` | Optional. Defaults to `draft`. Set `completed` to deliver to internal testers automatically. |

The backend DSN stays in Fly.io, and the GlitchTip issue-read token stays on Devbox. Each store job uses the matching mobile DSN at build time.

### Google Play crash reports

Release bundles include the R8 mapping and available native symbol tables. CI installs the NDK pinned in `gradle.properties` and checks the signed bundle for the mapping and C++ runtime symbols on arm64-v8a and x86_64. The current FFmpegKit and Sentry binaries arrive stripped. Resolving their internal frames requires matching symbols from the library publishers.

For local release builds, install the pinned NDK before building. If Gradle previously ran without it, add `:app:stripReleaseDebugSymbols --rerun :app:extractReleaseNativeSymbolTables --rerun` before `bundleRelease` to refresh cached outputs.
