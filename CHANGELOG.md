# Changelog
All notable changes to this application will be documented in this file.

The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.0.0/),
and this application adheres to [Semantic Versioning](https://semver.org/spec/v2.0.0.html).

## [Unreleased]

## [ZCHAT 2.13.2] - 2026-12-16

Emergency update for the Zcash network upgrade NU8 (mainnet block 3,685,000, around 17 December 2026), built on 2.13.1.
Match this entry to the published release notes on release day. versionCode 21302; the APKs carry 213020 (universal),
213021 (armeabi-v7a) and 213022 (arm64-v8a); the Google Play bundle io.zchat 213024.

### Changed:
- Zcash Android SDK fork 3.0.0-nu7-zchat.30 (2.13.1's build plus NU8: the new network upgrade's branch and
  activation height), pinned by SHA-256; test builds may read it from a local Maven folder, release builds refuse that.
- ZIP 219 (NU8 makes Sapling withdrawal-only): a payment that pays or returns change into Sapling while any input is
  not Sapling is refused before anything is built, stored or paid, at every height, with "Not sent. Nothing was paid"
  and the reason (recipient case: ask for a current address; change case: try a smaller amount). Automatic steps
  (KEX, KEXACK, group key grants, owed KEX) refused this way show a toast naming the contact and the step; nothing is
  paid. EN + ES.

### Known issues:
- A wallet holding both current and Sapling funds cannot pay a Sapling-only (zs1) address (refused, nothing paid).
- An owed KEX refused as a Sapling deposit is not sent again by itself; Retry on the notice or a new Reset sends it.
- The full list is in the release notes.

## [ZCHAT 2.13.1] - 2026-11-30

Match this entry to the published release notes on release day and drop any line whose gate failed on the frozen
build. versionCode 21301; the APKs carry 213010 (universal), 213011 (armeabi-v7a) and 213012 (arm64-v8a).

### Added:
- After a phone restart, the message and call listener starts again when a wallet exists and background sync is on
  (no need to open ZChat first).
- A required update also shows one notification from a background check, not only the bar inside the app; the
  notice is taken back once this version's sync completes on the network again.
- The ongoing-call card keeps its Hang up button on the lock screen; there it does not show the contact's name.
- Smaller per-phone APKs (arm64-v8a, armeabi-v7a) beside the universal APK, for app stores and manual downloads.
- The AI tab shows the official Built in Venice badge; Swap names NEAR Intents with its logo; About carries the
  trademark notice.

### Changed:
- Send File (owner W-240): a JPEG, PNG or WebP picture, recognised by its bytes whatever type the picker declared, is
  sent without its metadata (the same allow-list strip as Send Image: Exif GPS and camera tags, XMP, IPTC, comments,
  maker data; orientation kept); one that cannot be stripped is not sent. Picture formats the strip does not handle
  (HEIC/HEIF, AVIF, TIFF/DNG, JPEG XL, PSD) are not sent with Send File, whatever type was declared, and the refusal
  points to Send Image. GIF, PDF, ZIP and M4A go out unchanged only when their bytes are that type; a .txt file must
  be UTF-8 text (no NUL; a UTF-8 BOM allowed). Refusals are short toasts that start with "Not sent:". Side effects: a
  large camera JPEG sent with Send File loses its Ultra HDR gain map and Motion Photo video (bytes after the image
  end are dropped); text files in UTF-16, Latin-1 or Windows-1252 are refused.
- The 2.13.1 app claims its free AI trial when it opens an AI account (W-163.3). Once 2.13.1 is published, 2.13.0 and
  older get no new free trial; the AI server tells them to update ZChat (2.13.0 can still top up).
- Swap quotes, deposit submits and status checks go through ZChat's server, which forwards them to NEAR Intents (1Click)
  with ZChat's own partner key, without the user's IP address, and keeps no record of them. The partner key that came
  with the forked wallet code is gone from the app. The public token list is still fetched from 1Click directly.
- Installs by F-Droid, IzzyOnDroid or another store keep the built-in updater off; the store updates them. Their
  update bar, About and chat-list menu say "Updates come from the app store you installed ZChat from." instead of
  offering a self-update.
- The update prompt says that Android may ask to turn on Install unknown apps.
- The background sync card, its channel and the chat notification channel are string resources, in English and Spanish.
- The swap and pay info texts, What ZCHAT Protects and the store description say what ZChat's server sees of a swap.
- The store description gives the NU7 wait for received ZEC: 10 confirmations, about 4 to 5 minutes.
- The AI sign-up and sign-in limit messages no longer say "from this network".

### Fixed:
- Photos shared with Send Image at or below 500 KB, which went out byte for byte, are now sent without their Exif, XMP
  and other metadata (strict allow-list strip); larger photos were already re-encoded without it.
- Every price and handshake-permission question keeps Pay / Allow disabled for 1 second after it opens, and the view
  model refuses a confirm inside that window; each question has its own id, so a Pay pays only the question on the
  screen, and a re-ask with a new price is never paid by the earlier tap (also in New Chat and group questions).
- New Chat asks a first-contact price only when the hold or the withdraw behind it is stored; Cancel then pays
  nothing, also after a restart. When the store refuses both, it asks nothing, pays nothing, keeps the text and shows
  the storage notice.
- A first message's row is stored on disk before its owed key exchange, allowance and owner are written (also for
  queued and attachment first messages), so a process death right after Pay pays nothing for a message that was not
  saved. A row the store cannot save stays FAILED with Retry and its text or file, nothing paid, with the storage
  notice (shown once even while another send runs).
- A Retry of a message left FAILED by a mode switch keeps the old row until the new one is stored: it pays at most
  once, a Delete of the old row during the Retry pays nothing and leaves one copy, and a refused Retry leaves one
  copy.
- Deleting a fresh first message while its key exchange is being built pays neither the key exchange nor the message;
  a Delete that is cut off no longer leaves a key exchange owed that a later block would pay.

## [ZCHAT 2.13.0] - 2026-11-17

Required after the Zcash network upgrade of 28 July 2026 (Ironwood). Match this entry to the published release notes
(`RELEASE_NOTES_2130_DRAFT.md`) on release day and drop any line whose gate failed on the frozen build.

### Why:
- Since the upgrade, ZChat 2.12.4 and older can't send on the blockchain, can't see Vault (Shielded) messages sent to
  them, and may not show some ZEC sent to them. 2.13.0 works on the upgraded network (Zcash Android SDK 3.0.0; on-chain
  messages use the Ironwood pool).
