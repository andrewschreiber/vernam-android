package chat.vernam.push

import android.content.Context
import org.signal.core.util.logging.Log
import org.unifiedpush.android.connector.FailedReason
import org.unifiedpush.android.connector.MessagingReceiver
import org.unifiedpush.android.connector.UnifiedPush
import org.unifiedpush.android.connector.data.PushEndpoint
import org.unifiedpush.android.connector.data.PushMessage

/**
 * The UnifiedPush token source (research 15, option A2): a distributor such as ntfy or Sunup
 * gives an endpoint, and MollySocket posts to it directly (no gateway). A port of the Molly
 * fork's `UnifiedPushReceiver`, with the decisions moved to the core.
 *
 * MollySocket's wake body is `{"urgent":true}` (or empty); the connection test sends
 * `{"test":true}`. Neither carries a message, sender or account id.
 */
class VernamUnifiedPushReceiver : MessagingReceiver() {

  override fun onNewEndpoint(context: Context, endpoint: PushEndpoint, instance: String) {
    Log.i(TAG, "onNewEndpoint")
    VernamPushManager.onUnifiedPushEndpoint(endpoint.url)
  }

  override fun onRegistrationFailed(context: Context, reason: FailedReason, instance: String) {
    Log.w(TAG, "onRegistrationFailed($reason)")
    VernamPushManager.onUnifiedPushLost()
  }

  override fun onUnregistered(context: Context, instance: String) {
    // The distributor dropped us (uninstalled, or the user removed the app there). With no
    // endpoint push is not healthy, so the websocket service comes back.
    Log.i(TAG, "onUnregistered")
    UnifiedPush.forceRemoveDistributor(context)
    VernamPushManager.onUnifiedPushLost()
  }

  override fun onMessage(context: Context, message: PushMessage, instance: String) {
    val text = message.content.toString(Charsets.UTF_8)
    if (text.contains("\"test\":true")) {
      Log.d(TAG, "MollySocket test message")
      return
    }
    VernamPushManager.onWake(context, fromUnifiedPush = true)
  }

  private companion object {
    val TAG = Log.tag(VernamUnifiedPushReceiver::class.java)
  }
}
