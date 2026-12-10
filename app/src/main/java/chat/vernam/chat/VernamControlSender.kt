package chat.vernam.chat

import android.content.Context
import chat.vernam.VernamStorage
import chat.vernam.carrier.VernamCarrier
import org.signal.core.util.logging.Log
import org.thoughtcrime.securesms.crypto.SealedSenderAccessUtil
import org.thoughtcrime.securesms.net.SignalNetwork
import org.thoughtcrime.securesms.recipients.Recipient
import org.whispersystems.signalservice.api.crypto.ContentHint
import org.whispersystems.signalservice.api.crypto.EnvelopeContent
import org.signal.network.service.SendRequest
import org.thoughtcrime.securesms.keyvalue.SignalStore
import org.thoughtcrime.securesms.util.OutgoingContent
import org.whispersystems.signalservice.internal.push.Content
import org.whispersystems.signalservice.internal.push.DataMessage
import org.whispersystems.signalservice.internal.push.SyncMessage
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.io.IOException
import java.util.Optional
import java.util.concurrent.ConcurrentHashMap

/**
 * Sends SPEC-v0 2.8 and 2.10 control envelopes (`RETIRE`, `ACK`, `LOW`, `GIFT`, `EPOCH`, and the
 * linked-device `SPLIT`, `REVOKE`, `SUBEPOCH`) to the peer, in the section 3 carrier, without a
 * message row: the receiving Vernam app applies a control envelope and never stores it
 * (`VernamInbox`).
 *
 * **My own devices.** When this account has linked devices, each envelope also goes to them as a
 * Signal sent transcript (`SyncMessage.Sent` with the peer as destination), as Desktop expects: a
 * linked Desktop learns its `SPLIT`, a `REVOKE`, a `RETIRE` (and keeps its view of the pad in step)
 * only this way. An envelope whose peer send worked but whose transcript failed waits as
 * `<n>.own` and is sent again to my devices only.
 *
 * An envelope that fails to send is kept in `no_backup/vernam/outbox/<peer>/` (ciphertext only),
 * and the pad screen offers to send it again. Official clients and the peer's other linked
 * devices see the carrier stub text.
 *
 * One lock per peer serialises [send] and [flush]: the automatic passes ([VernamControls]) and the
 * pad screen can run at the same time, and two flushes of one outbox would send an envelope twice
 * (the peer then sees a replay) or read a file the other already sent and deleted.
 */
object VernamControlSender {
  private val TAG = Log.tag(VernamControlSender::class.java)

  private fun dir(context: Context, peerAci: String): File =
    File(File(VernamStorage.root(context), "outbox"), peerAci.filter { it.isLetterOrDigit() || it == '-' })

  /** Envelopes still waiting for [peerAci]. */
  @JvmStatic
  fun waiting(context: Context, peerAci: String): Int = dir(context, peerAci).listFiles()?.count { isQueued(it) } ?: 0

  private const val PEER = ".env"
  private const val OWN = ".own"

  private fun isQueued(f: File) = f.name.endsWith(PEER) || f.name.endsWith(OWN)

  private fun order(f: File): Long = f.name.substringBefore('.').toLongOrNull() ?: Long.MAX_VALUE

  private val locks = ConcurrentHashMap<String, Mutex>()

  private fun lock(peerAci: String): Mutex = locks.getOrPut(peerAci) { Mutex() }

  /** Queues [envelopes] and tries to send everything waiting. Returns the number still waiting. */
  @JvmStatic
  suspend fun send(context: Context, recipient: Recipient, peerAci: String, envelopes: List<ByteArray>): Int = lock(peerAci).withLock {
    val d = dir(context, peerAci).also { it.mkdirs() }
    // Names sort in queue order and never collide: after the newest waiting name, under the lock.
    val newest = d.listFiles()?.filter { isQueued(it) }?.map { order(it) }?.filter { it != Long.MAX_VALUE }?.maxOrNull() ?: 0L
    var n = maxOf(System.currentTimeMillis(), newest + 1)
    for (e in envelopes) {
      val tmp = File(d, "${n}.tmp")
      tmp.writeBytes(e)
      if (!tmp.renameTo(File(d, "${n++}$PEER"))) throw IOException("control envelope not queued")
    }
    flushLocked(context, recipient, peerAci)
  }

  /** Sends every waiting envelope in order; stops at the first failure. Returns the number left. */
  @JvmStatic
  suspend fun flush(context: Context, recipient: Recipient, peerAci: String): Int = lock(peerAci).withLock {
    flushLocked(context, recipient, peerAci)
  }

  private suspend fun flushLocked(context: Context, recipient: Recipient, peerAci: String): Int {
    val files = dir(context, peerAci).listFiles()?.filter { isQueued(it) }?.sortedBy { order(it) }.orEmpty()
    for ((i, f) in files.withIndex()) {
      val bytes = try {
        f.readBytes()
      } catch (e: IOException) {
        Log.w(TAG, "outbox file unreadable; kept", e)
        return files.size - i
      }
      val ownOnly = f.name.endsWith(OWN)
      val timestamp = System.currentTimeMillis()
      val dataMessage = VernamCarrier.wrap(DataMessage(timestamp = timestamp), bytes)
      if (!ownOnly && !sendToPeer(recipient, dataMessage, timestamp)) return files.size - i
      if (!sendToMyDevices(recipient, dataMessage, timestamp)) {
        // The peer has it; only my devices still need it. Keep its place in the queue.
        if (!ownOnly && !f.renameTo(File(f.parentFile, "${order(f)}$OWN"))) Log.w(TAG, "outbox file not marked; the peer may see it twice (a replay)")
        return files.size - i
      }
      f.delete()
    }
    return 0
  }

  private suspend fun sendToPeer(recipient: Recipient, dataMessage: DataMessage, timestamp: Long): Boolean {
    val content = EnvelopeContent.encrypted(Content(dataMessage = dataMessage), ContentHint.IMPLICIT, Optional.empty())
    return try {
      val result = SignalNetwork.messageService.sendMessage(
        serviceId = recipient.requireServiceId(),
        sealedSenderAccess = SealedSenderAccessUtil.getSealedSenderAccessFor(recipient),
        request = SendRequest(content, timestamp = timestamp, urgent = false),
      )
      result.isRight().also { if (!it) Log.w(TAG, "control send failed: ${result.leftOrNull()}") }
    } catch (e: Exception) {
      Log.w(TAG, "control send failed", e)
      false
    }
  }

  /** The sent transcript of [dataMessage] to this account's other devices. True when there are none. */
  private suspend fun sendToMyDevices(recipient: Recipient, dataMessage: DataMessage, timestamp: Long): Boolean {
    if (!SignalStore.account.isMultiDevice) return true
    return try {
      val sent = SyncMessage.Sent(
        destinationServiceIdBinary = recipient.requireServiceId().toByteString(),
        timestamp = timestamp,
        message = dataMessage,
      )
      val result = SignalNetwork.messageService.sendSyncMessage(timestamp = timestamp, envelopeContent = OutgoingContent.syncSent(sent), urgent = false, onEncrypted = null)
      result.isRight().also { if (!it) Log.w(TAG, "control transcript failed: ${result.leftOrNull()}") }
    } catch (e: Exception) {
      Log.w(TAG, "control transcript failed", e)
      false
    }
  }
}
