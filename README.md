# Sticker Fiesta

<img src="ios/StickerFiesta/Assets.xcassets/AppLogo.imageset/AppLogo.png" alt="Sticker Fiesta app logo" width="128">

Sticker Fiesta is a cross-platform sticker pack manager that allows to share the same sticker packs between different messaging apps.

## Messaging App Integrations

| App | Integration | Details |
| --- | --- | --- |
| **Telegram** | 🟢 Full | Import packs by link, auto-sync updates, publish sets, and interactive bot. |
| **WhatsApp** | 🟡 Partial | Native iOS & Android pack import (with automatic 30-sticker splitting) and `.wastickers` export. Exporting packs out of WhatsApp is not supported yet. |
| **iMessage (Apple Messages)** | 🟠 Manual | In-conversation sticker browser via the iOS Messages extension and Xcode sticker catalog import. |
| **Discord** | 🟠 Manual | Import custom server stickers and publish individual stickers via bot API. |
| **Signal** | 🟠 Manual | Import `signal.art` pack links. Packs are exported as bundles that you upload yourself through Signal Desktop's pack creator. |
| **Matrix** | 🟠 Manual | Import and publish named room image packs (`m.room.image_pack`). |

🟢 Full two-way integration · 🟡 Partial (automatic import, limited in one direction) · 🟠 Manual (import is not automatic) — see [docs/sticker-providers.md](docs/sticker-providers.md) for the full provider matrix.

## Apps & Documentation

| Component | Path | Summary |
| --- | --- | --- |
| **iOS App & Extensions** | `ios/` | Native SwiftUI app (iOS 17+), `StickerFiestaCore` SwiftPM package, Live Activity / Dynamic Island widget, and iMessage extension. See [ios/README.md](ios/README.md). |
| **Android App** | `app/` | Native Android app (64-bit, Android 8.0+) with WhatsApp `ContentProvider` integration and background sync. |
| **Backend & Bot** | `src/`, `test/`, `deploy/` | Node.js 24+ TypeScript server, web UI, CLI, media converter (WebP/TGS/VP9 WebM), and Telegram bot. |
| **Documentation** | `docs/` | [Transfer guide](docs/transfers.md) · [Provider matrix](docs/sticker-providers.md) · [WhatsApp import notes](docs/whatsapp-pack-import.md) · [App Store release guide](docs/app-store-release.md) · [Privacy policy](docs/PRIVACY.md) |

## Mobile Apps

### iOS

Open `ios/Sticker Fiesta.xcodeproj` in Xcode (macOS, iOS 17+ target), select a signing team, and run on an iPhone. Full setup and App Group provisioning instructions are in [ios/README.md](ios/README.md) and [docs/app-store-release.md](docs/app-store-release.md).

### Android

Requires JDK 17, Android SDK Platform 36, and Build Tools 35.0.0:

```sh
./gradlew assembleDebug
# Side-by-side preview build:
./gradlew -PstickerFiestaPreview=true :app:assembleDebug
```

## Pack & Platform Limits

- **Supported formats:** Static WebP/PNG, Telegram TGS (Lottie), and VP9 WebM video stickers (transparency preserved).
- **WhatsApp 30-sticker cap:** Sets over 30 stickers are kept as a single collection in Sticker Fiesta and split into numbered WhatsApp parts (1–2 sticker sets repeat the last sticker to meet WhatsApp's minimum of 3).

## Backend, CLI & Deployment

### Local Development (Node.js 24+ & FFmpeg with VP9)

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

### Tests & Checks

```sh
# Backend typecheck & tests
npx tsc --noEmit
node --test

# iOS Core SwiftPM tests & release-settings check
swift test --package-path ios/Core
python3 -m unittest ios/test_release_settings.py

# Android unit tests & debug APK
./gradlew testDebugUnitTest assembleDebug
```

### Fly.io & Release Packaging

The public backend runs on Fly.io (`fly.toml`, `deploy/Dockerfile`) and deploys automatically on `main` pushes via `.github/workflows/deploy.yml`, or manually with:

```sh
flyctl deploy --remote-only
```

For iOS App Store archiving, see [docs/app-store-release.md](docs/app-store-release.md). For source packaging and Android AAB verification, see `scripts/package-sources.py` and `app/CheckReleaseBundle.java`.

For error reporting and automatic Devbox fix threads, see [GlitchTip setup](docs/glitchtip.md).

For signed mobile builds and automatic store uploads from a GitHub Release, see [Mobile release CI](docs/mobile-release-ci.md).
