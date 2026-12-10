package chat.vernam.vault

import chat.vernam.ffi.KeyVault
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.security.GeneralSecurityException
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Seals the pad plaintext (opened and sent Vernam texts) that the app keeps for display, so it
 * lives outside Signal's database (STATUS gap 2, Android finding 4). AES-256-GCM, a random 96-bit
 * nonce per blob, and the caller's associated data (the store row) bound in.
 *
 * Blob: `0x01 || nonce(12) || ciphertext || tag(16)`.
 */
object TextSealer {
  private const val VERSION: Byte = 1
  private const val NONCE_LEN = 12
  private const val TAG_BITS = 128
  private val random = SecureRandom()

  fun seal(key: ByteArray, aad: ByteArray, text: String): ByteArray {
    require(key.size == 32) { "key must be 32 bytes" }
    val nonce = ByteArray(NONCE_LEN).also { random.nextBytes(it) }
    val cipher = Cipher.getInstance("AES/GCM/NoPadding")
    cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(TAG_BITS, nonce))
    cipher.updateAAD(aad)
    val ct = cipher.doFinal(text.toByteArray(Charsets.UTF_8))
    return byteArrayOf(VERSION) + nonce + ct
  }

  /** The text of [blob]. Throws [GeneralSecurityException] for a wrong key, row or a changed blob. */
  fun open(key: ByteArray, aad: ByteArray, blob: ByteArray): String {
    require(key.size == 32) { "key must be 32 bytes" }
    if (blob.size < 1 + NONCE_LEN + TAG_BITS / 8 || blob[0] != VERSION) throw GeneralSecurityException("not a text blob")
    val cipher = Cipher.getInstance("AES/GCM/NoPadding")
    cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(TAG_BITS, blob, 1, NONCE_LEN))
    cipher.updateAAD(aad)
    return cipher.doFinal(blob, 1 + NONCE_LEN, blob.size - 1 - NONCE_LEN).toString(Charsets.UTF_8)
  }
}

/**
 * The key of [TextSealer]: one wrap key from the [KeyVault] (Android Keystore, unlocked device
 * required), whose id is kept in [idFile]. Loaded once per process and kept in memory, as the open
 * pads are. [get] fails while the device is locked until the first load.
 *
 * When the vault reports the key gone (`load` returns null), the texts sealed under it cannot be
 * opened again; a new key is made so new texts still work.
 */
class TextKey(private val vault: KeyVault, private val idFile: File) {
  @Volatile
  private var cached: ByteArray? = null

  @Synchronized
  fun get(): ByteArray {
    cached?.let { return it }
    val id = idFile.takeIf { it.isFile }?.readText()?.trim()?.takeIf { it.isNotEmpty() }
    val key = id?.let { vault.load(it) } ?: run {
      if (id != null) android.util.Log.w("TextKey", "text key gone; texts sealed under it are lost")
      val wk = vault.newWrapKey()
      writeAtomically(idFile, wk.id)
      wk.key
    }
    require(key.size == 32) { "text key must be 32 bytes" }
    cached = key
    return key
  }

  private fun writeAtomically(target: File, text: String) {
    target.parentFile?.mkdirs()
    val tmp = File(target.parentFile, "${target.name}.tmp")
    FileOutputStream(tmp).use { out ->
      out.write(text.toByteArray(Charsets.US_ASCII))
      out.fd.sync()
    }
    if (!tmp.renameTo(target)) throw IOException("rename $tmp")
  }
}