- Update in place and never uninstall ZChat: uninstalling deletes your chats, and your ZEC comes back only with your
  recovery phrase.

### Added:
- A catch-up bar on the chat list while ZChat re-reads the blockchain after the update, and a one-time What's New.
- A one-time move of older (pre-Ironwood) ZEC the first time you spend it, explained before you confirm; that move shows
  the amount publicly.
- A reminder in Shielded chats with friends who haven't updated, with a button to ask them to.
- Group messages and group actions (invite, add, remove, rotate key, leave) state their on-chain cost and ask first.
- More of the app in Spanish (chat screens, menus, group screens, many dialogs).

### Changed:
- Privacy wording in the app now says plainly what relays and servers can see.
- The old "ZChat Team" contact is renamed "ZChat Team (old address, not monitored)"; help is More → Send Us Feedback.
- Keys for new chats are derived from the recovery phrase; chats begun earlier keep their existing keys.
- The protocol fee on each on-chain message (one output of 0.00001 ZEC / 1,000 zatoshi, less when the message
  output itself is smaller) now goes to a new fee address.

### Fixed:
- Send Payment read "0,5" as 5 ZEC (the comma was dropped); a comma now counts as the decimal point, also in time-lock
  and payment-request amounts, and so do the Arabic decimal mark and the phone language's own decimal mark.
- Group messages showed a 1970 date and could appear out of order.
- A sent message could jump far up the conversation once confirmed; while it waits for the blockchain it can still
  move by one place.
- ZChat now saves a payment before it can be offered or made again, closing the ways we found for a crash to pay twice
  for a payment request, a group reply or a setup message.
- Two sends at the same moment could show one message with the other's transaction.
- A group message too long for the blockchain is refused before you pay, with how much to cut; sending in a group nobody has joined yet
  spends nothing and keeps your text.
- A background setup message no longer turns the first message to a new contact into an unreadable reply.
- Cost prompts match what is charged for a first message.
- Text shared into ZChat from another app is cut to 5,000 characters, with a notice.
- A briefly unresponsive phone keystore no longer makes ZChat say your chat key is gone for good.
- When ZChat can't be sure a send went out it says so ("may have been sent", or "Send Not Confirmed" in Wallet → Send),
  clears the form and doesn't offer the same send again; when it knows nothing went out it says "Not sent".
- A send to a "tex" exchange address whose second step was never sent no longer says "will retry".
- Cancelling the PIN or fingerprint check before a payment shows "Not sent", not "Failed"; payment notices are in
  Spanish too.
- A kept chat copy is offered only to the wallet it belongs to, and restoring it no longer hides chats written meanwhile.
- "Still reading this chat's history" no longer promises that the message goes by itself; tap Retry when it finishes.

## [ZCHAT 2.12.4] - 2026-07-12

### Fixed:
- Crash on launch while the chat screen loaded (0 crashes in 25 cold launches on the test phone, was about 80%).
- Crash when opening Restore Wallet after a wallet-backup QR had been scanned.
- Six more fields of the same class hardened, three of them in the Tunnel handshake path.

## [ZCHAT 2.12.3] - 2026-07-12

### Fixed:
- A Tunnel first message is recognised by the receiver, can be answered, and both sides show Tunnel.
- Removing your profile photo now clears it on your contacts too (over the free relay).
- Send All appears whenever you have shielded funds and never over-spends; the Wallet tab's See All is back.
- A wallet payment no longer shows chat wording on the progress sheet.
- A 0-ZEC on-chain message no longer shows a raw error; errors use plain ZChat wording.

### Added:
- "My Address" and "Invite Friend" show a second QR with your messaging key, so a contact can write to you free from
  the first message (Open mode).

## [ZCHAT 2.12.2] - 2026-07-12

### Fixed:
- Profile-photo sharing fires when you pick a photo and retries on the next launch if the app was killed mid-picker;
  contacts added since your last photo get it automatically. Checked end to end on two phones.

## [ZCHAT 2.12.1] - 2026-07-11

### Fixed:
- Profile-photo sharing survives the app being killed while the image picker is open (seen on HONOR/Huawei).

## [ZCHAT 2.12.0] - 2026-07-11

### Added:
- Send All: one tap fills your spendable shielded balance minus the network fee.
- A Wallet-tab banner shields transparent funds in one tap, and a privacy card on the review screen explains shielded
  vs transparent payments.
- Profile photos reach your established contacts over the free encrypted relay (never on-chain) and show on your own
  "My Address" screen.
- When a contact moves a chat to Vault (paid, on-chain), you choose to accept or keep your mode, with the cost shown.

### Changed:
- End-to-end encryption is always on; the on/off toggle is gone.

### Fixed:
- A full-balance send no longer fails because the balance check ignored the network fee.

## [ZCHAT 2.11.0] - 2026-07-10

First release signed with ZChat's own release key (certificate SHA-256
`F1:7A:F1:28:23:CA:20:8B:63:2E:29:81:38:B7:89:13:74:F6:65:17:C8:9D:BF:BE:12:FC:3A:C3:65:01:C8:06`), published on
GitHub Releases (versionCode 152). Anyone on an earlier debug-signed build needed a one-time fresh install.

### Added:
- An end-to-end ratchet on top of ECDH + AES-256-GCM (it keeps a persistent root, so there is no per-message forward
  secrecy), safety numbers and key-change warnings.
- File and image sharing: encrypted on the phone, uploaded to NIP-96/Blossom hosts, the link sent in the message.
- Quantum Shield: an optional pre-shared key exchanged by QR code and mixed into the chat keys.

### Fixed:
- Wallet create and restore crashed on signed release builds (native secp256k1 library now loads).

## [ZCHAT 2.10.6] - 2026-04-07

Not published on GitHub Releases.

### Added:
- Chat search (by contact name, address and last message).
- Real transaction history on the Wallet tab, with See All.

### Fixed:
- Swap screens: back and "I've sent the funds" always leave the progress screens.
- Message text and timestamps readable on dark bubbles.

## [ZCHAT 2.10.5] - 2026-04-03

Not published on GitHub Releases.

### Added:
- The Wallet tab with the in-app swap (NEAR Intents 1Click).

## [ZCHAT 2.10.4] - 2026-03-24

Not published on GitHub Releases.

### Fixed:
- QR scanning on HONOR phones (a screen-capture block broke the camera).
- Default sync server moved from the expired lwdv3.zecwallet.co to zec.rocks.

## [ZCHAT 2.10.3] - 2026-03-11

