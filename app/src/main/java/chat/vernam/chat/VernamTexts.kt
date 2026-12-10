package chat.vernam.chat

import android.app.Application
import chat.vernam.VernamStorage
import chat.vernam.carrier.VernamCarrier
import chat.vernam.vault.TextKey
import chat.vernam.vault.TextSealer
import org.signal.core.models.recipients.RecipientId
import org.signal.core.util.logging.Log
import org.thoughtcrime.securesms.database.SignalDatabase
import org.thoughtcrime.securesms.database.model.MessageRecord
import org.thoughtcrime.securesms.database.model.MmsMessageRecord
import org.thoughtcrime.securesms.dependencies.AppDependencies
import org.thoughtcrime.securesms.recipients.Recipient
import java.io.File

/**
 * Pad text outside Signal's database (STATUS gap 2, Android finding 4).
 *
 * Signal's message table holds only [VernamCarrier.STUB] for a pad text, sent or received; the
 * text itself is in [VernamMessageDatabase], sealed with a KeyVault key ([TextKey], AES-256-GCM,
 * bound to the row id). So Signal's search index, thread snippets, quotes, exports, backups and
 * device transfer see only the stub.
 *
 * Hooks:
 * - [displayBody] (`ConversationMessageFactory.createWithUnresolvedData`): the conversation, the
 *   message details, starred, pinned and the quote list show the text in place of the stub.
 * - [onDelete] (`MessageTable.deleteMessage`, `markAsRemoteDeleteInternal`): deleting a message, or
 *   its remote delete, deletes the text. Bulk deletes (a whole chat, trims) are caught by [sweep].
 * - [onScheduledSend] (`MessageTable.clearScheduledStatus`): a scheduled message's row moves to
 *   its new sent timestamp.
 *
 * Notifications already show the stub only ([VernamInbox.notificationText]).
 */
object VernamTexts {
  private val TAG = Log.tag(VernamTexts::class.java)

  /** Text of a message Signal has not committed yet is kept at least this long. */
  private const val MIN_AGE_MS = 10 * 60 * 1000L
  private const val SWEEP_INTERVAL_MS = 15 * 60 * 1000L

  @Volatile
  private var textKey: TextKey? = null

  @Volatile
  private var lastSweep = 0L

  private fun db(app: Application) = VernamMessageDatabase.get(app)

  private fun key(app: Application): ByteArray {
    val k = textKey ?: synchronized(this) {
      textKey ?: TextKey(VernamChats.vault(app), File(VernamStorage.vaultDir(app), "text-store.id")).also { textKey = it }
    }
    return k.get()
  }

  private fun aad(rowId: Long) = "vernam-text-v1:$rowId".toByteArray(Charsets.US_ASCII)

  /**
   * Stores [text] for the existing row (peer, sent timestamp, direction). Sealed with the vault key;
   * if the key cannot be loaded now, as plaintext in the Vernam database (SQLCipher, `no_backup`)
   * until [sweep] seals it. False when there is no row.
   */
  @JvmStatic
  fun write(app: Application, peerId: Long, sentTimestamp: Long, outgoing: Boolean, text: String): Boolean {
    val db = db(app)
    val rowId = db.rowId(peerId, sentTimestamp, outgoing) ?: return false
    val sealed = try {
      TextSealer.seal(key(app), aad(rowId), text)
    } catch (e: Exception) {
      Log.w(TAG, "text key unavailable; plaintext kept in the Vernam store until the next sweep", e)
      null
    }
    db.setText(rowId, sealed, if (sealed == null) text else null)
    return true
  }

  /**
   * Records an opened pad text: the OK row and its text in one transaction, so a crash or a
   * failed write never leaves an OK row without its text (redelivery trusts an OK row).
   * [outgoing]: a sent transcript of my other device, shown as my own message.
   */
  @JvmStatic
  fun keepOpened(app: Application, peerId: Long, sentTimestamp: Long, outgoing: Boolean, text: String) {
    val db = db(app)
    db.inTransaction {
      db.put(peerId, sentTimestamp, outgoing, VernamMessageDatabase.Label.PAD_PROTECTED, VernamMessageDatabase.Status.OK, null, null)
      check(write(app, peerId, sentTimestamp, outgoing, text)) { "no row" }
    }
  }

  /** The stored text, or null when none is stored or it cannot be opened now. */
  @JvmStatic
  fun read(app: Application, peerId: Long, sentTimestamp: Long, outgoing: Boolean): String? {
    val t = db(app).textOf(peerId, sentTimestamp, outgoing) ?: return null
    val sealed = t.sealed ?: return t.plain
    return try {
      TextSealer.open(key(app), aad(t.rowId), sealed)
    } catch (e: Exception) {
      Log.w(TAG, "pad text not opened: ${e.javaClass.simpleName}")
      t.plain
    }
  }

