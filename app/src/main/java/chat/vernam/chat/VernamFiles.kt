package chat.vernam.chat

import android.app.Application
import android.content.Context
import android.net.Uri
import androidx.annotation.WorkerThread
import chat.vernam.R as VernamR
import chat.vernam.VernamStorage
import chat.vernam.carrier.VernamCarrier
import chat.vernam.chat.VernamMessageDatabase.Kind
import chat.vernam.chat.VernamMessageDatabase.Label
import chat.vernam.chat.VernamMessageDatabase.Status
import chat.vernam.ffi.FileKeeper
import chat.vernam.ffi.OpenedFile
import chat.vernam.ffi.PadException
import org.signal.core.models.recipients.RecipientId
import org.signal.core.util.logging.Log
import org.signal.core.models.database.AttachmentId
import org.thoughtcrime.securesms.attachments.DatabaseAttachment
import org.thoughtcrime.securesms.attachments.UriAttachment
import org.thoughtcrime.securesms.database.AttachmentTable
import org.thoughtcrime.securesms.database.SignalDatabase
import org.thoughtcrime.securesms.database.model.MessageRecord
import org.thoughtcrime.securesms.dependencies.AppDependencies
import org.thoughtcrime.securesms.mms.OutgoingMessage
import org.thoughtcrime.securesms.recipients.Recipient
import org.thoughtcrime.securesms.sms.MessageSender
import org.whispersystems.signalservice.internal.push.DataMessage
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.security.SecureRandom

/**
 * Pad-protected files (SPEC-v0 2.9, STATUS gap 1) over the attachment carrier of
 * `~/git/vernam/docs/carrier-decision.md` section 3: one `B_*` envelope per file, sent as ONE
 * attachment `application/vnd.vernam.otp` / `vernam.bin` with the stub body. The file's own
 * content type and name travel inside the encryption (vernam-ffi `encryptFile`).
 *
 * **Send** ([send], from [VernamAttachmentChoice]): each file the user marked pad-protected is
 * staged, sealed with `encryptFile` and sent as its own message through `MessageSender.send`
 * (the normal upload chain uploads only the carrier). All files are sealed before any is sent: if
 * one cannot be sealed, none goes out. The original is kept as an encrypted blob, and once the
 * send succeeds ([onSent], `IndividualSendJobV2` hook) it replaces the carrier in the sender's own
 * row, so the sender sees the photo or file, with the lock badge.
 *
 * **Receive:** `VernamInbox.open` hands a carrier from a pad peer to [onReceived], which keeps
 * only the bare carrier pointer and a local notice body. [forceDownload] lets the carrier download
 * on any network (`AttachmentUtil` hook). After the download ([onDownloaded],
 * `AttachmentDownloadJob` hook) the carrier is decrypted into Signal's own attachment store (app
 * private, encrypted at rest) as the original media or file, the carrier is deleted and the body
 * cleared. A failure keeps the carrier and shows "could not be opened (reason)". A carrier that
 * arrives while the phone is locked waits; [retry] opens it after the unlock.
 *
 * **Plaintext on disk:** decrypted bytes go only to [VernamStorage.tmpDir] (`no_backup`, deleted
 * in a `finally`) and then into Signal's attachment store.
 *
 * **From my other device (SPEC-v0 2.10):** a sent transcript with a carrier (my computer sent a
 * pad file) gets an outgoing row, PENDING, without a `fileRef`. It downloads and opens like a
 * received one, with `decryptFileFromKept(fromOwnDevice = true)`, and shows as my own message. Never to shared storage or MediaStore:
 * the Save action refuses pad files ([blocksSave], `AttachmentSaver` hook), and the exports skip
 * them ([VernamExport]).
 */
object VernamFiles {
  private val TAG = Log.tag(VernamFiles::class.java)

  const val PENDING_BODY = "🔒 Vernam file: opening"
  const val LOCKED_BODY = "🔒 Vernam file: unlock this phone to open it"
  const val NO_PAD_BODY = "🔒 Vernam file: no pad on this device"
  const val FAILED_BODY = "🔒 Vernam file could not be opened"
  const val RETRY_BODY = "🔒 Vernam file: could not be opened yet (storage); tried again later"

  private fun failedBody(reason: String) = "$FAILED_BODY ($reason)"

  private fun app() = AppDependencies.application

