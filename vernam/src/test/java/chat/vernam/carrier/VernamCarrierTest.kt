package chat.vernam.carrier

import com.squareup.wire.FieldEncoding
import okio.ByteString.Companion.encodeUtf8
import okio.ByteString.Companion.toByteString
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.whispersystems.signalservice.internal.push.AttachmentPointer
import org.whispersystems.signalservice.internal.push.BodyRange
import org.whispersystems.signalservice.internal.push.DataMessage
import org.whispersystems.signalservice.internal.push.Preview

/**
 * The SPEC-v0 section 3 wire contract: the envelope survives a real encode/decode in field 22094,
 * and nothing that could carry plaintext leaves in a wrapped message.
 */
class VernamCarrierTest {

  private val envelope = ByteArray(31 + 256 + 16) { it.toByte() }

  private fun plain() = DataMessage(
    body = "secret text",
    timestamp = 1234L,
    expireTimer = 60,
    profileKey = ByteArray(32) { 7 }.toByteString(),
    bodyRanges = listOf(BodyRange(start = 0, length = 6, style = BodyRange.Style.BOLD)),
    preview = listOf(Preview(url = "https://example.com/secret", title = "secret title")),
    contact = listOf(DataMessage.Contact()),
    sticker = DataMessage.Sticker(packId = ByteArray(16).toByteString(), stickerId = 1),
    attachments = listOf(AttachmentPointer(contentType = "image/jpeg", fileName = "secret.jpg")),
    quote = DataMessage.Quote(
      id = 99L,
      authorAciBinary = ByteArray(16) { 1 }.toByteString(),
      text = "quoted secret",
      attachments = listOf(DataMessage.Quote.QuotedAttachment(contentType = "image/jpeg", fileName = "q.jpg")),
      bodyRanges = listOf(BodyRange(start = 0, length = 3, style = BodyRange.Style.ITALIC)),
      type = DataMessage.Quote.Type.NORMAL,
    ),
  )

  @Test
  fun `wrap then wire round trip carries the envelope and no plaintext`() {
    val wire = DataMessage.ADAPTER.encode(VernamCarrier.wrap(plain(), envelope))
    val decoded = DataMessage.ADAPTER.decode(wire)

    assertEquals(VernamCarrier.STUB, decoded.body)
    assertTrue(decoded.bodyRanges.isEmpty())
    assertTrue(decoded.preview.isEmpty())
    assertTrue(decoded.contact.isEmpty())
    assertNull(decoded.sticker)
    assertTrue(decoded.attachments.isEmpty())
    assertEquals(99L, decoded.quote!!.id)
    assertEquals("", decoded.quote!!.text)
    assertTrue(decoded.quote!!.attachments.isEmpty())
    assertTrue(decoded.quote!!.bodyRanges.isEmpty())
    assertEquals(1234L, decoded.timestamp)
    assertEquals(60, decoded.expireTimer)
    assertNull(decoded.requiredProtocolVersion)
    assertTrue("plaintext on the wire", !String(wire, Charsets.ISO_8859_1).contains("secret"))

    val found = VernamCarrier.unwrap(decoded)
    assertTrue(found is VernamCarrier.Found.Envelope)
    assertArrayEquals(envelope, (found as VernamCarrier.Found.Envelope).bytes)

    val opened = VernamCarrier.withBody(decoded, "secret text")
    assertEquals("secret text", opened.body)
    assertSame(VernamCarrier.Found.None, VernamCarrier.unwrap(opened))
  }

  @Test
  fun `a plain message has no envelope and other unknown fields survive`() {
    val other = plain().newBuilder()
      .addUnknownField(500, FieldEncoding.LENGTH_DELIMITED, "keep".encodeUtf8())
      .build()
    assertSame(VernamCarrier.Found.None, VernamCarrier.unwrap(plain()))
    assertSame(VernamCarrier.Found.None, VernamCarrier.unwrap(other))

    val wrapped = DataMessage.ADAPTER.decode(DataMessage.ADAPTER.encode(VernamCarrier.wrap(other, envelope)))
    val opened = VernamCarrier.withBody(wrapped, "x")
    assertEquals(other.unknownFields, opened.unknownFields)
  }

  @Test
  fun `two envelopes or a wrong wire type are malformed`() {
    val twice = VernamCarrier.wrap(plain(), envelope).newBuilder()
      .addUnknownField(VernamCarrier.FIELD, FieldEncoding.LENGTH_DELIMITED, envelope.toByteString())
      .build()
    assertSame(VernamCarrier.Found.Malformed, VernamCarrier.unwrap(DataMessage.ADAPTER.decode(twice.encode())))

    val varint = plain().newBuilder()
      .addUnknownField(VernamCarrier.FIELD, FieldEncoding.VARINT, 5L)
      .build()
    assertSame(VernamCarrier.Found.Malformed, VernamCarrier.unwrap(DataMessage.ADAPTER.decode(varint.encode())))
  }

