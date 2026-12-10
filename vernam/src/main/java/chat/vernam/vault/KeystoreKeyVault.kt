package chat.vernam.vault

import android.app.KeyguardManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyInfo
import android.security.keystore.KeyProperties
import chat.vernam.VernamStorage
import chat.vernam.ffi.KeyVault
import chat.vernam.ffi.VaultException
import chat.vernam.ffi.WrapKey
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.security.KeyStore
import java.security.ProviderException
import java.security.SecureRandom
import java.util.Properties
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec

/**
 * The `KeyVault` of SPEC-v0 2.3 over Android Keystore. One instance serves every pad.
 *
 * **Wrap keys.** The Rust core needs the 32 key bytes, and a Keystore key never leaves the
 * Keystore. So each wrap key is two parts:
 * - a non-exportable AES-256-GCM Keystore key under the alias `vernam.wrap.<id>`, made in StrongBox
 *   when the device has it (otherwise the TEE), with `setUnlockedDeviceRequired(true)`;
 * - a blob `no_backup/vernam/vault/<id>.wk` = `0x01 || iv[12] || AES-GCM(key bytes)[32 + 16 tag]`,
 *   with the AAD `"vernam-wrap-v1:" || id`.
 *
 * [destroy] deletes the Keystore key first. After that the blob cannot be opened, so deleting a
 * pad's history rests on Keystore key deletion, as the spec requires, and not on erasing flash.
 *
 * **Rollback resistance.** The public SDK cannot ask for a rollback-resistant key
 * (`setRollbackResistant` is not in the android-37 SDK). Keystore keys are not part of the app's
 * files, so a restore of the app's files cannot bring a deleted wrap key back. On devices whose
 * KeyMint stores keys in rollback-resistant storage, deletion is also final against a full-device
 * image; this class cannot request or verify that. [capabilities] reports what is known.
 *
 * **Counters.** [readCounter] and [advanceCounter] use [MonotonicCounters] over:
 * - [KeystoreUsageCounterStore] (Keystore usage counts, API 31+, when the probe passes), and
 * - [FileCounterStore] (always; the fallback, in `no_backup`, so no backup can roll it back).
 * The value read is the maximum of the two. [readCounter] never returns null.
 *
 * **Device lock.** Wrap keys need an unlocked device. While the device is locked, every state
 * write fails with `VaultException.Failed`. Callers must not encrypt or decrypt while
 * [isDeviceLocked] is true (queue the work until the user unlocks).
 *
 * The key bytes returned to Rust pass through Kotlin `ByteArray`s and UniFFI buffers, which are
 * not reliably wiped (vernam-ffi README, "Open issues"). Every method blocks: call it off the
 * UI thread. The methods are synchronized.
 */
class KeystoreKeyVault(context: Context) : KeyVault {

  enum class WrapKeySecurity { STRONGBOX, TEE, SOFTWARE, UNKNOWN }

  enum class CounterTier {
    /** Keystore usage counts plus the file store. */
    KEYSTORE_USAGE_COUNT,

    /** The file store only. */
    FILE_ONLY,
  }

  data class Capabilities(
    val wrapKeySecurity: WrapKeySecurity,
    val counterTier: CounterTier,
    /** `FEATURE_KEYSTORE_SINGLE_USE_KEY`: KeyMint has rollback-resistant key storage. */
    val deviceHasRollbackResistantStorage: Boolean,
    val unlockedDeviceRequired: Boolean,
  )

  private val app = context.applicationContext
  private val dir: File = VernamStorage.vaultDir(app)
  private val keyStore: KeyStore = KeyStore.getInstance(PROVIDER).apply { load(null) }
  private val random = SecureRandom()
  private val hasStrongBox = Build.VERSION.SDK_INT >= 28 &&
    app.packageManager.hasSystemFeature(PackageManager.FEATURE_STRONGBOX_KEYSTORE)
  private val fileCounters = FileCounterStore(File(dir, "counters"))
  private val usageCounters: KeystoreUsageCounterStore? =
    if (Build.VERSION.SDK_INT >= 31 && usageCounterWorks()) KeystoreUsageCounterStore(keyStore) else null
  private val counters = MonotonicCounters(listOfNotNull(usageCounters, fileCounters))

  @Volatile private var lastWrapKeySecurity = WrapKeySecurity.UNKNOWN