  private fun db() = VernamMessageDatabase.get(app())

  /** One file the user chose to send pad-protected. [open] gives its plaintext. */
  class Item(val name: String?, val contentType: String, val open: () -> InputStream)

  /** A sealed file: the `B_*` envelope in [envelope] (tmp), the original kept in the blob [original]. */
  private class Sealed(val envelope: File, val original: Uri)

  private val random = SecureRandom()

  private fun tmpFile(context: Context, prefix: String): File {
    val name = ByteArray(8).also { random.nextBytes(it) }.joinToString("") { "%02x".format(it) }
    return File(VernamStorage.tmpDir(context), "$prefix-$name")
  }

  /** The longest prefix of [s] that is at most [max] bytes of UTF-8 (vernam-ffi's limit for the type and name). */
  private fun utf8Prefix(s: String, max: Int): String {
    var out = s
    while (out.toByteArray(Charsets.UTF_8).size > max) out = out.dropLast(1)
    return out
  }

  private class OverLimit : IOException("over the limit")

  /** Copies [input] to [out], at most [limit] bytes; more throws [OverLimit]. */
  private fun copyCapped(input: InputStream, out: File, limit: Long): Long {
    var total = 0L
    input.use { i ->
      out.outputStream().use { o ->
        val buf = ByteArray(64 * 1024)
        while (true) {
          val n = i.read(buf)
          if (n < 0) break
          total += n
          if (total > limit) throw OverLimit()
          o.write(buf, 0, n)
        }
      }
    }
    return total
  }

  /**
   * Seals [items] and sends each as its own pad-protected message to [recipient]. Blocks: run it
   * off the main thread. Returns null when all were sent, or the reason none was.
   */
  @WorkerThread
  @JvmStatic
  fun send(context: Context, recipient: Recipient, items: List<Item>): String? {
    val app = context.applicationContext as Application
    val aci = recipient.aci.orElse(null)?.toString() ?: return app.getString(VernamR.string.vernam_files_err_no_aci)
    val active = when (val state = VernamChats.padFor(app, aci)) {
      is VernamChats.PadState.Active -> state
      VernamChats.PadState.None -> return app.getString(VernamR.string.vernam_files_err_no_pad)
      VernamChats.PadState.Retired -> return app.getString(VernamR.string.vernam_files_err_retired)
      is VernamChats.PadState.Unavailable -> return if (state.locked) app.getString(VernamR.string.vernam_files_err_unlock) else app.getString(VernamR.string.vernam_files_err_cannot_open, state.reason)
    }
    val blobs = AppDependencies.blobs

    // Seal every file first: if one cannot be sealed, none is sent. The pad ranges of files
    // sealed before a failure are spent (a lost envelope is lost pad, never reused pad).
    val sealed = ArrayList<Sealed>()
    var done = false
    try {
      for (item in items) {
        val plain = tmpFile(app, "in")
        val envelope = tmpFile(app, "env")
        try {
          val len = try {
            copyCapped(item.open(), plain, VernamCarrier.FILE_LIMIT)
          } catch (e: IOException) {
            return app.getString(if (e is OverLimit) VernamR.string.vernam_files_err_over_limit else VernamR.string.vernam_files_err_unreadable)
          }
          try {
            active.pad.encryptFile(plain.absolutePath, envelope.absolutePath, utf8Prefix(item.contentType, 255), utf8Prefix(item.name ?: "", 255))
          } catch (e: PadException) {
            Log.w(TAG, "encryptFile failed: ${e.javaClass.simpleName}")
            return when (e) {
              // Budget only: a counter-found rollback skips the whole bulk region (SPEC-v0 2.8) but text still sends.
              is PadException.PadExhausted -> app.getString(if (VernamChats.checkStopped(app, aci, active.pad)) VernamR.string.vernam_files_err_stopped else VernamR.string.vernam_files_err_no_room)
              is PadException.MessageTooLarge -> app.getString(VernamR.string.vernam_files_err_no_room)
              is PadException.Retired -> app.getString(VernamR.string.vernam_files_err_retired)
              is PadException.Vault -> app.getString(VernamR.string.vernam_files_err_unlock)
              else -> app.getString(VernamR.string.vernam_files_err_seal_failed, e.javaClass.simpleName)
            }
          }
          val original = try {
            plain.inputStream().use { blobs.forData(it, len).withMimeType(item.contentType).withFileName(item.name).createForMultipleSessionsOnDisk(app) }
          } catch (e: IOException) {
            Log.w(TAG, "keeping the original failed", e)
            return app.getString(VernamR.string.vernam_files_err_unwritable)
          }
          sealed += Sealed(envelope, original)
        } finally {
          plain.delete()
          File(envelope.absolutePath + ".part").delete()
          if (sealed.lastOrNull()?.envelope !== envelope) envelope.delete()
        }
      }
      done = true
      VernamControls.afterTraffic(app, aci)
    } finally {
      if (!done) sealed.forEach { it.envelope.delete(); blobs.delete(app, it.original) }
    }

    val peerId = recipient.id.toLong()
    var ts = System.currentTimeMillis()
    for (s in sealed) {
      try {
        // The intent row comes first, so the toDataMessage hook knows this message is a pad file.
        db().put(peerId, ts, true, Label.PAD_PROTECTED, Status.OK, null, null, kind = Kind.FILE, fileRef = s.original.toString())
        val message = OutgoingMessage(
          threadRecipient = recipient,
          sentTimeMillis = ts,
          body = "",
          expiresIn = recipient.expiresInSeconds * 1000L,
          isUrgent = true,
          isSecure = true,
          attachments = listOf(
            UriAttachment(
              Uri.fromFile(s.envelope), VernamCarrier.FILE_CONTENT_TYPE, AttachmentTable.TRANSFER_PROGRESS_STARTED, s.envelope.length(),
              VernamCarrier.FILE_NAME, false, false, false, false, null, null, null, null, null, null
            )
          ),
        )
        MessageSender.send(app, message, -1L, MessageSender.SendType.SIGNAL, null, null)
      } finally {
        // The insert copied the envelope into Signal's attachment store.
        s.envelope.delete()
      }
      ts++
    }
    return null
  }

