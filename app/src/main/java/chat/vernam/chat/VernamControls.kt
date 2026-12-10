package chat.vernam.chat

import android.app.Application
import chat.vernam.VernamStorage
import chat.vernam.ffi.PadException
import chat.vernam.pad.ControlSchedule
import kotlinx.coroutines.runBlocking
import org.signal.core.models.ServiceId.ACI
import org.signal.core.util.AppForegroundObserver
import org.signal.core.util.concurrent.SignalExecutors
import org.signal.core.util.logging.Log
import org.thoughtcrime.securesms.keyvalue.SignalStore
import org.thoughtcrime.securesms.recipients.Recipient
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.Properties
import java.util.concurrent.ConcurrentHashMap

/**
 * Automatic control envelopes (SPEC-v0 2.8; STATUS gap 6). Before this, Android sent them only from
 * the pad screen.
 *
 * - **Launch `ACK`.** On a foreground, each live pad sends `encryptAcks()` (one `ACK` per peer lane it
 *   received from: unsplit region, linked-device entry, slab), so a peer
 *   whose state went back finds it ("Rollback"). Rate: [ControlSchedule.ackDue] (the first foreground
 *   of a process when the last `ACK` is at least 1 h old, later foregrounds every 6 h). The time of
 *   the last `ACK` is kept per pad in `no_backup/vernam/controls.properties`.
 * - **Due controls.** After each Vernam send and receive ([afterTraffic]), and after launch and
 *   each unlock ([flushAll]), a pad with `controlsPending()` sends `takeDueControls()`: queued
 *   `EPOCH`/`GIFT` envelopes and a `LOW` for each region where the core says one is due.
 * - Each pass also sends what waits in the outbox ([VernamControlSender]).
 *
 * All work runs on a background executor, one pass per peer at a time. Nothing is sent before
 * registration, and nothing is encrypted while the device is locked (the outbox still flushes).
 */
object VernamControls {
  private val TAG = Log.tag(VernamControls::class.java)
  private const val FILE = "controls.properties"

  private val ackedThisProcess: MutableSet<String> = ConcurrentHashMap.newKeySet()
  private val busy: MutableSet<String> = ConcurrentHashMap.newKeySet()

  @Volatile
  private var registered = false

  /** Sends launch `ACK`s on each foreground. Called once, from [VernamInbox.registerUnlockRetry]. */
  @JvmStatic
  fun register(app: Application) {
    if (registered) return
    registered = true
    AppForegroundObserver.addListener(object : AppForegroundObserver.Listener {
      override fun onForeground() {
        SignalExecutors.UNBOUNDED.execute { runAll(app, withAck = true) }
      }
    })
  }

  /** Every bound pad: due controls and the outbox; launch `ACK`s when the app is in the foreground. Blocks. */
  @JvmStatic
  fun flushAll(app: Application) = runAll(app, withAck = AppForegroundObserver.isForegrounded())

  /** After a Vernam send or receive with [peerAci]: due controls and the outbox, in the background. */
  @JvmStatic
  fun afterTraffic(app: Application, peerAci: String) {
    SignalExecutors.UNBOUNDED.execute {
      try {
        flushPeer(app, peerAci, withAck = false)
      } catch (e: Exception) {
        Log.w(TAG, "controls not sent", e)
      }
    }
  }

  private fun runAll(app: Application, withAck: Boolean) {
    try {
      for (aci in VernamChats.boundPeers(app).keys) flushPeer(app, aci, withAck)
    } catch (e: Exception) {
      // Before the database is ready or before registration; the next pass retries.
      Log.w(TAG, "controls pass failed", e)
    }
  }

  private fun flushPeer(app: Application, peerAci: String, withAck: Boolean) {
    if (!SignalStore.account.isRegistered) return
    if (!busy.add(peerAci)) return
    try {
      val envelopes = ArrayList<ByteArray>()
      var acked: Pair<String, Long>? = null
      val state = VernamChats.padFor(app, peerAci)
      if (state is VernamChats.PadState.Active && !VernamChats.vault(app).isDeviceLocked()) {
        val padKey = state.padTag.joinToString("") { "%02x".format(it) }
        val now = System.currentTimeMillis()
        val ackDue = withAck && ControlSchedule.ackDue(now, lastAck(app, padKey), padKey in ackedThisProcess)
        try {
          if (ackDue || state.pad.controlsPending()) envelopes += state.pad.takeDueControls()
          if (ackDue) {
            // One ACK per lane received from: each unsplit region, each entry of a split region
            // (the peer's linked devices, SPEC-v0 2.10) and each peer slab.
            envelopes += state.pad.encryptAcks()
            ackedThisProcess += padKey
            acked = padKey to now
          }
        } catch (e: PadException) {
          // An exhausted control region, or the vault: the envelopes built so far still go.
          Log.w(TAG, "controls not built: ${e.javaClass.simpleName}")
        }
      }
      if (envelopes.isEmpty() && VernamControlSender.waiting(app, peerAci) == 0) return
      val aci = ACI.parseOrNull(peerAci) ?: return
      // send() writes every envelope to the outbox first, so a failed send keeps them.
      val left = runBlocking { VernamControlSender.send(app, Recipient.externalPush(aci), peerAci, envelopes) }
      Log.i(TAG, "${envelopes.size} new control envelopes; $left waiting")
      acked?.let { (padKey, time) -> runCatching { setLastAck(app, padKey, time) }.onFailure { Log.w(TAG, "launch ACK time not saved", it) } }
    } finally {
      busy.remove(peerAci)
    }
  }

  private fun file(app: Application) = File(VernamStorage.root(app), FILE)

  @Synchronized
  private fun lastAck(app: Application, padKey: String): Long? {
    val f = file(app)
    if (!f.isFile) return null
    val props = Properties().apply { f.inputStream().use { load(it) } }
    return props.getProperty(padKey)?.toLongOrNull()
  }

  @Synchronized
  private fun setLastAck(app: Application, padKey: String, time: Long) {
    val f = file(app)
    val props = Properties()
    if (f.isFile) f.inputStream().use { props.load(it) }
    props.setProperty(padKey, time.toString())
    f.parentFile?.mkdirs()
    val tmp = File(f.parentFile, "$FILE.tmp")
    FileOutputStream(tmp).use { out ->
      props.store(out, null)
      out.fd.sync()
    }
    if (!tmp.renameTo(f)) throw IOException("rename $tmp")
  }
}
