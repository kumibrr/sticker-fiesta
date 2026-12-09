# App Store & TestFlight Release Guide (iOS)

Sticker Fiesta’s native iOS project is in [ios/Sticker Fiesta.xcodeproj](../ios/Sticker%20Fiesta.xcodeproj) (iOS 17+, SwiftUI, Live Activities, and Messages extension).

## 1. Register identifiers in Apple Developer Portal

Before archiving in Xcode, choose a unique reverse-DNS bundle prefix you own (for example `com.yourname.stickerfiesta`) and register these identifiers under **Certificates, Identifiers & Profiles**:

1. **App Group:** Register `group.<team>.stickerfiesta.stickers` and replace `<team>` with your Apple Developer Team ID.
2. **Main App ID:** `com.yourname.stickerfiesta` — enable **App Groups** and attach the group above.
3. **Import Widget Extension ID:** `com.yourname.stickerfiesta.ImportWidget`
4. **Messages Extension ID:** `com.yourname.stickerfiesta.Messages` — enable **App Groups** and attach the same group above.

The App Group lets the containing app and embedded Messages extension share published packs. Use the same group on both App IDs and in their Release provisioning profiles. Refresh manually managed profiles after assigning the group. [Register an App Group](https://developer.apple.com/help/account/identifiers/register-an-app-group/) · [Enable app capabilities](https://developer.apple.com/help/account/identifiers/enable-app-capabilities/)

## 2. Configure Build Settings in Xcode (on macOS)

For App Store Connect, open `ios/Sticker Fiesta.xcodeproj` in Xcode 26 or later and archive with the iOS 26 SDK or newer. The app deployment target remains iOS 17. [Apple SDK requirements](https://developer.apple.com/support/upcoming-requirements/requirement-20260428a/)

1. Select the **Sticker Fiesta** project → **Build Settings**. Set these project-level values for **Release** and repeat them for **Debug** if you use it to test the signed builds.
   - `STICKER_FIESTA_BUNDLE_IDENTIFIER` = `com.yourname.stickerfiesta`
   - `STICKER_FIESTA_MESSAGES_APP_GROUP` = `group.<team>.stickerfiesta.stickers` using the exact registered identifier
   - `STICKER_FIESTA_MESSAGES_ENTITLEMENTS` = `Shared/MessagesAppGroup.entitlements`
   - `STICKER_FIESTA_SERVER_URL` = `https://your-sticker-fiesta-server.example.com` (optional bundled server address)
2. Under **Signing & Capabilities**, select your Apple Developer Team for all three targets:
   - `Sticker Fiesta`
   - `StickerFiestaImportWidget`
   - `StickerFiestaMessages`
3. Confirm that `CODE_SIGN_ENTITLEMENTS` resolves to `Shared/MessagesAppGroup.entitlements` for both **Sticker Fiesta** and **StickerFiestaMessages** in **Release**. The Import Widget uses its own signing profile.
4. On a Mac, check the resolved Release settings before archiving. The Python 3 preflight checks the selected iOS SDK and signing settings for all three targets. It verifies that the app and Messages extension point to the same App Group in their entitlements and Info.plist files. Xcode verifies the certificates and profiles during the archive.
   ```sh
   cd ios
   python3 check-release-settings.py &&
   swift test --package-path Core &&
   xcodebuild -project 'Sticker Fiesta.xcodeproj' -scheme 'Sticker Fiesta' -configuration Release \
     -destination 'generic/platform=iOS' archive -archivePath build/StickerFiesta.xcarchive &&
   python3 check-release-settings.py --archive build/StickerFiesta.xcarchive
   ```
   If you already have the pinned dependencies in a prepared Xcode `SourcePackages` directory, pass `--package-cache /path/to/SourcePackages` to the preflight.

   For a command-line archive from the source ZIP, you can put your registered signing settings in a local `.xcconfig` outside the checkout.

   ```xcconfig
   DEVELOPMENT_TEAM = YOURTEAMID
   STICKER_FIESTA_BUNDLE_IDENTIFIER = com.yourname.stickerfiesta
   STICKER_FIESTA_MESSAGES_APP_GROUP = group.YOURTEAMID.stickerfiesta.stickers
   STICKER_FIESTA_MESSAGES_ENTITLEMENTS = Shared/MessagesAppGroup.entitlements
   ```

   Pass `--xcconfig /path/to/Release.xcconfig` to the preflight and `-xcconfig /path/to/Release.xcconfig` to `xcodebuild archive` so they use the same settings. The finished-archive check reads the archive's embedded settings and signatures.

   The archive check verifies the recorded iOS SDK for each bundle, nested code signatures, the Messages App Group in the signed entitlements, matching app and extension versions, and the bundled privacy manifest. It also checks the declarations for Live Activity resume links, the WhatsApp handoff, and opening `.stickerfiesta` and `.wastickers` files. Use Xcode Organizer for App Store Connect distribution validation. [Inspect signed entitlements](https://developer.apple.com/documentation/technotes/tn3125-inside-code-signing-provisioning-profiles)
5. Test on a physical iPhone with WhatsApp installed.
   - Save [Fiesta Tickets](../assets/release-demo/Fiesta-Tickets.stickerfiesta) in Files and import it. It contains 31 numbered stickers, grouped as one collection with WhatsApp parts of 28 and 3.
   - In Airplane Mode with the server address cleared, open **Send to… → Export a file → Save Sticker Fiesta backup**. Cancel the Files picker once, reopen it, and save locally. Verify the app shows the saved filename, Files lists it with the `.stickerfiesta` extension, and importing the saved backup restores all 31 tickets in order.
   - In Airplane Mode, import [Fiesta Tickets Part 1](../assets/release-demo/Fiesta-Tickets-Part-1.wastickers) from local Files. Verify the title, cover, and tickets 01–28 in order. Rename a copy to `.zip` and import it. Check that Sticker Fiesta reuses the saved collection.
   - With the server address cleared, select a ZIP that needs conversion. Save the address and check that the filename stays visible and the destination appears. Cancel once, then reopen the file and choose **Upload and import**.
   - Tap **Open WhatsApp**, confirm in WhatsApp, then return to Sticker Fiesta and tap **Mark added**.
   - Open the 3-sticker part of Fiesta Tickets first. It contains tickets 29–31. Verify the count stays at 0 until you tap **Mark added**. Tap the Live Activity to return to the opened part, then confirm it. Check for 3 of 31 on the Lock Screen or Dynamic Island and verify the app scrolls to the remaining part. From the library, use **Resume WhatsApp import** and verify it returns to that part. Confirm it and check that the app scrolls to **31 of 31 stickers added**.
   - In a separate pass, open a WhatsApp part and close Sticker Fiesta before confirming it. Relaunch Sticker Fiesta and verify **Resume WhatsApp import** opens at that part with the previous confirmed count.
   - With a server connected, open **Send to… → Export a file → WhatsApp (.wastickers)**. Verify **Download all (ZIP)** opens the ZIP directly. Expand **Individual parts**, download Part 2, and check that it contains tickets 29–31. In Airplane Mode, import the combined ZIP intact and verify that it restores all 31 tickets in order as one collection. Open a copy with the `.wastickers` extension from Files and verify it reuses the same collection.
   - In Airplane Mode, open **Settings → Privacy policy** and verify that the policy displays. Sign in with a test Telegram account after reconnecting, then use **Settings → Telegram account → Delete account**. Check that the account signs out and packs already saved on the iPhone are still available.
   - Tap **Add to Messages** and verify the pack appears in Apple Messages → **+** → **Sticker Fiesta**.

## 3. Verify Telegram bot sign-in

1. Run the Sticker Fiesta web server and Telegram bot together using `node src/cli.ts serve`. Configure the bot credentials on the server and use an HTTPS address reachable from the iPhone. [Server setup](../README.md#web-app-and-telegram-bot-recommended-no-mobile-app-required)
2. In Sticker Fiesta, open **Settings** from the library. If the build has no bundled address, enter the HTTPS address under **Sticker Fiesta Server** and tap **Save server address**.
3. Tap **Connect with Telegram**. Tap **Start** in the bot chat that opens, then return to Sticker Fiesta. Check that the Telegram section shows the signed-in account.
4. Return to the library, then open **Add from a link → Telegram**, paste a sample sticker set link, and tap **Import pack**. Check that the set appears in the gallery and can be synced.

## 4. Upload to App Store Connect

1. In Xcode: **Product → Archive** → **Distribute App → App Store Connect → Upload**.
2. `Info.plist` sets `ITSAppUsesNonExemptEncryption = false`. `PrivacyInfo.xcprivacy` declares no tracking and lists required reasons for file timestamps (`C617.1`), disk space (`E174.1`), and app-private UserDefaults (`CA92.1`).
3. For immediate personal use without waiting for review, add yourself to **TestFlight → Internal Testing** and install via the TestFlight app (valid 90 days per build, no Beta Review required).

## 5. App Store Review Checklist

When submitting for public App Store review:

- **Support URL** is `https://stickerfiesta.app/support`. Set `STICKER_FIESTA_HOST=stickerfiesta.app` and `STICKER_FIESTA_SUPPORT_EMAIL=israeldlbarreral@gmail.com` in the production environment file. After deployment, verify that the signed-out page shows the email address and any other contact details required for your storefronts. [App Store Connect support URL requirements](https://developer.apple.com/help/app-store-connect/reference/app-information/platform-version-information/)
- **Privacy Policy URL** is `https://stickerfiesta.app/privacy`. Open it while signed out before adding the URL to App Store Connect. [Sticker Fiesta privacy policy](PRIVACY.md)
- **App Privacy questionnaire.** Base your answers on the data practices of the submitted build and any bundled service. Review how that service handles Telegram account details and uploaded packs. [Apple’s App Privacy disclosure guidance](https://developer.apple.com/app-store/app-privacy-details/)
- **Demo and review notes (Guideline 2.1).** Attach or link the original [Fiesta Tickets demo pack](../assets/release-demo/Fiesta-Tickets.stickerfiesta) and tell reviewers to open it from Files. For Telegram sync, keep a review server and its bot running, provide the HTTPS server address and a sample set link in **App Review Information → Notes**, and include the **Settings → Connect with Telegram → Start → return to Sticker Fiesta** steps. Ensure the review path is accessible if your bot restricts sign-in.
- **Third-party trademarks (Guideline 5.2):** Frame screenshots and description around managing and importing your own or authorized sticker packs ("Compatible with WhatsApp and Telegram", rather than implying affiliation with Meta or Telegram).
- **FFmpegKit / Open-source notices:** Third-party notices are already bundled in [ios/StickerFiesta/Licenses/Third-Party-Notices.txt](../ios/StickerFiesta/Licenses/Third-Party-Notices.txt) and [ios/FFmpegKitVideo/NOTICE.md](../ios/FFmpegKitVideo/NOTICE.md).

## Pre-Submission Reminder: WhatsApp "View Sticker Pack" Store Links

Before submitting to the App Store and Google Play (once the live store IDs/URLs are known):
- **iOS (`ios/Core/Sources/StickerFiestaCore/StickerLibrary.swift`):** Add `ios_app_store_link` (`https://apps.apple.com/app/id<APP_STORE_ID>`) and `android_play_store_link` (`https://play.google.com/store/apps/details?id=dev.stickerfiesta.stickers`) to the WhatsApp pasteboard `Payload`.
- **Android (`app/src/main/java/dev/stickerfiesta/stickers/WhatsAppStickerProvider.java`):** Populate `android_play_store_link` and `ios_app_download_link` in `addPack()`.
- **Note:** WhatsApp strictly validates official store domains (`apps.apple.com` / `itunes.apple.com` and `play.google.com`) and rejects custom `https://` redirect URLs.