  /**
   * Hook (`IndividualSendJobV2`, after `markAsSent`): in the sender's own row, the original file
   * replaces the carrier. Never throws: the message is already sent.
   */
  @JvmStatic
  fun onSent(messageId: Long, message: OutgoingMessage) {
    try {
      if (message.attachments.size != 1 || !VernamCarrier.isFileCarrier(message.attachments[0].contentType)) return
      val peerId = message.threadRecipient.id.toLong()
      swapToOriginal(messageId, peerId, message.sentTimeMillis)
    } catch (e: Exception) {
      Log.w(TAG, "onSent swap failed; retried later", e)
    }
  }

  @Synchronized
  private fun swapToOriginal(messageId: Long, peerId: Long, sentTimestamp: Long) {
    val app = app()
    val blobs = AppDependencies.blobs
    // Read again under the lock: onSent and retry() may both reach one message.
    val row = db().get(peerId, sentTimestamp, true) ?: return
    if (row.kind != Kind.FILE) return
    val uri = Uri.parse(row.fileRef ?: return)
    if (!blobs.hasStream(app, uri)) {
      Log.w(TAG, "original of a sent pad file is gone; the carrier stays")
    } else {
      val size = blobs.getFileSize(uri) ?: blobs.calculateFileSize(app, uri)
      val original = UriAttachment(
        uri, blobs.getMimeType(uri) ?: "application/octet-stream", AttachmentTable.TRANSFER_PROGRESS_DONE, size, blobs.getFileName(uri),
        false, false, false, false, null, null, null, null, null, null
      )
      SignalDatabase.attachments.insertAttachmentsForMessage(messageId, listOf(original), emptyList())
      deleteCarriers(messageId)
    }
    db().put(row.peerId, row.sentTimestamp, true, Label.PAD_PROTECTED, Status.OK, null, null, kind = Kind.FILE, fileRef = null)
    blobs.delete(app, uri)
  }

  private fun deleteCarriers(messageId: Long) {
    for (a in SignalDatabase.attachments.getAttachmentsForMessage(messageId)) {
      if (VernamCarrier.isFileCarrier(a.contentType)) SignalDatabase.attachments.deleteAttachment(a.attachmentId)
    }
  }

