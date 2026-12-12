# AGENTS.md — Coding Agent Guide for Sticker Fiesta

This file is the authoritative technical reference for coding agents working in this repository.

## Architecture Map

### Backend, Web App, CLI & Bots (`src/`, `test/`, `deploy/`)
- `src/cli.ts` — CLI entrypoint (`serve`, `web`, `telegram-bot`, `whatsapp-bot`, `transfer`, `providers`).
- `src/public-server.ts` / `src/public-https.ts` — Public HTTP/HTTPS server, rate limiting, health (`/api/health`) and readiness (`/api/ready`) endpoints.
- `src/webapp.ts` — Web UI, REST API, auth sessions, `/privacy`, `/support`, `/account`.
- `src/telegram-bot.ts` / `src/telegram-proxy-cache.ts` — Telegram Bot API polling & webhook handling, `/track`, `/export`, sticker forwarding.
- `src/tracker.ts` — Periodic pack sync and revision tracking (SQLite-backed).
- `src/transfer.ts`, `src/registry.ts`, `src/providers/` — Cross-provider transfer pipeline (Telegram, WhatsApp `.wastickers`, Discord, Signal, Matrix, local files).
- `src/media.ts`, `src/archives.ts`, `src/model.ts`, `src/http.ts`, `src/receivers.ts`, `src/pending-uploads.ts`, `src/worker-lock.ts` — Sticker conversion (`sharp`, `lottie-web` + `@napi-rs/canvas`, FFmpeg VP9), `.stickerfiesta` / `.wastickers` / ZIP packaging, and worker coordination.
- `test/*.test.ts` — Node built-in test runner (`node:test`) test suite.

### iOS (`ios/`)
- `ios/Core/` — SwiftPM package `StickerFiestaCore` (`ios/Core/Sources/StickerFiestaCore/`):
  - `StickerLibrary.swift` (pack storage, WhatsApp pasteboard `Payload`), `ServerClient.swift`, `TelegramClient.swift`, `WhatsAppPackClient.swift`, `WhatsAppStickerArchive.swift`, `WhatsAppWAS.swift`, `StickerPackFile.swift`, `StickerWebP.swift`, `StickerZIP.swift`, `SharedPackLink.swift`, `MessagesStickerStore.swift`, `MessagesStickerImage.swift`.
- `ios/StickerFiesta/` — Main SwiftUI app target (iOS 17+):
  - `StickerFiestaApp.swift`, `LibraryView.swift`, `OnboardingView.swift`, `FiestaTheme.swift`, `ImportLiveActivity.swift`, `StickerMedia.swift`, `MessagesExporter.swift`, `Info.plist`, `PrivacyInfo.xcprivacy`.
- `ios/StickerFiestaImportWidget/` — WidgetKit / ActivityKit extension for multi-part WhatsApp import Live Activities & Dynamic Island (`StickerFiestaImportWidget.swift`).
- `ios/StickerFiestaMessages/` — iMessage app extension (`MessagesViewController.swift`) sharing packs via App Group (`ios/Shared/MessagesAppGroup.entitlements`).
- `ios/FFmpegKitVideo/` — Bundled FFmpegKit video support & notices.
- `ios/check-release-settings.py` & `ios/test_release_settings.py` — Release build/archive preflight script and its unit tests.

### Android (`app/`)
- `app/src/main/java/dev/stickerfiesta/stickers/` — Native Android app (Java, minSdk 26 / Android 8.0, 64-bit, compileSdk 36):
  - `MainActivity.java`, `PackStore.java`, `PackFile.java`, `PackRules.java`, `SyncEngine.java`, `SyncJob.java`, `ServerClient.java`, `TelegramClient.java`, `WhatsAppStickerProvider.java`, `WhatsAppPackClient.java`, `WhatsAppCatalogImport.java`, `WhatsAppInstallStatus.java`, `WhatsAppResumeStore.java`, `StickerMedia.java`, `AnimatedWebp.java`, `ImportBatch.java`, `SharedPackLink.java`.
- `app/CheckReleaseBundle.java` — Verifies signed AAB payload files against the Play upload certificate SHA-256.

