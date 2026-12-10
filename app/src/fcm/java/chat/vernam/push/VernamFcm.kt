package chat.vernam.push

import android.content.Context
import com.google.android.gms.tasks.Tasks
import com.google.firebase.FirebaseApp
import com.google.firebase.FirebaseOptions
import com.google.firebase.messaging.FirebaseMessaging
import org.signal.core.util.PlayServicesUtil
import org.signal.core.util.logging.Log
import org.thoughtcrime.securesms.BuildConfig
import java.util.concurrent.TimeUnit

/**
 * Vernam's own FCM sender, the `fcm` flavor only (research 15, option A1). Firebase starts with
 * the values the build read from Vernam's google-services.json (`app/build.gradle.kts`,
 * `vernamFcm`), never from resources: the fork deletes Signal's `firebase_messaging.xml` and the
 * Firebase init provider.
 *
 * The token goes to the push-gateway (`POST /v1/register {fcm_token, app_id}`, built by the core)
 * and nowhere else. MollySocket posts to the gateway's endpoint; the gateway sends a high-priority
 * data message `{"w":"1"}`; upstream's `FcmReceiveService` starts the normal fetch, whose
 * foreground service shows a notification, so every wake is user-visible (FCM lowers the priority
 * of apps whose high-priority messages show nothing).
 */
object VernamFcm : VernamFcmSource {

  private val TAG = Log.tag(VernamFcm::class.java)

  override val gatewayUrl: String = BuildConfig.VERNAM_PUSH_GATEWAY_URL

  override fun isAvailable(context: Context): Boolean =
    PlayServicesUtil.getPlayServicesStatus(context) == PlayServicesUtil.PlayServicesStatus.SUCCESS

  override fun token(context: Context): String? {
    start(context)
    return try {
      Tasks.await(FirebaseMessaging.getInstance().token, 30, TimeUnit.SECONDS)?.takeIf { it.isNotEmpty() }
    } catch (e: Exception) {
      Log.w(TAG, "No FCM token: ${e.javaClass.simpleName}")
      null
    }
  }

  /** Starts the default FirebaseApp with Vernam's project. Before any FCM message can arrive. */
  @Synchronized
  fun start(context: Context) {
    if (FirebaseApp.getApps(context).isNotEmpty()) return
    FirebaseApp.initializeApp(
      context,
      FirebaseOptions.Builder()
        .setApplicationId(BuildConfig.VERNAM_FCM_APP_ID)
        .setApiKey(BuildConfig.VERNAM_FCM_API_KEY)
        .setProjectId(BuildConfig.VERNAM_FCM_PROJECT_ID)
        .setGcmSenderId(BuildConfig.VERNAM_FCM_SENDER_ID)
        .build()
    )
  }
}
