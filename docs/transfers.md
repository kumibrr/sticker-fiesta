# Sticker Fiesta transfers

Run the commands from the main repository with Node.js 24 or newer. After running `npm install` (see [package.json](../package.json)), use `node src/cli.ts providers` to see the source and receiver options. Install FFmpeg with VP9 support for WebM conversions.

## Web app and Telegram bot

Use the built-in web app and Telegram bot to export Telegram packs (or any supported source) into `.wastickers` for WhatsApp or into any other provider—no custom mobile app required.

```sh
export TELEGRAM_BOT_TOKEN="123456:your-botfather-token"
node src/cli.ts serve --host 0.0.0.0 --port 8765 --allowed-users 123456789
```

- **Telegram bot commands:** Forward a Telegram sticker or paste a pack link for a WhatsApp export, or use `/export <provider> [link] [target]`, `/track [link] [provider] [target]`, `/sync`, `/list`, `/untrack <id>`, and `/providers`. Replying to a sticker works with `/export` and `/track`.
- WhatsApp exports and tracked revisions over 30 stickers arrive as a combined ZIP when it fits Telegram’s upload limit. Open the ZIP in Sticker Fiesta to restore the whole collection, or unzip it to add the numbered `.wastickers` files through Sticker Maker. When the ZIP exceeds the limit, the bot sends each part that fits.
- Use `/export mobile <pack link>` or reply to a Telegram sticker with `/export mobile` to download one `.stickerfiesta` file for the whole collection.
- **Web app:** Supports link conversion, local file/ZIP uploads, live sticker thumbnail previews, `.wastickers` downloads (automatically split into ≤30-sticker parts), creator ZIP downloads for every provider, direct API publishing, and a shared tracked-packs sync dashboard.

Create a Telegram set with a one-time publish, then select **Telegram (Update Existing Set)** to track it. Slack Enterprise, Teams Graph, and GIPHY API publishing run on demand. To track updates for those destinations, choose their artwork ZIP exports.

For Matrix, tracking treats equivalent spellings of the same room and pack key as one rule. Different pack keys in the same room can be tracked separately.

## Transfer a pack

```sh
node src/cli.ts transfer \
  --from discord --ref 'SERVER_ID/STICKER_ID,STICKER_ID' \
  --to whatsapp --target exports/discord
```

Set `DISCORD_BOT_TOKEN` for a bot that can access the server. Replace the IDs with their numeric values. Omit the slash and sticker IDs to read the server's sticker inventory. Each complete export gets a revision directory under `--target`, which defaults to `exports/transfers`. The tool prints the directory after saving it.

