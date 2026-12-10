package chat.vernam

import android.content.Context
import java.io.File

/**
 * Where Vernam keeps its files. Everything is under [Context.getNoBackupFilesDir], which Android
 * never copies into a cloud backup or a device-to-device transfer. The backup rules in
 * `res/xml/vernam_*` exclude the same paths a second time.
 *
 * Signal's own backups (`FullBackupExporter`, backup v2) export only Signal's database tables,
 * allow-listed preferences and key/value entries, avatars, stickers and attachments. They never
 * read this directory. Rule for later stages: keep pad material, pad state and vault data out
 * of Signal's database and `SignalStore`; a Vernam table in Signal's database would be exported
 * unless it is added to `FullBackupExporter.TABLE_CONTENT_BLOCKLIST`.
 */
object VernamStorage {
  private const val ROOT = "vernam"

  /** `no_backup/vernam`. */
  @JvmStatic
  fun root(context: Context): File = File(context.noBackupFilesDir, ROOT)

  /** One subdirectory per pad, passed as `dir` to `VernamPad.open` / `VernamPad.create`. */
  @JvmStatic
  fun padsDir(context: Context): File = File(root(context), "pads").also { it.mkdirs() }

  /** Encrypted wrap-key blobs and the fallback counters of [chat.vernam.vault.KeystoreKeyVault]. */
  @JvmStatic
  fun vaultDir(context: Context): File = File(root(context), "vault").also { it.mkdirs() }

  @Volatile
  private var tmpSwept = false

  /**
   * Short-lived work files of pad-protected attachments: the plaintext staged for `encryptFile`,
   * the `B_*` envelope, and the output of `decryptFile`. Each user deletes its files in a
   * `finally`. The first call in a process deletes what a killed process left behind (no file is
   * in use yet then).
   */
  @JvmStatic
  fun tmpDir(context: Context): File {
    val dir = File(root(context), "tmp")
    if (!tmpSwept) {
      synchronized(this) {
        if (!tmpSwept) {
          dir.listFiles()?.forEach { it.delete() }
          tmpSwept = true
        }
      }
    }
    return dir.also { it.mkdirs() }
  }
}
