package chat.vernam.push

import android.app.Application
import chat.vernam.chat.VernamMessageDatabase

/**
 * Where push keeps its data: the `vernam_kv` table of [VernamMessageDatabase], a SQLCipher file
 * under `no_backup/vernam` keyed by Signal's database secret. Signal's backups, exports and
 * device transfer never read it, and Android's auto backup skips `no_backup`.
 *
 * - [stateJson]: the core machine's state (`PushMachine.stateJson()`). It holds the MollySocket
 *   linked device's password, so it lives nowhere else.
 * - [settings]: what the user chose on the push screen.
 * - [unifiedPushEndpoint]: the distributor's endpoint, as the connector reported it.
 */
class VernamPushStore(private val application: Application) {

  /**
   * No HOSTED: Vernam runs no hosted MollySocket (2026-12-11). A stored value that no longer
   * parses reads as [OFF].
   */
  enum class Mode { OFF, OWN }

  /** AUTO: Vernam's FCM sender when this build and phone have it, else UnifiedPush, else none. */
  enum class ProviderChoice { AUTO, UNIFIED_PUSH }

  data class Settings(
    val mode: Mode = Mode.OFF,
    val mollySocketUrl: String? = null,
    val vapid: String? = null,
    val provider: ProviderChoice = ProviderChoice.AUTO,
  )

  private val db: VernamMessageDatabase get() = VernamMessageDatabase.get(application)

  var stateJson: String?
    get() = db.kvGet(KEY_STATE)
    set(value) = db.kvPut(KEY_STATE, value)

  var settings: Settings
    get() = Settings(
      mode = db.kvGet(KEY_MODE)?.let { runCatching { Mode.valueOf(it) }.getOrNull() } ?: Mode.OFF,
      mollySocketUrl = db.kvGet(KEY_URL),
      vapid = db.kvGet(KEY_VAPID),
      provider = db.kvGet(KEY_PROVIDER)?.let { runCatching { ProviderChoice.valueOf(it) }.getOrNull() } ?: ProviderChoice.AUTO,
    )
    set(value) {
      db.inTransaction {
        db.kvPut(KEY_MODE, value.mode.name)
        db.kvPut(KEY_URL, value.mollySocketUrl)
        db.kvPut(KEY_VAPID, value.vapid)
        db.kvPut(KEY_PROVIDER, value.provider.name)
      }
    }

  var unifiedPushEndpoint: String?
    get() = db.kvGet(KEY_UP_ENDPOINT)
    set(value) = db.kvPut(KEY_UP_ENDPOINT, value)

  /** Wall-clock milliseconds of the last wake-up from MollySocket, 0 if none. */
  var lastWakeMs: Long
    get() = db.kvGet(KEY_LAST_WAKE)?.toLongOrNull() ?: 0L
    set(value) = db.kvPut(KEY_LAST_WAKE, value.toString())

  private companion object {
    const val KEY_STATE = "push.state"
    const val KEY_MODE = "push.mode"
    const val KEY_URL = "push.mollysocket_url"
    const val KEY_VAPID = "push.vapid"
    const val KEY_PROVIDER = "push.provider"
    const val KEY_UP_ENDPOINT = "push.unifiedpush_endpoint"
    const val KEY_LAST_WAKE = "push.last_wake_ms"
  }
}
