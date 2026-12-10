package chat.vernam.chat

import android.app.Application
import android.content.ContentValues
import chat.vernam.VernamStorage
import net.zetetic.database.sqlcipher.SQLiteDatabase
import net.zetetic.database.sqlcipher.SQLiteOpenHelper
import org.signal.core.util.logging.Log
import org.signal.storage.database.DatabaseSecret
import org.signal.storage.database.DatabaseSecretProvider
import org.signal.storage.database.SqlCipherDatabaseHook
import org.signal.storage.database.SqlCipherErrorHandler
import org.signal.storage.database.SqlCipherLibraryLoader
import java.io.File

/**
 * The per-message protection label (SPEC-v0 2.9 "the UI labels each item"), kept out of Signal's
 * database so upstream migrations and Signal backups never see it
 * (`docs/integration/android.md` 5.2). A separate SQLCipher file under `no_backup/vernam`, keyed by
 * Signal's database secret (DatabaseSecretProvider).
 *
 * A row is keyed by (peer recipient id, sent timestamp, direction), the same pair Signal uses to
 * identify a message (`MessageTable.getMessageFor`). Only chats with a bound pad get rows; a
 * message with no row is Signal-only by default.
 *
 * **Pad text (STATUS gap 2).** The opened (received) and sent text of a pad message lives here,
 * never in Signal's message table, which holds only [chat.vernam.carrier.VernamCarrier.STUB]. It is
 * sealed with a KeyVault key ([VernamTexts], column `text_sealed`, bound to the row id). The
 * `body` column holds plaintext only as a fallback, when that key could not be loaded at write
 * time; [VernamTexts.sweep] seals it later. Signal's exports, backups and device transfer never
 * read this file.
 *
 * A received text is written before Signal commits the message. Decryption spends the pad range
 * at once, so a rolled-back receive batch or a redelivery finds this row and is answered from it
 * ([VernamInbox.open]) instead of failing as a replay.
 */
