package chat.vernam

/**
 * Upstream features that Vernam turns off (VERNAM.md, "Rebrand"). Each `VERNAM:` hook that
 * disables one names its switch here, so a later decision changes one line.
 *
 * - Donations go to Signal's Stripe, PayPal and Google Pay accounts under Signal's keys. A fork
 *   must not collect them, and must not send its users to Signal's donation page as if Signal
 *   ran this app. Hooks: `InAppDonations` (no payment method, so no donate screen, megaphone or
 *   badge purchase) and the donate row in `feature/app-settings` `AppSettingsScreen`.
 * - MobileCoin payments: `PaymentsValues.paymentsAvailability` reports `DISABLED_REMOTELY`, which
 *   hides the payments menu and the send-payment action.
 * - GIF search needs a Giphy API key. Upstream's belongs to Signal, so the build config holds none.
 *   Hooks: `ChatScreen` drops the GIF tab from the media keyboard, `ConversationFragment` does not
 *   offer it as the remembered tab, and `GiphyActivity` closes itself. (`RemoteConfig.gifSearchAvailable`
 *   stays upstream's: the media-keyboard tests mock it, and a lib module cannot see this object.)
 * - The location picker needs Google Maps. Signal's key is for Signal's package, so the manifest
 *   holds none. Hook: the attachment keyboard no longer lists `AttachmentKeyboardButton.LOCATION`.
 * - Remote backups (Signal's free backup tier, on Signal's servers) are off in v0 (launch decision 7,
 *   2026-12-09, D7). Users cannot pay for the storage, a restore holds only stubs for pad messages,
 *   and it is one more path for a pad file to leave the device. Local backups and device transfer stay.
 *   Hooks: `BackupValues.backupTier` (reads null, refuses a non-null write, so every backup job and
 *   check sees "no backups") and `BackupsSettingsScreen` (no remote row, only "On-device backups").
 * - Paid backups (Google Play billing) need no hook: upstream enables billing only when
 *   `BuildConfig.APPLICATION_ID` is Signal's (`Environment.supportsGooglePlayBilling`), and this
 *   app's id is `chat.vernam.android`.
 */
object VernamFeatures {
  const val DONATIONS: Boolean = false
  const val MOBILECOIN_PAYMENTS: Boolean = false
  const val GIF_SEARCH: Boolean = false
  const val LOCATION_PICKER: Boolean = false
  const val REMOTE_BACKUPS: Boolean = false
}
