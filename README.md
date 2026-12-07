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

# Or run the web app and bot in separate processes with the same data directory:
node src/cli.ts web --host 0.0.0.0 --port 8765
node src/cli.ts telegram-bot --allowed-users 123456789
```

- **In Telegram:** Forward a sticker or paste its pack link to receive a WhatsApp export in chat. Packs over 30 stickers arrive as one ZIP when it fits Telegram’s upload limit. Open it in Sticker Fiesta to see one collection, or unzip it to add the numbered `.wastickers` files through Sticker Maker. Use `/track <link>` for automatic updates and `/export <provider> [link] [target]` to send the pack to another provider.
- **In the Web App:** Open `http://<your-computer-ip>:8765` and sign in with Telegram. Paste a link or upload a file, then choose **Export a file** for a download or **Publish to a provider** for a direct server transfer. The web app can use a separate Telegram bot process once it successfully polls using the same data directory.

For a local preview without a provider account, run `node src/cli.ts web --host 127.0.0.1 --port 8765`. Open the app and choose **Try sample pack** to load Fiesta Tickets, then export its 31 stickers to a destination of your choice.

For public HTTPS hosting, use `serve` or set `STICKER_FIESTA_REQUIRE_AUTH=1` when running `web` with a separate bot. Configure the reverse proxy to preserve the public `Host` header for browser requests. [Caddy reverse proxy](https://caddyserver.com/docs/caddyfile/directives/reverse_proxy#defaults) · [NGINX proxy headers](https://nginx.org/en/docs/http/ngx_http_proxy_module.html#proxy_set_header)

The web server serves `/privacy` and `/support` without sign-in. Use their public HTTPS URLs for the store listings. Set `STICKER_FIESTA_SUPPORT_EMAIL` to show the support address on `/support`. [Privacy policy](docs/PRIVACY.md)

For deployment checks, use `/api/health` to check that HTTP is responding. Use `/api/ready` to check whether a deployment that requires sign-in has seen a successful Telegram poll in the past two minutes. Readiness returns HTTP 503 when that poll is missing or stale.

When running the web app and Telegram bot as separate processes, use the same release and keep their shared data directory on a local filesystem. If a worker stops during a sync, the existing download stays available and the next sync can retry it.

### Deploy with Docker Compose and HTTPS

The server source ZIP includes a Compose stack with Sticker Fiesta and Caddy. Point the public DNS hostname at your Docker host and allow inbound TCP ports 80 and 443. Caddy obtains and renews the certificate for that hostname. [Caddy HTTPS requirements](https://caddyserver.com/docs/automatic-https#hostname-requirements)

From the extracted server directory, copy the example and restrict access before editing the file.

```sh
cp deploy/server.env.example deploy/.env
chmod 600 deploy/.env
```

Set `STICKER_FIESTA_HOST` to the hostname and `TELEGRAM_BOT_TOKEN` to the BotFather token. Use a bot dedicated to this deployment. Add any configured provider credentials to the same file. Then start the stack.

```sh
docker compose --env-file deploy/.env -f deploy/compose.yaml up -d --build
```

Open `/support`, `/privacy`, and `/account` at the HTTPS hostname while signed out. Check that `/support` shows your contact address and that `/api/ready` returns HTTP 200 after the bot starts polling. The web server and database stay inside the Docker network, and Caddy serves the public ports.

The `server-data` volume holds the SQLite database and saved packs. Preserve the named volumes when updating. Keep Caddy’s data volume so it can retain its certificates.

The app and optional WhatsApp Business bot run with read-only root filesystems. Each stores temporary files in its own memory-backed `/tmp` and keeps persistent files in its named data volume.

The optional [WhatsApp Business bot](docs/transfers.md#whatsapp-business-bot) uses the same public HTTPS hostname with a separate credentials file and queue volume.

#### Back up and restore server data

Run the backup from the deployed server directory using Bash. The command stops Sticker Fiesta while it copies the database and pack files, then starts the server again. Keep the resulting archive in restricted storage because it contains account data. [Docker volume backup and restore](https://docs.docker.com/engine/storage/volumes/#back-up-restore-or-migrate-data-volumes)

```bash
(
  set -e
  umask 077
  compose=(docker compose --env-file deploy/.env -f deploy/compose.yaml)
  backup_dir="$(mktemp -d "${TMPDIR:-/tmp}/sticker-fiesta-backup.XXXXXXXX")"
  backup="$backup_dir/server-data.tar.gz"
  "${compose[@]}" stop server
  trap 'result=$?; "${compose[@]}" start server >&2 || result=1; exit "$result"' EXIT
  "${compose[@]}" run --no-deps --rm -T server tar -czf - -C /var/lib/sticker-fiesta . > "$backup.partial"
  gzip -t "$backup.partial"
  mv "$backup.partial" "$backup"
  printf '%s\n' "$backup"
)
```

On the replacement deployment, use the same release to restore the archive. Prepare `deploy/.env` for the replacement host. Stop the old Telegram bot before starting the replacement if both use the same token. On the same Docker host, also stop the old Caddy service to free ports 80 and 443.

```bash
backup="/absolute/path/to/server-data.tar.gz"
restore=(docker compose --env-file deploy/.env -p sticker-fiesta-restored -f deploy/compose.yaml)
gzip -t "$backup" &&
"${restore[@]}" build server &&
"${restore[@]}" run --no-deps --rm -T server sh -eu -c '
  data=/var/lib/sticker-fiesta
  if [ -n "$(find "$data" -mindepth 1 -maxdepth 1 -print -quit)" ]; then
    echo "The destination volume already contains data." >&2
    exit 1
  fi
  tar -xzf - -C "$data"
' < "$backup" &&
"${restore[@]}" up -d --no-build
```

Check `/api/ready` over HTTPS once the bot has polled, then verify a tracked pack and an existing download. The restored data reflects the time of the backup.

## Transfer between providers (CLI)

Run these commands from the repository root with Node.js 24 or later. Install FFmpeg with VP9 support for video sticker conversion.

```sh
npm install
node src/cli.ts providers
node src/cli.ts transfer --from files --ref ./artwork --to whatsapp
```

Open the resulting `pack.stickerfiesta` from `exports/transfers/` with Sticker Fiesta. Tap **Add to WhatsApp** for each part, or **Add to Messages** in a configured iPhone build. Use `--to whatsapp` to generate `.wastickers` files for Sticker Maker, or `--to files` to preserve a pack in a portable ZIP. [WhatsApp Business bot setup](docs/transfers.md#whatsapp-business-bot)

## Android

1. Install a signed build of Sticker Fiesta or use **Sticker-Fiesta-Preview.apk** to test this checkout alongside it. Sticker Fiesta supports 64-bit Android 8.0 and later. Install WhatsApp or WhatsApp Business on the same device.
2. Sign in under **Settings → Telegram account**, then tap **Start** in the Sticker Fiesta Telegram bot. Use **Settings → Sticker Fiesta server** to change the server on builds that let you choose an address. To bundle a default server, pass `-PstickerFiestaServerUrl=https://your-server.example.com` to Gradle.

3. Use **Get from Telegram** to paste a set link such as `https://t.me/addstickers/HotCherry`. You can also share a Telegram pack link or a Discord server, channel, or server message link to Sticker Fiesta. Use **Import file** to open a local pack.
4. Open **Send to… → Add to WhatsApp** on the pack. If both WhatsApp apps are installed, choose the one you want. For a split pack, select a numbered part and confirm **Add** in WhatsApp. When you return, Sticker Fiesta shows the confirmed sticker count and offers a button for the first part WhatsApp reports as missing. If you leave Sticker Fiesta partway through, use **Resume WhatsApp import** on the pack to check progress again.

Android release builds require HTTPS for the server address. Android debug builds also allow HTTP on `localhost`, `127.0.0.1`, and the Android emulator host alias `10.0.2.2` for local development.

To try a split import, open [Fiesta Tickets](assets/release-demo/Fiesta-Tickets.stickerfiesta) on Android and add Part 2 first. The picker should show **3 of 31 stickers added to WhatsApp** before you add Part 1.

If Sticker Fiesta downloads a newer revision during a multipart import, returning to Sticker Fiesta reopens the current part list for review.

Tap a pack’s artwork or choose **View stickers** from its menu to browse all the original stickers in order.

Use **Send to… → Export a file → Save Sticker Fiesta backup** to save one `.stickerfiesta` file for the whole collection. Open it with **Import file** on another device to restore the stickers and their order.

`.stickerfiesta`, `.wastickers`, and Sticker Fiesta’s combined WhatsApp ZIPs import offline. You can also open a creator ZIP with its `contents.json` or `sticker_packs.wasticker` manifest and choose a pack when it contains several. The app preserves the manifest’s sticker order and keeps the chosen pack together in the library. When a different file needs server conversion, Sticker Fiesta shows the filename, file size, and destination before you tap **Upload and import**. If the server finds several packs, such as in an Xcode sticker catalog ZIP, choose which one to import.

If you share more links or files into Sticker Fiesta while another import is in progress, it processes them in the order received.

Sticker Fiesta checks saved packs about every six hours when Android allows background work and the device has a connection. Use **Sync all** for an immediate check or **Sync now** in a pack’s menu. Sticker Fiesta reuses unchanged stickers and preserves the last complete copy when a check fails.

Sticker Fiesta publishes an updated version for each changed pack under its existing pack ID. When the number of parts stays the same, it keeps existing part boundaries where the updated pack fits. WhatsApp controls its imported copy and may keep showing a cached version. If that happens, remove the old pack from WhatsApp’s sticker manager, then tap **Add to WhatsApp** in Sticker Fiesta. Confirm each new part if a set grows, and remove obsolete parts from WhatsApp if it shrinks. On Android, **Resume WhatsApp import** stays available for an unfinished import that shrinks to one part, so you can review the updated pack. [WhatsApp Android sticker integration](https://github.com/WhatsApp/stickers/blob/main/Android/README.md#update-image-data-version)

## iPhone

The native iPhone app is in `ios/Sticker Fiesta.xcodeproj`. Open it on a Mac in Xcode, choose a signing team, and run it on an iPhone with iOS 17 or later. The iPhone app imports directly into WhatsApp and shows confirmed progress for sets over 30 stickers in a Live Activity. The Messages extension adds an in-conversation browser for Sticker Fiesta packs after App Group provisioning. [iPhone setup and build instructions](ios/README.md)

On either platform, open **Send to…** on a pack and choose **Publish to a provider** to send it to a destination such as Discord or Telegram. Choose **Export a file** for a downloadable archive such as a Signal Desktop ZIP or a `.wastickers` file. Both actions use your configured Sticker Fiesta server.

To bring in a WhatsApp public pack, choose **WhatsApp** under **Add from a link** and paste a `wa.me/stickerpack/…` link or a shared message that contains it. You can paste the link with or without `https://`. Sticker Fiesta looks up the pack on the device first and retries through your configured server if the lookup fails.

If a connection error interrupts the download, tap **Retry download** to try the same pack again. On Android, the download continues when you rotate the screen.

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

Use Node.js 24+ for the TypeScript web app, bots, and CLI, and JDK 17, Android SDK Platform 36, and Build Tools 35.0.0 for Android.

```sh
npm run typecheck
npm test
./gradlew testDebugUnitTest lintRelease assembleDebug
./gradlew connectedDebugAndroidTest
```

To make a debug build that installs alongside the release, run `./gradlew -PstickerFiestaPreview=true :app:assembleDebug`. Third-party license texts and source links are packaged in the Android app’s `assets/licenses/`.

### Package release source

From the repository checkout, use Python 3 to package the current working tree, including unpublished source edits. Choose a new output directory. The package includes the server ZIP with its test fixtures, the iOS ZIP with the Xcode dependency lockfile, and a `SHA256SUMS` manifest. Pass `--android` to include the Android project with its Gradle wrapper, tests, and bundle signature checker.

```sh
python3 scripts/package-sources.py dist/release-source --android
(cd dist/release-source && shasum -a 256 -c SHA256SUMS)
```

In the extracted server directory, run `npm ci`, `npm run typecheck`, and `npm test`. Use the iOS source ZIP with the [iOS release guide](docs/app-store-release.md). In the extracted Android directory, set up JDK 17 and Android SDK 36, then use the signing commands below.

### Sign an Android release

Set these variables in the release build environment using your existing keystore and secret store.

- `STICKER_FIESTA_ANDROID_KEYSTORE` is the absolute keystore path.
- `STICKER_FIESTA_ANDROID_KEY_ALIAS` identifies the key in that file.
- `STICKER_FIESTA_ANDROID_STORE_PASSWORD` and `STICKER_FIESTA_ANDROID_KEY_PASSWORD` unlock the keystore and key.

Run `./gradlew --no-configuration-cache :app:bundleRelease` with the Play upload key to build a signed AAB. For direct APK distribution, run `./gradlew --no-configuration-cache :app:assembleRelease` with the signing key used for the APKs you distribute. Use the same certificate when issuing an update to an existing installation. [Android signing and upload keys](https://developer.android.com/studio/publish/app-signing)

Verify the AAB with the SHA-256 fingerprint of the upload certificate registered for this app in Play Console. The check verifies every bundle payload file against that certificate.

```sh
java app/CheckReleaseBundle.java app/build/outputs/bundle/release/app-release.aab "$UPLOAD_CERT_SHA256"
```

For an APK, run `apksigner verify --print-certs app/build/outputs/apk/release/app-release.apk` and compare the certificate fingerprint with the key used to sign the APKs you distribute.

For 16 KB compatibility, check that `bundletool dump config --bundle=app/build/outputs/bundle/release/app-release.aab` reports `PAGE_ALIGNMENT_16K` and that `zipalign -c -P 16 -v 4 app/build/outputs/apk/release/app-release.apk` passes. Run the media and import tests on a device or emulator where `adb shell getconf PAGE_SIZE` prints `16384`. [Android’s 16 KB testing guide](https://developer.android.com/guide/practices/page-sizes#test)

Release packaging requires signing by default. For a local packaging check without a keystore, unset all four variables and run `./gradlew -PstickerFiestaUnsignedRelease=true :app:bundleRelease` (or `:app:assembleRelease`). This produces an unsigned artifact for local build checks. Gradle rejects partial signing configuration.

For Google Play’s account deletion field, use the HTTPS `/account` page of the Sticker Fiesta deployment started with `sticker-fiesta serve`. That command runs the web server and the Telegram sign-in bot together. Test deletion with a disposable Telegram account through the page and **Settings → Telegram account → Delete account** in the app before submitting. [Google Play account deletion requirements](https://support.google.com/googleplay/android-developer/answer/13327111?hl=en)
