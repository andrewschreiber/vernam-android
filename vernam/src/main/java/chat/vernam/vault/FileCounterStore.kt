package chat.vernam.vault

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.util.zip.CRC32

/**
 * The fallback counter store: one small file per pad under `no_backup/vernam/vault/counters`.
 *
 * What it protects against: a backup restore or a device-to-device transfer, because the
 * directory is never backed up. What it does not protect against: anyone who can write the
 * app's private files (root, a forensic image written back). On a device without a Keystore
 * usage counter this is the only store, and SPEC-v0's counter check then rests on it alone.
 *
 * Format: "VCTR" || u64 big-endian value || u32 CRC32 of the first 12 bytes. A file that fails
 * the check is an error, not 0: returning 0 would let a rollback pass unnoticed.
 */
class FileCounterStore(private val dir: File) : CounterStore {

  @Synchronized
  override fun read(padHex: String): Long {
    val file = fileOf(padHex)
    if (!file.exists()) return 0
    val bytes = file.readBytes()
    if (bytes.size != SIZE) throw IOException("counter file ${file.name} has ${bytes.size} bytes")
    val buf = ByteBuffer.wrap(bytes)
    val magic = ByteArray(4).also { buf.get(it) }
    val value = buf.getLong()
    val crc = buf.getInt().toLong() and 0xffffffffL
    if (!magic.contentEquals(MAGIC) || crc != crcOf(bytes, 12)) {
      throw IOException("counter file ${file.name} is corrupt")
    }
    return value
  }

  @Synchronized
  override fun raiseTo(padHex: String, value: Long) {
    if (value <= read(padHex)) return
    val bytes = ByteBuffer.allocate(SIZE).put(MAGIC).putLong(value).array()
    ByteBuffer.wrap(bytes).putInt(12, crcOf(bytes, 12).toInt())
    dir.mkdirs()
    val target = fileOf(padHex)
    val tmp = File(dir, "${target.name}.tmp")
    FileOutputStream(tmp).use { out ->
      out.write(bytes)
      out.fd.sync()
    }
    if (!tmp.renameTo(target)) {
      tmp.delete()
      throw IOException("could not replace counter file ${target.name}")
    }
  }

  @Synchronized
  fun forget(padHex: String) {
    fileOf(padHex).delete()
  }

  private fun fileOf(padHex: String): File = File(dir, "$padHex.ctr")

  private companion object {
    val MAGIC = byteArrayOf('V'.code.toByte(), 'C'.code.toByte(), 'T'.code.toByte(), 'R'.code.toByte())
    const val SIZE = 16

    fun crcOf(bytes: ByteArray, len: Int): Long = CRC32().apply { update(bytes, 0, len) }.value
  }
}
