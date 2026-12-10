package chat.vernam.pad

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import androidx.activity.compose.setContent
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.lifecycleScope
import chat.vernam.R as VernamR
import chat.vernam.chat.VernamChats
import chat.vernam.chat.VernamControlSender
import chat.vernam.chat.VernamLinkedShares
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.signal.core.models.ServiceId.ACI
import org.signal.core.ui.compose.theme.SignalTheme
import org.signal.core.util.logging.Log
import org.thoughtcrime.securesms.recipients.Recipient
import org.thoughtcrime.securesms.util.DynamicTheme

/**
 * After the user unlinks a Signal device (hook: `LinkDeviceRepository.removeDevice`), asks whether to
 * revoke the pad shares that device holds (SPEC-v0 2.10, "Unlink": a lost device is revoked with
 * `reclaim = 0`). Unlinking in Signal does not touch the pads: the device's copy keeps working
 * until it is revoked, so the question comes at once. A device with no pad share asks nothing.
 */
class VernamUnlinkPromptActivity : AppCompatActivity() {

  /** One pad share of the unlinked device. */
  private class Target(val peerAci: String, val peerName: String, val padTagHex: String, val padDevice: UInt)

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    val signalDevice = intent.getIntExtra(EXTRA_DEVICE, -1)
    setContent {
      SignalTheme(isDarkMode = DynamicTheme.isDarkTheme(LocalContext.current)) {
        val targets by produceState<List<Target>?>(null) { value = withContext(Dispatchers.IO) { targets(this@VernamUnlinkPromptActivity, signalDevice) } }
        val list = targets ?: return@SignalTheme
        if (list.isEmpty()) {
          LaunchedEffect(Unit) { forget(signalDevice) }
          return@SignalTheme
        }
        AlertDialog(
          onDismissRequest = { forget(signalDevice) },
          title = { Text(stringResource(VernamR.string.vernam_unlink_title)) },
          text = { Text(stringResource(VernamR.string.vernam_unlink_body, list.map { it.peerName }.distinct().joinToString(", "))) },
          confirmButton = { TextButton(onClick = { revoke(list, signalDevice) }) { Text(stringResource(VernamR.string.vernam_unlink_revoke)) } },
          dismissButton = { TextButton(onClick = { forget(signalDevice) }) { Text(stringResource(VernamR.string.vernam_unlink_keep)) } }
        )
      }
    }
  }

  /**
   * Signal unlinked [signalDevice], and Signal reuses device ids: its share entries go in every
   * outcome, so a later device with the same id never inherits them. A kept share stays live in
   * the pad state, and the pad screen lists it as a share of no listed device.
   */
  private fun forget(signalDevice: Int) {
    val app = applicationContext
    lifecycleScope.launch {
      withContext(Dispatchers.IO) { runCatching { VernamLinkedShares.removeSignalDevice(app, signalDevice) } }
      finish()
    }
  }

  private fun revoke(list: List<Target>, signalDevice: Int) {
    val app = applicationContext
    lifecycleScope.launch {
      var ok = true
      withContext(Dispatchers.IO) {
        for (t in list) {
          try {
            val pad = (VernamChats.padFor(app, t.peerAci) as? VernamChats.PadState.Active)?.pad ?: continue
            val envelopes = pad.revokeDevice(t.padDevice)
            VernamLinkedShares.remove(app, t.padTagHex, t.padDevice)
            val aci = ACI.parseOrNull(t.peerAci) ?: continue
            // send() queues first: a failed send waits in the outbox and the pad screen offers it again.
            VernamControlSender.send(app, Recipient.externalPush(aci), t.peerAci, envelopes)
          } catch (e: Exception) {
            Log.w(TAG, "revoke after unlink failed: ${e.javaClass.simpleName}")
            ok = false
          }
        }
        runCatching { VernamLinkedShares.removeSignalDevice(app, signalDevice) }
      }
      Toast.makeText(app, if (ok) getString(VernamR.string.vernam_linked_revoked) else getString(VernamR.string.vernam_linked_revoke_failed, "pad"), Toast.LENGTH_LONG).show()
      finish()
    }
  }

  companion object {
    private val TAG = Log.tag(VernamUnlinkPromptActivity::class.java)
    private const val EXTRA_DEVICE = "vernam_signal_device"

    /** The live pad shares of Signal device [signalDevice], across all bound pads. Blocks. */
    private fun targets(context: Context, signalDevice: Int): List<Target> {
      val recorded = VernamLinkedShares.sharesOf(context, signalDevice)
      if (recorded.isEmpty()) return emptyList()
      val out = ArrayList<Target>()
      for (peerAci in VernamChats.boundPeers(context).keys) {
        val st = VernamChats.padFor(context, peerAci) as? VernamChats.PadState.Active ?: continue
        val tag = PadBudgets.hex(st.padTag)
        val info = try {
          st.pad.deviceInfo()
        } catch (e: Exception) {
          continue
        }
        if (!LinkedDevices.isPrimary(info)) continue
        val live = info.linked.filter { !it.revoked }.map { it.device }.toSet()
        val name = ACI.parseOrNull(peerAci)?.let { Recipient.externalPush(it).getDisplayName(context) } ?: peerAci
        recorded.filter { it.padTagHex == tag && it.padDevice in live }.forEach { out += Target(peerAci, name, tag, it.padDevice) }
      }
      return out
    }

    /**
     * Hook (`LinkDeviceRepository.removeDevice`, after Signal unlinked [signalDevice]). Opens the
     * prompt when that device holds a pad share. Blocks briefly (reads the share file); never throws.
     */
    @JvmStatic
    fun onUnlinked(context: Context, signalDevice: Int) {
      try {
        if (VernamLinkedShares.sharesOf(context, signalDevice).isEmpty()) return
        context.startActivity(Intent(context, VernamUnlinkPromptActivity::class.java).putExtra(EXTRA_DEVICE, signalDevice).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
      } catch (e: Exception) {
        Log.w(TAG, "unlink prompt not shown", e)
      }
    }
  }
}
