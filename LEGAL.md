# Legal notices for Vernam for Android

## Modified version (GNU AGPLv3, section 5a)

Vernam for Android is a modified version of Signal for Android
(https://github.com/signalapp/Signal-Android), Copyright 2013-2026 Signal Messenger, LLC.

- Base: upstream tag `v8.37.3` (commit `2dd57038758b7630c028dcfd5eaf4e27acc0b11a`).
- Modified by the Vernam project, starting on 2026-12-09. The changes are the commits on the
  `vernam` branch after that tag. Each change to an upstream file carries a `VERNAM:` marker.
- Main changes: the one-time-pad layer (the `vernam/` Gradle module and
  `app/src/main/java/chat/vernam/`), a separate application id (`chat.vernam.android`; changed 2026-12-10: prefix im.vernam -> chat.vernam) and name,
  no use of Signal's Firebase Cloud Messaging sender (push goes through MollySocket, to a
  UnifiedPush distributor or, in the `fcm` build only, Vernam's own Firebase project), no debug-log
  upload, and no donations or MobileCoin payments.
  The full list is in `VERNAM.md`.

The work as a whole stays under the GNU Affero General Public License, version 3
(`LICENSE`). The Vernam Rust core (`vernam-ffi`) is a separate repository with its own license.

## Not affiliated with Signal

Vernam is not affiliated with, endorsed by, or supported by Signal Messenger, LLC or the
Signal Foundation. "Signal" and the Signal logo are trademarks of Signal Messenger, LLC. Vernam
does not use the Signal logo as its icon. Vernam talks to the Signal service as a third-party
client.

## Third-party notices

The upstream notices in `NOTICE` and in each module still apply. Vernam adds:

- JNA (`net.java.dev.jna:jna`), used under the Apache License 2.0 (it is dual-licensed
  Apache-2.0 OR LGPL-2.1-or-later).
- The UnifiedPush Android connector (`org.unifiedpush.android:connector`), Apache License 2.0,
  and its dependency Tink (`com.google.crypto.tink:tink`), Apache License 2.0.
- Portions derived from Molly (https://github.com/mollyim/mollyim-android), AGPL-3.0-only,
  copyright Molly Instant Messenger contributors: the MollySocket device linking
  (`chat/vernam/push/VernamMollySocketLinker.kt`) and the app-name list in
  `vernam/scripts/app-self-strings.txt`.
- Generated UniFFI bindings (`vernam/src/main/java/chat/vernam/ffi/vernam_ffi.kt`): much of their
  text comes from UniFFI's binding templates (https://github.com/mozilla/uniffi-rs), licensed
  under the Mozilla Public License 2.0 (https://mozilla.org/MPL/2.0/). Those parts stay under
  MPL-2.0; the parts generated from Vernam's own interface are under AGPL-3.0-only.
- The native library statically links the Vernam core (https://github.com/andrewschreiber/vernam,
  AGPL-3.0-only) and the Apache-2.0 crates vernam-otp and camera-entropy, at the revisions in
  `vernam/FFI_REV` and `vernam/FFI_SIBLINGS`.

## Cryptography notice

The cryptography notice in `README.md` applies to this distribution too.