  fun capabilities(): Capabilities = Capabilities(
    wrapKeySecurity = lastWrapKeySecurity,
    counterTier = if (usageCounters != null) CounterTier.KEYSTORE_USAGE_COUNT else CounterTier.FILE_ONLY,
    deviceHasRollbackResistantStorage = Build.VERSION.SDK_INT >= 31 &&
      app.packageManager.hasSystemFeature(PackageManager.FEATURE_KEYSTORE_SINGLE_USE_KEY),
    unlockedDeviceRequired = Build.VERSION.SDK_INT >= 28,
  )

  fun isDeviceLocked(): Boolean {
    val km = app.getSystemService(KeyguardManager::class.java) ?: return false
    return km.isDeviceLocked
  }

  // ---- KeyVault ----

  @Synchronized
  override fun newWrapKey(): WrapKey = vault("newWrapKey") {
    val id = ByteArray(16).also(random::nextBytes).toHex()
    val alias = WRAP_PREFIX + id
    val blobFile = blobOf(id)
    try {
      val kek = generateWrapKek(alias)
      val material = ByteArray(32).also(random::nextBytes)
      val cipher = Cipher.getInstance(TRANSFORMATION)
      cipher.init(Cipher.ENCRYPT_MODE, kek)
      cipher.updateAAD(aadOf(id))
      val sealed = cipher.doFinal(material)
      val iv = cipher.iv
      check(iv.size == IV_LEN && sealed.size == SEALED_LEN) { "unexpected GCM output size" }
      writeAtomically(blobFile, byteArrayOf(BLOB_VERSION) + iv + sealed)
      WrapKey(id, material)
    } catch (e: Exception) {
      runCatching { deleteAlias(alias) }
      blobFile.delete()
      throw e
    }
  }

  @Synchronized
  override fun load(id: String): ByteArray? = vault("load") {
    if (!ID_RE.matches(id)) return@vault null
    val alias = WRAP_PREFIX + id
    val blobFile = blobOf(id)
    val kek = keyStore.getKey(alias, null) as? SecretKey
    if (kek == null) {
      // The key is destroyed; a leftover blob is unreadable. Tidy it.
      blobFile.delete()
      return@vault null
    }
    if (!blobFile.exists()) {
      // A newWrapKey or a destroy was interrupted. Nothing can use this key.
      deleteAlias(alias)
      return@vault null
    }
    val blob = blobFile.readBytes()
    if (blob.size != 1 + IV_LEN + SEALED_LEN || blob[0] != BLOB_VERSION) {
      throw IOException("wrap key blob $id is malformed")
    }
    val cipher = Cipher.getInstance(TRANSFORMATION)
    cipher.init(Cipher.DECRYPT_MODE, kek, GCMParameterSpec(128, blob, 1, IV_LEN))
    cipher.updateAAD(aadOf(id))
    cipher.doFinal(blob, 1 + IV_LEN, SEALED_LEN)
  }

  @Synchronized
  override fun destroy(id: String) = vault("destroy") {
    if (!ID_RE.matches(id)) return@vault
    val alias = WRAP_PREFIX + id
    deleteAlias(alias)
    if (keyStore.containsAlias(alias)) throw IOException("Keystore still holds wrap key $id")
    blobOf(id).delete()
    Unit
  }

  @Synchronized
  override fun readCounter(padId: ByteArray): ULong? = vault("readCounter") {
    counters.read(padHexOf(padId)).toULong()
  }

  @Synchronized
  override fun advanceCounter(padId: ByteArray, value: ULong) = vault("advanceCounter") {
    if (value > Long.MAX_VALUE.toULong()) throw IllegalArgumentException("counter value out of range")
    counters.advance(padHexOf(padId), value.toLong())
  }

  /**
   * Removes the counters of a pad after `VernamPad.shred()` or `PendingPad.discard()`, to free
   * the Keystore entry. Never call it for a live pad: its counter would restart at 0.
   */
  @Synchronized
  fun forgetPad(padId: ByteArray) = vault("forgetPad") {
    val hex = padHexOf(padId)
    usageCounters?.forget(hex)
    fileCounters.forget(hex)
  }

  // ---- internals ----