### Added:
- **Onboarding Redesign** — New multi-screen guided flow for first-time users:
  - **Screen 1 (Welcome)**: Rewritten copy — "Private messaging that no one can read" with "Start Chatting" / "Restore from Backup" buttons. No crypto jargon.
  - **Screen 2 (Identity Ready)**: After PIN setup, wallet is created silently and the user sees their QR code + address with Copy/Share buttons.
  - **Screen 3 (How It Works)**: Three info cards explaining encryption, no central server, and ~75s delivery latency. Buttons: "I Have ZEC" / "I Need ZEC" / "What is ZEC?"
  - **Screen 4 (Getting ZEC)**: Guide for users who need ZEC — ask a friend, buy on exchange, or use in-app swap. Continue/Skip buttons.
  - New `ONBOARDING_IN_PROGRESS` state decouples wallet creation from navigation, so the wallet exists (for the address/QR) while the user stays in onboarding.
  - ZChat Team contact is pre-loaded into the contact book on onboarding completion.
- **Invite Friend** — New screen accessible from the Chat List menu:
  - Shows user's QR code, address (monospace, copyable), and pre-formatted invite text preview.
  - Share Invite (text via system share sheet), Share QR Code (image), Copy Address buttons.
  - Invite text includes download link (zsend.xyz/download) and user's address.
- **Welcome ZEC Suggestion** — When opening a conversation with a new contact who has zero outgoing messages, a card suggests sending ~0.005 ZEC so they can start messaging.
- **"Invite Friend" menu item** in Chat List top-bar dropdown menu with PersonAdd icon.
- **Backup reminder preferences** — Foundation for seed phrase backup reminders: `hasBackedUpSeed`, `firstOutgoingMessageTimestamp`, `lastBackupReminderTimestamp`, `backupReminderCount` in ZchatPreferences.

### Changed:
- Onboarding welcome screen buttons renamed from "Create New Wallet" / "Import Existing Wallet" to "Start Chatting" / "Restore from Backup".
- Onboarding header changed from format string with currency name to plain "Private messaging that no one can read".
- Spanish translations updated to match new onboarding copy.
- DestroyPinSetup now calls `createNewWalletForOnboarding()` (keeps user in onboarding) instead of `createNewWallet()` (which jumped straight to ChatList).

## [ZCHAT 2.8.8] - 2026-02-20

### Fixed:
- Fixed FileProvider authorities across all build variants — migrated from `co.electriccoin.zcash.*` to `xyz.zsend.zchat.*` to match actual applicationId. Fixes file sharing crashes on Store and Testnet variants.
- Fixed namespace typo in ui-screenshot-test module (`electroniccoin` → `electriccoin`).
- Fixed force-unwrap crash on `hdAccountIndex` for Keystone accounts — now safely falls back to index 0.
- Fixed force-unwrap crash on `sapling` field in AccountDataSource — now gracefully skips accounts with null sapling info during initialization.
- Fixed race condition on `seenReceiveTxIds` in SyncForegroundService — now uses `Collections.synchronizedSet()`.
- Fixed unhandled exceptions in service sync/notification coroutines — both launch blocks now wrapped in try-catch.
- Fixed byte-aware chunking for ZMSG Protocol — all 7 chunking functions now use UTF-8 byte length instead of character count, preventing data corruption with emoji and multi-byte characters.
- Fixed MAX_CHUNKS enforcement — all 5 chunk creation functions now validate chunk count before sending.
- Fixed payment request amount validation — `createPaymentRequest` now rejects non-positive amounts, `parsePaymentRequest` returns null for invalid amounts.
- Fixed SharedPreferences `clearAll()` — all 14 prefs instances now use synchronous `.commit()` instead of async `.apply()` to ensure data is wiped before process termination.
- Fixed FileProvider path scope — narrowed `<root-path>` entries from entire app data directory to `no_backup/` subdirectory only.
- Fixed cloud backup config — set `disableIfNoEncryptionCapabilities="true"` to prevent unencrypted backup.
- Fixed WorkManager policy — changed from `KEEP` to `UPDATE` so new constraints apply on app updates.
- Fixed leaked CoroutineScope in AndroidChat — replaced manual `CoroutineScope(Dispatchers.Main)` with `rememberCoroutineScope()`.
- Fixed transaction flow performance — added 300ms debounce to prevent excessive reprocessing during sync.
- Fixed WakeLock lifecycle — now releases on SYNCED status instead of holding for full 10-minute timeout.
- Fixed O(1) reply lookup in ChatDetailView — uses pre-computed `messageById` map instead of linear search.

### Added:
- Added ProGuard rules for Tink (crypto), Ktor (HTTP), and kotlinx.coroutines libraries.
- Added legacy FileProvider paths for backward compatibility with `co.electriccoin.zcash.*` app data directories.

## [ZCHAT 2.8.7] - 2026-02-19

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
- Removed all remaining user-facing "Zashi" references from UI.

## [ZCHAT 2.8.5] - 2026-02-12

### Added:
- Full notification system with 5-phase implementation:
  - **Phase 1 - Core Notifications**: Custom cyberpunk notification sound (zchat_message.wav), notification channel migration (chat_messages_v2) with custom vibration pattern (double-pulse), lock screen privacy (VISIBILITY_PRIVATE with generic public version), MessagingStyle for FULL_PREVIEW mode, notification content truncation (200 chars max).
  - **Phase 2 - Background Sync**: Android 15 FGS timeout handler (onTimeout), reduced WorkManager sync interval from 6 hours to 15 minutes, AlarmManager fallback with setExactAndAllowWhileIdle for Doze-resistant scheduling (SyncAlarmReceiver + SyncAlarmScheduler), battery optimization exemption permission.
  - **Phase 3 - Notification Settings Screen**: New dedicated settings screen (Settings > Notifications) with Privacy Level selector (Full Preview / Sender Only / New Message Only / Silent), Sound toggle, Vibration toggle, Notification Permission status + Enable button, Battery Optimization status, Muted Conversations list with unmute.
  - **Phase 4 - Per-Conversation Mute**: Mute/unmute button in chat detail top bar (bell icon), muted speaker indicator in chat list, mute check in notification posting (muted conversations produce no notifications), unmute from Notification Settings screen.
  - **Phase 5 - In-App Notification Banner**: InAppNotificationManager with StateFlow-based notification state, AnimatedVisibility slide-in banner from top when app is in foreground, auto-dismiss after 4 seconds, tap to navigate to conversation.
