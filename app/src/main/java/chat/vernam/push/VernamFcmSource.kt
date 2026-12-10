package chat.vernam.push

import android.content.Context

/**
 * Vernam's own FCM sender (research 15, option A1), present only in the `fcm` flavor. That
 * flavor's manifest declares `VernamFcmInit` (`app/src/fcm/`), which sets [VernamPushManager.fcm]
 * at process start. Every other flavor leaves it null, never initializes Firebase and never asks
 * for an FCM token.
 *
 * Not Signal's sender: Signal's 312334754206 stays banned (`VernamFcmPolicy`,
 * `:vernam:checkVernamNoSignalFcm`), and this token never goes to Signal. The account keeps
 * `fetchesMessages = true`; the token goes only to the push-gateway.
 */
interface VernamFcmSource {
  /** The push-gateway that holds this Firebase project's service account. */
  val gatewayUrl: String

  /** Play Services can deliver FCM on this phone. */
  fun isAvailable(context: Context): Boolean

  /** The FCM token for Vernam's sender. Blocks; null when Firebase could not give one. */
  fun token(context: Context): String?
}