### CI/CD & Deployment
- `.github/workflows/ci.yml` — Runs backend (`npx tsc --noEmit`, `node --test`), iOS Core (`swift test`, `python3 -m unittest ios/test_release_settings.py`), and Android (`./gradlew testDebugUnitTest assembleDebug`).
- `.github/workflows/deploy.yml` — Deploys backend to Fly.io (`flyctl deploy --remote-only`) on pushes to `main` touching backend/deploy files.
- `fly.toml`, `deploy/Dockerfile`, `.dockerignore` — Fly.io app `sticker-fiesta-api` (region `cdg`, `PUBLIC_MODE=1`, auto-stop/start machines, mounted volume `sticker_fiesta_data` at `/var/lib/sticker-fiesta`).

## Build, Typecheck & Test Commands

Run these exact commands (matching `.github/workflows/ci.yml`):

```sh
# Backend (requires Node.js 24+ and FFmpeg with libvpx-vp9)
npx tsc --noEmit
node --test

# iOS Core & release preflight tests (macOS for SwiftPM; Python works anywhere)
swift test --package-path ios/Core
python3 -m unittest ios/test_release_settings.py

# Android JVM unit tests & debug APK (requires JDK 17, Android SDK 36, Build Tools 35.0.0)
./gradlew testDebugUnitTest assembleDebug
```

## Key Invariants & Gotchas

1. **Piñata Pop Theme Tokens (`ios/StickerFiesta/FiestaTheme.swift`)**
   - Use the shared semantic color tokens rather than ad-hoc hex/system colors so light and dark modes stay consistent:
     - `fiestaCanvas`: Light `#FFFBF2` (sunlit cream) / Dark `#17120F` (warm espresso)
     - `fiestaTile`: Light `#FAF3E3` / Dark `#312620`
     - `fiestaPomPomPink`: Light `#FF5E9C` / Dark `#FF6BA6`
     - `accentInk`: Light `#7A2EE6` (`0.478, 0.180, 0.902`) / Dark `#D2B3FF` (`0.824, 0.702, 1.000`)
     - `fiestaPurple`: `#7C3AED` (`0.486, 0.227, 0.929`)
   - Keep `FiestaMascot` and onboarding/empty-state visuals aligned with these tokens.

2. **iOS ActivityKit 4 KB Limit & WidgetKit Icon Constraint (`ios/StickerFiesta/ImportLiveActivity.swift`)**
   - ActivityKit enforces a **4 KB total payload limit** (and base64 adds ~33% overhead), so `compactIconData(from:)` caps encoded icon data at `2_400` bytes.
   - **Never encode Live Activity icons as HEIC** — HEIC crashes WidgetKit.
   - Always encode the Dynamic Island / Live Activity icon as a **JPEG composited on pure black** (`compositeOnBlack`), stepping down from 96px to 48px and quality `0.80` → `0.35` until `<= 2_400` bytes.

3. **WhatsApp Store Links Pre-Submission Checklist (`docs/app-store-release.md`)**
   - Before App Store / Google Play submission (once live store IDs are assigned), populate the WhatsApp "View Sticker Pack" store links:
     - iOS: `ios/Core/Sources/StickerFiestaCore/StickerLibrary.swift` — add `ios_app_store_link` (`https://apps.apple.com/app/id<APP_STORE_ID>`) and `android_play_store_link` (`https://play.google.com/store/apps/details?id=dev.stickerfiesta.stickers`) to the WhatsApp pasteboard `Payload`.
     - Android: `app/src/main/java/dev/stickerfiesta/stickers/WhatsAppStickerProvider.java` — populate `android_play_store_link` and `ios_app_download_link` in `addPack()`.
   - WhatsApp strictly validates official store domains (`apps.apple.com` / `itunes.apple.com` and `play.google.com`) and rejects custom `https://` redirect URLs.

4. **Fly.io Deploy & `.dockerignore` Allowlist**
   - `.dockerignore` uses a **deny-all (`*`) allowlist** so Fly.io remote builds only upload backend files (`package.json`, `package-lock.json`, `src/**`, `assets/privacy/PrivacyPolicy.html`, `deploy/Dockerfile`).
   - If you add a new runtime asset or top-level directory needed by the server container, you **must** add an explicit `!path` entry to `.dockerignore` (and update `.github/workflows/deploy.yml` `paths:` if pushes should trigger CD).
   - Never commit secrets to `fly.toml`; set them via `fly secrets set`.