- New permissions: VIBRATE, SCHEDULE_EXACT_ALARM, REQUEST_IGNORE_BATTERY_OPTIMIZATIONS.

### Changed:
- More screen "Notifications" item now navigates to full settings screen instead of showing inline privacy dialog.
- Removed notification privacy dialog from More screen (moved to dedicated Notification Settings).

## [ZCHAT 2.8.4] - 2026-02-09

### Fixed:
- Fixed sync status card showing block range from 0 instead of wallet birthday. Now correctly displays "Blocks <birthday> - <current>" during sync/restore.
- Fixed "Sent!" full-screen confirmation appearing after sending first chat message. Now shows a brief Toast notification instead.
- Fixed messages from same wallet landing in separate chats when peer uses diversified addresses. Added reverse convId lookup and diversified address caching to resolve peer correctly.
- Fixed Settings screen not reflecting active Zypherpunk theme. `chatColors()` now dynamically selects colors based on active `ZashiColors`.

### Changed:
- Renamed "Deep Cyber" theme to "Zypherpunk". Removed "Cyberpunk" theme. Only 3 themes remain: Light, Dark, Zypherpunk.
- Users with old "cyberpunk" or "deep_cyber" stored preferences are automatically migrated to "zypherpunk".
- Renamed all `DeepCyber*` color objects to `Zypherpunk*` and deleted `Cyberpunk*` color files.

## [ZCHAT 2.8.3] - 2026-02-07

### Added:
- Cyberpunk-themed "Message Sent" success screen with animated neon icons, Orbitron gradient title, circuit board background, GlassSurface recipient pill, and CyberButton actions.
- Claude-Codex intercommunication channel (`docs/CLAUDE_CODEX_CHANNEL.md`) for dual-agent collaboration protocol.

### Fixed:
- Fixed false "Insufficient ZEC" error when sending 3rd message before change note confirms. Now shows "Please wait for your previous message to confirm on-chain" instead of generic error.
- Fixed chat list showing wrong latest message. Preview now uses timestamp-based selection instead of block-height sort (which biased pending messages).
- Fixed inverted message order in chat detail. Added `reverseLayout=true` for standard messenger UX (newest at bottom).
- Fixed duplicate sent messages appearing. Two-tier dedup now matches against unmined confirmed messages (txId != null) in addition to mined ones. Mined matches permanently remove pending; unmined matches suppress in UI only (safety: pending resurfaces if unmined tx fails).
- Fixed error message in chat Toast preserving specific "Please wait" message instead of overwriting with generic "Insufficient balance".

### Changed:
- Updated `ChatViewModel` dedup logic from `minedHeight != null` to `txId != null` for broader confirmed message matching.
- Updated `CreateChunkedMessageProposalUseCase` with pending balance classification via `hasPendingShieldedBalanceBlockingSpend()`.
- Updated `InsufficientFundsException` to accept optional message parameter for specific error context.

## [2.4.9 (1387)] - 2025-12-09

### Added:
- We added error handling improvements for the most frequent Zashi errors to help you understand and troubleshoot.
- We added an option to allow you to turn on Tor IP protection in the Restore flow.

### Changed:
- We added a Swap button leading directly to swaps.
- We improved Currency Conversion performance.
- We moved Pay with Flexa feature to More options.
- We removed Coinbase Onramp integration.
- We also improved Reset Zashi experience.

### Fixed:
- We caught and fixed a number of user-reported issues.
- We implemented a feature to allow you to fetch transaction data


## [2.4.9 (1386)] - 2025-12-04

### Added:
- We added error handling improvements for the most frequent Zashi errors to help you understand and troubleshoot.
- We added an option to allow you to turn on Tor IP protection in the Restore flow.

### Changed:
- We added a Swap button leading directly to swaps.
- We improved Currency Conversion performance.
- We moved Pay with Flexa feature to More options.
- We removed Coinbase Onramp integration.
- We also improved Reset Zashi experience.

### Fixed:
- We caught and fixed a number of user-reported issues.
- We implemented a feature to allow you to fetch transaction data

## [2.4.8 (1321)] - 2025-11-20

### Changed:
- We updated Swap and Pay features to use shielded addresses instead of transparent ones. Shields up!

### Fixed:
- We also fixed a few user reported issues.


## [2.4.8 (1319)] - 2025-11-14

### Changed:
- We updated Swap and Pay features to use shielded addresses instead of transparent ones. Shields up!

### Fixed:
- We also fixed a few user reported issues.

## [2.4.7 (1309)] - 2025-11-05

### Added:
- We added haptic feedback for important user actions.

### Changed:
- We added a new server to the Zashi server list.
- We increased the swap deadline to prevent early refunds.

### Fixed:
- We made a whole bunch of bug fixes, refactoring and UX/UI improvements.
- We implemented a mechanism for discovering failed TEX transaction funds.

## [2.4.6 (1279)] - 2025-10-27

### Fixed:
- We fixed an issue with swapping larger amounts that was resulting in an error. Swap away!

## [2.4.5 (1276)] - 2025-10-24

### Added:
- Support for Solana app store

## [2.4.5 (1274)] - 2025-10-23

### Fixed:
- Fixed a crash on invalid server url
- FOSS build now displays More button on homepage if flexa is present 
- We fixed a balance and shielding issue impacting some user's wallets.

## [2.4.4 (1265)] - 2025-10-20

### Added:
- Swap statuses now load from activity history screen in addition to swap detail screen 

### Fixed:
- All native libraries are now using 16KB memory page
- TEX error handling improved in case one transaction fails
- AB recipient selection screen now does not offer selected account on send screen
- Crash when focusing restore BD height text field resolved

### Changed:
- Improved transaction loading performance
- Improved edge case error handling during proposal creation for both Zashi and Keystone

## [2.4.3 (1250)] - 2025-10-13

### Added:
- Predictive back enabled
- ConfigurationOverride added to override light and dark theme

### Changed:
- Flexa version bumped
- Copy button removed from taddr on receive screen
- QR center icons are now colorful

### Fixed:
- Screen lock now works correctly if user opts in and restore is in progress
- Fixed an issue which caused app crash if break-lines were appended to seed (unknown reason how this could happen)

## [2.4.2 (1248)] - 2025-10-07

### Changed:
- We removed lwd servers from the server list because they will stop being supported soon.
- Referral parameter is now added when creating near swap quote
- Receive QR and Request ZEC QR now show icons when sharing QR with other apps
- Error updated for not unique chain and address pair in AB

## [2.4.1 (1240)] - 2025-10-03