Download `pack.stickerfiesta` and open it with Sticker Fiesta from the phone's file manager. If it appears as a generic download, use **Import pack file** in the app. The file contains one collection. The app splits it into numbered WhatsApp packs when necessary. Reimporting a newer file generated from the same source provider and reference updates the collection. Open WhatsApp's importer to add the pack, or tap **Add to Messages** if the installed iPhone build includes the configured Messages integration. [iPhone setup](../ios/README.md#use-packs-in-messages)

Re-exporting a `.stickerfiesta` backup as a mobile pack keeps its collection ID, even if you first convert it to a portable ZIP. Import the result to restore or update the same collection.

## API and pack sources

| Source | `--ref` and setup |
| --- | --- |
| `files` | An image, a folder of assets, a Sticker Fiesta ZIP or `.stickerfiesta` file, a `.wastickers` archive, or a creator ZIP with `contents.json` or `sticker_packs.wasticker`. Also accepts an Apple Messages Xcode sticker catalog ZIP. The archive manifest controls order. Without a manifest, filenames are sorted naturally. |
| `telegram` | Set short name or `t.me/addstickers/` or `t.me/addemoji/` URL. Set `TELEGRAM_BOT_TOKEN`. [Bot API](https://core.telegram.org/bots/api#getstickerset) |
| `discord` | A Discord server, channel, or server message link, a shared text containing the link, a numeric `SERVER_ID`, or `SERVER_ID/STICKER_ID,STICKER_ID`. Channel and message links import the server’s sticker collection. Set `DISCORD_BOT_TOKEN`. [Sticker API](https://docs.discord.com/developers/resources/sticker) |
| `whatsapp` | Public `https://wa.me/stickerpack/PACK_ID` or `wa.me/stickerpack/PACK_ID` link, a creator archive, or a ZIP from your own WhatsApp chat exported with media. The catalog lookup is undocumented and tested on select public packs. A chat export recovers the sticker files it actually includes. Use artwork you own or have permission to transfer. [WhatsApp import research](whatsapp-pack-import.md) |
| `whatsapp-business` | Local webhook JSON or `media:MEDIA_ID` from a sticker sent to the business number. Set `WHATSAPP_ACCESS_TOKEN` for sticker media. Graph API version defaults to `v27.0` and can be set with `WHATSAPP_GRAPH_API_VERSION`. Text messages with a public pack link use the catalog. An exact match between a received sticker and its identified public pack can recover the full pack. Other stickers remain individual entries. [Media webhook](https://www.postman.com/meta/whatsapp-business-platform/request/g1ktufl/received-media-message-with-sticker) |
| `whatsapp-desktop` | Select a pack from your own WhatsApp for Mac database snapshot and sticker assets using CLI options or a local JSON descriptor. [Desktop snapshot instructions](#whatsapp-desktop-snapshot) |
| `signal` | A `signal.art/addstickers` link. The URL fragment authorizes pack decryption. Use `--ref-file /path/to/share-link.txt` to keep the full link out of the command line. [Signal pack sharing](https://signal.org/blog/make-privacy-stick/) |
| `matrix` | `matrix:!room:example.org#my-pack`. Omit the fragment for the empty state key. Set `MATRIX_HOMESERVER` to your HTTPS server and set `MATRIX_ACCESS_TOKEN`. Client support and picker order depend on the client version. [Matrix image packs](https://spec.matrix.org/v1.19/client-server-api/#image-packs) |
| `slack` | Comma-separated custom emoji names or `all` to select up to 500 workspace originals. Set `SLACK_BOT_TOKEN` with `emoji:read`. [Slack emoji list](https://docs.slack.dev/reference/methods/emoji.list/) |
| `teams-api` | Comma-separated custom emoji names. Set `TEAMS_GRAPH_ACCESS_TOKEN` with the Graph beta custom emoji read permission. Graph beta is a preview. [Get custom emoji](https://learn.microsoft.com/en-us/graph/api/teamworkcustomemoji-get?view=graph-rest-beta) |

For LINE, Viber, KakaoTalk, WeChat, Messages, Teams, Snapchat, Instagram, TikTok, Google Messages and GIPHY, the provider entry accepts local source images or creator archives. The pack and favorites libraries in those apps are outside the file-based transfer. `line-animated` is an additional LINE receiver profile.

For an Apple Messages pack you own, ZIP its Xcode `.stickerpack` folder and upload the ZIP as **Sticker file or pack archive**, or use `--from imessage`. Sticker Fiesta follows the catalog order and preserves accessibility labels and supported raster animations. Use PNG, APNG, GIF, or JPEG artwork in the catalog. If the ZIP contains several Xcode or WhatsApp creator packs, choose one by name and sticker count in the web form. After exporting a pack, select **Choose another pack** to return to the picker, which shows how many packs are left. The server can reuse the upload for five minutes. After it expires, the web form resends the selected file for exports. In the CLI, use `archive.zip#PACK_NAME` for Xcode or `archive.zip#PACK_ID` for a WhatsApp creator manifest.

To open a WhatsApp creator pack offline on Android or iPhone, include its `contents.json` or `sticker_packs.wasticker` manifest and the artwork in the ZIP. The artwork can sit beside the manifest or in a folder named after the pack identifier. In Sticker Fiesta, select it from **Import file**. An archive with several creator packs opens a picker. The app uses the chosen pack's manifest order and splits packs over 30 when preparing the WhatsApp handoff.

A ZIP opened as a generic file is recognized as a WhatsApp chat export when it contains `_chat.txt`, an English `WhatsApp Chat …` transcript, or a localized transcript whose name contains WhatsApp alongside standard Android attachment filenames. Sticker Fiesta imports only sticker attachments from these archives. For an export with renamed or missing transcripts, choose **WhatsApp chat export ZIP** or use `--from whatsapp`.

## Receivers

| Receiver | Result |
| --- | --- |
| `files` | Portable ZIP with original assets, cover when available, and a manifest that preserves title, publisher, sequence, emoji and accessibility text. |
| `mobile` | One normalized `.stickerfiesta` file for the Android or iPhone Files picker. |
| `whatsapp` | Sticker Maker `.wastickers` archives. A WhatsApp pack holds 3–30 stickers. Sticker Fiesta preserves sequence across parts, pads a one- or two-sticker collection, and uses animated packs when the collection is mixed. [WhatsApp requirements](https://github.com/WhatsApp/stickers/blob/main/Android/README.md#sticker-art-and-app-requirements) |
| `telegram` | Creates a regular set of up to 120. Use `--target OWNER_ID/SET_SHORT_NAME` with the full `_by_<bot_username>` suffix and `TELEGRAM_BOT_TOKEN`. Existing set names need a different target. Sticker Fiesta stages all assets before creating the set and checks the published sticker count before reporting success. If the count is unconfirmed or differs from the source, open the reported set link before retrying. [Create sticker set](https://core.telegram.org/bots/api#createnewstickerset) |
| `telegram-update` | Replaces the contents of an existing bot-managed regular set at the same `--target OWNER_ID/SET_SHORT_NAME`. Use the bot that created the set. The source supplies the complete desired membership, order, title and emoji. Keep a backup before replacing your set. If Telegram fails partway through, re-run with the same source to reconcile it. [Set update API](https://core.telegram.org/bots/api#replacestickerinset) |
| `discord` | Adds custom server stickers individually. Set `DISCORD_BOT_TOKEN`, give the bot Create Guild Expressions, and pass a server or channel link or a server ID to `--target`. Available slots depend on boosts, and Lottie uploads require a Verified or Partnered server. Retrying the same pack reuses server stickers whose metadata and artwork match. A same-name sticker with an unverified match stops the transfer before any uploads. Sticker Fiesta can retry each rate-limited upload once, with up to 10 seconds of waiting across the pack. If the delay is longer or Discord limits the retry, Sticker Fiesta reports the confirmed count and when to try again, when Discord provides a delay. A running Sticker Fiesta server holds recent unconfirmed uploads for up to two minutes while Discord updates its list. After an unconfirmed CLI upload, check the guild before running the command again. [Discord sticker management](https://docs.discord.com/developers/resources/sticker#create-guild-sticker) · [Discord rate limits](https://docs.discord.com/developers/topics/rate-limits#exceeding-a-rate-limit) |
| `matrix` | Publishes or replaces one Matrix room image pack. Provide the room ID and state key through `--target`, plus the homeserver and token. The account needs permission to update the room's pack state. If the final publish fails, the previous room pack remains available and uploaded media can remain on the homeserver. The Matrix spec leaves display order up to the client. [Matrix image packs](https://spec.matrix.org/v1.19/client-server-api/#image-packs) |
| `signal` | Creator ZIP containing ordered PNG or APNG files, cover, title and emoji metadata. Unzip and drag the files into Signal Desktop's pack creator. Each animation must be three seconds or shorter. [Signal creator](https://support.signal.org/hc/en-us/articles/360031836512-Stickers) |
| `line` and `line-animated` | ZIP for LINE Creators Market. Static packs accept 8, 16, 24, 32, or 40 stickers. Animated packs accept 8, 16, or 24 and must meet the APNG frame and duration limits. Submit from the creator portal. [Static requirements](https://creator.line.me/en/guideline/sticker/) · [Animated requirements](https://creator.line.me/en/guideline/animationsticker/) |
| `imessage` | Ordered Xcode sticker asset catalog. Add it to a Sticker Pack App or Messages extension and build it with your Apple signing configuration. [Apple asset requirements](https://developer.apple.com/documentation/messages/adding-your-sticker-packs-to-messages) |
| `mobile` → Messages | Import the mobile file in a build with the Messages extension configured and tap **Add to Messages**. The collection appears in Sticker Fiesta's sticker browser in Messages. [iPhone setup](../ios/README.md#use-packs-in-messages) |
| `slack-api` | Publishes individual custom emoji on Slack Enterprise. Set the organization admin OAuth token in `SLACK_ADMIN_TOKEN` with scope `admin.teams:write`. [Slack Enterprise handoff](#slack-enterprise) |
| `giphy-api` | Uploads animated items with `GIPHY_API_KEY`. Set `--target` to comma-separated tags, or `-` for no tags. Optionally set an approved `GIPHY_CHANNEL`. Use your own artwork. Items get individual IDs. [GIPHY upload API](https://developers.giphy.com/docs/api/#upload-endpoint) |
| `teams-api` | Graph beta uploads individual custom emoji. Specify `--target NAME_PREFIX` and use a token with the Graph beta custom emoji create permission. [Create custom emoji](https://learn.microsoft.com/en-us/graph/api/teamworkmessaging-post-customemojis?view=graph-rest-beta) |
| `viber`, `kakao`, `wechat` | Artwork bundles with a manifest and instructions for the provider's manual creator. The creator owns submission, grouping and review. [Provider details](sticker-providers.md) |
| `slack`, `teams`, `snapchat`, `instagram`, `tiktok`, `google-messages`, `giphy` | Artwork and instructions for manual item-by-item import or upload. These handoffs apply to custom emoji, overlays, Cutouts or similar individual items. [Provider details](sticker-providers.md) |

## WhatsApp Business bot

Use an authorized Meta business number and app. Set `WHATSAPP_APP_SECRET`, `WHATSAPP_WEBHOOK_VERIFY_TOKEN`, `WHATSAPP_ACCESS_TOKEN`, and `WHATSAPP_PHONE_NUMBER_ID`.

If you use the [Docker Compose deployment](../README.md#deploy-with-docker-compose-and-https), create the bot’s environment file and add the overlay to your Compose commands.

```sh
cp deploy/whatsapp.env.example deploy/.whatsapp.env
chmod 600 deploy/.whatsapp.env
# Set the Meta values in deploy/.whatsapp.env before starting the bot.
docker compose --env-file deploy/.env -f deploy/compose.yaml -f deploy/compose.whatsapp.yaml up -d --build
```

Caddy serves `/webhook` and `/download/` on the same HTTPS hostname as Sticker Fiesta. The bot keeps its credentials and queue in a separate service and data volume. Keep using both Compose files while the bot is enabled. In Meta, set the callback URL to the deployment’s HTTPS `/webhook` and use the same verification token. Subscribe the Meta app to WhatsApp messages. Keep webhook query strings and download links out of proxy access logs. [Meta webhooks setup](https://developers.facebook.com/docs/graph-api/webhooks/getting-started/)

For a standalone installation, forward `/webhook` and `/download/` through your reverse proxy to the bot’s default listener at `127.0.0.1:8766`.

```sh
node src/cli.ts whatsapp-bot \
  --inbox ./exports/whatsapp-bot --public-base-url https://stickers.example.com
```

Send or forward a message with one public `wa.me/stickerpack/` link to receive a `.stickerfiesta` download. If the message contains several pack links, the bot asks you to send one at a time. If a single received sticker still carries a catalog pack ID and matches that catalog's assets, the bot can recover the whole pack. Otherwise it returns a one-sticker file. For a private collection you have permission to transfer, send `collect My pack`, send up to 120 stickers in order, and send `finish`. Use `status` to check how many stickers the bot received or `cancel` to clear the collection. Unfinished collections expire 24 hours after the last sticker was received or the collection was opened. Open the returned file in Sticker Fiesta within one hour. Anyone holding that link can download it until it expires.

The bot retries temporary delivery failures with the same reply and download link. A timeout after Meta accepted a message can produce a duplicate reply. If sending fails, send `finish` again while the collection remains open. The bot reuses the prepared download for an unchanged collection until the link expires.

To use Sticker Maker, open the `.wastickers` download. When a collection exceeds 30 stickers, download the combined ZIP, unzip it, and add each numbered part in WhatsApp.

To restore the whole collection in Sticker Fiesta, upload the combined ZIP on the web or use **Import file** in the mobile app. The mobile app can open the ZIP offline. Keep every numbered part in the ZIP.

## WhatsApp Business inbox

With an authorized Meta business number and app, set `WHATSAPP_APP_SECRET` and `WHATSAPP_WEBHOOK_VERIFY_TOKEN`. Run the capture server and point your HTTPS reverse proxy and Meta messages subscription at its `/webhook` path. The service binds to loopback by default. It checks the signature before saving sticker media references and exact public pack links, deduplicates repeated events, and discards other chat content.

```sh
node src/cli.ts capture-whatsapp --inbox ./exports/whatsapp-inbox
node src/cli.ts transfer \
  --from whatsapp-business --ref ./exports/whatsapp-inbox/EVENT.json \
  --to whatsapp --target ./exports/whatsapp-export
```

Use an actual inbox filename for `EVENT.json`, and set `WHATSAPP_ACCESS_TOKEN` to download sticker media. This mode is for operator-driven transfers. The bot and capture server have local protocol tests. Delivery and sticker metadata retention still need testing with a live Cloud API account. [Meta webhooks setup](https://developers.facebook.com/docs/graph-api/webhooks/getting-started/)

## WhatsApp desktop snapshot

Use a checkpointed copy of `Sticker.sqlite` and a copy of the matching sticker assets from your own WhatsApp for Mac data. List the packs and choose a `pack_id`. The output shows each pack’s declared sticker count and the number of sticker rows in the snapshot. Sticker Fiesta verifies the matching artwork and its stored order during export. [Documented Sticker.sqlite schema](https://github.com/americo/whatsapp-cli/blob/876797297051ae984a0fd9d61936ce3932b0e2b1/docs/WHATSAPP.md#7-auxiliary-database-stickersqlite)

```sh
node src/cli.ts whatsapp-desktop-packs --database ./Sticker.sqlite
node src/cli.ts transfer --from whatsapp-desktop \
  --database ./Sticker.sqlite --assets ./stickers --pack-id 'my-pack' --to mobile
```

Open the resulting `pack.stickerfiesta` in the mobile app to restore the full collection. Use `--to whatsapp` to generate numbered `.wastickers` files for Sticker Maker. These operations read the selected snapshot and assets locally. The database schema may vary between WhatsApp versions.

A local JSON descriptor also works. Paths in the descriptor are relative to its location, or absolute.

```json
{"database":"Sticker.sqlite","assets":"stickers","pack_id":"my-pack"}
```

```sh
node src/cli.ts transfer --from whatsapp-desktop \
  --ref snapshot.json --to whatsapp
```

## Slack Enterprise

First use `--to slack` to prepare the source collection. Extract the bundle and host its `stickers-01/` folder under an HTTPS directory Slack can reach, so the first PNG would be at `https://art.example.com/my-pack/stickers-01/001.png`. Use the same source again with `--to slack-api --target https://art.example.com/my-pack`. The tool checks that each hosted file matches the prepared artwork before uploading any emoji. Slack reads those same URLs. [Slack Admin API](https://docs.slack.dev/reference/methods/admin.emoji.add/)

## Add an adapter

Source adapters return an ordered `Pack` containing metadata and sticker bytes. File receivers write their artifacts to the temporary directory supplied by the transfer engine. The engine records checksums and publishes the completed directory. API receivers take a platform target and return the confirmed destination identifier. Register the adapter in the provider registry and cover its API contract with transport fixtures. [Pack model](../src/model.ts) · [Provider registry](../src/registry.ts) · [File publication](../src/transfer.ts)
