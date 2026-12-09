# Vernam on Signal-Android

This repository is Vernam's Android app: a fork of upstream Signal-Android
(https://github.com/signalapp/Signal-Android), with the Vernam one-time-pad layer ported from the
earlier Molly fork (`~/git/vernam-android`, kept unchanged as the reference). Andrew decided the
move to a direct Signal fork on 2026-12-09. The iOS app (`~/git/vernam-ios`, a Signal-iOS fork) is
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
- Remotes: `upstream` = signalapp/Signal-Android, fetch only (push URL `no_push`). There is no
  Vernam remote yet (decision D1).
- Upstream merges: merge an upstream release tag into `vernam` (never rebase), then run
  `vernam/scripts/rebrand-strings.py` and `./gradlew :vernam:checkVernamHooks
  :vernam:checkVernamNoSignalFcm`.

## 2. What was ported

All of it compiles and the module's unit tests pass (section 6). None of it ran on a device.

- **`:vernam` module** (45 files, byte copies except comments): the generated UniFFI bindings
  (`im/vernam/ffi/vernam_ffi.kt`, core `d42d5e6`), `KeystoreKeyVault` and the counters,
  `VernamStorage` (`no_backup/vernam`), the carrier mapping (`VernamCarrier`, DataMessage field
  22094 and the `application/vnd.vernam.otp` file carrier), the pad-to-chat binding and linked
  shares, pad budgets and dirs, transfer helpers (QR, code, hotspot, courier), the RAW camera
  entropy hub, the push consent text and its contract test, the backup-exclusion rules, the
  launcher icon, UI strings (English), and the unit tests.
- **Build wiring:** `include(":vernam")`, `implementation(project(":vernam"))`, JNA `5.18.1@aar`
  with its checksum in `gradle/verification-metadata.xml`, `vernam/scripts/sync-ffi.sh` and the
  `FFI_REV` pin (`d42d5e6bc1496f7c1a9927a7fbd2f64d1fd9206a`), and the `preBuild` checks:
  `checkVernamNative` (the `.so` files exist and were built at the pin), `checkVernamHooks` (48
  `VERNAM:` hook lines in upstream files) and the new `checkVernamNoSignalFcm` (section 4).
- **App glue** `app/src/main/java/im/vernam/` (byte copies except comments): send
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
| Molly's UnifiedPush + MollySocket, Vernam push setup screen (`VernamPushSetupActivity`), hooks in `NotificationsSettingsEntry` and `UnifiedPushSettingsFragment` | Not ported. No push service at all: websocket in a foreground service (section 4) | Molly-only code (about 1,500 lines in `im/molly/unifiedpush` plus the UnifiedPush connector library). Port it as a follow-up (open item O1). |
| `VernamFcmPolicy`: FCM opt-in | `VernamFcmPolicy`: FCM never. Hooks in `FcmUtil.getToken`, `ApplicationContext.initializeFcmCheck`, `FcmRefreshJob.onRun` | Upstream's FCM is Signal's own Firebase sender (section 4). |
| Molly's encrypted-database passphrase (the "locked" app state) | Nothing to replace | Upstream has no passphrase lock. The Vernam code only catches "database not ready" and retries; the comments now say that. `KeyCachingService.isLocked(context)` is upstream's screen-lock state, and the notification hook uses it as before. |
| `VernamMessageDatabase` keyed by "Molly's database secret" | Same class, same call, `org.signal.storage.database.DatabaseSecretProvider` | Upstream has the identical API at the identical path. |
| Rebrand overlay for "Molly" plus a short list of "Signal = this app" strings | Overlay for "Signal = this app" strings in every locale, from Molly's `mollyify="true"` list (227 names, `vernam/scripts/app-self-strings.txt`); `app_name` = Vernam | Upstream says "Signal" for both the app and the service; Molly already sorted which is which for this exact base. |
| `website`/`store` flavors, `prodStoreDebug` | `github`/`website`/`play`/`nightly` flavors, **`githubProdDebug`** | Upstream's flavors. `github` has no updater and no Play billing. |
| `basePackageId=im.vernam.android` in `app/gradle.properties` | `applicationId = "im.vernam.android"` in `app/build.gradle.kts` | Same id; upstream has no such property. `namespace` stays `org.thoughtcrime.securesms`. |
| Molly minSdk 27 | **minSdk 27** (upstream 23), in `gradle/libs.versions.toml` | The Vernam code and `libvernam_ffi.so` (built for API 27) were written for 27. Decision D4. |
| Molly `licensee` allow-list entry for JNA | none | Upstream has no `licensee` plugin. |
| Help legal line "Vernam is based on Molly and Signal." | "Vernam is a modified version of Signal for Android. It is not affiliated with Signal Messenger, LLC." | AGPL section 5a and the not-affiliated notice. |
| Splash and launcher icon in Molly's theme | Vernam icon in `mipmap-anydpi-v26/ic_launcher.xml`, every `ic_launcher_alt_*` (upstream's alternate icons are Signal artwork), the legacy PNGs (rendered from `~/git/vernam/design/icon.svg`) and the API 31 splash | Do not ship Signal's logo. |