### Fixed:
- Copy update in swap quote bottom sheet footer

## [2.4.1 (1239)] - 2025-10-02

### Fixed:
- Get some zec on transaction widget is now hidden
- Zatoshi now shows all 8 decimals instead of rounding them to 6
- Swap in integrations is now disabled while restoring is in progress
- Slippage text field now updates slippage value immediately when focused
- Adopts sdk 2.3.6 with released librustzcash crates
- More bugfixes and design updates

## [2.4.0 (1225)] - 2025-09-30

### Fixed:
- Fixed an issue where storing empty string in AB resulted in data loss

## [2.4.0 (1223)] - 2025-09-30

### Added:
- Swap to ZEC feature that you have been waiting for! Supported by Near Intents.
- Use Zashi to swap any supported cryptocurrency to Zcash.
- Deposit funds using any of your favorite wallets.
- Receive ZEC in Zashi and shield it.
- See incoming transactions faster with mempool detection.
- Get your change confirmed faster with 3 confirmations.

## [2.3.0 (1160)] - 2025-09-15

### Added
- New CrossPay feature available from Pay button via Homepage

### Changed
- Updated design of Homepage navigation buttons

## [2.3.0 (1159)] - 2025-09-15

### Added
- New CrossPay feature available from Pay button via Homepage 

### Changed
- Updated design of Homepage navigation buttons

## [2.2.1 (1121)] - 2025-08-29

### Fixed
- Fixed concurrency between [WalletClient] and [Metadata] update at the same time

## [2.2.0 (1120)] - 2025-08-27

### Added
- Swap ZEC with Zashi:
- Swap shielded ZEC to any supported cryptocurrency with the Near Intents integration.
- Zashi is a ZEC-only wallet, so you’ll need a valid wallet address for the asset you’re swapping to.

## [2.1.0 (999)] - 2025-08-06

### Changed
- Tor opt-in is now decoupled from Exchange rate opt-in

## [2.1.0 (997)] - 2025-07-30

### Changed
- Copies for Tor opt-in flow update

## [2.1.0 (996)] - 2025-07-29

### Added
- Tor opt-in message is now shown on homepage to prompt the user to use tor
- Tor opt-in is now possible from settings
- Enabling Tor enables currency conversion and vice versa
- Receive screen now contains info about shielded and transparent addresses

### Fixed
- Scanning zip321 now properly prefills memo
- Send again now correctly prefills amount based on previous amount and fee
- Status and navigation bar now correctly show colors in both light and dark themes
- App startup startup time improved
- Fixed a bug where user could navigate to a screen twice if he tapped a button several times too fast

### Changed
- Currency conversion now works only if Tor is enabled

## [2.0.5 (974)] - 2025-06-25

- `TorClient` initialization within `Synchronizer` now does not crash the application in case it fails 

## [2.0.4 (973)] - 2025-06-16

### Added
- `Synchronizer.onForeground` and `Synchronizer.onBackground` is called when application goes into background or 
  foreground

### Fixed
- Receive screen now correctly displays colors for shielded addresses for both Zashi and Keystone

### Changed
- Exchange rate is now always refreshed upon navigating to Send screen
- Transaction progress screen has a new animation while sending/shielding a new transaction
- Spendable balance button and bottom sheet now hide sensitive information for incognito mode as expected
- Amount on send screen now has unified handling of decimal and group separators to prevent overspend

## [2.0.3 (965)] - 2025-05-19

### Fixed 
- Shared preferences object cached in-memory and locked with semaphore in order to improve stability of security-crypto library
- Shielded address is now rotated by navigating to Receive and Request screens from homepage

## [2.0.2 (962)] - 2025-05-14

### Fixed
- Fiat text field on Send screen is disabled if fetching exchange rate fails

### Changed
- When entering amount in USD in the Send or Request ZEC flow, we floor the Zatoshi amount automatically to the nearest 5000 Zatoshi to prevent creating unspendable dust notes in your wallet.
- Integrations dialog screen now displays a disclaimer
- Primary & secondary button order now follows UX best practices
- Receive screen design now aligns better with UX after home navigation changes
- Copy updated in a few places

## [2.0.1 (941)] - 2025-04-29

### Fixed
- Homepage buttons now display correctly on small screen devices
- Scan navigates back to zip 321 when insufficient funds detected 

## [2.0.0 (934)] - 2025-04-25

### Added:
- Zashi 2.0 is here!
- New Wallet Status Widget helps you navigate Zashi with ease and get more info upon tap.

### Changed:
- Redesigned Home Screen and streamlined app navigation.
- Balances redesigned into a new Spendable component on the Send screen.
- Revamped Restore flow.
- Create Wallet with a tap! New Wallet Backup flow moved to when your wallet receives first funds.
- Firebase Crashlytics are fully opt-in. Help us improve Zashi, or don’t, your choice.
- Scanning a ZIP 321 QR code now opens Zashi!

## [1.5.2 (932)] - 2025-04-23

### Added
- The new Crash Reporting Opt In/Out screen has been added 

## [1.5.2 (929)] - 2025-04-09

### Changed
- The Security Warning screen has been removed from onboarding of the FOSS app build type

## [1.5.2 (926)] - 2025-04-03

### Changed
- Adopted Zcash SDK v2.2.11

### Fixed
- Database migration bugs in SDK's `zcash_client_sqlite 0.16.0` and `0.16.1` have
  been fixed by updating to `zcash_client_sqlite 0.16.2`. These caused a few
  wallets to stop working after the Zcash SDK v2.2.9 upgrade due to failed database
  migrations.

## [1.5.1 (925)] - 2025-03-31

### Changed
- Flexa v1.0.12

### Fixed
- The Flexa issue of voucher signing timeouts has been fixed. 

## [1.5 (923)] - 2025-03-27

### Added
- Support for `zcashtestnetFossRelease` has been added to the app resources package

### Changed
- All internal dependencies have been updated
- Bip39 v1.0.9
- Zcash SDK v2.2.10-SNAPSHOT

### Fixed
- We fixed the `zcashtestnetStoreDebug` app build variant file provider, so the export private data and export tax 
  file features work for this build variant as expected

## [1.4 (876)] - 2025-03-04

### Fixed
- Export tax now works correctly for F-Droid build and other Testnet based build variants

## [1.4 (873)] - 2025-03-03

### Added
- The new `Foss` build dimension has been added that suits for Zashi build that follows FOSS principles
- The `release.yaml` has been added. It provides us with ability to build and deploy Zashi to GitHub Releases and 
  F-Droid store.