  private fun peerOf(record: MessageRecord): Recipient? {
    val peer = if (record.isOutgoing) record.toRecipient else record.fromRecipient
    return if (peer.isIndividual && !peer.isSelf) peer else null
  }

  /**
   * Hook (`ConversationMessageFactory.createWithUnresolvedData`, a worker thread): the text to
   * show for [record]. The stored pad text when [body] is the stub of a pad message, else [body].
   */
  @JvmStatic
  fun displayBody(record: MessageRecord, body: CharSequence): CharSequence {
    if (body.length != VernamCarrier.STUB.length || body.toString() != VernamCarrier.STUB) return body
    return try {
      val peer = peerOf(record) ?: return body
      val app = AppDependencies.application
      if (!db(app).isPadProtected(peer.id.toLong(), record.dateSent)) return body
      read(app, peer.id.toLong(), record.dateSent, record.isOutgoing) ?: body
    } catch (e: Exception) {
      Log.w(TAG, "displayBody failed", e)
      body
    }
  }

  /** Hook (`MessageTable.deleteMessage`, `markAsRemoteDeleteInternal`): before message [messageId] is deleted. */
  @JvmStatic
  fun onDelete(messageId: Long) {
    try {
      val app = AppDependencies.application
      val db = db(app)
      if (!db.hasAnyPadProtected()) return
      val record = SignalDatabase.messages.getMessageRecordOrNull(messageId) ?: return
      val peer = peerOf(record) ?: return
      db.clearText(peer.id.toLong(), record.dateSent, record.isOutgoing)
    } catch (e: Exception) {
      Log.w(TAG, "pad text not deleted now; the sweep retries", e)
    }
  }

  /** Hook (`MessageTable.clearScheduledStatus`): before scheduled message [messageId] gets [newSentTimestamp]. */
  @JvmStatic
  fun onScheduledSend(messageId: Long, newSentTimestamp: Long) {
    try {
      val app = AppDependencies.application
      val db = db(app)
      if (!db.hasAnyPadProtected()) return
      val record = SignalDatabase.messages.getMessageRecordOrNull(messageId) as? MmsMessageRecord ?: return
      if (record.scheduledDate == -1L || !record.isOutgoing) return
      val peer = peerOf(record) ?: return
      db.moveSentTimestamp(peer.id.toLong(), record.dateSent, newSentTimestamp, outgoing = true)
    } catch (e: Exception) {
      // The send then finds no text and fails closed (VernamOutgoing.seal: "text missing").
      Log.w(TAG, "scheduled pad row not moved", e)
    }
  }

  private fun signalRecord(peerId: Long, sentTimestamp: Long, outgoing: Boolean): MessageRecord? {
    val author = if (outgoing) Recipient.self().id else RecipientId.from(peerId)
    return SignalDatabase.messages.getMessageFor(sentTimestamp, author)
  }

  /**
   * Housekeeping, at most every 15 minutes (from [VernamInbox.retryPending], after launch and each
   * unlock). Blocks.
   * 1. Seals plaintext fallbacks.
   * 2. Deletes the text of messages Signal no longer has, or that were remotely deleted. A received
 *    text with no Signal row waits until this process has drained the websocket.
   */
  @JvmStatic
  fun sweep(app: Application) {
    val now = System.currentTimeMillis()
    if (now - lastSweep < SWEEP_INTERVAL_MS) return
    lastSweep = now
    val db = db(app)
    // A received text is written before Signal commits its row. After a process death the
    // server redelivers that envelope only once this process drains the websocket, however old
    // the text is: until then a missing Signal row is not proof the message was deleted.
    val drained = try {
      AppDependencies.incomingMessageObserver.decryptionDrained
    } catch (e: Exception) {
      false
    }
    for (row in db.textRows()) {
      val record = signalRecord(row.peerId, row.sentTimestamp, row.outgoing)
      val gone = record == null || record.isRemoteDelete
      // A sent transcript of my other device (outgoing) is kept before its Signal row commits too.
      if (gone && now - row.updated >= MIN_AGE_MS && (drained || record != null)) {
        db.clearText(row.peerId, row.sentTimestamp, row.outgoing)
      } else if (!gone && row.plain != null) {
        write(app, row.peerId, row.sentTimestamp, row.outgoing, row.plain)
      }
    }
  }
}
