# Sticker Fiesta

Sticker Fiesta moves sticker collections between messaging apps. The Android and iPhone apps track Telegram links, check for changes, and open WhatsApp’s native pack importer. The desktop transfer tool adds provider APIs, file import and creator handoffs.

See the [transfer guide](docs/transfers.md) for commands, [provider list](docs/sticker-providers.md) for platform capabilities, and [WhatsApp import research](docs/whatsapp-pack-import.md) for the public-pack and private-pack routes.

## Web app and Telegram bot (recommended, no mobile app required)

Run the TypeScript web app and interactive Telegram bot on any computer or server with **Node.js 24+** and **FFmpeg** (with VP9 support). WhatsApp exports default to **`.wastickers`** files, which open directly in **Sticker Maker Studio** on iPhone or **Sticker Maker** on Android—no custom app build or App Store submission required.

```sh
npm install
export TELEGRAM_BOT_TOKEN="123456:your-botfather-token"

# Run both the web app (http://127.0.0.1:8765) and the Telegram bot together:
node src/cli.ts serve --host 0.0.0.0 --port 8765

# Or run either one standalone:
node src/cli.ts web --host 0.0.0.0 --port 8765
node src/cli.ts telegram-bot --allowed-users 123456789
```

- **In Telegram:** Forward or send any sticker (or paste a `t.me/addstickers/...` link) to your bot to get `.wastickers` file(s) right back in chat. Use `/export <provider> [link] [target]` (or reply to a sticker with `/export signal`) to convert a Telegram pack for **any** supported provider (`whatsapp`, `signal`, `imessage`, `line`, `discord`, `matrix`, `slack`, `teams`, `viber`, `kakao`, `wechat`, `giphy`, etc.). Use `/track <link>` to receive updated packs automatically whenever a set changes.
- **In the Web App:** Open `http://<your-computer-ip>:8765` on your iPhone, Android, or desktop browser to paste links or upload files, preview stickers, download `.wastickers` / provider ZIPs, publish directly to APIs, and manage tracked packs.

## Transfer between providers (CLI)

Run these commands from the repository root with Node.js 24 or later. Install FFmpeg with VP9 support for video sticker conversion.

```sh
npm install
node src/cli.ts providers
node src/cli.ts transfer --from files --ref ./artwork --to whatsapp
```

Open the resulting `pack.stickerfiesta` from `exports/transfers/` with Sticker Fiesta. Tap **Add to WhatsApp** for each part, or **Add to Messages** in a configured iPhone build. Use `--to whatsapp` to generate `.wastickers` files for Sticker Maker, or `--to files` to preserve a pack in a portable ZIP. [WhatsApp Business bot setup](docs/transfers.md#whatsapp-business-bot)

## Android

1. Install the signed **Sticker-Fiesta.apk** from `dist/`. Sticker Fiesta supports 64-bit Android 8.0 and later. Install WhatsApp or WhatsApp Business on the same device.
2. In Sticker Fiesta, open **Settings → Open BotFather**. In Telegram, send BotFather `/newbot`, follow its prompts, and paste the resulting token in Sticker Fiesta. Use a dedicated bot. Sticker Fiesta uses the official Telegram Bot API for pack metadata and files and holds the token in private app storage with backups disabled. [Telegram bot setup](https://core.telegram.org/bots/tutorial#obtain-your-bot-token)
3. Paste a link such as `https://t.me/addstickers/HotCherry` and tap **Track pack**. You can also share a Telegram pack link to Sticker Fiesta or enter its short name.
4. Tap **Add to WhatsApp** and confirm **Add** in WhatsApp. This imports all stickers in that pack together.

Sticker Fiesta checks saved packs about every six hours when Android allows background work and the device has a connection. Use **Sync all** for an immediate check or **Sync now** in a pack’s menu. Sticker Fiesta reuses unchanged stickers and preserves the last complete copy when a check fails.

Sticker Fiesta publishes an updated version for each changed pack under its existing pack ID. WhatsApp controls its imported copy and may keep showing a cached version. If that happens, remove the old pack from WhatsApp’s sticker manager, then tap **Add to WhatsApp** in Sticker Fiesta. Confirm each new part if a set grows, and remove obsolete parts from WhatsApp if it shrinks. [WhatsApp Android sticker integration](https://github.com/WhatsApp/stickers/blob/main/Android/README.md#update-image-data-version)

## iPhone

The native iPhone app is in `ios/Sticker Fiesta.xcodeproj`. Open it on a Mac in Xcode, choose a signing team, and run it on an iPhone with iOS 17 or later. The iPhone app imports directly into WhatsApp and shows confirmed progress for sets over 30 stickers in a Live Activity. The Messages extension adds an in-conversation browser for Sticker Fiesta packs after App Group provisioning. [iPhone setup and build instructions](ios/README.md)

## Format and pack limits

- Static WebP and PNG, Telegram TGS animation, and VP9 WebM video stickers are supported. Conversion preserves transparency. Mixed Telegram sets import as animated packs, with stills retaining their appearance in identical frames.
- WhatsApp accepts up to 30 stickers per pack. Its built-in pack creator has the same cap. Sticker Fiesta keeps the full set in one collection and preserves Telegram order across numbered WhatsApp packs. Add each numbered pack once. For one- or two-sticker sets, Sticker Fiesta repeats the last sticker to meet the import format’s minimum. [WhatsApp’s built-in pack requirements](https://faq.whatsapp.com/1056840314992666/) · [Android import requirements](https://github.com/WhatsApp/stickers/blob/main/Android/README.md#sticker-art-and-app-requirements)

## Desktop export

Run the exporter on a computer with Node.js 24+ and FFmpeg with the `libvpx-vp9` decoder on its path. The Node dependencies include a Lottie/TGS renderer (`lottie-web` + `@napi-rs/canvas`) and `sharp`.

```sh
npm install
TELEGRAM_BOT_TOKEN="123456:your-botfather-token" \
  node src/cli.ts transfer --from telegram --ref https://t.me/addstickers/HotCherry --to whatsapp --watch 15
```

Supply `TELEGRAM_BOT_TOKEN` through your environment. Omit `--watch 15` for a single check; with `--watch 15`, the exporter checks every 15 minutes while it runs.

Each changed revision creates a new folder under `exports/transfers/`. Copy its `.wastickers` files to the phone. Open each file in Sticker Maker Studio on iPhone or Sticker Maker on Android, then choose **Add to WhatsApp**. Repeat for newer revisions to refresh your phone’s library. Sticker Maker is a separate app. [Sticker Maker download links](https://img.getstickerpack.com/faq)

## Build and test

Use Node.js 24+ for the TypeScript web app, bots, and CLI, and JDK 17, Android SDK Platform 35, and Build Tools 35.0.0 for Android.

```sh
npm run typecheck
npm test
./gradlew testDebugUnitTest lintRelease assembleDebug
./gradlew connectedDebugAndroidTest
```

The signed release APK is built from `./gradlew assembleRelease` and signed with Android’s `apksigner`. To make a debug build that installs alongside the release, run `./gradlew -PstickerFiestaPreview=true assembleDebug`. Third-party license texts and source links are packaged in the Android app’s `assets/licenses/`.
