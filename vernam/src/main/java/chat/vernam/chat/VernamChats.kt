package chat.vernam.chat

import android.content.Context
import android.util.Log
import chat.vernam.VernamStorage
import chat.vernam.ffi.PadException
import chat.vernam.ffi.VernamPad
import chat.vernam.pad.PadBudgets
import chat.vernam.vault.KeystoreKeyVault
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.Properties
import java.util.concurrent.ConcurrentHashMap

/**
 * Which chat uses which pad. A pad belongs to one peer: the 1:1 chat with that peer's ACI.
 *
 * The binding is a small file, `no_backup/vernam/chats.properties` (peer ACI -> pad directory
 * name under [VernamStorage.padsDir]). [PadTransfers.Pending.confirm] calls [bind] after
 * `PendingPad.confirm()`. Nothing unbinds: a retired pad stays bound ([PadState.Retired]).
 *
 * [padFor] keeps one open [VernamPad] per directory for the process: opening reads and checks the
 * state file, and the object is thread-safe. The core also takes an exclusive OS lock on the
 * directory (`pad.lock`) for the life of each open pad, so a second open of the same directory
 * fails at once ([isBusy]). Every open of a bound pad therefore goes through [padFor] (one open per
 * directory, serialised per directory), and a pad opened elsewhere for a bound directory is handed
 * over with [adopt].
 */
object VernamChats {
  private const val TAG = "VernamChats"
  private const val FILE = "chats.properties"
  private const val STOPPED_FILE = "stopped.properties"

  @Volatile
  private var vaultInstance: KeystoreKeyVault? = null
  /** Guarded by `this`. */
  private val openPads = HashMap<String, VernamPad>()

  /** One lock object per pad directory: [padFor] opens a directory under its lock only. */
  private val openLocks = ConcurrentHashMap<String, Any>()

  /** The stored reason of a pad that was busy (open in another handle). Retry later. */
  const val BUSY_REASON = "pad in use; retry"

  /**
   * True when [e], from `VernamPad.open` or `VernamPad.create`, means the directory is already
   * open in another handle (the core's exclusive `pad.lock`). Not a broken pad: retry once that
   * handle is closed. vernam-otp reports it as `Error::Io` with this text (vernam-otp `store.rs`).
   */
  @JvmStatic
  fun isBusy(e: PadException): Boolean = e is PadException.Io && e.reason.contains("already open in another handle")

  /** What [padFor] found for a peer. */
  sealed interface PadState {
    /** No pad is bound to this peer: a plain Signal chat. */
    data object None : PadState

    /** A pad is bound but retired: a plain Signal chat again, labelled Signal-only. */
    data object Retired : PadState

    /** A live pad. */
    class Active(val pad: VernamPad, val padTag: ByteArray) : PadState

    /**
     * A pad is bound but cannot be used now: the device is locked (the wrap keys need an unlocked
     * device), or the pad failed to open. Callers fail closed: never send plaintext instead.
     */
    class Unavailable(val locked: Boolean, val reason: String, val busy: Boolean = false) : PadState
  }

  /** The process-wide [KeystoreKeyVault]. Call off the UI thread. */
  @JvmStatic
  fun vault(context: Context): KeystoreKeyVault {
    vaultInstance?.let { return it }
    synchronized(this) {
      return vaultInstance ?: KeystoreKeyVault(context.applicationContext).also { vaultInstance = it }
    }
  }

  @JvmStatic
  @Synchronized
  fun bind(context: Context, peerAci: String, padDirName: String) {
    require(padDirName.isNotEmpty() && !padDirName.contains('/') && padDirName != "." && padDirName != "..")
    val props = load(context)
    props.setProperty(peerAci, padDirName)
    save(context, props)
  }

  /** True when a pad (live, retired or unavailable) is bound to [peerAci]. */
  @JvmStatic
  @Synchronized
  fun isBound(context: Context, peerAci: String): Boolean = load(context).getProperty(peerAci) != null

  /** Every binding: peer ACI -> pad directory name (live, retired or unavailable pads). */
  @JvmStatic
  @Synchronized
  fun boundPeers(context: Context): Map<String, String> {
    val props = load(context)
    return props.stringPropertyNames().associateWith { props.getProperty(it) }
  }

  /**
   * Pad directories whose copy stopped sending after a rollback (SPEC-v0 2.8 burn). The core keeps
   * `burned` in the pad state but reports only `rollbackDetected`, and only while the pad stays
   * open, so the mark is stored: `no_backup/vernam/stopped.properties` (pad directory name ->
   * `1`). A new pad gets a new directory, so it starts clear. Loaded on first use.
   */
  @Volatile
  private var stoppedDirs: MutableSet<String>? = null

  private fun stoppedDirs(context: Context): MutableSet<String> {
    stoppedDirs?.let { return it }
    synchronized(this) {
      stoppedDirs?.let { return it }
      val set: MutableSet<String> = ConcurrentHashMap.newKeySet()
      try {
        val f = File(VernamStorage.root(context), STOPPED_FILE)
        if (f.isFile) f.inputStream().use { Properties().apply { load(it) }.stringPropertyNames().forEach(set::add) }
      } catch (e: IOException) {
        Log.w(TAG, "stopped marks unreadable: ${e.javaClass.simpleName}")
      }
      stoppedDirs = set
      return set
    }
  }

  @Synchronized
  private fun saveStopped(context: Context, set: Set<String>) {
    val props = Properties()
    set.forEach { props.setProperty(it, "1") }
    val f = File(VernamStorage.root(context), STOPPED_FILE)
    f.parentFile?.mkdirs()
    val tmp = File(f.parentFile, "$STOPPED_FILE.tmp")
    try {
      FileOutputStream(tmp).use { out ->
        props.store(out, null)
        out.fd.sync()
      }
      if (!tmp.renameTo(f)) throw IOException("rename $tmp")
    } catch (e: IOException) {
      // Kept in memory: this process still shows it; the next one finds the burn again only
      // while the core reports the rollback.
      Log.w(TAG, "stopped mark not stored: ${e.javaClass.simpleName}")
    }
  }

