# Sticker Fiesta for iPhone

Sticker Fiesta tracks Telegram sticker sets and imports sticker pack files on an iPhone. It opens WhatsApp’s sticker importer directly and can share packs with its Messages extension. It converts static images, Telegram TGS animations, and VP9 WebM videos on the device, preserving transparency. The app requires iOS 17 or later.

## Run on an iPhone

1. On a Mac, open `Sticker Fiesta.xcodeproj` in Xcode 16 or later. Use an Xcode version that supports your iPhone’s iOS version. Xcode downloads the pinned media dependencies on the first build.
2. In **Signing & Capabilities**, choose the same Apple development team for **Sticker Fiesta**, **StickerFiestaImportWidget**, and **StickerFiestaMessages**. If your team needs a unique bundle identifier, change the project-level `STICKER_FIESTA_BUNDLE_IDENTIFIER` build setting so all targets use the same prefix. Connect the iPhone, select it as the run destination, and click **Run**. [Apple’s device signing instructions](https://developer.apple.com/documentation/xcode/running-your-app-on-simulated-or-physical-devices)
3. For Telegram imports, open **Settings** from the library. Enter your HTTPS Sticker Fiesta server address (unless bundled via `STICKER_FIESTA_SERVER_URL`), tap **Connect with Telegram**, and tap **Start** in the bot chat to sign in. Your Telegram bot token stays on the server and Sticker Fiesta stores only your session token in this iPhone’s Keychain.
4. Open **Add from a link**, choose a source, enter the link or reference, and tap **Import pack**. For a local `.stickerfiesta` or `.wastickers` file, tap **Import file** from the library. In the pack, tap **Open WhatsApp**, confirm in WhatsApp, then return and tap **Mark added**. Allow paste if iOS asks.

## Import a pack file

Open a pack from Files with Sticker Fiesta, or tap **Import file** in the app. Sticker Fiesta backups, `.wastickers` files, and complete numbered WhatsApp ZIPs work offline. Open the combined ZIP intact to restore one collection. A creator ZIP with its `contents.json` or `sticker_packs.wasticker` manifest also works offline, with a pack picker when the ZIP contains several packs.

If a file needs conversion, enter a Sticker Fiesta server address when prompted. Saving the address keeps the file selected. Review the filename, file size, and server address, then choose **Upload and import** to send the full file. If the server finds several packs, choose the one to import, for example from a ZIP of Xcode sticker catalogs.

Use **Send to… → Export a file → Save Sticker Fiesta backup** to save one `.stickerfiesta` file for the whole collection in Files. With a server connected, the same screen lists conversion formats. A multipart WhatsApp export offers a combined ZIP and each `.wastickers` archive.

Tap a pack’s artwork in the library or **View stickers** in its details to browse the full pack in its original order.

Use `--to mobile` in the CLI to export a `.stickerfiesta` file. Reimport a newer export of the same pack to retain progress for unchanged parts. [Sticker Fiesta CLI](../README.md)

## Use packs in Messages

1. Register an App Group with your Apple development team, such as `group.com.example.stickerfiesta.messages`. In your development team’s identifiers, enable the group on both the main app’s App ID and the Messages extension’s App ID, which ends in `.Messages`. [Apple’s App Groups setup](https://developer.apple.com/documentation/xcode/configuring-app-groups)
2. In the project’s **Build Settings**, set `STICKER_FIESTA_MESSAGES_APP_GROUP` to the registered group and `STICKER_FIESTA_MESSAGES_ENTITLEMENTS` to `Shared/MessagesAppGroup.entitlements` for the configurations you use. Xcode applies the entitlement to **Sticker Fiesta** and **StickerFiestaMessages**. Builds with these two settings empty support the WhatsApp import workflow without App Group provisioning.
3. Run the app on your iPhone. Open a synced or imported pack and tap **Add to Messages**. In a Messages conversation, tap **+**, then select **Sticker Fiesta** from the app list. Choose a pack and tap a sticker to insert it, or drag it onto a message bubble.

Sticker Fiesta publishes one Messages pack per collection and preserves the sticker order. Tap **Add to Messages** again after updating the collection. The app saves PNG or animated PNG files under 500 KB each. If a sticker’s animation cannot be read or cannot fit the limit, the app identifies that sticker and keeps the last published pack. [Apple’s Messages sticker file limits](https://developer.apple.com/documentation/messages/mssticker/init(contentsoffileurl:localizeddescription:))

## Large sets and updates

WhatsApp’s limit is 30 stickers per pack, including packs created inside WhatsApp. A 30-sticker control pack imported into official WhatsApp Android 2.26.46.83. The same pack with one additional valid sticker received an explicit count error from WhatsApp. [WhatsApp’s built-in pack requirements](https://faq.whatsapp.com/1056840314992666/) · [WhatsApp’s iOS importer specification](https://github.com/WhatsApp/stickers/blob/main/iOS/README.md)

Sticker Fiesta keeps a large pack in one collection with numbered WhatsApp parts and preserves the original sticker order. Each part shows its sticker count. Tap **Open WhatsApp** on the part you want to add. After adding it, return to Sticker Fiesta and tap **Mark added** to advance the count. Tap **Undo** next to **Added** to correct your progress. If you canceled the import, use **Open WhatsApp again** to retry the same part.

The first handoff for a set with more than 30 stickers starts a Live Activity when iOS allows it. The Lock Screen and Dynamic Island show the imported sticker count for the whole set. Tap the Live Activity or **Resume WhatsApp import** on the pack in your library to open the parts list. The list opens at a part awaiting confirmation or at the next unconfirmed part. Sticker Fiesta saves confirmations on the phone and briefly shows the completed count after the last part. [Apple’s Live Activities overview](https://developer.apple.com/documentation/activitykit)

For a set with fewer than three stickers, Sticker Fiesta repeats the last sticker to meet the import format’s minimum.

Use **Sync all** or **Sync now** to check tracked Telegram sets for changes. Sticker Fiesta also checks for updates on foreground launch when a set is overdue and asks iOS for a background check after roughly six hours. iOS decides when that job can run. When the number of parts stays the same, Sticker Fiesta keeps existing part boundaries where the updated pack fits. Progress for unchanged parts carries over. If a sync or file update changes an unfinished import, use **Review WhatsApp update** in the library to open and confirm the replacement parts. This works even if the collection shrinks to one part. Remove any older parts that are still listed in WhatsApp. Sticker Fiesta keeps the last complete snapshot if a Telegram check or conversion fails.

## Build checks

From this directory, on a Mac with Xcode:

```sh
xcodebuild -project 'Sticker Fiesta.xcodeproj' -scheme 'Sticker Fiesta' \
  -destination 'generic/platform=iOS Simulator' CODE_SIGNING_ALLOWED=NO build
swift test --package-path Core
```

The Swift core tests also run on Linux. WhatsApp’s pasteboard handoff can be verified on an iPhone with WhatsApp installed. [FFmpegKit binary notices and source](FFmpegKitVideo/NOTICE.md)

For an installable simulator build, use ad hoc signing so iOS can load the bundled media frameworks.

```sh
xcodebuild -project 'Sticker Fiesta.xcodeproj' -scheme 'Sticker Fiesta' \
  -destination 'generic/platform=iOS Simulator' \
  CODE_SIGNING_ALLOWED=YES CODE_SIGN_IDENTITY=- DEVELOPMENT_TEAM= build
```
