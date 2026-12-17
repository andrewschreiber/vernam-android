package chat.vernam.chat

import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import androidx.core.content.ContextCompat
import chat.vernam.carrier.VernamCarrier
import chat.vernam.chat.VernamMessageDatabase.Label
import chat.vernam.chat.VernamMessageDatabase.Status
import chat.vernam.ffi.DecryptKeeper
import chat.vernam.ffi.ControlMessage
import chat.vernam.ffi.DecryptedMessage
import chat.vernam.ffi.PadException
import org.signal.core.models.ServiceId
import org.signal.core.models.recipients.RecipientId
import org.signal.core.util.concurrent.SignalExecutors
import org.signal.core.util.logging.Log
import org.thoughtcrime.securesms.database.SignalDatabase
import org.thoughtcrime.securesms.database.model.MessageRecord
import org.thoughtcrime.securesms.dependencies.AppDependencies
import org.thoughtcrime.securesms.mms.QuoteModel
import org.thoughtcrime.securesms.recipients.Recipient
import org.whispersystems.signalservice.api.push.SignalServiceAddress
import org.whispersystems.signalservice.internal.push.DataMessage
import org.whispersystems.signalservice.internal.push.SyncMessage

/**
 * The receive side of the SPEC-v0 section 3 carrier.
 *
 * Hook: `DataMessageProcessor.process`, before the message is dispatched and stored. [open] reads
 * field 22094 and returns the `DataMessage` to store. Signal stores only [VernamCarrier.STUB]: the
 * opened text goes to Vernam's own store ([VernamTexts], STATUS gap 2) before Signal commits. It
 * never drops a Vernam message silently: every failure becomes a visible body
 * ([FAILED_BODY] and a reason, or [NO_PAD_BODY]), and the row in [VernamMessageDatabase] keeps the
 * label and the reason.
 *
 * **Locked device.** The wrap keys need an unlocked device, so a message that arrives while the
 * phone is locked cannot be decrypted then. It is stored with [LOCKED_BODY], and its envelope
 * waits in [VernamMessageDatabase] (status PENDING). [retryPending] decrypts it after the user
 * unlocks ([registerUnlockRetry]), stores the text in [VernamTexts] and sets the stored body to the stub.
 *
 * Control envelopes (SPEC-v0 2.8) are applied by `decrypt` and not stored as messages. One that
 * arrives while the phone is locked is recognised by its bucket code (0x40) and waits with no
 * Signal row, so it shows no bubble and fires no notification.
 *
 * **Reprocessing.** Decryption spends the pad range at once, but Signal commits the stored
 * message (and acks the envelope) only when the whole receive batch commits. A rolled-back batch
 * or a process death makes Signal process the same envelope again. [open] then answers from the
 * row it wrote the first time: the stub (the text is already in [VernamTexts]), or a drop for a
 * control envelope. It never turns a good message into a "replay" failure.
 *
 * Every opened envelope also gives [VernamControls] a chance to send due control envelopes.
 *
 * **Origin (SPEC-v0 2.10).** Every envelope opens with `decryptFromKept` and the origin Signal
 * authenticated: `fromOwnDevice = false` for a message from the peer's account (any of the peer's
 * devices), `true` for a sent transcript from another device of this account ([openSent], the
 * `SyncMessageProcessor` hook). A transcript is stored as the user's own outgoing message (rows
 * with `outgoing = true`), so a text the user's computer sent shows as sent by the user. The
 * controls `SPLIT`, `REVOKE`, `RELEASE` and `SUBEPOCH` are applied like the others and never make a
 * row; a `RELEASE` from the user's computer queues `REVOKE` envelopes in the core, which
 * [VernamControls.afterTraffic] sends at once.
 *
 * A carrier attachment (a pad-protected file) goes to [VernamFiles.onReceived] instead.
 *
 * **Notifications** in pad chats show only [VernamCarrier.STUB] ([notificationText]) and no media ([hidesMedia]): a
 * notification stays on the lock screen and on paired watches after the phone locks.
 */
object VernamInbox {
  private val TAG = Log.tag(VernamInbox::class.java)

  const val FAILED_BODY = "🔒 Vernam message could not be decrypted"
  const val NO_PAD_BODY = "🔒 Vernam message: no pad on this device"
  const val LOCKED_BODY = "🔒 Vernam message: unlock this phone to open it"

  private fun failed(reason: String) = "$FAILED_BODY ($reason)"