- Confirm the rejection of a Keystone transaction dialog added.
- A new transaction history screen added with capability to use fulltext and predefined filters
- A new transaction detail screen added
- A capability to bookmark and add a note to transaction added
- A new QR detail screen added when clicking any QR
- A new Tax Export screen added to Advanced Settings
- Keystone added to integrations

### Changed
- `Flexa` version has been bumped to 1.0.11
- Several non-FOSS dependencies has been removed for the new FOSS Zashi build type
- Keystone flows swapped the buttons for the better UX, the main CTA is the closes button for a thumb.
- `Synchronizer.redactPcztForSigner` is now called in order to generate pczt bytes to display as QR for Keystone
- Transaction history widget has been redesigned

## [1.3.3 (839)] - 2025-01-23

### Changed
- The QR code image logic of the `QrCode`, `Request`, and `SignTransaction` screens has been refactored to work 
  with the newer `ZashiQr` component
- The colors of the QR code image on the `SignTransaction` screen are now white and black for both color themes to 
  improve the successful scanning chance by the Keystone device
- The block synchronization progress logic has been changed to return an uncompleted percentage in case the
  `Synchronizer` is still in the `SYNCING` state
- The Keystone SDK has been updated to version `0.7.10`, which brings a significant QR codes scanning improvement 

### Fixed
- The Disconnected popup trigger when the app is backgrounded has been fixed
- The issue when the application does not clean navigation stack after clicking View Transactions after a successful 
  transaction has been resolved

## [1.3.2 (829)] - 2025-01-10

### Changed
- Send Confirmation & Send Progress screens have been refactored
- ZXing QR codes scanning library has been replaced with a more recent MLkit Barcodes scanning library, which gives 
  us better results in testing
- Zashi now displays dark version of QR code in the dark theme on the QR Code and Request screens

### Fixed
- The way how Zashi treats ZIP 321 single address within URIs results has been fixed

## [1.3.1 (822)] - 2025-01-07

### Fixed
- Coinbase now passes the correct transparent address into url

## [1.3 (812)] - 2024-12-19

### Added
- New feature: Keystone integration with an ability to connect HW wallet to Zashi wallet, preview transactions, sign
  new transactions and shield transparent funds
- Thus, several new screens for the Keystone account import and signing transactions using the Keystone device have 
  been added

### Changed
- App bar has been redesigned to give users ability to switch between wallet accounts
- The Integrations screen is now enabled for the Zashi account only
- The Address book screen now shows the wallet addresses if more than one Account is imported
- Optimizations on the New wallet creation to prevent indeterministic chain of async actions
- Optimizations on the Wallet restoration to prevent indeterministic chain of async actions
- Optimizations on the Send screen to run actions on ViewModel scope to prevent actions from being interrupted by 
  finalized UI scope
- `SynchronizerProvider` is now the single source of truth when providing synchronizer
- `SynchronizerProvider` provides synchronizer only when it is fully initialized

### Fixed
- Wallet creation and restoration are now more stable for troublesome devices

## [1.2.3 (798)] - 2024-11-26

### Added
- Disclaimer widget has been added to the Integrations screen

### Changed
- The Flexa integration has been turned on
- Both the Flexa Core and Spend libraries have been bumped to version 1.0.9

### Fixed
- The Seed screen recovery phrase has been improved to properly display on small screens

## [1.2.2 (789)] - 2024-11-18

### Added
- Address book encryption
- Android auto backup support for address book encryption
- The device authentication feature on the Zashi app launch has been added
- Zashi app now supports Spanish language. It can be changed in the System settings options.
- The Flexa SDK has been adopted to enable payments using the embedded Flexa UI
- New Sending, Success, Failure, and GrpcFailure subscreens of the Send Confirmation screen have been added
- New Copy Transaction IDs feature has been added to the MultipleTransactionFailure screen

### Changed
- Shielded transactions are properly indicated in transaction history
- The in-app update logic has been fixed and is now correctly requested with every app launch
- The Not enough space and In-app udpate screens have been redesigned
- External links now open in in-app browser
- All the Settings screens have been redesigned
- Adopted Zcash SDK version 2.2.6

### Fixed
- Address book toast now correctly shows on send screen when adding both new and known addresses to text field
- The application now correctly navigates to the homepage after deleting the current wallet and creating a new or 
  recovering an older one
- The in-app update logic has been fixed and is now correctly requested with every app launch

## [1.2.1 (760)] - 2024-10-22

### Changed
- Global design updates
- Onboarding screen has been redesigned
- Scan QR screen has been redesigned
- The Receive screen UI has been redesigned
- Send screen redesigned & added a possibility to pick a contact from address book
- Confirmation screen redesigned & added a contact name to the transaction if the contact is in address book
- History item redesigned & added an option to create a contact from unknown address
- Address Book, Create/Update/Delete Contact, Create Contact by QR screens added
- The Scan QR code screen now supports scanning of ZIP 321 Uris

### Added
- Address book local storage support
- New Integrations screen in settings
- New QR Code detail screen has been added
- The new Request ZEC screens have been added. They provide a way to build ZIP 321 Uri consisting of the amount, 
  message, and receiver address and then creates a QR code image of it. 

## [1.2 (739)] - 2024-09-27 

### Changed
- Adopted snapshot Zcash SDK version 2.2.5, which brings fix for the incorrect check inside the `BlockHeight` component

## [1.2 (735)] - 2024-09-20

### Added
- All app's error dialogs now have a new Report error button that opens and prefills users' email clients

### Changed
- The Message text field on the Send Form screen has been updated to provide the Return key on the software keyboard 
  and make auto-capitalization on the beginning of every sentence or new line. 

### Fixed
- `EmailUtils.newMailActivityIntent` has been updated to produce an `Intent` that more e-mail clients can understand

## [1.2 (731)] - 2024-09-16

### Changed
- Adopted the latest snapshot Zcash SDK version 2.2.4 that brings improvements in the disposal logic of its 
  internal `TorClient` component

## [1.2 (729)] - 2024-09-13

### Added
- Transaction resubmission feature has been added. It periodically searches for unmined sent transactions that 
  are still within their expiry window and resubmits them if there are any.
- The Choose server screen now provides a new search for the three fastest servers feature
- Android 15 (Android SDK API level 35) support for 16 KB memory page size has been added
- Coinbase Onramp integration button has been added to the Advanced Settings screen

### Changed
- Choose server screen has been redesigned
- Settings and Advanced Settings screens have been redesigned
- Android `compileSdkVersion` and `targetSdkVersion` have been updated to version 35