  /**
   * Called by `VernamInbox.open` for a message from a pad peer that holds a carrier attachment.
   * Returns the message to store: the bare carrier with a notice body, or no attachment when the
   * carrier is refused.
   */
  @JvmStatic
  fun onReceived(peerId: Long, sentTimestamp: Long, message: DataMessage, found: VernamCarrier.FileFound, outgoing: Boolean = false): DataMessage {
    val db = db()
    val previous = db.get(peerId, sentTimestamp, outgoing)
    fun refuse(reason: String): DataMessage {
      Log.w(TAG, "pad file ${if (outgoing) "from my other device to" else "from"} peer $peerId refused: $reason")
      db.put(peerId, sentTimestamp, outgoing, Label.PAD_PROTECTED, Status.FAILED, null, reason, kind = Kind.FILE)
      return VernamCarrier.withBody(message, failedBody(reason))
    }
    val carrier = when (found) {
      is VernamCarrier.FileFound.Carrier -> found.pointer
      VernamCarrier.FileFound.Malformed -> return refuse("malformed")
      VernamCarrier.FileFound.None -> return message
    }
    val size = carrier.size?.toLong() ?: 0L
    if (size <= 0 || size > VernamCarrier.CARRIER_LIMIT) return refuse("size")
    // A redelivered copy of a file that already opened keeps its row; Signal drops the duplicate.
    if (previous == null || previous.kind != Kind.FILE || previous.status == Status.PENDING) {
      db.put(peerId, sentTimestamp, outgoing, Label.PAD_PROTECTED, Status.PENDING, null, null, kind = Kind.FILE)
    }
    return VernamCarrier.withFile(message, carrier, PENDING_BODY)
  }

  /** The chat peer of [record]: the recipient of my own message, else its author. */
  private fun peerOf(record: MessageRecord): Recipient = if (record.isOutgoing) record.toRecipient else record.fromRecipient

  /**
   * The row of a carrier that waits to be opened: received, or (outgoing) a sent transcript of my
   * other device, which is PENDING without a `fileRef` (this phone's own sent files never are).
   */
  private fun waitingRow(record: MessageRecord): VernamMessageDatabase.Row? {
    val row = db().get(peerOf(record).id.toLong(), record.dateSent, record.isOutgoing) ?: return null
    if (row.kind != Kind.FILE || row.label != Label.PAD_PROTECTED) return null
    if (record.isOutgoing && (row.status != Status.PENDING || row.fileRef != null)) return null
    return row
  }

  /**
   * Hook (`AttachmentUtil.isAutoDownloadPermitted`): a carrier from a pad peer downloads on any
   * network. Signal's default keeps documents to Wi-Fi, which would leave the file unopened.
   */
  @JvmStatic
  @WorkerThread
  fun forceDownload(attachment: DatabaseAttachment): Boolean {
    if (!VernamCarrier.isFileCarrier(attachment.contentType)) return false
    if (attachment.size <= 0 || attachment.size > VernamCarrier.CARRIER_LIMIT) return false
    return try {
      val record = SignalDatabase.messages.getMessageRecordOrNull(attachment.mmsId) ?: return false
      waitingRow(record) != null
    } catch (e: Exception) {
      Log.w(TAG, "forceDownload check failed", e)
      false
    }
  }

  /** Hook (`AttachmentDownloadJob.retrieveAttachment`, after the download is stored). Never throws. */
  @JvmStatic
  fun onDownloaded(messageId: Long, attachmentId: AttachmentId) {
    try {
      val attachment = SignalDatabase.attachments.getAttachment(attachmentId) ?: return
      if (!VernamCarrier.isFileCarrier(attachment.contentType)) return
      val record = SignalDatabase.messages.getMessageRecordOrNull(messageId) ?: return
      val row = waitingRow(record) ?: return
      if (row.status != Status.PENDING) return
      if (open(record, attachment)) AppDependencies.messageNotifier.updateNotification(app())
    } catch (e: Exception) {
      Log.w(TAG, "opening a pad file failed", e)
    }
  }

