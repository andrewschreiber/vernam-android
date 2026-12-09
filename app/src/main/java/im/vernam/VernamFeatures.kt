package im.vernam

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
 * - Paid backups (Google Play billing) need no hook: upstream enables billing only when
 *   `BuildConfig.APPLICATION_ID` is Signal's (`Environment.supportsGooglePlayBilling`), and this
 *   app's id is `im.vernam.android`.
 */
object VernamFeatures {
  const val DONATIONS: Boolean = false
  const val MOBILECOIN_PAYMENTS: Boolean = false
}
