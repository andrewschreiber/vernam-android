package chat.vernam.pad

import android.Manifest
import android.content.pm.PackageManager
import android.os.Bundle
import android.util.Log
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import chat.vernam.R as VernamR
import chat.vernam.ffi.PadSource
import chat.vernam.transfer.OpticalTransfers
import chat.vernam.transfer.PadTransfers
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.signal.core.ui.compose.theme.SignalTheme
import org.thoughtcrime.securesms.util.DynamicTheme

/**
 * Debug builds only (`app/src/debug`): the optical transfer screen with no Signal account and no
 * chat, for a device check of the screen and camera path (STATUS Next 11). It uses fixed test
 * identity keys, so two debug phones pair with each other (one taps "sender", the other
 * "receiver"), and a 16 MiB system-generator source. A finished pad is shredded, never bound to a
 * chat. Open it with
 * `adb shell am start -n chat.vernam.android/chat.vernam.pad.OpticalDebugActivity`.
 *
 * The menu is not FLAG_SECURE (it shows nothing secret); the optical screen adds the flag.
 */
class OpticalDebugActivity : AppCompatActivity() {

  private val loop = mutableStateOf<OpticalLoop?>(null)
  private val result = mutableStateOf<String?>(null)
  private var pendingStart: (() -> Unit)? = null

  private val sidePx: Int get() = resources.displayMetrics.let { minOf(it.widthPixels, it.heightPixels) }

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    val permission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
      val next = pendingStart
      pendingStart = null
      if (granted) next?.invoke() else Toast.makeText(this, VernamR.string.vernam_xfer_optical_camera_needed, Toast.LENGTH_LONG).show()
    }
    val withCamera = { start: () -> Unit ->
      if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) start() else {
        pendingStart = start
        permission.launch(Manifest.permission.CAMERA)
      }
    }
    setContent {
      SignalTheme(isDarkMode = DynamicTheme.isDarkTheme(LocalContext.current)) {
        val running by loop
        val message by result
        BackHandler(enabled = running != null) { running?.stop() }
        val l = running
        if (l != null) {
          OpticalScreen(loop = l, title = if (l.sending) "Debug sender (test keys)" else "Debug receiver (test keys)", onCancel = { l.stop() })
          return@SignalTheme
        }
        SideEffect { window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE) }
        Surface {
          Column(Modifier.padding(24.dp).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("Optical transfer (debug)", style = MaterialTheme.typography.titleLarge)
            Text("Test identity keys and a 16 MiB system-generator pad. Nothing is saved.")
            Button(onClick = { withCamera { start(sending = true) } }, modifier = Modifier.fillMaxWidth()) { Text(stringResource(VernamR.string.vernam_xfer_send_optical)) }
            OutlinedButton(onClick = { withCamera { start(sending = false) } }, modifier = Modifier.fillMaxWidth()) { Text(stringResource(VernamR.string.vernam_xfer_receive_optical)) }
            Text(stringResource(VernamR.string.vernam_xfer_optical_warning))
            message?.let { Text(it) }
          }
        }
      }
    }
  }

  private fun start(sending: Boolean) {
    result.value = null
    lifecycleScope.launch {
      try {
        val session = withContext(Dispatchers.IO) {
          val a = ByteArray(33) { if (it == 0) 5 else 1 }
          val b = ByteArray(33) { if (it == 0) 5 else 2 }
          if (sending) {
            val frames = OpticalTransfers.targetFrames(OpticalTransfers.minSourceBytes()) ?: error("no optical frame count")
            val src = PadSource.csprng(OpticalTransfers.minSourceBytes())
            try {
              OpticalTransfers.Send(applicationContext, src, PadTransfers.Identities(a, b), "debug-peer", null, frames)
            } finally {
              src.destroy()
            }
          } else {
            OpticalTransfers.Receive(applicationContext, PadTransfers.Identities(b, a), "debug-peer", null)
          }
        }
        val l = OpticalLoop(session, sidePx.toUInt())
        loop.value = l
        val pending = l.run()
        val code = pending.words.joinToString(" ")
        withContext(Dispatchers.IO) { runCatching { pending.discard() } }
        result.value = "Complete. Verify words: $code. The pad was shredded."
      } catch (e: Exception) {
        Log.w(TAG, "optical debug run ended: ${e.javaClass.simpleName}")
        result.value = "Ended: ${e.javaClass.simpleName}"
      } finally {
        loop.value = null
      }
    }
  }

  companion object {
    private const val TAG = "VernamOpticalDebug"
  }
}
