# Sticker Fiesta Privacy Policy

Last updated November 29, 2026

Sticker Fiesta stores your sticker library on your device. When you use a server-backed feature, the app sends the information needed for that action to your configured Sticker Fiesta server.

## Data we collect

The Sticker Fiesta app includes no analytics, advertising SDKs, or crash reporting. We do not sell personal data. Your Sticker Fiesta server is operated separately. Its operator controls how the server logs, stores, and deletes the data it receives.

## On-device storage

- **Telegram sign-in session (optional).** If you sign in through the Sticker Fiesta Telegram bot, the app stores your session token in your device’s Keychain on iOS or in private app storage with backups disabled on Android. The bot token stays on the server.
- **Sticker library and pack files.** Synced sticker packs and imported `.stickerfiesta` files are stored on your device. Packs you add to Messages are copied to the app’s private App Group container.

## Server and provider requests

- **Telegram sign-in and sync.** When you approve sign-in in Telegram, the bot provides the configured Sticker Fiesta server with your Telegram user ID, name, and username if available. The server uses them to create your session. The app sends the session token to that server to authenticate requests. Tracked Telegram sticker-set requests go through the server to the Telegram API to fetch the set metadata and artwork.
- **Provider imports.** For server-backed imports, the app sends the provider name and the link or reference you enter to your configured Sticker Fiesta server. A reference can include a pack ID, a Discord server ID, or a Signal share link with a pack key. The app tries to fetch public WhatsApp links directly from WhatsApp first and sends the link to the server if direct import fails and a server is configured.
- **Archive conversion and publishing.** When you import an archive or artwork that requires conversion, the app uploads the selected file to your configured server. An uploaded chat-export ZIP goes to the server in full and may contain messages or other media. For server-backed **Send to…** actions, the app uploads the selected pack’s artwork and metadata, along with the destination you specify. The server may store the resulting exports and sends relevant content to the destination provider if you choose to publish it.
- **On-device handoffs.** Opening a `.stickerfiesta` file imports it locally. **Add to WhatsApp** shares the selected part with WhatsApp using a local-only pasteboard that expires after 60 seconds on iOS or a permission-restricted content provider on Android. **Add to iMessage** uses the private App Group container on iOS.

## Contact

For support or privacy questions, open an issue in the Sticker Fiesta repository or contact the developer via the App Store support link.
