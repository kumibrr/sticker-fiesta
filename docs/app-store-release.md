# App Store & TestFlight Release Guide (iOS)

Sticker Fiesta’s native iOS project is in [ios/Sticker Fiesta.xcodeproj](../ios/Sticker%20Fiesta.xcodeproj) (iOS 17+, SwiftUI, Live Activities, and Messages extension).

## 1. Register identifiers in Apple Developer Portal

Before archiving in Xcode, choose a unique reverse-DNS bundle prefix you own (for example `com.yourname.stickerfiesta`) and register these identifiers under **Certificates, Identifiers & Profiles**:

1. **App Group:** `group.com.yourname.stickerfiesta.messages`
2. **Main App ID:** `com.yourname.stickerfiesta` — enable **App Groups** and attach the group above.
3. **Import Widget Extension ID:** `com.yourname.stickerfiesta.ImportWidget`
4. **Messages Extension ID:** `com.yourname.stickerfiesta.Messages` — enable **App Groups** and attach the same group above.

> **Important for App Store Review:** Do not leave `WUSSAT_MESSAGES_APP_GROUP` empty for an App Store submission. The embedded Messages extension requires the configured App Group so reviewers can test **Add to Messages**.

## 2. Configure Build Settings in Xcode (on macOS)

Open `ios/Sticker Fiesta.xcodeproj` in Xcode 16 or later:

1. Select the **Sticker Fiesta** project → **Build Settings** → update these project-level settings for both **Debug** and **Release**:
   - `WUSSAT_BUNDLE_IDENTIFIER` = `com.yourname.stickerfiesta`
   - `WUSSAT_MESSAGES_APP_GROUP` = `group.com.yourname.stickerfiesta.messages`
   - `WUSSAT_MESSAGES_ENTITLEMENTS` = `Shared/MessagesAppGroup.entitlements`
   - `WUSSAT_SERVER_URL` = `https://your-sticker-fiesta-server.example.com` (optional; pre-fills the server URL so users only tap **Connect with Telegram**)
2. Under **Signing & Capabilities**, select your Apple Developer Team for all three targets:
   - `Sticker Fiesta`
   - `StickerFiestaImportWidget`
   - `StickerFiestaMessages`
3. Verify the project builds and passes tests on a Mac:
   ```sh
   cd ios
   swift test --package-path Core
   xcodebuild -project 'Sticker Fiesta.xcodeproj' -scheme 'Sticker Fiesta' \
     -destination 'generic/platform=iOS' archive -archivePath build/StickerFiesta.xcarchive
   ```
4. Test on a physical iPhone with WhatsApp installed:
   - Import a `.stickerfiesta` file (generated with `node src/cli.ts transfer --from files --ref ./artwork --to mobile`, or from the Sticker Fiesta Web App / Telegram Bot).
   - Tap **Add to WhatsApp** and confirm in WhatsApp.
   - Test a >30-sticker pack to verify the Live Activity / Dynamic Island progress.
   - Tap **Add to Messages** and verify the pack appears in Apple Messages → **+** → **Sticker Fiesta**.

## 3. Upload to App Store Connect

1. In Xcode: **Product → Archive** → **Distribute App → App Store Connect → Upload**.
2. `Info.plist` already sets `ITSAppUsesNonExemptEncryption = false` and `PrivacyInfo.xcprivacy` declares zero tracking and zero collected data types (`FileTimestamp` reason `C617.1`, `DiskSpace` reason `E174.1` for FFmpegKit's `libavfilter`).
3. For immediate personal use without waiting for review, add yourself to **TestFlight → Internal Testing** and install via the TestFlight app (valid 90 days per build, no Beta Review required).

## 4. App Store Review Checklist

When submitting for public App Store review:

- **Privacy Policy URL:** Host [docs/PRIVACY.md](PRIVACY.md) (e.g., via GitHub Pages or your domain) and paste the URL in App Store Connect.
- **App Privacy questionnaire:** Select **No, we do not collect data from this app**.
- **Demo / Review Notes (Guideline 2.1):** Explain clearly how reviewers can test both flows without needing external infrastructure:
  1. Mention that **Import pack file** works immediately without any Telegram account, and attach or link a sample `.stickerfiesta` file (created from original artwork you own).
  2. If reviewers want to test Telegram sync, either supply a dedicated test BotFather token and a sample original Telegram sticker set short name in App Store Connect’s **App Review Information → Notes** (revoke the demo token after approval), or note that Telegram sync uses a user-supplied BotFather token.
- **Third-party trademarks (Guideline 5.2):** Frame screenshots and description around managing and importing your own or authorized sticker packs ("Compatible with WhatsApp and Telegram", rather than implying affiliation with Meta or Telegram).
- **FFmpegKit / Open-source notices:** Third-party notices are already bundled in [ios/Wussat/Licenses/Third-Party-Notices.txt](../ios/Wussat/Licenses/Third-Party-Notices.txt) and [ios/FFmpegKitVideo/NOTICE.md](../ios/FFmpegKitVideo/NOTICE.md).