  /** Outcome of one decryption attempt. */
  private sealed interface Opened {
    class Text(val text: String) : Opened
    data object Control : Opened
    data object Locked : Opened
    data object NoPad : Opened
    class Failed(val reason: String) : Opened
  }

  /**
   * Hook (`DataMessageProcessor.process`). Returns the message to process, or null when it was a
   * control envelope (applied or refused), which must not be stored.
   */
  @JvmStatic
  fun open(context: Context, sender: Recipient, thread: Recipient, sentTimestamp: Long, message: DataMessage): DataMessage? {
    val app = context.applicationContext as Application
    return openFrom(app, sender, thread.isIndividual && !thread.isSelf, outgoing = false, sentTimestamp, message)
  }

  /**
   * Hook (`SyncMessageProcessor.handleSynchronizeSentMessage`): a sent transcript from another
   * device of this account (SPEC-v0 2.10). Returns the transcript to process (its message carries
   * the stub or a failure body), or null when it was a control envelope (applied or refused) and
   * must not be stored. Groups, stories and edits pass unchanged.
   */
  @JvmStatic
  fun openSent(context: Context, sent: SyncMessage.Sent): SyncMessage.Sent? {
    val message = sent.message ?: return sent
    if (message.groupV2 != null || sent.storyMessage != null || sent.editMessage != null) return sent
    val timestamp = sent.timestamp ?: return sent
    val destination = try {
      Recipient.externalPush(SignalServiceAddress(ServiceId.parseOrThrow(sent.destinationServiceId, sent.destinationServiceIdBinary), sent.destinationE164))
    } catch (e: Exception) {
      return sent
    }
    val app = context.applicationContext as Application
    val opened = openFrom(app, destination, oneToOne = destination.isIndividual && !destination.isSelf, outgoing = true, timestamp, message) ?: return null
    return if (opened === message) sent else sent.copy(message = opened)
  }

  /**
   * Opens field 22094 of [message] in the chat with [peer]. [outgoing]: a sent transcript of
   * another device of this account (the row is the user's own message); else a message from the
   * peer's account.
   */
  private fun openFrom(app: Application, peer: Recipient, oneToOne: Boolean, outgoing: Boolean, sentTimestamp: Long, message: DataMessage): DataMessage? {
    val found = VernamCarrier.unwrap(message)
    val aci = peer.aci.orElse(null)?.toString()

    if (found is VernamCarrier.Found.None) {
      val file = VernamCarrier.fileCarrier(message)
      if (file !is VernamCarrier.FileFound.None && aci != null && oneToOne && VernamChats.isBound(app, aci)) {
        return VernamFiles.onReceived(peer.id.toLong(), sentTimestamp, message, file, outgoing)
      }
      if (aci != null && oneToOne && message.body != null && VernamChats.isBound(app, aci)) {
        db(app).put(peer.id.toLong(), sentTimestamp, outgoing, Label.SIGNAL_ONLY, Status.OK, null, null)
      }
      return message
    }

    val db = db(app)
    val peerId = peer.id.toLong()
    val previous = db.get(peerId, sentTimestamp, outgoing)

    // The same envelope again (batch rollback or redelivery): its pad range is already spent.
    if (previous != null && previous.label == Label.PAD_PROTECTED) {
      if (previous.status == Status.CONTROL) return null
      if (previous.status == Status.OK && previous.kind == VernamMessageDatabase.Kind.TEXT) return VernamCarrier.withBody(message, VernamCarrier.STUB)
    }

    if (found is VernamCarrier.Found.Malformed) {
      return failure(db, peerId, sentTimestamp, outgoing, previous, message, "malformed")
    }
    val envelope = (found as VernamCarrier.Found.Envelope).bytes

    if (aci == null || !oneToOne) {
      // v0 is two-party: a pad belongs to one 1:1 chat.
      return failure(db, peerId, sentTimestamp, outgoing, previous, message, "not a 1:1 chat")
    }

    // The keeper records the OK row and the text together, before the range is consumed.
    val keep = { text: String -> VernamTexts.keepOpened(app, peerId, sentTimestamp, outgoing, text) }
    return when (val opened = decrypt(app, aci, envelope, outgoing, keep)) {
      is Opened.Text -> {
        VernamControls.afterTraffic(app, aci)
        VernamCarrier.withBody(message, VernamCarrier.STUB)
      }
      Opened.Control -> {
        db.put(peerId, sentTimestamp, outgoing, Label.PAD_PROTECTED, Status.CONTROL, null, null)
        VernamControls.afterTraffic(app, aci)
        null
      }
      Opened.Locked -> {
        db.put(peerId, sentTimestamp, outgoing, Label.PAD_PROTECTED, Status.PENDING, envelope, null)
        // A control envelope waits with no Signal row: no bubble, no notification.
        if (VernamCarrier.isControlEnvelope(envelope)) null else VernamCarrier.withBody(message, LOCKED_BODY)
      }
      Opened.NoPad -> {
        db.put(peerId, sentTimestamp, outgoing, Label.PAD_PROTECTED, Status.NO_PAD, null, null)
        // A control envelope never makes a Signal row, opened or not (SPEC-v0 2.10).
        if (VernamCarrier.isControlEnvelope(envelope)) null else VernamCarrier.withBody(message, NO_PAD_BODY)
      }
      is Opened.Failed -> {
        val body = failure(db, peerId, sentTimestamp, outgoing, previous, message, opened.reason)
        // A refused control (a late RELEASE from a revoked share, a duplicate) is logged and kept
        // as a FAILED row in the Vernam store only: no bubble, no notification.
        if (VernamCarrier.isControlEnvelope(envelope)) null else body
      }
    }
  }