  /**
   * Decrypts the carrier [attachment] of [record] and puts the file in its place. Returns true
   * when the message changed.
   */
  @Synchronized
  private fun open(record: MessageRecord, attachment: DatabaseAttachment): Boolean {
    val app = app()
    val db = db()
    val outgoing = record.isOutgoing
    val peer = peerOf(record)
    val peerId = peer.id.toLong()
    val ts = record.dateSent
    // Checked again under the lock: the download hook and retry() may both reach one carrier,
    // and the second must not touch a file that already opened (or fail it as a replay).
    val row = waitingRow(record)
    if (row == null || row.status != Status.PENDING) return false

    fun finish(status: Status, body: String, reason: String?): Boolean {
      db.put(peerId, ts, outgoing, Label.PAD_PROTECTED, status, null, reason, kind = Kind.FILE)
      SignalDatabase.messages.updateMessageBodyKeepType(record.id, body)
      return true
    }

    val aci = peer.aci.orElse(null)?.toString() ?: return finish(Status.FAILED, failedBody("no account id"), "no account id")
    val active = when (val state = VernamChats.padFor(app, aci)) {
      VernamChats.PadState.None -> return finish(Status.NO_PAD, NO_PAD_BODY, null)
      VernamChats.PadState.Retired -> return finish(Status.FAILED, failedBody("pad retired"), "pad retired")
      is VernamChats.PadState.Unavailable ->
        return when {
          state.locked -> waitForUnlock(record)
          state.busy -> retryLater(record) // open in another handle: not a broken pad
          else -> finish(Status.FAILED, failedBody(state.reason), state.reason)
        }
      is VernamChats.PadState.Active -> state
    }
    if (VernamChats.vault(app).isDeviceLocked()) return waitForUnlock(record)

    val envelope = tmpFile(app, "carrier")
    val plain = tmpFile(app, "out")
    var kept = false
    try {
      try {
        copyCapped(SignalDatabase.attachments.getAttachmentStream(attachment.attachmentId, 0), envelope, VernamCarrier.CARRIER_LIMIT)
      } catch (e: IOException) {
        Log.w(TAG, "reading the carrier failed", e)
        if (e is OverLimit) return finish(Status.FAILED, failedBody("size"), "size")
        return retryLater(record)
      }
      // decryptFileFromKept: the keeper stores the file before the pad range is consumed, so a
      // failed store or a crash leaves the carrier openable (the next retry opens it again).
      val keeper = object : FileKeeper {
        override fun keep(file: OpenedFile): Boolean = try {
          storeOpened(record, attachment, plain, file)
          kept = true
          true
        } catch (e: Exception) {
          Log.w(TAG, "storing an opened pad file failed; the range stays live", e)
          false
        }
      }
      try {
        active.pad.decryptFileFromKept(envelope.absolutePath, plain.absolutePath, outgoing, keeper)
      } catch (e: PadException) {
        Log.w(TAG, "decryptFileFromKept failed: ${e.javaClass.simpleName}${if (kept) " after the file was stored" else ""}")
        if (!kept) {
          if (e is PadException.Vault && VernamChats.vault(app).isDeviceLocked()) return waitForUnlock(record)
          val reason = when (e) {
            is PadException.UnknownPad -> return finish(Status.NO_PAD, NO_PAD_BODY, null)
            // The range is still live (no space for the output, a refused store): try again later.
            is PadException.Io -> return retryLater(record)
            is PadException.AuthFailed -> if (e.burned) "forged; range burned" else "authentication failed"
            else -> VernamInbox.reasonOf(e)
          }
          return finish(Status.FAILED, failedBody(reason), reason)
        }
      }
      VernamControls.afterTraffic(app, aci)
      return true
    } finally {
      envelope.delete()
      plain.delete()
      File(plain.absolutePath + ".part").delete()
    }
  }

  /**
   * The keeper of [open]: puts the opened file in place of the carrier. Idempotent, because a crash
   * after it and before the core consumes the range makes the next retry open the carrier again:
   * a message that already holds a non-carrier attachment gets no second copy.
   */
  private fun storeOpened(record: MessageRecord, carrier: DatabaseAttachment, plain: File, opened: OpenedFile) {
    val peerId = peerOf(record).id.toLong()
    val stored = SignalDatabase.attachments.getAttachmentsForMessage(record.id).any { !VernamCarrier.isFileCarrier(it.contentType) }
    if (!stored) {
      val file = UriAttachment(
        Uri.fromFile(plain), VernamCarrier.safeContentType(opened.contentType), AttachmentTable.TRANSFER_PROGRESS_DONE, opened.len.toLong(),
        VernamCarrier.safeFileName(opened.fileName), false, false, false, false, null, null, null, null, null, null
      )
      // The insert copies the file into Signal's attachment store (encrypted at rest); the
      // plaintext file goes in open()'s finally.
      SignalDatabase.runInTransaction {
        SignalDatabase.attachments.insertAttachmentsForMessage(record.id, listOf(file), emptyList())
        SignalDatabase.messages.updateMessageBodyKeepType(record.id, "")
      }
    }
    db().put(peerId, record.dateSent, record.isOutgoing, Label.PAD_PROTECTED, Status.OK, null, null, kind = Kind.FILE)
    try {
      SignalDatabase.attachments.deleteAttachment(carrier.attachmentId)
    } catch (e: Exception) {
      Log.w(TAG, "carrier of an opened pad file not deleted", e)
    }
  }