  @Test
  fun `a pad file goes as one bare carrier attachment with the stub`() {
    val carrier = AttachmentPointer(
      cdnKey = "k", cdnNumber = 3, key = ByteArray(64).toByteString(), size = 1234, digest = ByteArray(32).toByteString(),
      contentType = VernamCarrier.FILE_CONTENT_TYPE, fileName = VernamCarrier.FILE_NAME, uploadTimestamp = 9L,
      blurHash = "secret-hash", width = 640, height = 480, caption = "secret caption", flags = 1,
      clientUuid = ByteArray(16).toByteString(), thumbnail = "secret-thumb".encodeUtf8(),
    )
    val message = plain().copy(attachments = listOf(carrier))
    val wire = DataMessage.ADAPTER.encode(VernamCarrier.wrapFile(message)!!)
    val decoded = DataMessage.ADAPTER.decode(wire)

    assertEquals(VernamCarrier.STUB, decoded.body)
    assertSame(VernamCarrier.Found.None, VernamCarrier.unwrap(decoded))
    assertTrue("plaintext on the wire", !String(wire, Charsets.ISO_8859_1).contains("secret"))
    val p = (VernamCarrier.fileCarrier(decoded) as VernamCarrier.FileFound.Carrier).pointer
    assertEquals(AttachmentPointer(cdnKey = "k", cdnNumber = 3, key = carrier.key, size = 1234, digest = carrier.digest,
      contentType = VernamCarrier.FILE_CONTENT_TYPE, fileName = VernamCarrier.FILE_NAME, uploadTimestamp = 9L), p)

    // The send fails unless the carrier is the only attachment.
    assertNull(VernamCarrier.wrapFile(plain()))
    assertNull(VernamCarrier.wrapFile(message.copy(attachments = listOf(carrier, AttachmentPointer(contentType = "image/jpeg")))))
    assertSame(VernamCarrier.FileFound.Malformed, VernamCarrier.fileCarrier(message.copy(attachments = listOf(carrier, carrier))))
    assertSame(VernamCarrier.FileFound.None, VernamCarrier.fileCarrier(plain()))
  }

  @Test
  fun `a decrypted file's type and name from the peer are cleaned`() {
    assertEquals("image/jpeg", VernamCarrier.safeContentType(" Image/JPEG "))
    assertEquals("application/octet-stream", VernamCarrier.safeContentType(""))
    assertEquals("application/octet-stream", VernamCarrier.safeContentType("text/x-signal-plain"))
    assertEquals("application/octet-stream", VernamCarrier.safeContentType(VernamCarrier.FILE_CONTENT_TYPE))
    assertEquals("application/octet-stream", VernamCarrier.safeContentType("image/jpeg; x=../../a"))
    assertEquals("report.pdf", VernamCarrier.safeFileName("../../shared_prefs/report.pdf"))
    assertEquals("a.txt", VernamCarrier.safeFileName("C:\\x\\a\u0000.txt"))
    assertNull(VernamCarrier.safeFileName(".."))
    assertNull(VernamCarrier.safeFileName(""))
  }

  @Test
  fun `control envelopes are told apart by the SPEC-v0 2_4 bucket byte`() {
    // v=1, pad_tag[8], region, epoch u32, offset u64, then the bucket code at byte 22.
    val control = ByteArray(31 + 64 + 16).also { it[0] = 1; it[22] = 0x40 }
    val text = ByteArray(31 + 256 + 16).also { it[0] = 1; it[22] = 0 }
    assertTrue(VernamCarrier.isControlEnvelope(control))
    assertEquals(false, VernamCarrier.isControlEnvelope(text))
    assertEquals(false, VernamCarrier.isControlEnvelope(ByteArray(22)))
  }

  /** Regression: a 16 MiB file with a long name made a 257-unit carrier above the old limit. */
  @Test
  fun carrierLimitHoldsTheLargestLegalCarrier() {
    assertEquals(16_842_801L, VernamCarrier.CARRIER_LIMIT)
  }

  @Test
  fun textLimitCountsUtf8Bytes() {
    assertTrue(VernamCarrier.textFits("a".repeat(16_380)))
    assertTrue(!VernamCarrier.textFits("a".repeat(16_381)))
    // A 3-byte character: 5,460 of them are 16,380 bytes, one more is over.
    assertTrue(VernamCarrier.textFits("\u20ac".repeat(5_460)))
    assertTrue(!VernamCarrier.textFits("\u20ac".repeat(5_461)))
  }
}
