# App Store & TestFlight Release Guide (iOS)

Sticker Fiesta’s native iOS project is in [ios/Sticker Fiesta.xcodeproj](../ios/Sticker%20Fiesta.xcodeproj) (iOS 17+, SwiftUI, Live Activities, and Messages extension).

## 1. Register identifiers in Apple Developer Portal

Before archiving in Xcode, choose a unique reverse-DNS bundle prefix you own (for example `com.yourname.stickerfiesta`) and register these identifiers under **Certificates, Identifiers & Profiles**:

1. **App Group:** Register `group.<team>.wussat.stickers` and replace `<team>` with your Apple Developer Team ID.
2. **Main App ID:** `com.yourname.stickerfiesta` — enable **App Groups** and attach the group above.
3. **Import Widget Extension ID:** `com.yourname.stickerfiesta.ImportWidget`
4. **Messages Extension ID:** `com.yourname.stickerfiesta.Messages` — enable **App Groups** and attach the same group above.

The App Group lets the containing app and embedded Messages extension share published packs. Use the same group on both App IDs and in their Release provisioning profiles. Refresh manually managed profiles after assigning the group. [Register an App Group](https://developer.apple.com/help/account/identifiers/register-an-app-group/) · [Enable app capabilities](https://developer.apple.com/help/account/identifiers/enable-app-capabilities/)

## 2. Configure Build Settings in Xcode (on macOS)

Open `ios/Sticker Fiesta.xcodeproj` in Xcode 16 or later:

1. Select the **Sticker Fiesta** project → **Build Settings**. Set these project-level values for **Release** and repeat them for **Debug** if you use it to test the signed builds.
   - `WUSSAT_BUNDLE_IDENTIFIER` = `com.yourname.stickerfiesta`
   - `WUSSAT_MESSAGES_APP_GROUP` = `group.<team>.wussat.stickers` using the exact registered identifier
   - `WUSSAT_MESSAGES_ENTITLEMENTS` = `Shared/MessagesAppGroup.entitlements`
   - `WUSSAT_SERVER_URL` = `https://your-sticker-fiesta-server.example.com` (optional bundled server address)
2. Under **Signing & Capabilities**, select your Apple Developer Team for all three targets:
   - `Sticker Fiesta`
   - `StickerFiestaImportWidget`
   - `StickerFiestaMessages`
3. Confirm that `CODE_SIGN_ENTITLEMENTS` resolves to `Shared/MessagesAppGroup.entitlements` for both **Sticker Fiesta** and **StickerFiestaMessages** in **Release**. The Import Widget uses its own signing profile.
4. Verify the project builds and passes tests on a Mac.
   ```sh
   cd ios
   swift test --package-path Core
   xcodebuild -project 'Sticker Fiesta.xcodeproj' -scheme 'Sticker Fiesta' -configuration Release \
     -destination 'generic/platform=iOS' archive -archivePath build/StickerFiesta.xcarchive
   ```
5. Test on a physical iPhone with WhatsApp installed.
   - Import a `.stickerfiesta` file (generated with `node src/cli.ts transfer --from files --ref ./artwork --to mobile`, or from the Sticker Fiesta Web App / Telegram Bot).
   - Tap **Add to WhatsApp**, confirm in WhatsApp, then return to Sticker Fiesta and tap **Mark added**.
   - Test a pack with more than 30 stickers and mark each part added to verify Live Activity and Dynamic Island progress.
   - Tap **Add to iMessage** and verify the pack appears in Apple Messages → **+** → **Sticker Fiesta**.

## 3. Verify Telegram bot sign-in

1. Run the Sticker Fiesta web server and Telegram bot together using `node src/cli.ts serve`. Configure the bot credentials on the server and use an HTTPS address reachable from the iPhone. [Server setup](../README.md#web-app-and-telegram-bot-recommended-no-mobile-app-required)
2. In Sticker Fiesta, open **Connect to providers**. If the build has no bundled address, enter the HTTPS address under **Sticker Fiesta Server** and tap **Save server address**.
3. Tap **Connect with Telegram**. Tap **Start** in the bot chat that opens, then return to Sticker Fiesta. Check that the Telegram section shows the signed-in account.
4. Paste a sample Telegram sticker set link and tap **Get from Telegram**. Check that the set appears in the gallery and can be synced.

## 4. Upload to App Store Connect

1. In Xcode: **Product → Archive** → **Distribute App → App Store Connect → Upload**.
2. `Info.plist` sets `ITSAppUsesNonExemptEncryption = false`. `PrivacyInfo.xcprivacy` declares no tracking and lists required reasons for file timestamps (`C617.1`), disk space (`E174.1`), and app-private UserDefaults (`CA92.1`).
3. For immediate personal use without waiting for review, add yourself to **TestFlight → Internal Testing** and install via the TestFlight app (valid 90 days per build, no Beta Review required).

## 5. App Store Review Checklist

When submitting for public App Store review:

- **Privacy Policy URL:** Host [docs/PRIVACY.md](PRIVACY.md) (e.g., via GitHub Pages or your domain) and paste the URL in App Store Connect.
- **App Privacy questionnaire.** Base your answers on the data practices of the submitted build and any bundled service. Review how that service handles Telegram account details and uploaded packs. [Apple’s App Privacy disclosure guidance](https://developer.apple.com/app-store/app-privacy-details/)
- **Demo and review notes (Guideline 2.1).** Attach or link an original sample `.stickerfiesta` pack for local import. For Telegram sync, keep a review server and its bot running, provide the HTTPS server address and a sample set link in **App Review Information → Notes**, and include the **Connect with Telegram → Start → return to Sticker Fiesta** steps. Ensure the review path is accessible if your bot restricts sign-in.
- **Third-party trademarks (Guideline 5.2):** Frame screenshots and description around managing and importing your own or authorized sticker packs ("Compatible with WhatsApp and Telegram", rather than implying affiliation with Meta or Telegram).
- **FFmpegKit / Open-source notices:** Third-party notices are already bundled in [ios/Wussat/Licenses/Third-Party-Notices.txt](../ios/Wussat/Licenses/Third-Party-Notices.txt) and [ios/FFmpegKitVideo/NOTICE.md](../ios/FFmpegKitVideo/NOTICE.md).