New in this fork (no Molly equivalent): donations off, MobileCoin payments off
(`im.vernam.VernamFeatures`), the debuglogs.org upload off, the upstream GitHub workflows moved to
`.github/workflows-upstream-disabled/` (all six: two need Signal's secrets, the others act on
Signal's repository or issues), `FUNDING.yml` deleted, the website updater off, release signing
from a properties file (section 5), and `README.md`, `LEGAL.md`, `SECURITY.md`.

Paid backups (Google Play billing) need no change: upstream turns billing on only when
`BuildConfig.APPLICATION_ID` is `org.thoughtcrime.securesms` (`Environment.supportsGooglePlayBilling`).
The free tier of Signal's remote backups is still in the app; the Molly fork's exclusion hooks keep
pad text and pad files out of it.

## 4. Push design

**Decision for now: websocket only, no push provider, nothing sent to Signal's FCM.**

- Signal-Android's FCM client uses Signal's Firebase project (sender `312334754206`,
  `res/values/firebase_messaging.xml`). That sender belongs to Signal's package. A fork with its own
  application id must not ask it for a token, and must not upload such a token to Signal's server
  (where Signal would then push for this account through Signal's sender).
- This fork deletes `firebase_messaging.xml`, removes `FirebaseInitProvider` from the manifest, and
  gates the three token paths on `VernamFcmPolicy.mayFetchFcmToken()` (always false). The build
  fails (`:vernam:checkVernamNoSignalFcm`) if the sender id appears in any XML under `app/src`.
- Result: registration has no FCM token, so it stores `fcmEnabled = false` and the account reports
  `fetchesMessages = true`. With `ForceWebsocketMode.DISABLED_AUTOMATICALLY` (the default),
  `shouldStayConnected(fcmEnabled = false)` is true, and `IncomingMessageObserver` keeps the
  authenticated websocket open in a foreground service. This is upstream's own no-Play-Services
  mode. It costs battery and shows a persistent notification.
- Registration side effect: without a push token, Signal asks for a captcha instead of a push
  challenge. I did not verify the registration flow on a device.
- **Next step (open item O1), matching the iOS direction:** port Molly's UnifiedPush +
  MollySocket client (`im/molly/unifiedpush/*`, `UnifiedPushRefreshJob`, the
  `org.unifiedpush.android:connector` library, the settings screens) and the Molly fork's
  `VernamPushSetupActivity` (own MollySocket by default, hosted MollySocket only after the verbatim
  consent text). The consent text and its contract test are already in `:vernam`. iOS uses the
  same MollySocket linked-device model with `services/apns-gateway` as the endpoint
  (`~/git/vernam/docs/integration/ios.md` sections 2-3, SPEC-v0 section 6), so the Android and iOS
  apps would share one hosted MollySocket.

## 5. Build

Run on the build Mac. Variant: **`githubProdDebug`**. It needs no Google services keys: Firebase is off,
and `github` has no updater and no Play billing. (The Google Maps key in the manifest is still
upstream's default, `getMapsKey()`; open item O8.)
`githubProdDebug` was added to `selectableVariants`, and `github` is the default distribution.

```sh
# 1. Native library at the pinned core (once per pin; outputs are gitignored)
#    sync-ffi.sh refuses a core checkout whose crates differ from vernam/FFI_REV. When ~/git/vernam
#    has moved on, clone it at the pin instead of moving the shared checkout:
git clone -q ~/git/vernam /tmp/vernam-core-pin && git -C /tmp/vernam-core-pin checkout -q $(cat vernam/FFI_REV)
VERNAM_REPO=/tmp/vernam-core-pin vernam/scripts/sync-ffi.sh

# 2. Tests and the debug APK (JDK 21; JDK 17 fails)
export JAVA_HOME=/opt/homebrew/opt/openjdk@21 ANDROID_HOME=$HOME/Library/Android/sdk
~/git/vernam/scripts/heavy.sh ./gradlew --max-workers=4 --console=plain \
  :vernam:testDebugUnitTest :Signal-Android:assembleGithubProdDebug
```

The `.so` build uses NDK `27.0.12077973` through the core's `build-android.sh` (no `cargo-ndk` on
this box) for arm64-v8a, armeabi-v7a and x86_64. Upstream's `ndkVersion` (28.0.13004108) is not
installed and not needed: no Gradle module compiles native code.

**Release (not done, no key exists):** the Mes convention (`<mes>/docs/release/android.md`).
Set `VERNAM_ANDROID_SIGNING` to a properties file (`storeFile`, `storePassword`, `keyAlias`,
`keyPassword`) kept under `~/.vernam-android/` and never committed; the release
build type then signs with it (`signingConfigs.vernamRelease`). Without it, a release build stays
unsigned: there is no fallback to the debug key. `.gitignore` refuses `*.keystore`, `*.jks`,
`*.p12` and `vernam-signing.properties`. Versions: upstream's `versionCode`
(`canonicalVersionCode * 100 + hotfix slot`) and `versionName` stay, because the Signal server reads
the version from the user agent; a Vernam-only rebuild uses the next hotfix slot
(`currentHotfixVersion`). A keygen and build script like Mes's `scripts/android/build.mjs` is open
item O6.

## 6. Build and test results

Run on the build Mac, 2026-12-09, each through `~/git/vernam/scripts/heavy.sh` with `--max-workers=4`.
Logs are in the session scratchpad, not in git.

| Step | Result |
|---|---|
| `VERNAM_REPO=<clone at d42d5e6> vernam/scripts/sync-ffi.sh` | Exit 0. `libvernam_ffi.so` for arm64-v8a (1,749,512 bytes), armeabi-v7a (1,328,728) and x86_64 (1,861,080). The generated `vernam_ffi.kt` is byte-identical to the committed one. |
| `:vernam:testDebugUnitTest :Signal-Android:assembleGithubProdDebug` (first run, before the commits) | `BUILD SUCCESSFUL in 5m 26s`, 729 tasks (595 executed, 123 from the local build cache). `checkVernamHooks`, `checkVernamNative` and `checkVernamNoSignalFcm` ran and passed. The ported glue and all hooks compiled with no source change. |
| Unit tests (`:vernam`) | 20 tests in 9 classes, 0 failures, 0 skipped. |
| The same command at `7cce9e5b77` (the last code commit) | `BUILD SUCCESSFUL in 1m`. |
| APK check (`aapt2 dump badging`, arm64-v8a split) | package `im.vernam.android`, label `Vernam`, versionCode 178601, versionName 8.37.3, minSdk 27, targetSdk 36. Contains `libvernam_ffi.so`, `libjnidispatch.so` and `libsignal_jni.so`. No `google_app_id` or `gcm_defaultSenderId` resource and no `FirebaseInitProvider` in the manifest. |

Outputs: `app/build/outputs/apk/githubProd/debug/Signal-Android-github-prod-<abi>-debug-8.37.3.apk`
(arm64-v8a, armeabi-v7a, x86_64 and universal; the file names still say Signal-Android, from the
Gradle project name). The first build also made an x86 split without `libvernam_ffi.so`; x86 is
now off.

Not done: no install, no run on a device or an emulator, no instrumentation tests, no app-module
unit tests (`:Signal-Android:testGithubProdDebugUnitTest`), no lint, no release build.

## 7. Open items (in order)

- **O1. Push:** port UnifiedPush + MollySocket and the Vernam push setup screen (section 4).
- **O2. Device run:** nothing ran on a phone or an emulator. Register, bind a pad, send and
  receive a pad text and a pad file between this build and the Molly build or iOS.
- **O3. Rebrand depth:** 227 app-name strings are covered. Not covered: strings that mix the app and
  the service (only three are hand-written in English), images with Signal artwork other than the
  launcher (onboarding illustrations, the "Signal" wordmark if any), notification channel names
  that say Signal, and the app icon picker (every choice now shows the Vernam icon).
- **O4. Upstream links:** support, FAQ and donation links still open signal.org pages (support
  articles describe the Signal service, so most are correct). The support email and install link
  are `usevernam.invalid` placeholders (TODO(andrew)).
- **O5. Remote config:** Signal's remote config still controls upstream features (for example new
  backup tiers). A fork may want to pin some flags locally.
- **O6. Release tooling:** a keygen and build script with an APK inspection, as in Mes.
- **O7. Upstream tracking:** a job that tries the next upstream merge and reports hook conflicts.
- **O8. Google keys still upstream's:** the Maps API key (`getMapsKey()` default and the
  `defaultConfig` placeholder), the Giphy key and Stripe's publishable key (unused with donations
  off) are Signal's. The Maps key is likely restricted to Signal's package, so the location picker
  may not show a map. Set Vernam's own (`-PmapsKey` / `MAPS_KEY`) or remove the feature.

## 8. Decisions needed from Andrew

- **D1. GitHub repo:** create `andrewschreiber/vernam-android` (or rename the Molly one) for this
  branch? Nothing was pushed.
- **D2. Push:** confirm websocket-only for the first test builds, then the UnifiedPush +
  MollySocket port (O1). Or another design (for example a Vernam FCM project with its own sender:
  that would need Vernam's own push gateway, because Signal's server pushes only to Signal's
  sender).
- **D3. The Molly fork:** archive `~/git/vernam-android`, or keep it building until this fork
  passes O2?
- **D4. minSdk 27** (upstream 23): drops Android 6.0-7.1 devices.
- **D5. URLs and addresses:** the website, the install page, the support email and the hosted
  MollySocket URL and VAPID key (all `TODO(andrew)`).
- **D6. Release key:** where its backup lives, before any device that is not ours gets a build.
- **D7. Remote backups:** keep Signal's free remote-backup tier (pad data is excluded), or turn it
  off in this fork?