class VernamMessageDatabase private constructor(
  application: Application,
  secret: DatabaseSecret,
  path: String,
) : SQLiteOpenHelper(
  application,
  path,
  secret.asHex(),
  null,
  VERSION,
  0,
  SqlCipherErrorHandler(application, path),
  SqlCipherDatabaseHook(),
  true
) {

  enum class Label(val code: Int) {
    /** The body went through the pad (or, received, should have: see [Status]). */
    PAD_PROTECTED(1),

    /** Sent or received in a pad chat without the pad (attachments, stories, polls, ...). */
    SIGNAL_ONLY(2);

    companion object {
      fun of(code: Int) = entries.firstOrNull { it.code == code } ?: SIGNAL_ONLY
    }
  }

  enum class Status(val code: Int) {
    /** Sent: the envelope is stored and reused by every retry. Received: decrypted. */
    OK(0),

    /** Received while the wrap keys were unavailable (device locked). The envelope waits here. */
    PENDING(1),

    /** Sealing or decryption failed; [Row.error] says why. */
    FAILED(2),

    /** Received for a pad this device does not hold. */
    NO_PAD(3),

    /** Received: a control envelope (SPEC-v0 2.8), applied and never stored as a message. */
    CONTROL(4);

    companion object {
      fun of(code: Int) = entries.firstOrNull { it.code == code } ?: FAILED
    }
  }

  /** What the pad protected in a PAD_PROTECTED message. */
  enum class Kind(val code: Int) {
    /** Text (`T_*`) or control (`C_*`) envelope, inline in field 22094. */
    TEXT(0),

    /** A file (`B_*` envelope) in the one carrier attachment ([VernamFiles]). */
    FILE(1);

    companion object {
      fun of(code: Int) = entries.firstOrNull { it.code == code } ?: TEXT
    }
  }

  class Row(
    val peerId: Long,
    val sentTimestamp: Long,
    val outgoing: Boolean,
    val label: Label,
    val status: Status,
    val envelope: ByteArray?,
    val error: String?,
    /** Plaintext fallback of the pad text ([VernamTexts]); normally null. */
    val body: String?,
    val kind: Kind = Kind.TEXT,
    /** Sent file: the blob of the original, shown in place of the carrier once sent ([VernamFiles.onSent]). */
    val fileRef: String? = null,
  )

  companion object {
    private val TAG = Log.tag(VernamMessageDatabase::class.java)
    private const val KEY_WHERE = "peer_recipient_id = ? AND sent_ts = ? AND outgoing = ?"
    private const val VERSION = 5
    private const val FILE = "vernam-messages.db"

    private const val TABLE = "vernam_message"
    private const val PEER_ID = "peer_recipient_id"
    private const val SENT_TS = "sent_ts"
    private const val OUTGOING = "outgoing"
    private const val LABEL = "label"
    private const val STATUS = "status"
    private const val ENVELOPE = "envelope"
    private const val ERROR = "error"
    private const val UPDATED = "updated"
    private const val BODY = "body"
    private const val INTENT_HASH = "intent_hash" // unused since v4 (scheduled rows move by MessageTable hook)
    private const val KIND = "kind"
    private const val FILE_REF = "file_ref"
    private const val TEXT_SEALED = "text_sealed"

    /** Small values of other Vernam parts (since v5): the push state ([chat.vernam.push.VernamPushStore]). */
    private const val KV_TABLE = "vernam_kv"
    private const val KV_KEY = "key"
    private const val KV_VALUE = "value"

    private val COLUMNS = arrayOf(PEER_ID, SENT_TS, OUTGOING, LABEL, STATUS, ENVELOPE, ERROR, BODY, KIND, FILE_REF)

    @Volatile
    private var instance: VernamMessageDatabase? = null

    @JvmStatic
    fun get(application: Application): VernamMessageDatabase {
      instance?.let { return it }
      synchronized(this) {
        instance?.let { return it }
        SqlCipherLibraryLoader.load()
        val path = File(VernamStorage.root(application).also { it.mkdirs() }, FILE).absolutePath
        return VernamMessageDatabase(application, DatabaseSecretProvider.getOrCreateDatabaseSecret(application), path)
          .also { instance = it }
      }
    }
  }

  override fun onCreate(db: SQLiteDatabase) {
    db.execSQL(
      """
      CREATE TABLE $TABLE (
        _id INTEGER PRIMARY KEY AUTOINCREMENT,
        $PEER_ID INTEGER NOT NULL,
        $SENT_TS INTEGER NOT NULL,
        $OUTGOING INTEGER NOT NULL,
        $LABEL INTEGER NOT NULL,
        $STATUS INTEGER NOT NULL,
        $ENVELOPE BLOB,
        $ERROR TEXT,
        $UPDATED INTEGER NOT NULL,
        $BODY TEXT,
        $INTENT_HASH TEXT,
        $KIND INTEGER NOT NULL DEFAULT 0,
        $FILE_REF TEXT,
        $TEXT_SEALED BLOB,
        UNIQUE($PEER_ID, $SENT_TS, $OUTGOING)
      )
      """
    )
    db.execSQL("CREATE INDEX vernam_message_status ON $TABLE ($STATUS, $OUTGOING)")
    createKvTable(db)
  }

  private fun createKvTable(db: SQLiteDatabase) {
    db.execSQL("CREATE TABLE IF NOT EXISTS $KV_TABLE ($KV_KEY TEXT PRIMARY KEY, $KV_VALUE TEXT NOT NULL)")
  }

  override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
    Log.i(TAG, "onUpgrade($oldVersion, $newVersion)")
    if (oldVersion < 2) {
      db.execSQL("ALTER TABLE $TABLE ADD COLUMN $BODY TEXT")
      db.execSQL("ALTER TABLE $TABLE ADD COLUMN $INTENT_HASH TEXT")
    }
    if (oldVersion < 3) {
      db.execSQL("ALTER TABLE $TABLE ADD COLUMN $KIND INTEGER NOT NULL DEFAULT 0")
      db.execSQL("ALTER TABLE $TABLE ADD COLUMN $FILE_REF TEXT")
    }
    if (oldVersion < 4) {
      db.execSQL("ALTER TABLE $TABLE ADD COLUMN $TEXT_SEALED BLOB")
    }
    if (oldVersion < 5) {
      createKvTable(db)
    }
  }

  /** A value of [KV_TABLE], or null. */
  fun kvGet(key: String): String? {
    readableDatabase.query(KV_TABLE, arrayOf(KV_VALUE), "$KV_KEY = ?", arrayOf(key), null, null, null).use { c ->
      return if (c.moveToFirst()) c.getString(0) else null
    }
  }

  /** Sets a value of [KV_TABLE]; null deletes it. */
  fun kvPut(key: String, value: String?) {
    if (value == null) {
      writableDatabase.delete(KV_TABLE, "$KV_KEY = ?", arrayOf(key))
    } else {
      writableDatabase.insertWithOnConflict(
        KV_TABLE,
        null,
        ContentValues().apply {
          put(KV_KEY, key)
          put(KV_VALUE, value)
        },
        SQLiteDatabase.CONFLICT_REPLACE
      )
    }
  }

  fun get(peerId: Long, sentTimestamp: Long, outgoing: Boolean): Row? {
    readableDatabase.query(
      TABLE,
      COLUMNS,
      "$PEER_ID = ? AND $SENT_TS = ? AND $OUTGOING = ?",
      arrayOf(peerId.toString(), sentTimestamp.toString(), if (outgoing) "1" else "0"),
      null,
      null,
      null
    ).use { c ->
      return if (c.moveToFirst()) readRow(c) else null
    }
  }

  /** The label of one message, for the UI badge. Null: no row, so Signal-only by default. */
  fun label(peerId: Long, sentTimestamp: Long, outgoing: Boolean): Label? = get(peerId, sentTimestamp, outgoing)?.label

  /**
   * Writes the row's label, status and envelope, inserting it when new. Written before the message
   * leaves or is stored. The pad text ([setText]) of an existing row is kept.
   */
  @JvmOverloads
  fun put(
    peerId: Long,
    sentTimestamp: Long,
    outgoing: Boolean,
    label: Label,
    status: Status,
    envelope: ByteArray?,
    error: String?,
    kind: Kind = Kind.TEXT,
    fileRef: String? = null,
  ) {
    val values = ContentValues().apply {
      put(LABEL, label.code)
      put(STATUS, status.code)
      if (envelope != null) put(ENVELOPE, envelope) else putNull(ENVELOPE)
      if (error != null) put(ERROR, error) else putNull(ERROR)
      put(KIND, kind.code)
      if (fileRef != null) put(FILE_REF, fileRef) else putNull(FILE_REF)
      put(UPDATED, System.currentTimeMillis())
    }
    val db = writableDatabase
    db.beginTransaction()
    try {
      val n = db.update(TABLE, values, KEY_WHERE, keyArgs(peerId, sentTimestamp, outgoing))
      if (n == 0) {
        values.put(PEER_ID, peerId)
        values.put(SENT_TS, sentTimestamp)
        values.put(OUTGOING, if (outgoing) 1 else 0)
        db.insertOrThrow(TABLE, null, values)
      }
      db.setTransactionSuccessful()
    } finally {
      db.endTransaction()
    }
    if (label == Label.PAD_PROTECTED) padKeys?.add(peerId to sentTimestamp)
    VernamBadges.onPut(peerId, sentTimestamp, outgoing, label, status)
  }

  /** Runs [block] in one transaction of this database: its writes land together or not at all. */
  fun <T> inTransaction(block: () -> T): T {
    val db = writableDatabase
    db.beginTransaction()
    try {
      return block().also { db.setTransactionSuccessful() }
    } finally {
      db.endTransaction()
    }
  }

  /** The stored pad text of one row: sealed ([sealed]) or the plaintext fallback ([plain]). */
  class StoredText(val rowId: Long, val sealed: ByteArray?, val plain: String?)

  /** The row id of (peer, sent timestamp, direction), or null when there is no row. */
  fun rowId(peerId: Long, sentTimestamp: Long, outgoing: Boolean): Long? {
    readableDatabase.query(TABLE, arrayOf("_id"), KEY_WHERE, keyArgs(peerId, sentTimestamp, outgoing), null, null, null).use { c ->
      return if (c.moveToFirst()) c.getLong(0) else null
    }
  }

  /** Sets the pad text of row [rowId]: [sealed], or [plain] when it could not be sealed. */
  fun setText(rowId: Long, sealed: ByteArray?, plain: String?) {
    val values = ContentValues().apply {
      if (sealed != null) put(TEXT_SEALED, sealed) else putNull(TEXT_SEALED)
      if (plain != null) put(BODY, plain) else putNull(BODY)
    }
    writableDatabase.update(TABLE, values, "_id = ?", arrayOf(rowId.toString()))
  }

  /** The pad text of (peer, sent timestamp, direction), or null when none is stored. */
  fun textOf(peerId: Long, sentTimestamp: Long, outgoing: Boolean): StoredText? {
    readableDatabase.query(TABLE, arrayOf("_id", TEXT_SEALED, BODY), KEY_WHERE, keyArgs(peerId, sentTimestamp, outgoing), null, null, null).use { c ->
      if (!c.moveToFirst()) return null
      if (c.isNull(1) && c.isNull(2)) return null
      return StoredText(c.getLong(0), if (c.isNull(1)) null else c.getBlob(1), if (c.isNull(2)) null else c.getString(2))
    }
  }

  /** Deletes the pad text of a message (the message was deleted). The label row stays. */
  fun clearText(peerId: Long, sentTimestamp: Long, outgoing: Boolean) {
    val values = ContentValues().apply {
      putNull(TEXT_SEALED)
      putNull(BODY)
    }
    writableDatabase.update(TABLE, values, KEY_WHERE, keyArgs(peerId, sentTimestamp, outgoing))
  }

  /** One row that holds pad text, for [VernamTexts.sweep]. */
  class TextRow(val rowId: Long, val peerId: Long, val sentTimestamp: Long, val outgoing: Boolean, val updated: Long, val plain: String?)

  /** Every row that holds pad text (sealed or plaintext fallback). */
  fun textRows(): List<TextRow> {
    readableDatabase.query(
      TABLE,
      arrayOf("_id", PEER_ID, SENT_TS, OUTGOING, UPDATED, BODY),
      "$TEXT_SEALED IS NOT NULL OR $BODY IS NOT NULL",
      null,
      null,
      null,
      null
    ).use { c ->
      val out = ArrayList<TextRow>(c.count)
      while (c.moveToNext()) out += TextRow(c.getLong(0), c.getLong(1), c.getLong(2), c.getInt(3) == 1, c.getLong(4), if (c.isNull(5)) null else c.getString(5))
      return out
    }
  }

  /**
   * A scheduled message gets a new sent timestamp when it goes out (`MessageTable.clearScheduledStatus`):
   * its row, written by `VernamOutgoing.prepare` under the old one, moves with it.
   */
  fun moveSentTimestamp(peerId: Long, oldSentTimestamp: Long, newSentTimestamp: Long, outgoing: Boolean): Boolean {
    val values = ContentValues().apply {
      put(SENT_TS, newSentTimestamp)
      put(UPDATED, System.currentTimeMillis())
    }
    val n = writableDatabase.update(TABLE, values, KEY_WHERE, keyArgs(peerId, oldSentTimestamp, outgoing))
    if (n > 0) padKeys?.add(peerId to newSentTimestamp)
    return n > 0
  }

  private fun keyArgs(peerId: Long, sentTimestamp: Long, outgoing: Boolean) =
    arrayOf(peerId.toString(), sentTimestamp.toString(), if (outgoing) "1" else "0")

  @Volatile
  private var padKeys: MutableSet<Pair<Long, Long>>? = null

  /**
   * True when a pad-protected row (either direction, any status) exists for ([peerId],
   * [sentTimestamp]). For the export and notification hooks, which ask once per message: an
   * in-memory set, loaded on the first call. Call off the main thread.
   */
  fun isPadProtected(peerId: Long, sentTimestamp: Long): Boolean {
    val keys = padKeys ?: synchronized(this) {
      padKeys ?: loadPadKeys().also { padKeys = it }
    }
    return keys.contains(peerId to sentTimestamp)
  }

  private fun loadPadKeys(): MutableSet<Pair<Long, Long>> {
    val out = java.util.concurrent.ConcurrentHashMap.newKeySet<Pair<Long, Long>>()
    readableDatabase.query(TABLE, arrayOf(PEER_ID, SENT_TS), "$LABEL = ?", arrayOf(Label.PAD_PROTECTED.code.toString()), null, null, null).use { c ->
      while (c.moveToNext()) out += c.getLong(0) to c.getLong(1)
    }
    return out
  }

  /** (sent timestamp, outgoing) -> (label, status) for every row of one peer, for the badge cache. */
  fun labelsFor(peerId: Long): Map<Pair<Long, Boolean>, Pair<Label, Status>> {
    readableDatabase.query(
      TABLE,
      arrayOf(SENT_TS, OUTGOING, LABEL, STATUS),
      "$PEER_ID = ?",
      arrayOf(peerId.toString()),
      null,
      null,
      null
    ).use { c ->
      val out = HashMap<Pair<Long, Boolean>, Pair<Label, Status>>(c.count)
      while (c.moveToNext()) out[c.getLong(0) to (c.getInt(1) == 1)] = Label.of(c.getInt(2)) to Status.of(c.getInt(3))
      return out
    }
  }

  /**
   * Rows of pad-protected files that still need work: received and not opened (from the peer, or a
   * sent transcript of my other device: outgoing and PENDING), or sent here and not swapped.
   */
  fun fileWork(): List<Row> {
    readableDatabase.query(
      TABLE,
      COLUMNS,
      "$KIND = ? AND $LABEL = ? AND ($STATUS = ? OR ($OUTGOING = 1 AND $FILE_REF IS NOT NULL))",
      arrayOf(Kind.FILE.code.toString(), Label.PAD_PROTECTED.code.toString(), Status.PENDING.code.toString()),
      null,
      null,
      "$SENT_TS ASC"
    ).use { c ->
      val rows = ArrayList<Row>()
      while (c.moveToNext()) rows += readRow(c)
      return rows
    }
  }

  /** Every pad-protected (peer id, sent timestamp), a copy. For the archive filter ([VernamExport.archiveExclusion]). */
  fun padKeySnapshot(): Set<Pair<Long, Long>> {
    isPadProtected(0, 0)
    return padKeys?.toSet().orEmpty()
  }

  /** True when any pad-protected row exists: the export hooks skip all lookups otherwise. */
  fun hasAnyPadProtected(): Boolean {
    isPadProtected(0, 0)
    return padKeys?.isNotEmpty() == true
  }

  /**
   * Text rows whose envelope waits for the device to unlock: received from the peer, or a sent
   * transcript of my other device (outgoing, with its envelope; this phone's own unsent texts are
   * PENDING without one).
   */
  fun pendingIncoming(): List<Row> {
    readableDatabase.query(
      TABLE,
      COLUMNS,
      "$STATUS = ? AND $KIND = ? AND ($OUTGOING = 0 OR $ENVELOPE IS NOT NULL)",
      arrayOf(Status.PENDING.code.toString(), Kind.TEXT.code.toString()),
      null,
      null,
      "$SENT_TS ASC"
    ).use { c ->
      val rows = ArrayList<Row>()
      while (c.moveToNext()) rows += readRow(c)
      return rows
    }
  }

  private fun readRow(c: android.database.Cursor) = Row(
    peerId = c.getLong(0),
    sentTimestamp = c.getLong(1),
    outgoing = c.getInt(2) == 1,
    label = Label.of(c.getInt(3)),
    status = Status.of(c.getInt(4)),
    envelope = if (c.isNull(5)) null else c.getBlob(5),
    error = if (c.isNull(6)) null else c.getString(6),
    body = if (c.isNull(7)) null else c.getString(7),
    kind = Kind.of(c.getInt(8)),
    fileRef = if (c.isNull(9)) null else c.getString(9),
  )
}