  /** The carrier stays and the row stays PENDING: [retry] opens it at the next launch or unlock. */
  private fun retryLater(record: MessageRecord): Boolean {
    if (record.body == RETRY_BODY) return false
    SignalDatabase.messages.updateMessageBodyKeepType(record.id, RETRY_BODY)
    return true
  }

  private fun waitForUnlock(record: MessageRecord): Boolean {
    if (record.body == LOCKED_BODY) return false
    SignalDatabase.messages.updateMessageBodyKeepType(record.id, LOCKED_BODY)
    return true
  }

  /**
   * Finishes file work that a lock or a process death interrupted: opens downloaded carriers
   * (when the phone is unlocked) and swaps the original into sent rows. Blocks. Returns true
   * when a received message changed. Called by `VernamInbox.retryPending`.
   */
  @JvmStatic
  @WorkerThread
  fun retry(context: Context): Boolean {
    val app = context.applicationContext as Application
    // The first call in a process clears plaintext work files a killed process left behind.
    VernamStorage.tmpDir(app)
    var changed = false
    for (row in db().fileWork()) {
      try {
        if (row.outgoing && row.fileRef == null && row.status == Status.PENDING) {
          // A sent transcript of my other device: open its downloaded carrier.
          if (VernamChats.vault(app).isDeviceLocked()) continue
          val record = SignalDatabase.messages.getMessageFor(row.sentTimestamp, Recipient.self().id) ?: continue
          val carrier = SignalDatabase.attachments.getAttachmentsForMessage(record.id)
            .firstOrNull { VernamCarrier.isFileCarrier(it.contentType) && it.transferState == AttachmentTable.TRANSFER_PROGRESS_DONE }
            ?: continue
          if (open(record, carrier)) changed = true
        } else if (row.outgoing) {
          val record = SignalDatabase.messages.getMessageFor(row.sentTimestamp, Recipient.self().id)
          if (record == null) {
            // The message was deleted before it was sent: drop the kept original.
            row.fileRef?.let { AppDependencies.blobs.delete(app, Uri.parse(it)) }
            db().put(row.peerId, row.sentTimestamp, true, Label.PAD_PROTECTED, Status.OK, null, null, kind = Kind.FILE, fileRef = null)
          } else if (record.isSent) {
            swapToOriginal(record.id, row.peerId, row.sentTimestamp)
          }
        } else {
          if (VernamChats.vault(app).isDeviceLocked()) continue
          val record = SignalDatabase.messages.getMessageFor(row.sentTimestamp, RecipientId.from(row.peerId)) ?: continue
          val carrier = SignalDatabase.attachments.getAttachmentsForMessage(record.id)
            .firstOrNull { VernamCarrier.isFileCarrier(it.contentType) && it.transferState == AttachmentTable.TRANSFER_PROGRESS_DONE }
            ?: continue
          if (open(record, carrier)) changed = true
        }
      } catch (e: Exception) {
        Log.w(TAG, "pad file retry failed", e)
      }
    }
    return changed
  }

  /**
   * Hook (`AttachmentSaver.saveAttachments`): true when one of [uris] is a pad-protected file.
   * Saving writes to MediaStore (shared storage), so the save is refused.
   */
  @JvmStatic
  @WorkerThread
  fun blocksSave(uris: Collection<Uri>): Boolean = uris.any { uri ->
    try {
      org.thoughtcrime.securesms.mms.PartAuthority.isAttachmentUri(uri) &&
        VernamExport.isPadFile(org.thoughtcrime.securesms.mms.PartAuthority.requireAttachmentId(uri))
    } catch (e: Exception) {
      Log.w(TAG, "save check failed; refusing", e)
      true
    }
  }
}
