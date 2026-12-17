package chat.vernam.carrier

import com.squareup.wire.FieldEncoding
import com.squareup.wire.ProtoAdapter
import com.squareup.wire.ProtoReader
import okio.Buffer
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.whispersystems.signalservice.internal.push.AttachmentPointer
import org.whispersystems.signalservice.internal.push.DataMessage

/**
 * The SPEC-v0 section 3 carrier: how one VENV1 envelope rides inside a Signal `DataMessage`
 * (`~/git/vernam/docs/carrier-decision.md`).
 *
 * - The envelope is the `bytes` field [FIELD] (22094) of `DataMessage`. No `.proto` change: Wire
 *   keeps an unknown field in `unknownFields`, and official clients do the same and show the body.
 * - The body is the constant [STUB]. A Vernam message has no `bodyRanges`, `preview`, `contact`,
 *   `sticker` or attachments, and its quote has no text and no attachments.
 *
 * Pure functions over Wire messages, so the mapping is tested on the JVM
 * (`VernamCarrierTest`). The pad calls live in the app glue (`chat.vernam.chat`).
 */
object VernamCarrier {
  /** `DataMessage` field number of the envelope. */
  const val FIELD = 22094

  /** The body an official client shows for a Vernam message. */
  const val STUB = "🔒 Vernam message"

  /**
   * The Vernam form of [message]: [STUB] body, the envelope in field [FIELD], and every field
   * that could carry plaintext removed. The quote keeps only its target (`id`, author, type).
   * Other fields (timestamp, profile key, expire timer) stay.
   */
  fun wrap(message: DataMessage, envelope: ByteArray): DataMessage {
    require(envelope.isNotEmpty()) { "empty envelope" }
    val quote = message.quote?.let {
      DataMessage.Quote(id = it.id, authorAciBinary = it.authorAciBinary, text = "", type = it.type)
    }
    val builder = message.copy(
      body = STUB,
      bodyRanges = emptyList(),
      preview = emptyList(),
      contact = emptyList(),
      sticker = null,
      attachments = emptyList(),
      quote = quote,
      unknownFields = ByteString.EMPTY,
    ).newBuilder()
    copyUnknownFieldsExcept(message.unknownFields, FIELD, builder)
    builder.addUnknownField(FIELD, FieldEncoding.LENGTH_DELIMITED, envelope.toByteString())
    return builder.build()
  }

  /** VENV1 header offset of the length-bucket code (SPEC-v0 2.4: v, pad_tag, region, epoch, offset). */
  private const val BUCKET_OFFSET = 1 + 8 + 1 + 4 + 8

  /** SPEC-v0 2.5 bucket code of a control envelope. */
  private const val CONTROL_BUCKET: Byte = 0x40

  /**
   * True when [envelope]'s header says it is a control envelope (SPEC-v0 2.8). The header is not
   * authenticated before decryption, so use this only to decide how to wait for the unlock, never
   * to trust the content.
   */
  fun isControlEnvelope(envelope: ByteArray): Boolean =
    envelope.size > BUCKET_OFFSET && envelope[0] == 1.toByte() && envelope[BUCKET_OFFSET] == CONTROL_BUCKET

  /** What a received `DataMessage` carries. */
  sealed interface Found {
    /** No field [FIELD]: a normal Signal message. */
    data object None : Found

    /** Field [FIELD] occurs more than once, or with a wire type other than `bytes`: reject. */
    data object Malformed : Found

    /** Exactly one envelope. */
    class Envelope(val bytes: ByteArray) : Found
  }

  /** Reads field [FIELD] from [message]'s unknown fields. */
  fun unwrap(message: DataMessage): Found {
    val unknown = message.unknownFields
    if (unknown.size == 0) return Found.None
    var envelope: ByteArray? = null
    var count = 0
    var malformed = false
    try {
      val reader = ProtoReader(Buffer().write(unknown))
      reader.forEachTag { tag ->
        if (tag == FIELD) {
          count++
          if (reader.peekFieldEncoding() == FieldEncoding.LENGTH_DELIMITED) {
            envelope = ProtoAdapter.BYTES.decode(reader).toByteArray()
          } else {
            malformed = true
            reader.readUnknownField(tag)
          }
        } else {
          reader.readUnknownField(tag)
        }
      }
    } catch (e: Exception) {
      return if (count > 0) Found.Malformed else Found.None
    }
    val bytes = envelope
    return when {
      count == 0 -> Found.None
      count > 1 || malformed || bytes == null || bytes.isEmpty() -> Found.Malformed
      else -> Found.Envelope(bytes)
    }
  }

  /**
   * The received [message] with [body] in place of the stub (the plaintext, or a local notice
   * after a failure). Field [FIELD] is removed, and so is every field a Vernam message must not
   * carry in plaintext: a peer's fork never sets them, and a forged one must not show beside a
   * pad-protected body.
   */
  fun withBody(message: DataMessage, body: String): DataMessage {
    val quote = message.quote?.let {
      DataMessage.Quote(id = it.id, authorAciBinary = it.authorAciBinary, text = "", type = it.type)
    }
    val builder = message.copy(
      body = body,
      bodyRanges = emptyList(),
      preview = emptyList(),
      contact = emptyList(),
      sticker = null,
      attachments = emptyList(),
      quote = quote,
      unknownFields = ByteString.EMPTY,
    ).newBuilder()
    copyUnknownFieldsExcept(message.unknownFields, FIELD, builder)
    return builder.build()
  }

  // ---- pad-protected files (SPEC-v0 2.9, carrier decision 3: the `B_*` attachment carrier) ----

