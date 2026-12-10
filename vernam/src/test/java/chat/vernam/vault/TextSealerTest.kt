package chat.vernam.vault

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.fail
import org.junit.Test
import java.security.GeneralSecurityException

/**
 * The sealed pad-text store: a blob opens only with its key and its own row (associated data),
 * and a changed byte is refused rather than shown.
 */
class TextSealerTest {
  private val key = ByteArray(32) { it.toByte() }
  private val row = "vernam-text-v1:7".toByteArray()

  @Test
  fun roundTripAndBinding() {
    val text = "meet at 9 — ünïcødé 🔒"
    val blob = TextSealer.seal(key, row, text)
    assertEquals(text, TextSealer.open(key, row, blob))
    assertNotEquals(text, String(blob, Charsets.UTF_8))

    refused { TextSealer.open(key, "vernam-text-v1:8".toByteArray(), blob) }
    refused { TextSealer.open(ByteArray(32), row, blob) }
    refused { TextSealer.open(key, row, blob.copyOf().also { it[it.size - 1] = (it[it.size - 1].toInt() xor 1).toByte() }) }
    refused { TextSealer.open(key, row, blob.copyOf(10)) }
  }

  private fun refused(block: () -> Unit) {
    try {
      block()
      fail("opened")
    } catch (_: GeneralSecurityException) {
    }
  }
}
