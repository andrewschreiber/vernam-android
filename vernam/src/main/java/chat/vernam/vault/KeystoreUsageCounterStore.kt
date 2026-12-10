package chat.vernam.vault

import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyInfo
import android.security.keystore.KeyProperties
import androidx.annotation.RequiresApi
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.SecretKeyFactory

/**
 * A per-pad counter held by Android Keystore itself, outside the app's files (API 31+).
 *
 * The public SDK has no rollback-resistant counter and no `setRollbackResistant` (checked
 * against the android-37 `android.jar`, 2026-12-06). It does have limited-use keys
 * (`setMaxUsageCount`, `FEATURE_KEYSTORE_LIMITED_USE_KEY`): Keystore counts every use of such
 * a key and reports what is left in `KeyInfo.getRemainingUsageCount()`. So each pad gets one
 * AES key `vernam.ctr.<pad>` with a usage limit of [LIMIT]; the counter is
 * `LIMIT - remaining`, and raising it by n means using the key n times.
 *
 * The count lives in Keystore's database (or in secure hardware where KeyMint enforces it), not in
 * the app's data directory. A restore of the app's files therefore cannot lower it. Where the
 * device only tracks the count in software (the keystore2 daemon), a full-device image rollback
 * could still lower it. [KeystoreKeyVault] probes once per OS build that a use really lowers
 * the remaining count; if it does not, this store is not used.
 *
 * Cost: one Keystore AES operation per step. SPEC-v0 raises the counter by 1 per state write.
 */
@RequiresApi(Build.VERSION_CODES.S)
class KeystoreUsageCounterStore(private val keyStore: KeyStore) : CounterStore {

  @Synchronized
  override fun read(padHex: String): Long {
    val key = keyStore.getKey(aliasOf(padHex), null) as? SecretKey ?: return 0
    return LIMIT.toLong() - remainingOf(key)
  }

  @Synchronized
  override fun raiseTo(padHex: String, value: Long) {
    require(value <= LIMIT.toLong() - 1) { "counter above the Keystore usage limit" }
    val key = keyStore.getKey(aliasOf(padHex), null) as? SecretKey ?: generate(aliasOf(padHex), LIMIT)
    var current = LIMIT.toLong() - remainingOf(key)
    while (current < value) {
      use(key)
      current++
    }
  }

  @Synchronized
  fun forget(padHex: String) {
    val alias = aliasOf(padHex)
    if (keyStore.containsAlias(alias)) keyStore.deleteEntry(alias)
  }

  companion object {
    const val LIMIT = Int.MAX_VALUE
    private const val PREFIX = "vernam.ctr."
    private const val PROBE_ALIAS = "vernam.probe.ctr"

    fun aliasOf(padHex: String) = PREFIX + padHex

    /** True when a use of a limited-use key lowers its reported remaining count on this device. */
    fun probe(keyStore: KeyStore): Boolean {
      return try {
        if (keyStore.containsAlias(PROBE_ALIAS)) keyStore.deleteEntry(PROBE_ALIAS)
        val key = generate(PROBE_ALIAS, 3)
        val before = remainingOf(key)
        use(key)
        val after = remainingOf(keyStore.getKey(PROBE_ALIAS, null) as SecretKey)
        before == 3 && after == 2
      } catch (e: Exception) {
        false
      } finally {
        runCatching { if (keyStore.containsAlias(PROBE_ALIAS)) keyStore.deleteEntry(PROBE_ALIAS) }
      }
    }

    private fun generate(alias: String, limit: Int): SecretKey {
      val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KeystoreKeyVault.PROVIDER)
      gen.init(
        KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT)
          .setKeySize(128)
          .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
          .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
          .setMaxUsageCount(limit)
          .build()
      )
      return gen.generateKey()
    }

    private fun use(key: SecretKey) {
      val cipher = Cipher.getInstance("AES/GCM/NoPadding")
      cipher.init(Cipher.ENCRYPT_MODE, key)
      cipher.doFinal(ByteArray(0))
    }

    private fun remainingOf(key: SecretKey): Int {
      val info = SecretKeyFactory.getInstance(key.algorithm, KeystoreKeyVault.PROVIDER)
        .getKeySpec(key, KeyInfo::class.java) as KeyInfo
      return info.remainingUsageCount
    }
  }
}