  private fun generateWrapKek(alias: String): SecretKey {
    fun spec(strongBox: Boolean): KeyGenParameterSpec {
      val b = KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
        .setKeySize(256)
        .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
        .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
        .setRandomizedEncryptionRequired(true)
      if (Build.VERSION.SDK_INT >= 28) {
        b.setUnlockedDeviceRequired(true)
        if (strongBox) b.setIsStrongBoxBacked(true)
      }
      return b.build()
    }

    val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, PROVIDER)
    val key = if (hasStrongBox) {
      try {
        gen.init(spec(strongBox = true))
        gen.generateKey()
      } catch (e: ProviderException) {
        // StrongBoxUnavailableException (API 28) is a ProviderException; any StrongBox refusal
        // falls back to the TEE.
        gen.init(spec(strongBox = false))
        gen.generateKey()
      }
    } else {
      gen.init(spec(strongBox = false))
      gen.generateKey()
    }
    if (lastWrapKeySecurity == WrapKeySecurity.UNKNOWN) lastWrapKeySecurity = securityOf(key)
    return key
  }

  private fun securityOf(key: SecretKey): WrapKeySecurity = runCatching {
    val info = SecretKeyFactory.getInstance(key.algorithm, PROVIDER).getKeySpec(key, KeyInfo::class.java) as KeyInfo
    if (Build.VERSION.SDK_INT >= 31) {
      when (info.securityLevel) {
        KeyProperties.SECURITY_LEVEL_STRONGBOX -> WrapKeySecurity.STRONGBOX
        KeyProperties.SECURITY_LEVEL_TRUSTED_ENVIRONMENT -> WrapKeySecurity.TEE
        KeyProperties.SECURITY_LEVEL_SOFTWARE -> WrapKeySecurity.SOFTWARE
        else -> WrapKeySecurity.UNKNOWN
      }
    } else {
      @Suppress("DEPRECATION")
      if (info.isInsideSecureHardware) WrapKeySecurity.TEE else WrapKeySecurity.SOFTWARE
    }
  }.getOrDefault(WrapKeySecurity.UNKNOWN)

  /** The usage-counter probe, cached per OS build in `vault/capabilities.properties`. */
  private fun usageCounterWorks(): Boolean {
    if (!app.packageManager.hasSystemFeature(PackageManager.FEATURE_KEYSTORE_LIMITED_USE_KEY)) return false
    val file = File(dir, "capabilities.properties")
    val props = Properties()
    if (file.exists()) runCatching { file.inputStream().use(props::load) }
    if (props.getProperty("fingerprint") == Build.FINGERPRINT) {
      return props.getProperty("usageCounter") == "true"
    }
    val works = KeystoreUsageCounterStore.probe(keyStore)
    props.setProperty("fingerprint", Build.FINGERPRINT)
    props.setProperty("usageCounter", works.toString())
    runCatching {
      val out = java.io.ByteArrayOutputStream()
      props.store(out, null)
      writeAtomically(file, out.toByteArray())
    }
    return works
  }

  private fun deleteAlias(alias: String) {
    if (keyStore.containsAlias(alias)) keyStore.deleteEntry(alias)
  }

  private fun blobOf(id: String) = File(dir, "$id.wk")

  private fun writeAtomically(target: File, bytes: ByteArray) {
    target.parentFile?.mkdirs()
    val tmp = File(target.parentFile, "${target.name}.tmp")
    FileOutputStream(tmp).use { out ->
      out.write(bytes)
      out.fd.sync()
    }
    if (!tmp.renameTo(target)) {
      tmp.delete()
      throw IOException("could not write ${target.name}")
    }
  }

  /** Runs [block]; any failure becomes `VaultException.Failed` without key material in it. */
  private inline fun <T> vault(op: String, block: () -> T): T {
    try {
      return block()
    } catch (e: VaultException) {
      throw e
    } catch (e: Exception) {
      throw VaultException.Failed("$op: ${e.javaClass.simpleName}: ${e.message}")
    }
  }

  companion object {
    const val PROVIDER = "AndroidKeyStore"
    private const val TRANSFORMATION = "AES/GCM/NoPadding"
    private const val WRAP_PREFIX = "vernam.wrap."
    private const val BLOB_VERSION: Byte = 1
    private const val IV_LEN = 12
    private const val SEALED_LEN = 32 + 16
    private val ID_RE = Regex("[0-9a-f]{32}")

    private fun aadOf(id: String) = "vernam-wrap-v1:$id".toByteArray(Charsets.US_ASCII)

    internal fun padHexOf(padId: ByteArray): String {
      require(padId.size == 16) { "pad id must be 16 bytes" }
      return padId.toHex()
    }

    private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it.toInt() and 0xff) }
  }
}