  private fun failure(
    db: VernamMessageDatabase,
    peerId: Long,
    ts: Long,
    outgoing: Boolean,
    previous: VernamMessageDatabase.Row?,
    message: DataMessage,
    reason: String,
  ): DataMessage {
    Log.w(TAG, "Vernam message ${if (outgoing) "from my other device to" else "from"} peer $peerId not opened: $reason")
    // A redelivered duplicate of a message that already opened fails as a replay. Keep the good
    // row; Signal's insert drops the duplicate by (author, timestamp).
    if (previous == null || previous.status != Status.OK || previous.label != Label.PAD_PROTECTED) {
      db.put(peerId, ts, outgoing, Label.PAD_PROTECTED, Status.FAILED, null, reason)
    }
    return VernamCarrier.withBody(message, failed(reason))
  }

  /**
   * Opens [envelope] with `decryptFromKept`: a text goes to [keep] before its pad range is consumed
   * (STATUS gap 4), so a crash or a failed state write after that never loses it. Once [keep] ran,
   * the outcome is the text, whatever the core reports after it. [fromOwnDevice]: a sent transcript
   * of another device of this account (SPEC-v0 2.10).
   */
  private fun decrypt(app: Application, aci: String, envelope: ByteArray, fromOwnDevice: Boolean, keep: (String) -> Unit): Opened {
    val active = when (val state = VernamChats.padFor(app, aci)) {
      VernamChats.PadState.None -> return Opened.NoPad
      VernamChats.PadState.Retired -> return Opened.Failed("pad retired")
      // A busy pad (open in another handle) waits like a locked one: the envelope stays PENDING
      // and retryPending opens it at the next launch or unlock. It never fails the message.
      is VernamChats.PadState.Unavailable -> return if (state.locked || state.busy) Opened.Locked else Opened.Failed(state.reason)
      is VernamChats.PadState.Active -> state
    }
    if (VernamChats.vault(app).isDeviceLocked()) return Opened.Locked
    if (fromOwnDevice) {
      // Route before opening (no state change): a transcript must come from another of my devices.
      // My own sends never come back as transcripts; one that names this device is refused unspent.
      try {
        val from = active.pad.envelopeSender(envelope, true)
        if (from.ownParty && from.device == active.pad.deviceInfo().device) return Opened.Failed("sent by this device")
      } catch (e: PadException) {
        // The open below reports the same refusal with its own handling (no pad, locked, ...).
      }
    }
    var kept: String? = null
    val keeper = object : DecryptKeeper {
      override fun keep(message: DecryptedMessage): Boolean {
        if (message !is DecryptedMessage.Text) return true
        return try {
          keep(message.text)
          kept = message.text
          true
        } catch (e: Exception) {
          Log.w(TAG, "pad text not kept; the range stays live", e)
          false
        }
      }
    }
    return try {
      val o = active.pad.decryptFromKept(envelope, fromOwnDevice, keeper)
      when (val m = o.message) {
        is DecryptedMessage.Text -> Opened.Text(m.text)
        // A rollback queues EPOCH/SUBEPOCH envelopes, and a RELEASE from my own linked device
        // queues REVOKE (reclaim = 1) on this primary; VernamControls.afterTraffic sends them.
        is DecryptedMessage.Control -> {
          logControl(m.message, o.ownParty, o.senderDevice)
          // An ACK-found rollback burns this copy's sending (SPEC-v0 2.8): the pad screen and the
          // composer say so. Receiving goes on.
          if (m.rollbackDetected) VernamChats.checkStopped(app, aci, active.pad)
          Opened.Control
        }
        is DecryptedMessage.Attachment -> Opened.Failed("attachment envelope in the text field")
      }
    } catch (e: PadException) {
      kept?.let { return Opened.Text(it) }
      when (e) {
        is PadException.UnknownPad -> Opened.NoPad
        is PadException.Vault -> if (VernamChats.vault(app).isDeviceLocked()) Opened.Locked else Opened.Failed("key vault")
        is PadException.AuthFailed -> Opened.Failed(if (e.burned) "forged; range burned" else "authentication failed")
        else -> Opened.Failed(reasonOf(e))
      }
    }
  }

