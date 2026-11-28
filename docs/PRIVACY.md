# Sticker Fiesta Privacy Policy

Last updated: November 28, 2026

Sticker Fiesta is designed to keep your sticker library and credentials on your own device.

## Data we collect

**We do not collect, store, sell, or share any personal data.** Sticker Fiesta has no analytics, no advertising SDKs, no crash-reporting servers, and no developer-operated backend.

## On-device storage

- **Telegram Bot Token (optional):** If you connect a Telegram bot token from `@BotFather`, Sticker Fiesta stores it in your device’s Keychain (iOS) or private app storage with backups disabled (Android). It is never transmitted to the developer.
- **Sticker library & pack files:** Synced sticker packs and imported `.stickerfiesta` files are stored locally on your device (and in your private App Group container when you enable the Messages extension).

## Third-party services you initiate

- **Telegram:** When you connect a bot token and track a Telegram sticker set, Sticker Fiesta makes HTTPS requests directly from your device to `https://api.telegram.org` to read the sticker set metadata and sticker files you requested.
- **WhatsApp:** When you tap **Add to WhatsApp**, Sticker Fiesta hands the selected sticker pack locally to the WhatsApp app installed on your device (via iOS local-only pasteboard with a 60-second expiration, or Android’s permission-restricted `ContentProvider`).

## Contact

For support or privacy questions, open an issue in the Sticker Fiesta repository or contact the developer via the App Store support link.
