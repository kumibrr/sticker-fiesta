# Sticker Fiesta for iPhone

Sticker Fiesta tracks Telegram sticker sets and imports sticker pack files on an iPhone. It opens WhatsApp’s sticker importer directly and can share packs with its Messages extension. It converts static images, Telegram TGS animations, and VP9 WebM videos on the device, preserving transparency. The app requires iOS 17 or later.

## Run on an iPhone

1. On a Mac, open `Sticker Fiesta.xcodeproj` in Xcode 16 or later. Use an Xcode version that supports your iPhone’s iOS version. Xcode downloads the pinned media dependencies on the first build.
2. In **Signing & Capabilities**, choose the same Apple development team for **Sticker Fiesta**, **StickerFiestaImportWidget**, and **StickerFiestaMessages**. If your team needs a unique bundle identifier, change the project-level `WUSSAT_BUNDLE_IDENTIFIER` build setting so all targets use the same prefix. Connect the iPhone, select it as the run destination, and click **Run**. [Apple’s device signing instructions](https://developer.apple.com/documentation/xcode/running-your-app-on-simulated-or-physical-devices)
3. Open Sticker Fiesta and tap **Connect to providers**. Enter your HTTPS Sticker Fiesta server address (unless bundled via `WUSSAT_SERVER_URL`), tap **Connect with Telegram**, and tap **Start** in the bot chat to sign in. Your Telegram bot token stays on the server and Sticker Fiesta stores only your session token in this iPhone’s Keychain.
4. Paste a Telegram or public WhatsApp (`https://wa.me/stickerpack/...`) sticker link, or import a `.stickerfiesta` / `.wastickers` file. Open the pack and tap **Add to WhatsApp** (confirm in WhatsApp, then return and tap **Mark added**). Allow paste if iOS asks.

## Import a pack file

Export a pack with `--to mobile` in the Sticker Fiesta CLI, then save the `.stickerfiesta` file to Files on the iPhone. Open the pack from Files with Sticker Fiesta, or tap **Import pack file** in the app and select the file. Telegram setup is optional for file imports. Tap **Add to WhatsApp** for a single part, or **Open next part** to start a large pack. To update a file import, select its updated export. Sticker Fiesta keeps your progress for unchanged parts. [Sticker Fiesta CLI](../README.md)

## Use packs in Messages

1. Register an App Group with your Apple development team, such as `group.com.example.stickerfiesta.messages`. In your development team’s identifiers, enable the group on both the main app’s App ID and the Messages extension’s App ID, which ends in `.Messages`. [Apple’s App Groups setup](https://developer.apple.com/documentation/xcode/configuring-app-groups)
2. In the project’s **Build Settings**, set `WUSSAT_MESSAGES_APP_GROUP` to the registered group and `WUSSAT_MESSAGES_ENTITLEMENTS` to `Shared/MessagesAppGroup.entitlements` for the configurations you use. Xcode applies the entitlement to **Sticker Fiesta** and **StickerFiestaMessages**. Builds with these two settings empty support the WhatsApp import workflow without App Group provisioning.
3. Run the app on your iPhone. Open a synced or imported pack and tap **Add to Messages**. In a Messages conversation, tap **+**, then select **Sticker Fiesta** from the app list. Choose a pack and tap a sticker to insert it, or drag it onto a message bubble.

Sticker Fiesta publishes one Messages pack per collection and preserves the sticker order. Tap **Add to Messages** again after updating the collection. The app saves PNG or animated PNG files under 500 KB each. If a sticker’s animation cannot be read or cannot fit the limit, the app identifies that sticker and keeps the last published pack. [Apple’s Messages sticker file limits](https://developer.apple.com/documentation/messages/mssticker/init(contentsoffileurl:localizeddescription:))

## Large sets and updates

WhatsApp’s limit is 30 stickers per pack, including packs created inside WhatsApp. A 30-sticker control pack imported into official WhatsApp Android 2.26.46.83. The same pack with one additional valid sticker received an explicit count error from WhatsApp. [WhatsApp’s built-in pack requirements](https://faq.whatsapp.com/1056840314992666/) · [WhatsApp’s iOS importer specification](https://github.com/WhatsApp/stickers/blob/main/iOS/README.md)

Sticker Fiesta keeps a large pack in one collection with numbered WhatsApp parts and preserves the original sticker order. Tap **Open next part** and add it in WhatsApp. Return to Sticker Fiesta, tap **Mark this part as imported**, and continue to the next part. WhatsApp does not report whether you added or canceled a part, so progress advances only when you mark it as imported. You can reopen a part if its import was canceled.

The first handoff for a set with more than 30 stickers starts a Live Activity when iOS allows it. The Lock Screen and Dynamic Island show the imported sticker count for the whole set. Tap the Live Activity to return to the set. Sticker Fiesta saves confirmations on the phone and briefly shows the completed count after the last part. If Live Activities are disabled, you can still see the same progress in Sticker Fiesta. [Apple’s Live Activities overview](https://developer.apple.com/documentation/activitykit)

For a set with fewer than three stickers, Sticker Fiesta repeats the last sticker to meet the import format’s minimum.

Use **Sync all** or **Sync now** to check tracked Telegram sets for changes. Sticker Fiesta also checks for updates on foreground launch when a set is overdue and asks iOS for a background check after roughly six hours. iOS decides when that job can run. When a part changes, import it again. Progress for unchanged parts carries over. Remove the older copy in WhatsApp if it still appears. Sticker Fiesta keeps the last complete snapshot if a Telegram check or conversion fails.

## Build checks

From this directory, on a Mac with Xcode:

```sh
xcodebuild -project 'Sticker Fiesta.xcodeproj' -scheme 'Sticker Fiesta' \
  -destination 'generic/platform=iOS Simulator' CODE_SIGNING_ALLOWED=NO build
swift test --package-path Core
```

The Swift core tests also run on Linux. WhatsApp’s pasteboard handoff can be verified on an iPhone with WhatsApp installed. [FFmpegKit binary notices and source](FFmpegKitVideo/NOTICE.md)