### Fixed
- The issue of printing the stacktrace of errors in dialogs has been resolved

## [1.1.7 (718)] - 2024-09-06

### Added
- Dependency injection using Koin has been added to the project. This helps us keep the codebase organized while
  adding new app features.

### Changed
- Zcash SDK version 2.2.3-SNAPSHOT has been adopted

### Fixed
- The Zec to USD currency conversion logic on the Send screen, which caused issues on lower Android SDK versions 
 together with non-English device localizations, has been fixed. 

## [1.1.6 (712)] - 2024-09-04

### Added
- Zcash SDK 2.2.2 has been adopted. It brings several new important features:
- Currency exchange rates (currently just USD/ZEC) are now made available via the SDK.
  The exchange rate computed as the median of values provided by at least three separate
  cryptocurrency exchanges, and is fetched over Tor connections in order to avoid leaking
  the wallet's IP address to the exchanges.
- Sending to ZIP 320 (TEX) addresses is now supported. When sending to a ZIP 320 address,
  the wallet will first automatically de-shield the required funds to a fresh ephemeral
  transparent address, and then will make a second fully-transparent transaction sending
  the funds to the eventual recipient that is not linkable via on-chain information to any
  other transaction in the  user's wallet.
- As part of adding ZIP 320 support, the SDK now also provides full support for recovering
  transparent transaction history. Prior to this release, only transactions belonging to the
  wallet that contained either some shielded component OR a member of the current
  transparent UTXO set were included in transaction history.
- Thus, the balances widget now optionally displays the USD value as well
- A new option to enter the USD amount in the Send screen has been added

### Changed
- Android NDK version has been bumped to 26.1.10909125

### Fixed
- The app screenshot testing has been re-enabled after we moved away from AppCompat components 

## [1.1.5 (706)] - 2024-08-09

### Changed
- Adopted the latest Zcash SDK version 2.1.3, which brings a significant block synchronization speed-up and improved 
  UTXOs fetching logic

## [1.1.4 (700)] - 2024-07-23

### Added
- A new What's New screen has been added, accessible from the About screen. It contains the release notes parsed 
  from the new [docs/whatsNew/WHATS_NEW_EN.md] file
- These release notes and release priority are both propagated to every new Google Play release using CI logic
- Copying sensitive information like addresses, transaction IDs, or wallet secrets into the device clipboard is now 
  masked out from the system visual confirmation, but it's still copied as expected. `ClipDescription.EXTRA_IS_SENSITIVE`
flag is used on Android SDK level 33 and higher, masking out the `Toast` text on levels below it.
- `androidx.fragment:fragment-compose` dependency has been added

### Changed
- The About screen has been redesigned to align with the new design guidelines
- `StyledBalance` text styles have been refactored from `Pair` into `BalanceTextStyle` 
- The Restore Success dialog has been reworked into a separate screen, allowing users to opt out of the Keep screen
  on while restoring option
- `targetSdk` property value changed from 33 to 34
- The Zcash SDK dependency has been switched from `2.1.2-SNAPSHOT` to `2.1.2`

### Fixed
- Support Screen now shows the Send button above keyboard instead of overlaying it. This was achieved by setting 
  `adjustResize` to `MainActivity` and adding `imePadding` to top level composable
- QR code scanning speed and reliability have been improved to address the latest reported scan issue. The obtained 
  image cropping and image reader hints have been changed as part of these improvements.
- The handling of Android configuration changes has been improved. 
  `android:configChanges="orientation|locale|layoutDirection|screenLayout|uiMode|colorMode|keyboard|screenSize"`
  option has been added to the app's `AndroidManifest.xml`, leaving the configuration changes handling entirely to 
  the Jetpack Compose layer.

### Removed
- `androidx.appcompat:appcompat` dependency has been removed

## [1.1.3 (682)] - 2024-07-03

### Added
- Proper ZEC amount abbreviation has been added across the entire app as described by the design document
- The new Hide Balances feature has been added to the Account, Send, and Balances screen.

### Fixed
- The app navigation has been improved to always behave the same for system, gesture, or top app bar back navigation 
  actions
- The app authentication now correctly handles authentication success after a previous failed state 

## [1.1.2 (676)] - 2024-06-24

### Fixed
- Disabled Tertiary button container color has been changed to distinguish between the button's disabled container 
  color and the circular loading bar

## [1.1.2 (673)] - 2024-06-21

### Fixed
- Conditional developer Dark mode switcher has been removed

## [1.1.2 (671)] - 2024-06-21

### Added
- New bubble message style for the Send and Transaction history item text components
- Display all messages within the transaction history record when it is expanded
- The Dark mode is now officially supported by the entire app UI
- The Scan screen now allows users to pick and scan a QR code of an address from a photo saved in the device library

### Changed
- The Not Enough Free Space screen UI has been slightly refactored to align with the latest design guidelines

## [1.1.1 (660)] - 2024-06-05

### Added
- Grid pattern background has been added to several screens
- A new disconnected dialog reminder has been added to inform users about possible server issues
- When the app is experiencing such server connection issues, a new DISCONNECTED label will be displayed below the 
  screen title
- The transaction history list will be displayed when the app has server connection issues. Such a list might have a 
  slightly different order.

### Changed
- The color palette used across the app has been reworked to align with the updated design document

### Fixed
- An updated snapshot Zcash SDK version has been adopted to improve unstable lightwalletd communication
- Transaction submission has been slightly refactored to improve its stability

## [1.1 (655)] - 2024-05-24

### Added
- Zashi now provides system biometric or device credential (pattern, pin, or password) authentication for these use 
  cases: Send funds, Recovery Phrase, Export Private Data, and Delete Wallet. 
- The app entry animation has been reworked to apply on every app access point, i.e. it will be displayed when 
  users return to an already set up app as well.
- Synchronizer status details are now available to users by pressing the simple status view placed above the
  synchronization progress bar. The details are displayed within a dialog window on the Balances and Account screens.
  This view also occasionally presents information about a possible Zashi app update available on Google Play. The 
  app redirects users to the Google Play Zashi page by pressing the view.

### Changed
- The app dialog window has now a bit more rounded corners
- A few more minor UI improvements

## [1.0 (650)] - 2024-05-07

### Added
- Delete Zashi feature has been added. It's accessible from the Advanced settings screen. It removes the wallet 
  secrets from Zashi and resets its state.
- Transaction messages are now checked and removed in case of duplicity  