  /**
   * True when the pad bound to [peerAci] is known to have stopped sending on this device. Reads
   * only the cached binding and the stored marks: cheap enough for the main thread after the
   * first call.
   */
  @JvmStatic
  fun knownStopped(context: Context, peerAci: String): Boolean {
    val dirName = synchronized(this) { load(context).getProperty(peerAci) } ?: return false
    return dirName in stoppedDirs(context)
  }

  /**
   * Checks [pad] (bound to [peerAci]) for a burned copy now and records the answer. Call after a
   * control reported a rollback, or a send failed with `PadExhausted`. Off the UI thread.
   */
  @JvmStatic
  fun checkStopped(context: Context, peerAci: String, pad: VernamPad): Boolean {
    val dirName = synchronized(this) { load(context).getProperty(peerAci) } ?: return false
    return record(context, dirName, pad)
  }

  /**
   * A copy is stopped when the core reported a rollback in this session and every lane it sends
   * from is spent ([PadBudgets.stoppedSending]), or when it was marked so before. A linked device
   * whose share was revoked or released has no live entry left: it is not burned, only unlinked,
   * so it is never marked. A mark is never cleared: the core never revives a burned copy.
   */
  private fun record(context: Context, dirName: String, pad: VernamPad): Boolean {
    val set = stoppedDirs(context)
    if (dirName in set) return true
    val stopped = try {
      val info = pad.info()
      PadBudgets.stoppedSending(info.rollbackDetected, pad.budget()) &&
        (info.device == 0u || pad.deviceInfo().assignments.any { it.ownParty && it.device == info.device && !it.revoked })
    } catch (e: PadException) {
      Log.w(TAG, "budget failed: ${e.javaClass.simpleName}")
      return false
    }
    if (stopped && set.add(dirName)) {
      Log.w(TAG, "pad copy stopped sending (rollback burn)")
      saveStopped(context, set)
    }
    return stopped
  }

  /**
   * The pad of the chat with [peerAci]. Blocks: call it off the UI thread.
   *
   * The open is atomic per directory: two callers never both open it (the second would fail on
   * the core's directory lock). A pad that is open in another handle (a transfer, an unconfirmed
   * shred) gives [PadState.Unavailable] with `busy` set and [BUSY_REASON]: retry later.
   */
  @JvmStatic
  fun padFor(context: Context, peerAci: String): PadState {
    val dirName = synchronized(this) { load(context).getProperty(peerAci) } ?: return PadState.None
    val vault = vault(context)
    val pad = synchronized(this) { openPads[dirName] } ?: synchronized(openLocks.getOrPut(dirName) { Any() }) {
      synchronized(this) { openPads[dirName] } ?: run {
        if (vault.isDeviceLocked()) return PadState.Unavailable(locked = true, reason = "device locked")
        val dir = File(VernamStorage.padsDir(context), dirName)
        val opened = try {
          VernamPad.open(dir.absolutePath, vault)
        } catch (e: PadException) {
          if (isBusy(e)) {
            Log.w(TAG, "open failed: pad directory busy")
            return PadState.Unavailable(locked = false, reason = BUSY_REASON, busy = true)
          }
          Log.w(TAG, "open failed: ${e.javaClass.simpleName}")
          return PadState.Unavailable(locked = vault.isDeviceLocked(), reason = e.javaClass.simpleName)
        }
        // Kept before anything else can throw: a dropped handle would hold the lock until GC.
        synchronized(this) { openPads[dirName] = opened }
        record(context, dirName, opened)
        opened
      }
    }
    return try {
      val info = pad.info()
      if (info.retired) PadState.Retired else PadState.Active(pad, info.padTag)
    } catch (e: PadException) {
      PadState.Unavailable(locked = vault.isDeviceLocked(), reason = e.javaClass.simpleName)
    }
  }

  /**
   * Hands [pad], opened outside [padFor] for pad directory [dirName] (`PendingPad.confirm()`), to
   * [padFor]. It holds the directory lock, so [padFor] could not open the directory again while it
   * lives. A handle already kept for [dirName] is closed and replaced.
   */
  @JvmStatic
  fun adopt(dirName: String, pad: VernamPad) {
    val old = synchronized(openLocks.getOrPut(dirName) { Any() }) {
      synchronized(this) { openPads.put(dirName, pad) }
    }
    if (old != null && old !== pad) old.close()
  }

  /** True when this process keeps [dirName] open ([padFor] or [adopt]). */
  @JvmStatic
  fun isOpen(dirName: String): Boolean = synchronized(this) { dirName in openPads }

  private fun file(context: Context) = File(VernamStorage.root(context), FILE)

  /** The last read or written binding file. This process is its only writer. */
  @Volatile
  private var cached: Properties? = null

  private fun load(context: Context): Properties {
    cached?.let { return Properties().apply { putAll(it) } }
    val props = Properties()
    val f = file(context)
    if (f.isFile) f.inputStream().use { props.load(it) }
    cached = Properties().apply { putAll(props) }
    return props
  }

  private fun save(context: Context, props: Properties) {
    val f = file(context)
    f.parentFile?.mkdirs()
    val tmp = File(f.parentFile, "$FILE.tmp")
    FileOutputStream(tmp).use { out ->
      props.store(out, null)
      out.fd.sync()
    }
    if (!tmp.renameTo(f)) throw IOException("rename $tmp")
    cached = Properties().apply { putAll(props) }
  }
}
