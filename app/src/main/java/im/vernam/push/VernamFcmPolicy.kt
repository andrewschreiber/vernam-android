package im.vernam.push

/**
 * Vernam never uses FCM (VERNAM.md, "Push").
 *
 * Signal-Android gets its FCM tokens from Signal's own Firebase project (sender 312334754206).
 * That sender belongs to Signal's package, so a fork with its own application id must not ask
 * it for a token, and must never upload such a token to Signal's server. This fork deletes
 * Signal's Firebase identifiers (`res/values/firebase_messaging.xml`), removes the Firebase init
 * provider from the manifest, and gates every token path on [mayFetchFcmToken]:
 *
 * - `FcmUtil.getToken` returns no token, so registration stores `fcmEnabled = false` and the
 *   account reports `fetchesMessages = true`.
 * - `ApplicationContext.initializeFcmCheck` never turns FCM on when Play Services appears.
 * - `FcmRefreshJob` never registers a token.
 *
 * With `fcmEnabled = false` and the default `ForceWebsocketMode.DISABLED_AUTOMATICALLY`, upstream
 * keeps the authenticated websocket open in a foreground service (`IncomingMessageObserver`).
 * That is the delivery path until a UnifiedPush + MollySocket port lands (VERNAM.md, open items).
 *
 * The `:vernam:checkVernamNoSignalFcm` task fails the build if Signal's sender id comes back
 * in any app resource (for example from an upstream merge).
 */
object VernamFcmPolicy {

  /** Always false. Kept as one switch so every hook names the same policy. */
  const val FCM_ALLOWED: Boolean = false

  @JvmStatic
  fun mayFetchFcmToken(): Boolean = FCM_ALLOWED
}
