package chat.vernam.pad

import android.content.Context
import android.util.Log
import chat.vernam.VernamStorage
import chat.vernam.chat.VernamChats
import chat.vernam.ffi.PadException
import chat.vernam.ffi.VernamPad
import chat.vernam.vault.KeystoreKeyVault
import java.io.File
import java.security.SecureRandom

/**
 * Pad directories and the vernam-ffi install rule ("Install rule" in crates/vernam-ffi/README.md):
 * a transfer writes the pad files before the users compare the verify code, and the library does
 * not record the confirmation. So every new directory gets a sibling marker
 * `pads/<dir>.unconfirmed` before the transfer starts, and the marker is removed only after
 * `PendingPad.confirm()`. [shredUnconfirmed] shreds every directory that still has a marker
 * (a crash, a killed process, or an abandoned verify screen).
 *
 * The marker cannot live inside the directory: `VernamPad.create` refuses a non-empty directory.
 */
object PadDirs {
  private const val TAG = "VernamPadDirs"
  private const val MARK = ".unconfirmed"

  /**
   * Directories this process made and has not finished with (a transfer or a verify screen in
   * progress). [shredUnconfirmed] never touches them: a streaming receive writes into its
   * directory from the first chunk, before any pad state exists. A crash empties this set, so the
   * next process shreds what was left.
   */
  private val live: MutableSet<String> = java.util.Collections.synchronizedSet(HashSet())

  /** A fresh, empty, marked pad directory. Returns its name (the binding key in `VernamChats`). */
  @JvmStatic
  fun newUnconfirmed(context: Context): String {
    val root = VernamStorage.padsDir(context)
    val rnd = ByteArray(8).also { SecureRandom().nextBytes(it) }
    val name = "pad-" + PadBudgets.hex(rnd)
    live += name
    File(root, name + MARK).writeText("unconfirmed\n")
    File(root, name).mkdirs()
    return name
  }

  @JvmStatic
  fun dir(context: Context, name: String): File = File(VernamStorage.padsDir(context), name)

  /** After `confirm()`: the pad is now a real pad. */
  @JvmStatic
  fun markConfirmed(context: Context, name: String) {
    File(VernamStorage.padsDir(context), name + MARK).delete()
    live -= name
  }

  /**
   * Shreds every pad directory that was never confirmed. Call off the UI thread, with the device
   * unlocked (opening a pad needs the wrap keys). A directory whose pad cannot be opened because
   * the device is locked is left for the next call. A directory still in use in this process
   * (a running transfer) is skipped.
   */
  @JvmStatic
  fun shredUnconfirmed(context: Context, vault: KeystoreKeyVault) {
    val root = VernamStorage.padsDir(context)
    val marks = root.listFiles { f -> f.isFile && f.name.endsWith(MARK) } ?: return
    for (mark in marks) {
      val name = mark.name.removeSuffix(MARK)
      if (name in live) continue
      val dir = File(root, name)
      if (!dir.isDirectory || dir.list().isNullOrEmpty()) {
        dir.delete()
        mark.delete()
        continue
      }
      // A directory this process keeps open is a live pad, whatever its marker says.
      if (VernamChats.isOpen(name)) continue
      try {
        // Closed at once: an open pad holds the directory's exclusive lock until it is closed.
        VernamPad.open(dir.absolutePath, vault).use { pad ->
          val padId = pad.info().padId
          pad.shred()
          vault.forgetPad(padId)
        }
        dir.deleteRecursively()
        mark.delete()
        Log.i(TAG, "shredded an unconfirmed pad directory")
      } catch (e: PadException) {
        if (vault.isDeviceLocked()) return
        // Open in another handle (a transfer this process still holds): not ours to remove. The
        // next call tries again.
        if (e is PadException.PadBusy) {
          Log.w(TAG, "unconfirmed pad directory is busy; left for the next call")
          continue
        }
        // No usable state (the transfer died before the pad was complete): nothing to shred
        // through the library. The files hold only encrypted chunks under keys we may not have.
        Log.w(TAG, "unconfirmed pad did not open (${e.javaClass.simpleName}); removing its files")
        dir.deleteRecursively()
        mark.delete()
      }
    }
  }
}
