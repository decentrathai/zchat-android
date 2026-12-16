# Changelog
All notable changes to this application will be documented in this file.

The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.0.0/),
and this application adheres to [Semantic Versioning](https://semver.org/spec/v2.0.0.html).

Supported section titles:
- Added, Changed, Fixed, Removed

**Please be aware that this changelog primarily focuses on user-related modifications, emphasizing changes that can
directly impact users rather than highlighting other key architectural updates.**

## [Unreleased]

## [2.13.2 (21302)] - 2026-12-16

### Changed:
- Required for the Zcash network upgrade of December 2026 (NU8). The upgrade starts at block 3,685,000, around 17 December 2026. ZChat now uses an updated Zcash library that knows the new rules, so your payments and on-chain messages are accepted after the upgrade. After it, ZChat 2.13.1 and older can't send ZEC or on-chain messages. Your ZEC stays on the blockchain. Don't uninstall ZChat: uninstalling deletes your chats.
- Payments into the old Sapling pool from your other funds are refused. From this upgrade the Zcash network no longer accepts them, so ZChat stops such a payment before anything is sent and says Not sent, nothing was paid. If the address starts with zs1 or can only receive into Sapling, ask your contact for a current address. If only the change would go back into Sapling, try a smaller amount. ZChat already refuses these payments before the upgrade starts.
- Automatic setup steps say when they are refused. If ZChat can't send an automatic step for a contact or a group for this Sapling reason, a short notice names the contact, says the step was not sent and nothing was paid, and why.

## [2.13.1 (21301)] - 2026-11-18

### Added:
- Messages and calls after a restart. If background sync is on, ZChat listens for Tunnel and Open messages and calls again after you restart your phone, without you opening it first.
- A notification when an update is required. If your version can no longer send, ZChat tells you with a notification, not only with the bar inside the app. The notice goes away once the network accepts your version again.
- Hang up on the lock screen. During a call, the call card on the lock screen has a Hang up button. It does not show your contact's name there.
- Venice and NEAR Intents by name. The AI tab shows the Built in Venice badge, and Swap names NEAR Intents, the service that carries out swaps.

### Changed:
- Coming from 2.12.4 or older? Zcash upgraded its network this year, and older versions can't send on it. Keep ZChat open while it catches up; until then your balance may look incomplete. Don't uninstall ZChat: uninstalling deletes your chats.
- Pictures sent with Send File lose their hidden data. A JPEG, PNG or WebP picture sent with Send File loses its location, camera and other hidden data, as photos sent with Send Image do. Picture formats ZChat can't clean (HEIC, AVIF, TIFF, JPEG XL, PSD) are not sent with Send File; send them with Send Image. A file whose content is not the GIF, PDF, ZIP or M4A it claims to be is not sent, and a .txt file must be UTF-8 text. ZChat then says Not sent and why. A large camera JPEG sent with Send File arrives without its Ultra HDR layer and its Motion Photo video.
- The free AI trial comes with 2.13.1. A new AI account opened with this version can get the free trial while that day's trial budget lasts. ZChat 2.13.0 and older no longer get a new free trial; they are asked to update ZChat.
- Swaps go through ZChat's server. Quotes, deposits and status checks now go to ZChat's server, which passes them to NEAR Intents with ZChat's own partner key, without your IP address, and keeps no record of them. NEAR Intents still sees each swap: the assets, the amounts and the addresses.
- Installed from an app store? If F-Droid, IzzyOnDroid or another store installed ZChat, the store updates it and the built-in updater stays off. Its update buttons say: Updates come from the app store you installed ZChat from. Copies from GitHub or zsend.xyz keep the updater.
- Updating from the app. Before the download, ZChat says that Android may ask you to turn on Install unknown apps for ZChat.
- More in Spanish. The background sync card and the chat notification settings are in Spanish on a Spanish phone.
- Already in ZChat: swaps between ZEC and other tokens through NEAR Intents (1Click), in the Wallet tab, with a 0.5% ZChat fee shown in the quote before you confirm; and an AI assistant with models hosted by Venice, paid with ZEC. AI prompts are not end-to-end encrypted: they pass through ZChat's server to Venice.
- Known issues of this version are listed in the release notes on GitHub (github.com/decentrathai/zchat-android/releases).

### Fixed:
- Photos lose their hidden data. Small photos sent with Send Image used to keep their location and camera data; that data is now removed. Larger photos were already sent without it.
- Pay and Allow wait 1 second. Price and permission questions keep Pay and Allow off for 1 second after they open, so a quick second tap can't pay a question you have not seen. Pay pays only the price on the screen, for that one message: if ZChat asks again with another price, the earlier tap pays nothing.
- Cancel in New Chat pays nothing. If you cancel the price of a first message in New Chat, nothing is paid for it later, even after a restart. If ZChat can't save that choice on your phone, it does not ask, pays nothing, keeps your text and tells you.
- Nothing is paid for a message that was not saved. If ZChat is closed right after you tap Pay on a first message, nothing is paid for a message that was not saved on your phone. If ZChat can't save a message, it stays Failed with Retry and keeps your text or file; nothing is paid, and ZChat tells you.
- Retry after a mode switch. Retry on a message that stayed Failed when the chat changed mode pays at most once, and pays nothing if you delete that message while it is being sent.
- Deleting a message no longer pays for it. If you delete a first message while ZChat is still setting up its key exchange, neither the key exchange nor the message is paid.
- AI sign-in limits. When too many new AI accounts are opened or too many sign-ins are tried, the message no longer says it is because of your network.

## [2.13.0 (21300)] - 2026-11-17

### Changed:
- Why you had to update. Zcash upgraded its network twice this year (28 July and 6 November 2026). Older ZChat versions can't send on it or see what arrives on it. This version can.
- Your balance is catching up. ZChat is re-reading the blockchain to catch up with both upgrades. Until it finishes, your balance and some messages may look incomplete. Nothing sent to you on the blockchain is lost, except in chats with disappearing messages on. Keep ZChat open, ideally on Wi-Fi. Progress shows at the top of your chat list.
- Your older ZEC. It is still yours. The first time you spend it, ZChat may ask you to move it once. That move shows the amount publicly, and ZChat explains this before you confirm.
- Friends who haven't updated. Shielded messages you send to a friend on 2.12.4 or older won't show until they update. Nothing is lost. Shielded chats show a reminder. Open messages go through relays, and the app explains what relays can see.
- Addresses. The wallet Receive screen shows a new address each time. All of them reach you. Your ZChat address (My Address) hasn't changed.
- ZChat Team. The team does not have access to the old ZChat Team address, so messages sent to it could not be read. That contact is now named “ZChat Team (old address, not monitored)”. For help, use More → Send Us Feedback.
- If something looks wrong. Don't uninstall ZChat and don't create a new wallet. Uninstalling deletes your chats, and your ZEC comes back only with your recovery phrase. Use More → Send Us Feedback, or go to zsend.xyz/update.

## [2.11.0 (62)] - 2026-04-13

### Added:
- End-to-end symmetric ratchet encryption — messages now use a deterministic, forward-secret ratchet layer on top of Zcash memo transport. Restore from seed is preserved: the ratchet root is re-derivable from the seed plus on-chain KEX transaction IDs.
- Encrypted file sharing — share images directly in chat. Files are AES-256-GCM encrypted with a per-file key wrapped with the E2E shared secret, uploaded via NIP-96 and Blossom relays, and rendered inline with a fullscreen viewer and Blurhash placeholders.
- Quantum Shield — optional 32-byte pre-shared key exchanged via QR code and mixed into the ratchet root. Adds a post-quantum hedge against harvest-now-decrypt-later adversaries.
- Safety Number verification — 32-hex fingerprint derived from SHA-256 of the sorted raw peer public keys. Shield icon in the chat header opens a dialog for out-of-band comparison.
- Key-Changed banner — magenta warning appears when a peer's public key changes during key exchange.
- Security info dialog in the More menu listing the protections ZCHAT provides and current known limitations.
- Image upload progress indicator with stage labels (Preparing, Compressing, Encrypting and uploading, Finalizing).
- Delete Message confirmation dialog explaining that deletion only hides the message locally.

### Fixed:
- InputStream leak in the image picker closed via .use for guaranteed cleanup.
- Cancellation handling in image upload — scope cancellation no longer surfaces as a spurious Upload failed toast.
- Send state no longer gets stuck in Sending after upload cancellation.
- Concurrent-upload guard rejects a second image tap while an upload is in progress.
- Bitmap memory bounded per decoded image via inSampleSize downsampling to prevent OOM in long image-heavy chats.
- Malformed E2E1 wire payloads now surface as the Encrypted message (unable to decrypt) placeholder instead of showing encrypted bytes as message text.
- First JVM unit test pipeline for ui-lib with 103 passing tests covering the ratchet, wire format, file sharing, sampling, and Quantum Shield state machine.
- Nightwire theme polish — Receive, Request, and QR screens now render in cyan instead of purple.

## [2.8.8 (3)] - 2026-02-20

### Fixed:
- Fixed FileProvider crashes on Store and Testnet build variants.
- Fixed crash on Keystone hardware wallet accounts.
- Fixed race condition in notification service.
- Fixed message corruption with emoji and multi-byte characters.
- Fixed SharedPreferences data persistence on app termination.
- Fixed battery drain from WakeLock held too long after sync.
- Fixed notification service crashes from unhandled exceptions.

### Added:
- ProGuard rules for Tink crypto and Ktor HTTP libraries.
- Comprehensive 3-cycle code audit with all findings resolved.

## [2.8.7 (2)] - 2026-02-19

### Fixed:
- Fixed Send All math — recipient now receives ~96% of balance instead of ~46%.
- Fixed custom amount text field glitching in the amount dialog.
- Fixed notification sound not playing (channel immutability issue).
- Fixed sync notification appearing on lock screen.

### Changed:
- Replaced Medium Tip with Send All option in amount selection.
- After sending first message, navigate directly to the conversation.
- Show available balance on compose screen and amount dialog.
- Updated README and About screen to show ZChat info instead of Zashi.

## [2.8.6 (1)] - 2026-02-18

### Fixed:
- Fixed message deduplication for multi-chunk messages.
- Fixed pending change balance detection for insufficient funds errors.
- Fixed conversation ID thread-safety for concurrent sends.
- Fixed zero-amount display inconsistency.
- Fixed address cache collision protection for validated sources.

## [2.8.5 (1)] - 2026-02-17

### Added:
- Full notification system with custom sound and vibration.
- Background sync via WorkManager (15-minute interval).
- In-app notification banners when app is in foreground.
- Lock screen notification privacy (hides message content).
- Notification settings screen with sound, vibration, and privacy controls.
- Per-conversation mute support.
- Deep linking from notifications to specific conversations.

## [2.8.3 (1)] - 2026-02-15

### Added:
- ZMSG Protocol v4 with conversation IDs for reliable message threading.
- Message chunking for messages longer than 512 bytes.
- End-to-end encryption with authenticated key exchange (ECDH + HKDF + AES-256-GCM).
- Group messaging with per-member ECIES key distribution.
- Reactions, read receipts, and reply threading.
- Time-locked messages (timestamp, block-height, payment-gated, answer-gated).
- Payment requests in chat.
- Contact book with aliases.
- QR code scanning for adding contacts.
- Cyberpunk UI theme with custom fonts and neon effects.
- Dead Man's Switch remote wipe capability.

### Changed:
- Forked from Zashi Android wallet.
- Added chat-centric navigation alongside standard wallet features.
- Custom lightwalletd server configuration.
