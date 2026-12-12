# Sticker Fiesta

**Sticker Fiesta** is a cross-platform sticker pack manager for **Telegram**, **WhatsApp**, and **iMessage** (plus Discord, Signal, and Matrix transfers). It combines a Node.js/TypeScript backend & Telegram bot deployed on Fly.io with native iOS and Android apps.

## Repository Overview

| Component | Path | Summary |
| --- | --- | --- |
| **Backend, Web App & Telegram Bot** | `src/`, `test/`, `deploy/` | Node.js 24+ TypeScript server, web UI, CLI, media converter (WebP/TGS/VP9 WebM), and Telegram bot. |
| **iOS App & Extensions** | `ios/` | Native SwiftUI app (iOS 17+), `StickerFiestaCore` SwiftPM package, Live Activity / Dynamic Island widget, and iMessage extension. See [ios/README.md](ios/README.md). |
| **Android App** | `app/` | Native Android app (64-bit, Android 8.0+) with WhatsApp `ContentProvider` integration and background sync. |
| **Deployment & CI/CD** | `fly.toml`, `deploy/`, `.github/workflows/` | Public Fly.io backend (`sticker-fiesta-api.fly.dev`), Docker Compose + Caddy option, and GitHub Actions CI/CD. |
| **Documentation** | `docs/` | [Transfer guide](docs/transfers.md) · [Provider matrix](docs/sticker-providers.md) · [WhatsApp import notes](docs/whatsapp-pack-import.md) · [App Store release guide](docs/app-store-release.md) · [Privacy policy](docs/PRIVACY.md) |

## Quick Start

### Backend & Telegram Bot (Node.js 24+ & FFmpeg with VP9)

```sh
npm install
export TELEGRAM_BOT_TOKEN="123456:your-botfather-token"

# Run the web app (http://127.0.0.1:8765) and Telegram bot together
node src/cli.ts serve --host 0.0.0.0 --port 8765

# Or run the web app locally without a bot (use "Try sample pack")
node src/cli.ts web --host 127.0.0.1 --port 8765

# CLI provider transfer
node src/cli.ts providers
node src/cli.ts transfer --from files --ref ./artwork --to whatsapp
```

### iOS App

Open `ios/Sticker Fiesta.xcodeproj` in Xcode (macOS, iOS 17+ target), select a signing team, and run on an iPhone. Full setup and App Group provisioning instructions are in [ios/README.md](ios/README.md) and [docs/app-store-release.md](docs/app-store-release.md).

### Android App

Requires JDK 17, Android SDK Platform 36, and Build Tools 35.0.0:

```sh
./gradlew assembleDebug
# Side-by-side preview build:
./gradlew -PstickerFiestaPreview=true :app:assembleDebug
```

## Common Commands

```sh
# Backend typecheck & tests
npx tsc --noEmit
node --test

# iOS Core SwiftPM tests & release-settings check
swift test --package-path ios/Core
python3 -m unittest ios/test_release_settings.py

# Android unit tests & debug APK
./gradlew testDebugUnitTest assembleDebug

# Deploy backend to Fly.io (also automated on main pushes via .github/workflows/deploy.yml)
flyctl deploy --remote-only
```

## Pack & Platform Limits

- **Supported formats:** Static WebP/PNG, Telegram TGS (Lottie), and VP9 WebM video stickers (transparency preserved).
- **WhatsApp 30-sticker cap:** Sets over 30 stickers are kept as a single collection in Sticker Fiesta and split into numbered WhatsApp parts (1–2 sticker sets repeat the last sticker to meet WhatsApp's minimum of 3).
- **Release packaging & signing:** See [docs/app-store-release.md](docs/app-store-release.md) for iOS archiving/App Store Connect steps, and `scripts/package-sources.py` / `app/CheckReleaseBundle.java` for source and Android AAB verification.