  /** The linked-device controls are applied silently; only the log names them (no content). */
  private fun logControl(m: ControlMessage, ownParty: Boolean, device: UInt) {
    val kind = when (m) {
      is ControlMessage.Split -> "SPLIT"
      is ControlMessage.Revoke -> "REVOKE"
      is ControlMessage.Release -> "RELEASE"
      is ControlMessage.SubEpoch -> "SUBEPOCH"
      else -> return
    }
    Log.i(TAG, "applied $kind from ${if (ownParty) "my" else "the peer's"} device $device")
  }

  /** The visible failure reason of a refused envelope. */
  @JvmStatic
  fun reasonOf(e: PadException): String = when (e) {
    is PadException.Replay -> "replay"
    is PadException.Retired -> "pad retired"
    is PadException.Dropped -> "unusable content"
    // SPEC-v0 2.10: the envelope came from a linked device after the primary revoked its share.
    is PadException.Revoked -> "sent by an unlinked device"
    is PadException.NotPeerRegion -> "not from this chat's sender"
    else -> e.javaClass.simpleName
  }

  /**
   * Decrypts the messages that arrived while the device was locked (the text goes to
   * [VernamTexts], the stored body becomes the stub), opens waiting files, sweeps the text store
   * and sends due control envelopes. Blocks: run it off the main thread.
   */
  @JvmStatic
  @Synchronized
  fun retryPending(context: Context) {
    val app = context.applicationContext as Application
    val db = db(app)
    val pending = db.pendingIncoming()
    if (pending.isNotEmpty() && !VernamChats.vault(app).isDeviceLocked()) {
      if (openPending(app, db, pending)) AppDependencies.messageNotifier.updateNotification(app)
    }
    if (VernamFiles.retry(app)) AppDependencies.messageNotifier.updateNotification(app)
    VernamTexts.sweep(app)
    VernamControls.flushAll(app)
  }

  /** True when a stored message changed. */
  private fun openPending(app: Application, db: VernamMessageDatabase, pending: List<VernamMessageDatabase.Row>): Boolean {
    var changed = false
    for (row in pending) {
      val envelope = row.envelope ?: continue
      val peer = Recipient.resolved(RecipientId.from(row.peerId))
      val aci = peer.aci.orElse(null)?.toString() ?: continue
      val control = VernamCarrier.isControlEnvelope(envelope)
      // A sent transcript of my other device: its Signal row is my own outgoing message.
      val author = if (row.outgoing) Recipient.self().id else peer.id
      // Decrypt a text only once its stub row exists (committed): decryption spends the range.
      // A control envelope has no row.
      val record = if (control) null else SignalDatabase.messages.getMessageFor(row.sentTimestamp, author) ?: continue
      // A text here was decrypted by an earlier pass that died before the Signal row changed.
      // The keeper stores the text on the PENDING row (one update) before the range is consumed,
      // and before the Signal row changes, so a crash in between loses nothing.
      val keep = { text: String -> check(VernamTexts.write(app, row.peerId, row.sentTimestamp, row.outgoing, text)) { "no row" } }
      val opened = VernamTexts.read(app, row.peerId, row.sentTimestamp, row.outgoing)?.let { Opened.Text(it) } ?: decrypt(app, aci, envelope, row.outgoing, keep)
      val body: String = when (opened) {
        is Opened.Text -> {
          if (record == null) {
            db.put(row.peerId, row.sentTimestamp, row.outgoing, Label.PAD_PROTECTED, Status.FAILED, null, "text in a control envelope")
            continue
          }
          VernamControls.afterTraffic(app, aci)
          VernamCarrier.STUB
        }
        Opened.Locked -> return changed
        Opened.Control -> {
          db.put(row.peerId, row.sentTimestamp, row.outgoing, Label.PAD_PROTECTED, Status.CONTROL, null, null)
          VernamControls.afterTraffic(app, aci)
          // A stub row from before control envelopes were recognised while locked: remove it.
          if (record != null) {
            SignalDatabase.messages.deleteMessage(record.id)
            changed = true
          }
          continue
        }
        Opened.NoPad -> {
          db.put(row.peerId, row.sentTimestamp, row.outgoing, Label.PAD_PROTECTED, Status.NO_PAD, null, null)
          NO_PAD_BODY
        }
        is Opened.Failed -> {
          db.put(row.peerId, row.sentTimestamp, row.outgoing, Label.PAD_PROTECTED, Status.FAILED, null, opened.reason)
          failed(opened.reason)
        }
      }
      if (record == null) continue
      SignalDatabase.messages.updateMessageBodyKeepType(record.id, body)
      if (opened is Opened.Text) {
        db.put(row.peerId, row.sentTimestamp, row.outgoing, Label.PAD_PROTECTED, Status.OK, null, null)
      }
      changed = true
    }
    return changed
  }

  /**
   * Hook (`DataMessageProcessor.getValidatedQuote`, used for the peer's messages and for sent
   * transcripts from this account's other devices): [quote] without the text and thumbnail of a
   * pad-protected quoted message. Signal-Android builds a received quote from the local quoted row, whose
   * body and files are the opened plaintext ([VernamFiles] stores the opened file in place of the
   * carrier). The quoting message is not pad-protected, so its quote attachment could reach the
   * remote media archive (audit P1, the receive side of [VernamOutgoing.stubPadQuote]). A failed
   * lookup counts as pad-protected (fail closed). [peer] is the 1:1 chat's recipient.
   */
  @JvmStatic
  fun stubPadQuote(peer: Recipient, quote: QuoteModel): QuoteModel {
    if (!peer.isIndividual || peer.isSelf) return quote
    if (quote.text.isEmpty() && quote.attachment == null) return quote
    val pad = try {
      VernamMessageDatabase.get(AppDependencies.application).isPadProtected(peer.id.toLong(), quote.id)
    } catch (e: Exception) {
      Log.w(TAG, "pad lookup failed: quote stubbed", e)
      true
    }
    if (!pad) return quote
    return QuoteModel(quote.id, quote.author, if (quote.text.isEmpty()) "" else VernamCarrier.STUB, quote.isOriginalMissing, null, emptyList(), quote.type, null)
  }

  /**
   * Hook (`MessageNotification.getPrimaryTextActual`): the notification text of a message in a
   * pad chat, or null for upstream's own text. A pad message never shows its plaintext there.
   */
  @JvmStatic
  fun notificationText(record: MessageRecord): CharSequence? {
    if (record.isOutgoing) return null
    val peer = record.fromRecipient
    if (!peer.isIndividual || peer.isSelf) return null
    val aci = peer.aci.orElse(null)?.toString() ?: return null
    return try {
      val app = AppDependencies.application
      if (VernamChats.isBound(app, aci) && db(app).isPadProtected(peer.id.toLong(), record.dateSent)) VernamCarrier.STUB else null
    } catch (e: Exception) {
      Log.w(TAG, "notification check failed", e)
      VernamCarrier.STUB
    }
  }

  /**
   * Hook (`NotificationItem.slideDeck`): true when a notification must not show the message's
   * media (a pad-protected file: the notification stays on the lock screen and on watches).
   */
  @JvmStatic
  fun hidesMedia(record: MessageRecord): Boolean = notificationText(record) != null

  /**
   * Runs [retryPending] now and after every unlock, and registers the automatic controls
   * ([VernamControls.register]). Call once from `Application.onCreate`.
   */
  @JvmStatic
  fun registerUnlockRetry(application: Application) {
    VernamControls.register(application)
    val receiver = object : BroadcastReceiver() {
      override fun onReceive(context: Context, intent: Intent) {
        SignalExecutors.BOUNDED.execute { runRetry(application) }
      }
    }
    ContextCompat.registerReceiver(application, receiver, IntentFilter(Intent.ACTION_USER_PRESENT), ContextCompat.RECEIVER_NOT_EXPORTED)
    SignalExecutors.BOUNDED.execute { runRetry(application) }
  }

  private fun runRetry(application: Application) {
    try {
      retryPending(application)
    } catch (e: Exception) {
      // The database or the account may not be ready yet; the next unlock retries.
      Log.w(TAG, "retryPending failed", e)
    }
  }

  private fun db(app: Application) = VernamMessageDatabase.get(app)
}