### Changed
- We've improved the visibility logic of the little loader that is part of the Balances widget
- The App-Update screen UI has been reworked to align with the latest design guidelines

### Removed
- Concatenation of the messages on a multi-messages transaction has been removed and will be addressed using a new 
  design

### Fixed
- Transparent funds shielding action has been improved to address the latest user feedback
- Onboarding screen dynamic height calculation has been improved
- A few more minor UI improvements

## [1.0 (638)] - 2024-04-26

### Fixed
- Default server selection option

## [1.0 (636)] - 2024-04-26

### Changed
- We have added one more group of server options (zec.rocks) for increased coverage and reliability
- zec.rocks:443 is now default wallet option

## [1.0 (630)] - 2024-04-24

### Changed
- We have added more server options for increased coverage and reliability
- If you experience issues with the Zcash Lightwalletd Mainnet server selected by default, please switch to one of 
  the Ywallet servers: https://status.zcash-infra.com/

## [1.0 (628)] - 2024-04-23

### Changed
- The Scan QR code screen has been reworked to align with the rest of the screens
- The Send Form screen scrolls to the Send button on very small devices after the memo is typed

### Fixed
- Sending zero funds is allowed only for shielded recipient address type
- The Balances widget loader has been improved to better handle cases, like a wallet with only transparent funds

## [0.2.0 (609)] - 2024-04-18

### Added
- Advanced Settings screen that provides more technical options like Export private data, Recovery phrase, or 
  Choose server has been added
- A new Server switching screen has been added. Its purpose is to enable switching between predefined and custom 
  lightwalletd servers in runtime.
- The About screen now contains a link to the new Zashi Privacy Policy website
- The Send Confirmation screen has been reworked according to the new design
- Transitions between screens are now animated with a simple slide animation
- Proposal API from the Zcash SDK has been integrated together with handling error states for multi-transaction 
  submission
- New Restoring Your Wallet label and Synchronization widget have been added to all post-onboarding screens to notify 
  users about the current state of the wallet-restoring process

### Changed
- The Transaction History UI has been incorporated into the Account screen and completely reworked according to the 
  design guidelines
- Reworked Send screens flow and their look (e.g., Send Failure screen is now a modal dialog instead of a separate 
  screen)
- The sending and shielding funds logic has been connected to the new Proposal API from the Zcash SDK
- The error dialog contains an error description now. It's useful for tracking down the failure cause.
- A small circular progress indicator is displayed when the app runs block synchronization, and the available balance 
  is zero instead of reflecting a result value.
- Block synchronization statuses have been simplified to Syncing, Synced, and Error states only
- All internal dependencies have been updated

### Fixed
- Button sizing has been updated to align with the design guidelines and preserve stretching if necessary

### Removed
- The seed copy feature from the New wallet recovery and Seed recovery screens has been removed for security reasons

## [0.2.0 (560)] - 2024-02-27

### Added
- A periodic background block synchronization has been added. When the device is connected to the internet using an 
 unmetered connection and is plugged into the power, the background task will start to synchronize blocks randomly 
  between 3 and 4 a.m.

### Changed
- The Send screen form has changed its UI to align with the Figma design. All the form fields provide validations 
  and proper UI response.

## [0.2.0 (554)] - 2024-02-13

### Changed
- Update the Zcash SDK dependency to version 2.0.6, which adds more details on current balances

### Added
- The Balances screen now provides details on current balances like Change pending and Pending transactions
- The Balances screen adds a new Block synchronization progress bar and status, which were initially part of the 
  Account screen and redesigned
- The Balances screen supports transparent funds shielding within its new shielding panel

### Fixed
- Fixed character replacement in Zcash addresses on the Receive screen caused by ligatures in the app's primary font 
 using the secondary font. This will be revisited once a proper font is added.
- Improved spacing of titles of bottom navigation tabs, so they work better on smaller screens 

## [0.2.0 (541)] - 2024-01-30
- Update the Zcash SDK dependency to version 2.0.5, which improves the performance of block synchronization

## [0.2.0 (540)] - 2024-01-27

### Added
- The current balance UI on top of the Account screen has been reworked. It now displays the currently available 
  balance as well.
- The same current balance UI was incorporated into the Send and Balances screens. 
- The Send Error screen now contains a simple text with the reason for failure. The Send screen UI refactoring is 
  still in progress.

### Fixed
- Properly clearing focus from the Send text fields when moved to another screen

## [0.2.0 (530)] - 2024-01-16

### Changed
- The Not Enough Space screen used for notifying about insufficient free device disk space now provides the light 
theme by default
- The App Update screen UI was improved to align with the other implemented screens according to the new design. Its 
final design is still in progress.
- The Receive screen provides a new UI and features. The Unified and Transparent Zcash addresses are displayed on
this screen, together with buttons for copying the address and sharing the address's QR code.

### Removed
- Address Detail screen in favor of the Receive screen

## [0.2.0 (523)] - 2024-01-09

### Added
- Transaction history items now display Memos within the Android Toast, triggered by clicking the item
- Transaction history items add displaying transaction IDs; the ID element is also clickable

### Changed
- All project dependencies have been updated, including the Zcash SDK dependency

## [0.2.0 (517)] - 2023-12-21

### Changed
- Home screen navigation switched from the Side menu to the Bottom Navigation Tabs menu
- Re-enabled the possibility of installing different Zashi application build types on the same device simultaneously 
  (i.e., Mainnet, Testnet, Production, Debug)  
- Send screen form now validates a maximum amount for sending with respect to the available balance
- Send form now supports software keyboard confirm actions 
- And a few more miner UI improvements

### Fixed
- Resizing Send screen Form TextFields when focused
- Hidden Send screen Form TextFields behind the software keyboard when focused
- Monetary separators issues on the Send screen Form

## [0.2.0 (505)] - 2023-12-11

### Added
- Unfinished features show a "Not implemented yet" message after accessing in the app UI 

### Changed
- Home and Receive screens have their Top app bar UI changed
- Automatic brightness adjustment switched to an on-demand feature after a new button is clicked on the Receive screen 

### Removed
- Home screen side menu navigation was removed in favor of the Settings screen

## [0.2.0 (491)] - 2023-12-01

### Changed
- Updated user interface of these screens:
   - New Wallet Recovery Seed screen (accessible from onboarding) 
   - Seed Recovery screen (accessible from Settings)
   - Restore Seed screen for an existing wallet (accessible from onboarding)
   - Restore Seed Birthday Height screen for an existing wallet (accessible from onboarding)
