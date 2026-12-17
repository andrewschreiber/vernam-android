# Vernam on Signal-Android

This repository is Vernam's Android app: a fork of upstream Signal-Android
(https://github.com/signalapp/Signal-Android), with the Vernam one-time-pad layer ported from the
earlier Molly-based fork (not published, kept unchanged as the reference). Andrew decided the
move to a direct Signal fork on 2026-12-09. The iOS app (https://github.com/andrewschreiber/vernam-ios, a Signal-iOS fork) is
the model for push, rebrand guards and the carrier.

Contract: `~/git/vernam/docs/SPEC-v0.md`. Integration map (written against the Molly fork, but the
hook sites are the same Signal 8.37.3 code): `~/git/vernam/docs/integration/android.md`. Module
reference: `vernam/README.md`.

## 1. Base

- **Tag `v8.37.3`** (`2dd57038758b7630c028dcfd5eaf4e27acc0b11a`, 2026-11-23), branch `vernam`.
- Why: it is the newest upstream release that GitHub marks "Latest" (stable). `v8.38.1` and
  `v8.38.2` (2026-12-02, 2026-12-03) are marked "Pre-release" (beta). It is also the exact Signal
  version under Molly `v8.37.3-2`, so every hook from the Molly fork maps onto the same upstream
  code. The Molly fork's hook diff applied with `patch` as it was, except one hunk each in
  `ApplicationContext.java` and `NotificationItem.kt` (Molly-changed context lines), which I
  applied by hand, and the two Molly push hooks, which are not ported (section 3).
- Remotes: `upstream` = signalapp/Signal-Android, fetch only (push URL `no_push`). The Vernam remote
  is https://github.com/andrewschreiber/vernam-android (decision D1).
- Upstream merges: merge an upstream release tag into `vernam` (never rebase), then run
  `vernam/scripts/rebrand-strings.py` and `./gradlew :vernam:checkVernamHooks
  :vernam:checkVernamNoSignalFcm`.

## 2. What was ported

All of it compiles and the module's unit tests pass (section 6). None of it ran on a device.

- **`:vernam` module** (45 files, byte copies except comments): the generated UniFFI bindings
  (`chat/vernam/ffi/vernam_ffi.kt`, package `chat.vernam.ffi`, public core `ccfa4da` since 2026-12-17; core revisions named before that are from the core's history before publication, which is not public; before that core `a352b55` since 2026-12-10: the package prefix im.vernam -> chat.vernam and the optical transfer objects, not used by the app yet; before that core `6aa0ac7` since 2026-12-09: local-only pad transfer and wire version 2, section 3c; before that `e8ea55a`, the push contract, section 4; ported at `d42d5e6`), `KeystoreKeyVault` and the counters,
  `VernamStorage` (`no_backup/vernam`), the carrier mapping (`VernamCarrier`, DataMessage field
  22094 and the `application/vnd.vernam.otp` file carrier), the pad-to-chat binding and linked
  shares, pad budgets and dirs, transfer helpers (QR, code, hotspot; the courier was removed on
  2026-12-09, section 3c), the RAW camera
  entropy hub, the backup-exclusion rules, the
  launcher icon, UI strings (English), and the unit tests.
- **Build wiring:** `include(":vernam")`, `implementation(project(":vernam"))`, JNA `5.18.1@aar`
  with its checksum in `gradle/verification-metadata.xml`, `vernam/scripts/sync-ffi.sh` and the
  `FFI_REV` pin (the core) with `FFI_SIBLINGS` (its sibling checkouts `vernam-otp` and
  `camera-entropy`, since 2026-12-16), and the `preBuild` checks:
  `checkVernamNative` (the `.so` files exist and were built at the pins), `checkVernamHooks` (the
  `VERNAM:` hook lines in upstream files, 62 entries with the push hooks) and the new
  `checkVernamNoSignalFcm` (section 4).
- **App glue** `app/src/main/java/chat/vernam/` (byte copies except comments): send
  (`VernamOutgoing`, `VernamAttachmentChoice`, `VernamMediaRoute`), receive (`VernamInbox`),
  pad files (`VernamFiles`), the pad text store (`VernamTexts`, `VernamMessageDatabase`, SQLCipher
  keyed by Signal's `DatabaseSecretProvider`), automatic controls (`VernamControls`,
  `VernamControlSender`), export exclusion (`VernamExport`), badges, the pad screen
  (`PadActivity`, `PadViewModel`, `PadSettingsRow`, QR scan, unlink prompt) and the RAW camera
  screen (`RawCaptureActivity`, `RawCaptureViewModel`).
- **Hooks in upstream files:** every hook of the Molly fork except its two push hooks: send
  (`MessageSender`, `SignalServiceTransformExtensions.toDataMessage`, `IndividualSendJobV2`), receive
  (`DataMessageProcessor`, `SyncMessageProcessor`), notifications (`NotificationItem`), unlock retry
  (`ApplicationContext`), exports and backups (`FullBackupExporter`, `ChatItemArchiveExporter`,
  `BackupRepository`, `AttachmentTable`, the three archive jobs), pad files (`AttachmentUtil`,
  `AttachmentDownloadJob`, `AttachmentSaver`), the pad text store (`MessageTable`,
  `ConversationMessage`), media routes (`MediaSelectionRepository`, `MultiShareSender`,
  `MultiselectForwardFragment`), the composer (`ConversationFragment`), badges
  (`ConversationItemFooter`, `V2ConversationItemTextOnlyViewHolder`), the entry point
  (`IndividualSettingsScreen`), unlink (`LinkDeviceRepository`) and Help (`HelpSettingsScreen`).
  `git grep -n "VERNAM:"` lists them.
- **Manifest:** the pad, QR, unlink-prompt and RAW camera activities; the debug-only exported
  RAW camera entry (`app/src/debug/AndroidManifest.xml`); the module's backup rules merge in.

## 3. Dropped or changed versus the Molly fork

| Molly fork | Here | Why |
|---|---|---|
| Molly's UnifiedPush + MollySocket (`im/molly/unifiedpush/*`, `UnifiedPushRefreshJob`, `UnifiedPushValues`), Vernam push setup screen (`VernamPushSetupActivity`), hooks in `NotificationsSettingsEntry` and `UnifiedPushSettingsFragment` | Ported onto the core's `PushMachine` (section 4): `chat/vernam/push/*` in the app and `:vernam`, one settings row, six hooks | The decisions (when to register, link, relink, clean up) live once in the Rust core for iOS and Android (research 15). Kotlin keeps the transport, the device link, the token sources and the UI. |
| `VernamFcmPolicy`: FCM opt-in | `VernamFcmPolicy`: Signal's FCM sender never. Hooks in `FcmUtil.getToken`, `ApplicationContext.initializeFcmCheck`, `FcmRefreshJob.onRun`. Vernam's own sender only in the `fcm` flavor, through the push-gateway | Upstream's FCM is Signal's own Firebase sender (section 4). |
| Molly's encrypted-database passphrase (the "locked" app state) | Nothing to replace | Upstream has no passphrase lock. The Vernam code only catches "database not ready" and retries; the comments now say that. `KeyCachingService.isLocked(context)` is upstream's screen-lock state, and the notification hook uses it as before. |
| `VernamMessageDatabase` keyed by "Molly's database secret" | Same class, same call, `org.signal.storage.database.DatabaseSecretProvider` | Upstream has the identical API at the identical path. |
| Rebrand overlay for "Molly" plus a short list of "Signal = this app" strings | Overlay for "Signal = this app" strings in every locale, from Molly's `mollyify="true"` list (227 names, `vernam/scripts/app-self-strings.txt`); `app_name` = Vernam | Upstream says "Signal" for both the app and the service; Molly already sorted which is which for this exact base. |
| `website`/`store` flavors, `prodStoreDebug` | `github`/`website`/`play`/`nightly` flavors, **`githubProdDebug`** | Upstream's flavors. `github` has no updater and no Play billing. |
| `basePackageId=im.vernam.android` in `app/gradle.properties` | `applicationId = "chat.vernam.android"` in `app/build.gradle.kts` (changed 2026-12-10: prefix im.vernam -> chat.vernam; the Kotlin packages and the `:vernam` namespace moved with it) | Same id until 2026-12-10, when Andrew chose the `chat.vernam` prefix (it reverses the domain `vernam.chat`); upstream has no such property. `namespace` stays `org.thoughtcrime.securesms`. |
| Molly minSdk 27 | **minSdk 27** (upstream 23), in `gradle/libs.versions.toml` | The Vernam code and `libvernam_ffi.so` (built for API 27) were written for 27. Decision D4. |
| Molly `licensee` allow-list entry for JNA | none | Upstream has no `licensee` plugin. |
| Help legal line "Vernam is based on Molly and Signal." | "Vernam is a modified version of Signal for Android. It is not affiliated with Signal Messenger, LLC." | AGPL section 5a and the not-affiliated notice. |
| Splash and launcher icon in Molly's theme | Vernam icon in `mipmap-anydpi-v26/ic_launcher.xml` (main, nightly, staging), every `ic_launcher_alt_*` (upstream's alternate icons are Signal artwork), the legacy PNGs (rendered from `~/git/vernam/design/icon.svg`), the API 31 splash, and the status-bar, in-app logo and splash drawables (section 3a) | Do not ship Signal's logo. |

### 3a. Rebrand depth, and what stays Signal

`vernam/scripts/check-rebrand.sh` is the guard (the iOS fork's `Scripts/vernam/check-rebrand.sh` is
the model). Run it after every upstream merge, every translation pull and before a release;
`release.mjs build` runs it. It fails when:

- the string overlay is out of date (`rebrand-strings.py --check`);
- a `NotificationChannel_*` string in any locale says Signal and has no overlay twin;
- the generated drawables differ (`render-brand-drawables.py --check`), Signal's density PNGs are
  back, or an adaptive launcher icon or the API 31 splash uses a Signal layer;
- one of Signal's Giphy, Stripe or Maps keys, or the Maps wiring, is back, or the two hooks that
  switch GIF search and the location picker off are gone;
- the APK rename task or a fresh APK still says `Signal-Android`; the application id or label is wrong.

What changed (this pass, on top of the 227 Molly-marked strings):

- **Strings:** the contact-joined notification channel name and the two AI-assistant screen-security
  texts are app strings in every locale. Three mixed strings have English overrides (the language-pack
  failure, the link-account warning, the captcha support email subject). Translations of the
  overrides keep upstream wording.
- **Artwork:** the status-bar icons (`ic_notification`, `ic_notification_unlocked`, the websocket
  foreground-service icon `ic_signal_background_connection`, `ic_signal_refresh`), the in-app logos
  (`ic_signal_logo_large`, `ic_signal_logo_small`) and the splash drawables are the Vernam notepad,
  written by `vernam/scripts/render-brand-drawables.py` from `vernam_launcher_foreground.xml`. File
  names keep upstream's `ic_signal_*`, so no Kotlin changed. The four status-bar icons are the same
  picture (upstream draws a lock and arrows on two of them). Not done: the `ic_kbs_splash` PIN
  illustration and the onboarding images, which are generic pictures.
- **Names in code:** saved media goes to a `Vernam` folder (upstream: `Signal`); the APK updater's
  download titles say Vernam.

**Stays Signal on purpose:** every string that names the Signal service, account, PIN, Secure Backups,
Signal Login, safety numbers, "is on Signal", calls over Signal, other people's copy of the app
("reinstalled Signal"), and Signal the organization (legal lines, release-notes chat, donations text).
The Help legal lines say Vernam is a modified, unaffiliated version.

### 3b. Third-party keys

Signal's keys are bound to Signal's package and a fork must not spend them.

| Key | Where it was | Now | Feature state |
|---|---|---|---|
| Google Maps | `manifestPlaceholders["mapsKey"]`, `getMapsKey()` (`-PmapsKey`, `MAPS_KEY`), the `com.google.android.geo.API_KEY` manifest entry | removed | The location picker is not in the attachment keyboard (`AttachmentKeyboard.java`, `VernamFeatures.LOCATION_PICKER`). A location message that arrives still shows its address text; its map thumbnail will not load. I did not check that on a device. |
| Giphy | `BuildConfig.GIPHY_API_KEY` | empty string | `VernamFeatures.GIF_SEARCH` is false: `ChatScreen` drops the GIF tab from the media keyboard, `ConversationFragment` never picks it as the remembered tab and `GiphyActivity` closes itself. `RemoteConfig.gifSearchAvailable` stays upstream's, because the media-keyboard tests mock it (a first attempt that forced it to `false` made 11 of them fail with a mockk error). Stickers and emoji are unchanged. |
| Stripe | `STRIPE_PUBLISHABLE_KEY` (live, and the staging test key) | empty string | Donations were already off (`VernamFeatures.DONATIONS`). |

To turn a feature on again: put the fork's own key into `app/build.gradle.kts` (Giphy, Stripe) or a
manifest placeholder (Maps), flip the switch, and change the hook line; `check-rebrand.sh` and
`checkVernamHooks` fail until the guard text is updated, on purpose. `GIPHY_API_KEY` is still read by
`SignalGifKeyboardRepository`, which is never reached with GIF search off.

New in this fork (no Molly equivalent): donations off, MobileCoin payments off
(`chat.vernam.VernamFeatures`), the debuglogs.org upload off, the upstream GitHub workflows moved to
`.github/workflows-upstream-disabled/` (all six: two need Signal's secrets, the others act on
Signal's repository or issues), `FUNDING.yml` deleted, the website updater off, release signing
from a properties file (section 5), and `README.md`, `LEGAL.md`, `SECURITY.md`.

Paid backups (Google Play billing) need no change: upstream turns billing on only when
`BuildConfig.APPLICATION_ID` is `org.thoughtcrime.securesms` (`Environment.supportsGooglePlayBilling`).
**Remote backups are off (D7, 2026-12-09).** `VernamFeatures.REMOTE_BACKUPS = false`:
`BackupValues.backupTier` reads null and refuses a non-null write, so no backup job, check or
subscription flow sees an enabled tier, and `BackupsSettingsScreen` shows only "On-device backups".
Local backups and device transfer stay, with the pad exclusions. The exclusion hooks stay too, in case the
flag comes back. Users who lose a phone lose their history unless they use a local backup: the app and
the site must say so. I did not run this on a device.

**User agent:** `StandardUserAgentInterceptor.USER_AGENT` is `Signal-Android/<upstream version>
Android/<sdk> Vernam/<version>` (`chat.vernam.VernamUserAgent`, marker `Vernam/0.1.0`, a constant in
that object, to be raised with a Vernam release). It still matches the server pattern
`^Signal-(Android|Desktop|iOS)/([^ ]+)( (.+))?$` (unit test `VernamUserAgentTest`). The libsignal
`Network` object takes the same string. I did not test it against Signal's servers; test the
registration, message, attachment and remote-config paths with a test number before release.

### 3c. Pad transfer: local links only, wired mode, no courier (2026-12-09)

**Andrew's decision (2026-12-09):** pad material never crosses the internet (SPEC-v0 5.11). The only
network path for pad material is a pad message itself (one-time pad plus one-time Wegman-Carter
Poly1305, the bulk lane). `GIFT` moves slab ownership with no bytes, so no internet pad transfer exists.
Every pad transfer (a peer pad, or the device copy to the user's own computer) runs over a local link
only: the same Wi-Fi, a hotspot, or a cable. Background: `~/git/vernam/docs/research/17-pad-sharing-audit-2026-12-09.md`
(B3, B4, B5, B6, B11), core `9cdc6fd`..`24ace90`, STATUS code gap 12.

| Before (Molly fork, and this fork until 2026-12-09) | Now | Why |
|---|---|---|
| Core `e8ea55a`, wire version 1 (`vernam-xfer:1:`), metadata in clear | Core `6aa0ac7`, wire version 2 (`vernam-xfer:2:`), identity keys, pad id, size and time sealed (B3) | An app on the old core cannot pair with this one. The pad size can still be read from the stream length. |
| `LocalNet.hints`: every up IPv4 interface, including cellular and VPN (rank 3) (B4) | `LocalNet.links`: Wi-Fi, this phone's hotspot and wired interfaces only; VPN and cellular interfaces never; addresses filtered with the core's `transferAddressAllowed` | A VPN on a private range passes the core's address check, so the app must filter interfaces. |
| Listener on `0.0.0.0` | Listeners on the chosen local addresses only (QR mode: up to 6 on one port, first sender wins; code mode: the first address only, one guess per code) | Nothing listens on a mobile or VPN interface. The core also drops non-local peers. |
| Sender connected to whatever the QR or the typed text said | Refuses while a VPN is up; typed addresses must be on a local subnet; after the stream, a route whose local address is on no local link shreds the pad; the core refuses non-local hints (`NotLocal`) | The route check runs after the bytes left (ciphertext). It catches a VPN or mobile route that the checks before it missed, and the pad is not used. |
| `.vpadx` courier to the share sheet, document picker on the receiver, a device-copy courier | Removed from the UI and from `PadTransfers` (the core keeps the API for a later local-drive mode) | A share sheet offers Drive, mail and messengers: the file could leave the meeting over the internet. |
| No cable mode | **Wired** (SPEC-v0 5.12): USB-C Ethernet adapters or USB tethering. "Wired" label from `TRANSPORT_ETHERNET`/`TRANSPORT_USB` networks and wired interface names, an airplane-mode hint, "went over the cable" from `PendingPad.route()`, `169.254` hints first, IPv6 link-local with the interface index in `TransferOptions.linkLocalScopes` | Andrew: support moving pad over a cable. |
| `FLAG_SECURE` on the pad screen only | Also on the QR scanner (B6 equivalent): its camera preview shows the other phone's secret QR | The pad screen (QR and verify code) already had it. |

**Caveats (all unverified on hardware).** No transfer of any kind has run on a device with this code.
No cable transfer has run at all. I did not check: whether two Android phones on USB-C Ethernet adapters
get a `169.254` address or only `fe80::` (Android may not assign IPv4 link-local on Ethernet without
DHCP); whether one phone can be the USB host for the other's tethering (needs an RNDIS or NCM host
driver in the host phone's kernel); whether USB tethering stays up in airplane mode; whether
`FLAG_SECURE` hides the CameraX preview surface in a screen recording on every Android version; how
interface names (`ap0`, `swlan0`, `wlan1`, `wlan2`) map to the hotspot per vendor. A phone whose hotspot
interface has another name still works if the name starts with `wlan` (it is then labelled Wi-Fi).
Android-to-Android direct USB (Android Open Accessory, AOA) is a possible later transport; it is not
built.

## 4. Push design

**State (2026-12-09): MollySocket push is ported onto the shared core (research 15, steps 6 and 7).
It compiles and its unit tests pass. Nothing ran on a phone, and no Vernam server exists yet.**
Design: `~/git/vernam/docs/research/15-push-architecture-2026-12-09.md`.

```
Signal server <-wss- MollySocket (the user's own; Vernam runs no hosted one, 2026-12-11)
   --POST endpoint--> push-gateway (push.vernam.chat) --> FCM, Vernam's own sender   (fcm flavor)
                 \--> the user's UnifiedPush distributor (ntfy, Sunup)                (every flavor)
Phone wakes -> upstream's fetch (FcmFetchManager) over its own websocket -> notification.
No push, or push not healthy -> upstream's websocket foreground service, as before.
```

**What lives where.**

| Core (`~/git/vernam`, `crates/vernam-push` through `vernam-ffi`) | Kotlin (this repo) |
|---|---|
| Every request and parser: MollySocket `/discover` and `POST /`, gateway `POST /v1/register` and `DELETE`, `mollysocket://link`, URL and VAPID checks, `is_hosted` | `VernamPushTransport`: OkHttp sends the core's `PushRequest` (no redirects, no cookies, no cache, 64 KB answer cap) |
| `PushMachine`: when to register, link, relink after `forbidden`, post the connection, clean up replaced registrations and devices; the 24 h re-check; `Disable` | `PushDriver` (`:vernam`): the loop that feeds outcomes back and saves `stateJson()` after every `handle`, before acting |
| | `VernamMollySocketLinker`: the libsignal linked device (port of Molly's `createDevice`, `fetchesMessages = true`, no push token, name "MollySocket") and its removal |
| The state's shape (`PushState`, JSON) | `VernamPushStore`: the state JSON, the settings and the UnifiedPush endpoint in a `vernam_kv` table of `VernamMessageDatabase` (SQLCipher, Signal's database secret, `no_backup/vernam`: not in Signal backups, exports, device transfer or Android auto backup) |
| | Token sources: `VernamUnifiedPushReceiver` (connector 3.3.6) and `VernamFcm` (fcm flavor); `VernamPushManager` picks one, runs the machine on one thread, and starts or stops the websocket service |
| | `VernamPushSettingsActivity` (Settings, Notifications, Push server): no push, or the user's own MollySocket |

**Delivery order** (`VernamPushManager.resolveProvider`): "Automatic" uses Vernam's FCM sender when the
build is `fcm`, Play Services is present and a push-gateway is live; otherwise a UnifiedPush
distributor. "UnifiedPush app" always uses the distributor. With neither, push stays off and the
websocket service stays.

**Websocket fallback.** `SettingsValues.shouldStayConnectedInBackground` (hook) treats healthy push like
`fcmEnabled`. "Healthy" (`VernamPushManager.isActive`, a plain preference) means the last run ended with
MollySocket's `ok` and the token source is present. A change restarts the network as upstream's
`FcmRefreshJob` does, and stops the foreground service when it is no longer needed. Not done: a
fallback when no wake comes for a long time (research 15, 5.2.5); today only `forbidden`, a failed run,
or a lost distributor turns the service back on.

**Signal's FCM sender stays banned.** `VernamFcmPolicy` still gates Signal's three token paths;
`:vernam:checkVernamNoSignalFcm` still fails on `312334754206` in any app XML or
`google-services.json`; and the `fcm` flavor refuses a Firebase configuration with that sender. The
Vernam FCM token goes only to the push-gateway. The account keeps `fetchesMessages = true`, as on iOS.

**Every FCM wake is visible.** The gateway sends a high-priority data message (`{"w":"1"}`). Upstream's
`FcmReceiveService` starts `FcmFetchForegroundService`, which shows a notification, and the fetched
message posts its own. MollySocket pushes only for urgent envelopes, so a wake almost always ends in a
message notification. I did not measure FCM's deprioritisation on a device.

**No hosted MollySocket (Andrew, 2026-12-11).** Vernam does not offer one. It would hold every
user's Signal linked-device credentials (a linked device can delete the account, change the recovery
key and remove the registration lock), and Cloudflare ends TLS for Vernam's hosts, so it would see
them too. The hosted option, its consent screen (`ConsentDocument`, the bundled CONSENT.md copy and
`VernamPushContractTest`), `HOSTED_MOLLYSOCKET_URL` and `HOSTED_VAPID_PUBLIC_KEY` were removed. The
user's own MollySocket stays, with FCM or UnifiedPush. A stored `push.mode` of `HOSTED` reads as off.
The core's `PushTarget.hosted` stays in the FFI and is always `false` here.

**The push-gateway is not live yet.** `VernamPush.GATEWAY_LIVE = false` (was `HOSTED_SERVERS_LIVE`):
`https://push.vernam.chat` runs dry-run with no Firebase key. While false, FCM works only in a build
with `-PvernamPushGatewayUrl=<own gateway>`.

**Hooks** (all in `checkVernamHooks`): `ApplicationContext` (run at start), `SettingsValues` (fallback),
`FcmReceiveService` (two: a wake, a new token), `NotificationsSettingsScreen` (the settings row,
`feature/app-settings`, opens the activity by class name), `AndroidManifest.xml` (the receiver).

**Limits.** Only the primary can create the MollySocket device (`DeviceLinkFailed{not_primary}` on a
linked install). Air-gapped MollySocket links are refused (the core needs a URL to post to). Each
linked device counts toward Signal's limit of five. The connector adds Tink 1.24.0 and moves Gson from
2.11.0 to 2.13.2 on the runtime classpath (checksums added to `verification-metadata.xml`, each SHA-1
checked against Maven Central). Registration without a push token: Signal asks for a captcha
instead of a push challenge. I did not verify the registration flow on a device.

## 5. Build

Run on the build Mac. Variant: **`githubProdDebug`**. It needs no third-party keys: Firebase is off, `github`
has no updater and no Play billing, and the Maps, Giphy and Stripe keys are gone (section 3b).
`githubProdDebug` was added to `selectableVariants`, and `github` is the default distribution.

**Flavors (distribution dimension).**

| Flavor | Push | Firebase |
|---|---|---|
| `github` (default; `githubProdDebug`, `githubProdRelease`) | UnifiedPush, else the websocket service | Never started: no Firebase values, no init provider, no Vernam FCM code (`app/src/fcm` is not in it). Upstream's `firebase-messaging` library is still linked, because upstream's `FcmReceiveService` and `FcmUtil` are main-source code; an F-Droid build needs stubs for them first (Molly's FOSS approach; not done). |
| `fcm` (`fcmProdDebug`, `fcmProdRelease`) | Vernam's own FCM sender through the push-gateway, else UnifiedPush, else the websocket | Started by `VernamFcmInit` with values the build reads from a **non-committed** `google-services.json` |
| `play`, `website`, `nightly` | as `github` | as `github` |

The `fcm` flavor needs Vernam's Firebase project (no project exists yet; research 15, section 10). Give it
one of:

```sh
cp <Vernam's google-services.json> app/src/fcm/google-services.json     # gitignored
./gradlew :Signal-Android:assembleFcmProdDebug -PvernamFcmConfig=/path/to/google-services.json
./gradlew ... -PvernamFcmAppId=... -PvernamFcmApiKey=... -PvernamFcmProjectId=... -PvernamFcmSenderId=...
```

Add `-PvernamPushGatewayUrl=https://<gateway>` until `push.vernam.chat` is live (the gateway must hold
that project's service account). Without values, `preFcm*Build` fails in `checkVernamFcmConfig` with
the three ways above; with Signal's sender it fails too. The client in the file must be for
`chat.vernam.android`.

```sh
# 1. Native library at the pinned core (once per pin; outputs are gitignored)
#    sync-ffi.sh refuses a core checkout whose crates differ from vernam/FFI_REV, and sibling
#    checkouts (../vernam-otp, ../camera-entropy beside the core; vernam-ffi depends on them by
#    path) whose src or Cargo.toml differ from vernam/FFI_SIBLINGS. When they have moved on, clone
#    all three at their pins side by side instead of moving the shared checkouts:
#    (the directory names vernam, vernam-otp and camera-entropy matter: the Cargo path dependencies use them)
mkdir -p /tmp/vernam-pin && git clone -q https://github.com/andrewschreiber/vernam /tmp/vernam-pin/vernam && git -C /tmp/vernam-pin/vernam checkout -q $(cat vernam/FFI_REV)
while read -r name rev; do git clone -q https://github.com/andrewschreiber/$name /tmp/vernam-pin/$name && git -C /tmp/vernam-pin/$name checkout -q $rev; done < vernam/FFI_SIBLINGS
VERNAM_REPO=/tmp/vernam-pin/vernam vernam/scripts/sync-ffi.sh

# 2. Tests and the debug APK (JDK 21; JDK 17 fails). Set JAVA_HOME to a JDK 21, ANDROID_HOME to
#    the SDK, and ANDROID_NDK_HOME to NDK 27.0.12077973. Rust per the core's rust-toolchain.toml.
./gradlew --max-workers=4 --console=plain \
  :vernam:testDebugUnitTest :Signal-Android:assembleGithubProdDebug
```

The `.so` build uses NDK `27.0.12077973` through the core's `build-android.sh` (no `cargo-ndk` on
this box) for arm64-v8a, armeabi-v7a and x86_64. Upstream's `ndkVersion` (28.0.13004108) is not
installed and not needed: no Gradle module compiles native code.

### Release

`node vernam/scripts/release.mjs` (plan; changes nothing), `build`, `inspect <apk>`, `ledger`. It has no
upload, publish or install verb. **No release key exists and none was created.**

1. **Make the key (once, by hand, when Andrew decides D6).** In a directory outside the repo, for
   example `~/.vernam-android/` (outside any repository):

   ```sh
   keytool -genkeypair -v -keystore release.keystore -storetype PKCS12 -alias vernam-release \
     -keyalg RSA -keysize 4096 -validity 9125 -dname "CN=Vernam"
   ```

   `keytool` asks for the password; PKCS12 uses one password for store and key. Then write
   `release-signing.properties` next to it (mode 0600) with `storeFile` (absolute path),
   `storePassword`, `keyAlias=vernam-release` and `keyPassword` (the same value). Back the keystore up
   before any device that is not ours gets a build: an app signed with another key can only replace
   this one by uninstalling it.
2. **Point the script at it:** `VERNAM_ANDROID_SIGNING=<that file>`, or leave it at
   `<state>/release-signing.properties`, or `<repo>/vernam-signing.properties` (gitignored; so are
   `*.keystore`, `*.jks`, `*.p12`), or set `VERNAM_KEYSTORE`, `VERNAM_KEYSTORE_PASSWORD`,
   `VERNAM_KEY_ALIAS`, `VERNAM_KEY_PASSWORD` (the script writes a 0600 temporary properties file for
   Gradle and removes it). State directory: `VERNAM_ANDROID_STATE`, default
   `~/.vernam-android`. Passwords are never printed or put on a command line.
3. **Build:** commit first (the build refuses a dirty tracked tree and a core pin whose `.so` stamp does
   not match `vernam/FFI_REV`), then `node vernam/scripts/release.mjs build`. It runs
   `check-rebrand.sh`, then `:Signal-Android:assembleGithubProdRelease` through
   `~/git/vernam/scripts/heavy.sh` with `--max-workers=4`, then inspects every APK: named `Vernam-*`,
   application id `chat.vernam.android`, label Vernam, not debuggable, no Maps key or Firebase id, has
   `libvernam_ffi.so` and JNA, not signed with a debug key, versionCode above 178602, signed by the
   recorded signer (the first kept build records its SHA-256 in `release-cert.sha256`).
4. **Kept build:** `<state>/builds/<versionCode>-<sha7>/` has the APKs, `mapping.txt` (to read a stack
   trace) and `build.json`; `ledger.jsonl` gets one line (time, versionCode, commit, core rev, signer,
   APK hashes); `version-code` is written last.

Version codes: releases start at **1000001** and rise by one per kept build (`-PvernamVersionCode`;
`app/build.gradle.kts` uses it when set). Upstream's scheme (`canonicalVersionCode * 100 + hotfix slot`,
178601 for 8.37.3) is below the old Molly fork's 178602 under the same application id, so Android would
refuse to update it. Debug builds keep upstream's value. `versionName` stays upstream's, because the
Signal server reads the version from the user agent. This script builds in the main
checkout (not a fresh worktree): the gitignored `.so` files live there.

## 6. Build and test results

Run on the build Mac, 2026-12-09, each through `~/git/vernam/scripts/heavy.sh` with `--max-workers=4`.
Logs are in the session scratchpad, not in git.

| Step | Result |
|---|---|
| `VERNAM_REPO=<clone at d42d5e6> vernam/scripts/sync-ffi.sh` | Exit 0. `libvernam_ffi.so` for arm64-v8a (1,749,512 bytes), armeabi-v7a (1,328,728) and x86_64 (1,861,080). The generated `vernam_ffi.kt` is byte-identical to the committed one. |
| `:vernam:testDebugUnitTest :Signal-Android:assembleGithubProdDebug` (first run, before the commits) | `BUILD SUCCESSFUL in 5m 26s`, 729 tasks (595 executed, 123 from the local build cache). `checkVernamHooks`, `checkVernamNative` and `checkVernamNoSignalFcm` ran and passed. The ported glue and all hooks compiled with no source change. |
| Unit tests (`:vernam`) | 20 tests in 9 classes, 0 failures, 0 skipped. |
| The same command at `7cce9e5b77` (the last code commit) | `BUILD SUCCESSFUL in 1m`. |
| `VERNAM_REPO=~/git/vernam vernam/scripts/sync-ffi.sh --update` (core `4e5e57f`, 2026-12-09, later session) | Exit 0. The generated `vernam_ffi.kt` is byte-identical to the one pinned at `d42d5e6` (the core's formatting, SPDX, serde and doc commits do not touch the bindings). `libvernam_ffi.so`: arm64-v8a 1,749,384 bytes, armeabi-v7a 1,328,636, x86_64 1,860,904. |
| Same command as above with the rebrand, key, APK-name and pin commits (`004150a03a`, then the GIF hook rework below), `--max-workers=4`, `:vernam:testDebugUnitTest --rerun`, plus `:feature:media-keyboard:testDebugUnitTest` | `BUILD SUCCESSFUL in 30s` (729 tasks, 11 executed; the first run after the edits was `1m 16s`). `checkVernamNative`, `checkVernamHooks` and `checkVernamNoSignalFcm` ran and passed. `:vernam` tests: 20 tests in 8 result files, 0 failures, 0 errors, 0 skipped. `:feature:media-keyboard` tests: 65, 0 failures (they mock `RemoteConfig.gifSearchAvailable`, which is why that property stays upstream's). `vernam/scripts/check-rebrand.sh`: `rebrand: ok`. APKs are named `Vernam-github-prod-<abi>-debug-8.37.3.apk` (arm64-v8a 233 MB, armeabi-v7a 231 MB, x86_64 235 MB, universal 421 MB); the first run's `Signal-Android-*` files from before the rename are still in the directory until `app/build` is cleaned. arm64-v8a: package `im.vernam.android`, label `Vernam`, versionCode 178601, minSdk 27, targetSdk 36, no `geo.API_KEY` in the manifest, has `libvernam_ffi.so`, `libjnidispatch.so`, `libsignal_jni.so`. |
| `node vernam/scripts/release.mjs build` at `29795f3e35`, with a throwaway key made for this test (30 days, `CN=throwaway-test`, deleted afterwards) and a scratch state directory | `BUILD SUCCESSFUL in 24m 2s` on a box at load 15 to 17 (R8 took most of it). Four APKs passed the inspection and were kept as versionCode 1000001: `Vernam-github-prod-<abi>-release-8.37.3.apk` (arm64-v8a, armeabi-v7a, x86_64, universal), with `mapping.txt`, `build.json` and one ledger line; the signer was recorded. Nothing from this run was installed, and its key is not a Vernam release key. The real state directory was untouched (no `version-code`, no signer pin). |
| APK check (`aapt2 dump badging`, arm64-v8a split) | package `im.vernam.android`, label `Vernam`, versionCode 178601, versionName 8.37.3, minSdk 27, targetSdk 36. Contains `libvernam_ffi.so`, `libjnidispatch.so` and `libsignal_jni.so`. No `google_app_id` or `gcm_defaultSenderId` resource and no `FirebaseInitProvider` in the manifest. |
| Push port, 2026-12-09: `sync-ffi.sh --update` to core `e8ea55a` | Exit 0. The new bindings add `PushMachine` and the push functions. `libvernam_ffi.so`: arm64-v8a 2,339,192 bytes, armeabi-v7a 1,775,268, x86_64 2,480,112. |
| `:vernam:testDebugUnitTest --rerun :feature:app-settings:testDebugUnitTest :Signal-Android:assembleGithubProdDebug` (the push commits) | APK built; `checkVernamHooks` (62 entries), `checkVernamNative`, `checkVernamNoSignalFcm` passed. `:vernam`: 24 tests, 0 failures (new `PushDriverTest`, 3). `:feature:app-settings`: 651 tests, 2 failures, both in `AppSettingsScreenTest` looking for the donate row that `1fced979e6` hid (the push change does not touch that screen; I did not rerun them without it); the notification-screen tests (34) pass with the new row. `check-rebrand.sh`: `rebrand: ok`. The github APK has no `google_app_id`/`gcm_defaultSenderId`, no `VernamFcm` or `VernamFcmInit` class, and has the receiver and the settings activity. |
| `:Signal-Android:assembleFcmProdDebug` with a dummy `google-services.json` from the session scratchpad (never in the repo) and `-PvernamPushGatewayUrl=https://gateway.example.org` | `BUILD SUCCESSFUL in 3m 42s`. The APK has `VernamFcm`, `VernamFcmInit` and the init provider. Without values, `preFcmProdDebugBuild` fails with the "no Firebase configuration" message; with Signal's sender `312334754206`, `checkVernamFcmConfig` fails. |
| Local-only transfer, 2026-12-09: `sync-ffi.sh --update` to core `6aa0ac7` | Exit 0. The bindings only add (address policy, `TransferRoute`, `PendingPad.route()`, `linkLocalScopes`, `NotLocal`); nothing was removed. `libvernam_ffi.so`: arm64-v8a 2,359,400 bytes, armeabi-v7a 1,790,264, x86_64 2,502,888. |
| `:vernam:testDebugUnitTest :Signal-Android:assembleGithubProdDebug` (the courier removal, local-only, wired and `FLAG_SECURE` changes, before their commits; same tree as `9c7ec2cec5`) | `BUILD SUCCESSFUL in 1m 16s`. `checkVernamNative`, `checkVernamHooks` and `checkVernamNoSignalFcm` passed. `:vernam`: 27 tests in 11 classes, 0 failures, 0 errors, 0 skipped (new `LocalNetTest`, 3). APKs built (arm64-v8a, armeabi-v7a, x86_64, universal). `check-rebrand.sh`: `rebrand: ok`. Only this final tree was built, not each commit. |
| Prefix change, 2026-12-10 (changed 2026-12-10: prefix im.vernam -> chat.vernam; the rows above record the old id `im.vernam.android`): `sync-ffi.sh --update` to core `a352b55` | Exit 0. The bindings move to package `chat.vernam.ffi` and only add the optical transfer objects (`OpticalSender`, `OpticalReceiver` and their records); nothing was removed. `libvernam_ffi.so`: arm64-v8a 2,570,048 bytes, armeabi-v7a 1,950,536, x86_64 2,751,552. |
| `:vernam:testDebugUnitTest :Signal-Android:assembleGithubProdDebug`, `--max-workers=3` (commit `085c337efe`) | `BUILD SUCCESSFUL in 2m 20s` (729 tasks, 49 executed). `checkVernamNative`, `checkVernamHooks` and `checkVernamNoSignalFcm` passed. `:vernam`: 27 tests in 11 classes, 0 failures, 0 errors, 0 skipped. `check-rebrand.sh`: `rebrand: ok`. arm64-v8a APK (`aapt2 dump badging`): package `chat.vernam.android`, label `Vernam`, versionCode 178601, has `libvernam_ffi.so`, `libjnidispatch.so` and `libsignal_jni.so`. |

Outputs: `app/build/outputs/apk/githubProd/debug/Vernam-github-prod-<abi>-debug-8.37.3.apk`
(arm64-v8a, armeabi-v7a, x86_64 and universal; the rename task replaces the Gradle project name
`Signal-Android`). The first build also made an x86 split without `libvernam_ffi.so`; x86 is
now off.

Not done: no install, no run on a device or an emulator, no instrumentation tests, no app-module
unit tests (`:Signal-Android:testGithubProdDebugUnitTest`, not run), no lint, no real
release build (no key; the pipeline ran once with a throwaway key, above).

## 7. Open items (in order)

- **O1. Push (code done 2026-12-09, section 4; not run):** MollySocket client on the core's
  `PushMachine`, UnifiedPush, the `fcm` flavor, the settings screen. Left: (a) a run on
  the moto g against a self-hosted MollySocket with ntfy or Sunup, and the websocket fallback when
  MollySocket stops; (b) Vernam's Firebase project and the push-gateway deploy (Andrew; research 15,
  section 10), then an `fcm` run in Doze; (c) the "no wake for a long time" fallback; (d) a
  notification when push breaks (today the status shows only in the settings screen); (e) an
  F-Droid build without the Firebase library (stubs for upstream's `FcmReceiveService` and
  `FcmUtil`); (f) `release.mjs` builds only `github`, not `fcm`; (g) a QR scanner for MollySocket
  links (the URL field takes a pasted `mollysocket://` link instead); (h) turn on
  `GATEWAY_LIVE` once the gateway's FCM key works.
- **O2. Device run:** nothing ran on a phone or an emulator. Register, bind a pad, send and
  receive a pad text and a pad file between this build and the Molly build or iOS.
- **O3. Rebrand depth (mostly done, section 3a):** guard script, channel name, status-bar and logo
  artwork, English overrides for six mixed strings. Left: the other mixed strings are still
  upstream's wording where I judged "Signal" to mean the network, account or organization (about 265
  English strings still say Signal; I read all of them once, a second reader may disagree on a few); onboarding illustrations (`ic_kbs_splash` and the registration images) are
  generic pictures, not checked one by one; the app icon picker (every choice shows the Vernam icon);
  the translated channel and string text is not proofread.
- **O4. Upstream links:** support, FAQ and donation links still open signal.org pages (support
  articles describe the Signal service, so most are correct). The support email is
  `support@vernam.chat`; security is `security@vernam.chat`; the site is https://vernam.chat. Still
  placeholders under vernam.chat (TODO(andrew)): the install page `https://vernam.chat/install`, the
  public source `https://vernam.chat/source` (README), the F-Droid repository
  `https://vernam.chat/fdroid/repo` (README) and the self-host guide `https://vernam.chat/self-host`
  (`VernamPush.SELF_HOST_GUIDE_URL`).
- **O5. Remote config:** Signal's remote config still controls upstream features. A fork may want
  to pin some flags locally. (Remote backups are no longer one of them: they are off in code, D7.)
- **O6. Release tooling (script done, section 5 "Release"):** `release.mjs` is written and its refusals
  were run against the old debug APK, but no release build has run: there is no key (D6).
- **O7. Upstream tracking:** a job that tries the next upstream merge and reports hook conflicts.
- **O8. Google keys (done, section 3b):** Signal's Maps, Giphy and Stripe keys are removed; GIF
  search and the location picker are off. Open: whether Vernam wants its own Giphy and Maps keys
  (each needs an account and a key restricted to `chat.vernam.android`), and what a received location
  message shows on a device.

- **O9. Pad transfer on hardware (code done 2026-12-09, section 3c; not run):** (a) a Wi-Fi and a
  hotspot transfer between two phones on this build (the old Molly build speaks wire version 1 and
  cannot pair); (b) a cable transfer with a USB-C Ethernet adapter on each phone (two adapters and a
  cable needed): which addresses each side gets (`169.254` or only `fe80::`), and the "Wired" labels;
  (c) USB tethering to a computer (the Desktop device copy) and between two phones; (d) USB tethering
  and Ethernet in airplane mode; (e) a VPN on: the refusal message; (f) `FLAG_SECURE` on the scanner
  in a screen recording; (g) hotspot interface names per vendor; (h) later: Android-to-Android
  direct USB (AOA) as another transport, not built.

## 8. Decisions needed from Andrew

Andrew decided these on 2026-12-09 (`~/git/vernam/docs/research/16-launch-decisions-2026-12-09.md`;
the numbers D1 to D7 below are this file's own, doc 16 numbers differ):

- **D1. GitHub repo:** done 2026-12-17. History rewritten once (doc 16 section 4) and published
  at https://github.com/andrewschreiber/vernam-android.
- **D2. Push:** research 15's direction (Andrew, 2026-12-09): one push stack for iOS and Android,
  the client contract in the Rust core. Ported (O1). Still Andrew's: the Firebase project, the
  hosting (research 15, section 10). Hosted MollySocket: no (Andrew, 2026-12-11; section 4).
- **D3. The Molly fork: frozen** (doc 16 section 6, 2026-12-09). The Molly-based fork (not published) has a FROZEN
  note, its push URL is `no_push`. It is archived (tag `molly-final`, kept local) after O1 and O2.
- **D4. minSdk 27: kept** (doc 16 section 5; upstream is 23). Drops Android 6.0-7.1, about 0.7% of
  devices; the native library is built for API 27.
- **D5. URLs and addresses:** vernam.chat since 2026-12-09 (support@, security@, https://vernam.chat;
  O4 lists what is still a placeholder). The hosted push-gateway is `push.vernam.chat`, behind
  `GATEWAY_LIVE = false`. There is no hosted MollySocket (2026-12-11).
- **D6. Release key:** doc 16 section 8: one self-made key (RSA 4096, PKCS12) for every channel, two
  offline encrypted copies, package and key registered with Google's developer verification. Andrew
  still has to make and hold the key.
- **D7. Remote backups: off in v0** (doc 16 section 7), as above. It can return if Signal says yes.
- Also from doc 16: ask Signal before the first public binary (section 3); user agent with a Vernam
  suffix (section 3, done above); channel order: source, GitHub Releases APK, own F-Droid repo,
  TestFlight, App Store, Desktop, Play last or never (section 11).