  /** Content type of the one attachment that carries a `B_*` envelope. */
  const val FILE_CONTENT_TYPE = "application/vnd.vernam.otp"

  /** File name of that attachment. The real name travels inside the encryption. */
  const val FILE_NAME = "vernam.bin"

  /** True for the carrier content type. A carrier is recognised by its content type alone. */
  fun isFileCarrier(contentType: String?): Boolean =
    contentType != null && contentType.trim().equals(FILE_CONTENT_TYPE, ignoreCase = true)

  /** What a received `DataMessage` carries as a file. */
  sealed interface FileFound {
    /** No carrier attachment. */
    data object None : FileFound

    /** A carrier next to other attachments, or two carriers: reject. */
    data object Malformed : FileFound

    /** Exactly one attachment, and it is a carrier. */
    class Carrier(val pointer: AttachmentPointer) : FileFound
  }

  /** Reads the carrier attachment of [message]. */
  fun fileCarrier(message: DataMessage): FileFound {
    val carriers = message.attachments.count { isFileCarrier(it.contentType) }
    return when {
      carriers == 0 -> FileFound.None
      carriers > 1 || message.attachments.size != 1 -> FileFound.Malformed
      else -> FileFound.Carrier(message.attachments[0])
    }
  }

  /**
   * The carrier pointer with only what a receiver needs to fetch it (carrier decision 3): the CDN
   * location, key, digest and size, the fixed content type and file name, and the upload time.
   * No `blurHash`, `width`, `height`, `caption`, `flags`, thumbnail, `incrementalMac`, waveform or
   * `clientUuid`.
   */
  fun carrierPointer(p: AttachmentPointer): AttachmentPointer = AttachmentPointer(
    cdnId = p.cdnId,
    cdnKey = p.cdnKey,
    cdnNumber = p.cdnNumber,
    key = p.key,
    size = p.size,
    digest = p.digest,
    contentType = FILE_CONTENT_TYPE,
    fileName = FILE_NAME,
    uploadTimestamp = p.uploadTimestamp,
  )

  /**
   * Sender: the Vernam form of a pad-protected file message. [message] must hold exactly one
   * attachment, the carrier; otherwise null (the send must fail). The body is [STUB], and every
   * field that could carry plaintext is removed, as in [wrap]. No field [FIELD].
   */
  fun wrapFile(message: DataMessage): DataMessage? {
    val carrier = (fileCarrier(message) as? FileFound.Carrier)?.pointer ?: return null
    return withFile(message, carrier, STUB)
  }

  /**
   * The received [message] reduced to the carrier [pointer] and [body] (a local notice until the
   * file opens). Field [FIELD] and every plaintext-capable field are removed.
   */
  fun withFile(message: DataMessage, pointer: AttachmentPointer, body: String): DataMessage =
    withBody(message, body).copy(attachments = listOf(carrierPointer(pointer)))

  /**
   * The largest text a pad message holds, in UTF-8 bytes: the largest text bucket (16,384) less the
   * 4-byte block length (vernam-otp `MAX_TEXT_LEN`). The core has no compression since 2026-12-16,
   * so a longer text gets `MessageTooLarge`. Send it as a pad-protected file instead.
   */
  const val TEXT_LIMIT = 16380

  /** True when [text] fits in one pad text message ([TEXT_LIMIT]). */
  @JvmStatic
  fun textFits(text: String): Boolean = text.toByteArray(Charsets.UTF_8).size <= TEXT_LIMIT

  /** The largest file a pad protects (SPEC-v0 2.9). Above it, files are Signal-only. */
  const val FILE_LIMIT = 16L * 1024 * 1024

  /**
   * The largest carrier a sender can make: the `B_*` block (a 4-byte length, the `VFM1` file
   * header of at most 6 + 255 + 255 bytes, and the file) rounded up to 64 KiB units, plus the
   * 33-byte envelope header and the 16-byte tag. A 16 MiB file takes 257 units (16,842,801 bytes).
   */
  const val CARRIER_LIMIT = 33L + 16L + 65536L * ((FILE_LIMIT + 4 + 516 + 65535) / 65536)

  /**
   * The content type to store for a decrypted file. The sender's value is not trusted: an empty
   * or malformed one, the carrier type itself, and Signal's internal `text/x-signal-*` types
   * (long text, which would be folded into the body) become `application/octet-stream`.
   */
  fun safeContentType(contentType: String): String {
    val t = contentType.trim().lowercase()
    val ok = Regex("^[a-z0-9][a-z0-9!#$&^_.+-]*/[a-z0-9][a-z0-9!#$&^_.+-]*$").matches(t)
    return if (!ok || isFileCarrier(t) || t.startsWith("text/x-signal")) "application/octet-stream" else t
  }

  /**
   * The display name to store for a decrypted file, or null. Only the last path segment, no
   * control characters, at most 255 characters. Never used as a path.
   */
  fun safeFileName(fileName: String): String? {
    val last = fileName.substringAfterLast('/').substringAfterLast('\\')
    val clean = last.filter { it >= ' ' && it != '\u007f' }.trim().take(255)
    return clean.takeIf { it.isNotEmpty() && it != "." && it != ".." }
  }

  private fun copyUnknownFieldsExcept(unknown: ByteString, skip: Int, builder: DataMessage.Builder) {
    if (unknown.size == 0) return
    val reader = ProtoReader(Buffer().write(unknown))
    reader.forEachTag { tag ->
      val encoding = reader.peekFieldEncoding()!!
      val value = encoding.rawProtoAdapter().decode(reader)
      if (tag != skip) builder.addUnknownField(tag, encoding, value)
    }
  }
}
