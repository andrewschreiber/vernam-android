package chat.vernam.pad

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import chat.vernam.R as VernamR
import chat.vernam.chat.VernamChats
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.signal.core.ui.compose.Rows
import org.thoughtcrime.securesms.recipients.Recipient
import org.signal.core.ui.R as CoreUiR

/**
 * The "One-time pad" row in a 1:1 chat's settings (hook `VERNAM:` in `IndividualSettingsScreen`).
 * Shown only for a registered peer with an ACI: v0 pads are two-party (SPEC-v0 2.1).
 * When this device's copy stopped sending after a rollback (SPEC-v0 2.8 burn), the row says so.
 */
@Composable
fun PadSettingsRow(recipient: Recipient, enabled: Boolean) {
  if (!recipient.isIndividual || recipient.isSelf || recipient.isReleaseNotes || !recipient.aci.isPresent) return
  val context = LocalContext.current
  val aci = recipient.aci.get().toString()
  val stopped by produceState(initialValue = VernamChats.knownStopped(context, aci), aci) {
    value = withContext(Dispatchers.IO) {
      runCatching {
        (VernamChats.padFor(context, aci) as? VernamChats.PadState.Active)?.let { VernamChats.checkStopped(context, aci, it.pad) } ?: false
      }.getOrDefault(false)
    }
  }
  Rows.TextRow(
    text = stringResource(VernamR.string.vernam_pad_title),
    label = stringResource(if (stopped) VernamR.string.vernam_pad_stopped_title else VernamR.string.vernam_pad_settings_summary),
    icon = painterResource(CoreUiR.drawable.symbol_lock_24),
    enabled = enabled,
    onClick = { context.startActivity(PadActivity.intent(context, recipient.id)) }
  )
}
