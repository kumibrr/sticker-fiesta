# Sticker Fiesta store privacy worksheet

This draft covers the Sticker Fiesta 1.0.1 candidate 10 mobile apps and the standard Sticker Fiesta server with Telegram sign-in. Use it to prepare App Store Connect **App Privacy** and Play Console **Data safety**. Confirm the production server, log and backup policies, enabled providers, and SDKs before submitting. Local library and file operations are available without signing in.

## Proposed disclosures

| Data and source | App Store Connect | Google Play |
| --- | --- | --- |
| Telegram display name returned by the bot when the user approves sign-in | **Name**, linked to the user, for **App Functionality**. | **Name**, collected, optional, for **Account management** and **App functionality**. |
| Telegram numeric ID and optional username or handle | **User ID**, linked to the user, for **App Functionality**. | **User IDs**, collected, optional, for **Account management** and **App functionality**. |
| Sticker pack artwork, including still images and video files submitted for conversion | **Photos or Videos**, linked to the user when saved in authenticated exports, for **App Functionality**. | **Photos** and **Videos**, collected, optional, for **App functionality**. |
| Uploaded pack archives and filenames, pack titles and other metadata, and provider references retained for sync | **Other User Content**, linked to the user for saved packs and tracking, for **App Functionality**. | **Files and docs** for uploaded archives and filenames, and **Other user-generated content** for saved pack metadata and references. Collected, optional, for **App functionality**. |

The optional server features are core app functionality. Approved sign-ins create account records, tracked references persist, and generated exports and previews can stay on disk. Disclose those data types even when the user chooses the feature. Both stores distinguish account identifiers from device identifiers. A Telegram handle belongs with **User ID**. The first and last names returned by Telegram belong with **Name**. [Apple App Privacy details](https://developer.apple.com/app-store/app-privacy-details/) · [Google Play Data safety definitions](https://support.google.com/googleplay/android-developer/answer/10787469)

## Chat-export ZIPs and third-party destinations

- The upload endpoint receives the complete selected archive and writes it to a temporary file. The WhatsApp chat reader extracts sticker artwork and skips the chat transcript. The handler removes the upload after processing. Generated sticker exports can remain, and the original filename can persist in an export reference or pack title. For Google Play, include **Other in-app messages** and any other separately classified data types present in the supported chat export and transmitted off the device. The uploaded archive is stored on disk while processed, outside Google’s in-memory ephemeral processing definition. For Apple, verify whether any message content or attachments remain accessible beyond servicing the request. Disclose retained message text as **Emails or Text Messages** and classify any other retained media by type. Check logs, backups, and failed jobs as well as the normal cleanup path. [Google Play Data safety definitions](https://support.google.com/googleplay/android-developer/answer/10787469) · [Apple App Privacy details](https://developer.apple.com/app-store/app-privacy-details/)
- The app can deliver artwork to WhatsApp or Messages on-device and can send content to third-party providers when the user requests publication. Check each enabled route and its confirmation screen before relying on Google Play’s exception for a specific user action where the transfer is reasonably expected. Treat any additional transfer by an operator or provider as a separate review item. Apply Apple’s third-party partner disclosure rules to the actual release. [Google Play Data safety definitions](https://support.google.com/googleplay/android-developer/answer/10787469) · [Apple App Privacy details](https://developer.apple.com/app-store/app-privacy-details/)

## Store form answers to verify against production

| Store field | Candidate evidence and final input |
| --- | --- |
| Privacy policy URL | Use the production HTTPS address ending in `/privacy`. Confirm the page opens while signed out and the store support contact is provided. Explain that export links allow anyone with the link to download the export while it remains available. Review whether deployment logs retain these links. |
| Account deletion | The app offers **Settings → Telegram account → Delete account**. The production `/account` URL must let a signed-out visitor sign in with Telegram and delete the Sticker Fiesta account without reinstalling Sticker Fiesta. Verify revocation of sessions and removal of the test account’s tracked packs, server exports, and previews. Confirm the deletion or retention policy for logs and backups. |
| Encrypted in transit | The updated Android release source requires HTTPS for configured servers and blocks app cleartext traffic. The original candidate 10 Android binaries permit HTTP on three local test addresses. Use the rebuilt release and verify the actual production path for all collected data, including any proxy-to-server hop and enabled integrations, before answering **Yes** to Google’s all-data question. |
| Tracking and advertising | Candidate 10 has no app analytics, advertising SDK, or crash-reporting integration. Base the final disclosure on the signed build, the production server and proxy logging, any enabled integrations, and how third parties use the submitted data. Sticker pack sync tracks changes to packs. |

For Google Play, enter the public production account-deletion URL and verify it after deployment. Candidate 10’s original iOS manifest has an empty `NSPrivacyCollectedDataTypes` array. The updated iOS source declares the four Apple categories listed above, and the archive verifier checks that the bundle contains the current manifest. Build a new archive for submission and complete the separate App Store Connect questionnaire for the actual deployment. [Google Play account deletion](https://support.google.com/googleplay/android-developer/answer/13327111) · [Apple privacy manifest guidance](https://developer.apple.com/documentation/technotes/tn3184-adding-data-collection-details-to-your-privacy-manifest) · [App Store Connect privacy settings](https://developer.apple.com/help/app-store-connect/manage-app-information/manage-app-privacy/)

## Source checked

- Server sign-in, session lifetime and deletion in [tracker.ts](../src/tracker.ts) and Telegram approval in [telegram-bot.ts](../src/telegram-bot.ts).
- Authenticated uploads, stored exports, and the public account route in [webapp.ts](../src/webapp.ts). Chat archive handling in [archives.ts](../src/archives.ts).
- Mobile server clients for [Android](../app/src/main/java/dev/wussat/stickers/ServerClient.java) and [iOS](../ios/Core/Sources/WussatCore/ServerClient.swift), [Android’s network configuration](../app/src/main/res/xml/network_security_config.xml), and the [iOS privacy manifest](../ios/Wussat/PrivacyInfo.xcprivacy).
- [Bundled and web privacy policy](../assets/privacy/PrivacyPolicy.html).
