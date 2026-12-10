package chat.vernam.chat

import android.database.Cursor
import chat.vernam.carrier.VernamCarrier
import org.signal.core.models.database.AttachmentId
import org.thoughtcrime.securesms.database.MessageTable
import org.thoughtcrime.securesms.database.SignalDatabase
import org.thoughtcrime.securesms.dependencies.AppDependencies

/**
 * Keeps pad plaintext out of every Signal export. The app stores the opened text in its own message
 * table, so without this the archive for a newly linked device ("transfer message history",
 * `LinkDeviceRepository` -> `BackupRepository.exportForLinkAndSync`), the Signal backups (v2,
 * `ChatItemArchiveExporter`) and the local backups (v1, `FullBackupExporter`) would carry it
 * under Signal-level protection only. SPEC-v0 section 3: an official linked Desktop shows the stub.
 *
 * Each exported body, and each quote body, of a pad-protected message becomes [VernamCarrier.STUB].
 * A message is matched by (recipient id, sent timestamp) against [VernamMessageDatabase], trying
 * both the sender and the receiver of the row, so the direction does not matter.
 */
object VernamExport {
  private fun isPad(fromRecipientId: Long, toRecipientId: Long, sentTimestamp: Long): Boolean {
    if (sentTimestamp <= 0) return false
    // A lookup failure throws and fails the export: it must not export a body it cannot classify.
    val db = VernamMessageDatabase.get(AppDependencies.application)
    return db.isPadProtected(fromRecipientId, sentTimestamp) || db.isPadProtected(toRecipientId, sentTimestamp)
  }

  /** Hook (v2 exporter): the body to export for one message row. */
  @JvmStatic
  fun body(body: String?, fromRecipientId: Long, toRecipientId: Long, dateSent: Long): String? =
    if (body != null && isPad(fromRecipientId, toRecipientId, dateSent)) VernamCarrier.STUB else body

  /** Hook (v2 exporter): the quote body to export for a row that quotes [quoteId]. */
  @JvmStatic
  fun quoteBody(quoteBody: String?, fromRecipientId: Long, toRecipientId: Long, quoteId: Long): String? =
    if (!quoteBody.isNullOrEmpty() && isPad(fromRecipientId, toRecipientId, quoteId)) VernamCarrier.STUB else quoteBody

  /**
   * True when message [messageId] is pad-protected. Pad-protected files are stored decrypted in
   * Signal's attachment store, so every export skips their attachments: [isPadFile] (v1 rows,
   * local archive files, the Save action) and [withoutPadFiles] (v2 chat items).
   */
  @JvmStatic
  fun isPadMessageId(messageId: Long): Boolean {
    if (messageId <= 0) return false
    val db = VernamMessageDatabase.get(AppDependencies.application)
    if (!db.hasAnyPadProtected()) return false
    val record = SignalDatabase.messages.getMessageRecordOrNull(messageId) ?: return false
    return isPad(record.fromRecipient.id.toLong(), record.toRecipient.id.toLong(), record.dateSent)
  }

  /** Hook (v1 attachment rows, local archive files, Save): true when the attachment belongs to a pad-protected message. */
  @JvmStatic
  fun isPadFile(attachmentId: AttachmentId): Boolean {
    if (!VernamMessageDatabase.get(AppDependencies.application).hasAnyPadProtected()) return false
    return isPadMessageId(SignalDatabase.attachments.getMessageId(attachmentId))
  }

  /** Hook (v2 exporter): the attachments to export per message id, without those of pad-protected messages. */
  @JvmStatic
  fun <T> withoutPadFiles(attachments: Map<Long, T>): Map<Long, T> {
    if (!VernamMessageDatabase.get(AppDependencies.application).hasAnyPadProtected()) return attachments
    return attachments.filterKeys { !isPadMessageId(it) }
  }

  /**
   * Hook (`AttachmentTable`, the remote media archive of the paid backup tier): a SQL clause, ending
   * in `AND`, that keeps every pad file out of archive upload, thumbnail upload and remote-key
   * creation. It excludes each attachment row of a pad-protected message (the opened plaintext, and
   * the carrier) and every carrier by its content type. [messageIdColumn] names the attachment
   * table's message id column as the query needs it. A lookup failure throws, so the archive query
   * fails rather than selecting a file it cannot classify.
   */
  @JvmStatic
  fun archiveExclusion(messageIdColumn: String, contentTypeColumn: String): String {
    val carrier = "LOWER(TRIM(IFNULL($contentTypeColumn, ''))) != '${VernamCarrier.FILE_CONTENT_TYPE.lowercase().replace("'", "''")}' AND"
    val ids = padMessageIds()
    if (ids.isEmpty()) return carrier
    return "($messageIdColumn IS NULL OR $messageIdColumn NOT IN (${ids.joinToString(",")})) AND $carrier"
  }

  /** Hook (archive upload jobs): true when [attachmentId] is a pad file or a carrier, which never go to the archive. */
  @JvmStatic
  fun blocksArchive(attachmentId: AttachmentId): Boolean {
    val attachment = SignalDatabase.attachments.getAttachment(attachmentId) ?: return false
    return VernamCarrier.isFileCarrier(attachment.contentType) || isPadFile(attachmentId)
  }

  /** The ids of Signal message rows that are pad-protected, matched like [isPad] (either direction). */
  private fun padMessageIds(): Set<Long> {
    val keys = VernamMessageDatabase.get(AppDependencies.application).padKeySnapshot()
    if (keys.isEmpty()) return emptySet()
    val out = HashSet<Long>()
    for (chunk in keys.map { it.second }.filter { it > 0 }.distinct().chunked(500)) {
      SignalDatabase.rawDatabase.rawQuery(
        "SELECT ${MessageTable.ID}, ${MessageTable.FROM_RECIPIENT_ID}, ${MessageTable.TO_RECIPIENT_ID}, ${MessageTable.DATE_SENT} " +
          "FROM ${MessageTable.TABLE_NAME} WHERE ${MessageTable.DATE_SENT} IN (${chunk.joinToString(",")})",
        arrayOf<String>()
      ).use { c ->
        while (c.moveToNext()) {
          val ts = c.getLong(3)
          if ((c.getLong(1) to ts) in keys || (c.getLong(2) to ts) in keys) out += c.getLong(0)
        }
      }
    }
    return out
  }

  /** Hook (v1 `FullBackupExporter.exportTable`): the string value of column [i] of [table]. */
  @JvmStatic
  fun v1String(table: String, cursor: Cursor, i: Int): String? {
    val value = cursor.getString(i)
    if (value == null || table != MessageTable.TABLE_NAME) return value
    val column = cursor.getColumnName(i)
    if (column != MessageTable.BODY && column != MessageTable.QUOTE_BODY) return value
    val from = cursor.getLong(cursor.getColumnIndexOrThrow(MessageTable.FROM_RECIPIENT_ID))
    val to = cursor.getLong(cursor.getColumnIndexOrThrow(MessageTable.TO_RECIPIENT_ID))
    return if (column == MessageTable.BODY) {
      body(value, from, to, cursor.getLong(cursor.getColumnIndexOrThrow(MessageTable.DATE_SENT)))
    } else {
      quoteBody(value, from, to, cursor.getLong(cursor.getColumnIndexOrThrow(MessageTable.QUOTE_ID)))
    }
  }
}
