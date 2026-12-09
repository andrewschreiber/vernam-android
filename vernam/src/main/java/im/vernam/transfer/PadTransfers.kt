package im.vernam.transfer

import android.content.Context
import im.vernam.chat.VernamChats
import im.vernam.ffi.IncomingPad
import im.vernam.ffi.PadSetup
import im.vernam.ffi.PadSource
import im.vernam.ffi.PendingPad
import im.vernam.ffi.ReceiverPairing
import im.vernam.ffi.TransferException
import im.vernam.ffi.TransferListener
import im.vernam.ffi.TransferObserver
import im.vernam.ffi.TransferOptions
import im.vernam.ffi.TransferProgress
import im.vernam.ffi.VerifyCode
import im.vernam.ffi.VernamPad
import im.vernam.ffi.generatePairingCode
import im.vernam.ffi.readCourierObserved
import im.vernam.ffi.sendDeviceCode
import im.vernam.ffi.sendDeviceQr
import im.vernam.ffi.sendPadCode
import im.vernam.ffi.sendPadQr
import im.vernam.ffi.wifiHint
import im.vernam.ffi.writeCourier
import im.vernam.ffi.writeDeviceCourier
import im.vernam.pad.PadDirs
import java.io.File

/**
 * The four SPEC-v0 5 transfer modes over vernam-ffi, with the pad-directory bookkeeping of
 * [PadDirs]. A receiver streams the pad to disk (memory stays about two 1 MiB chunks; the default
 * `maxPadLen` is 8 GiB) and refuses it before the first byte is stored when the phone lacks room
 * ([NotEnoughSpace]). The sender still holds the whole [PadSource] in memory (STATUS gap 8). Every call blocks: run it on a background thread. Every success is a [Pending]:
 * the pad files exist but the pad is not usable until both users compare the verify code and
 * [Pending.confirm] runs. [Pending.discard] (or a crash, then [PadDirs.shredUnconfirmed]) shreds it.
 *
 * Identities are the two 33-byte Signal ACI identity keys (`0x05 || key`). The receiver refuses
 * a pad whose metadata names other identities (vernam-ffi spec note 2).
 */
object PadTransfers {

  class Identities(val mine: ByteArray, val peer: ByteArray)

  /** A transferred pad waiting for the verify-code compare. */
  class Pending(private val context: Context, val pending: PendingPad, val dirName: String, private val peerAci: String) {
    val words: List<String> get() = pending.verify().words
    val digits: String get() = pending.verify().digits

    /** The users said the codes match: make the pad live and bind it to the chat. */
    fun confirm(): VernamPad {
      val pad = pending.confirm()
      PadDirs.markConfirmed(context, dirName)
      VernamChats.bind(context, peerAci, dirName)
      return pad
    }

    /** The codes differ, a side failed, or the user gave up: shred it. */
    fun discard() {
      try {
        pending.discard()
      } finally {
        PadDirs.dir(context, dirName).deleteRecursively()
        PadDirs.markConfirmed(context, dirName)
      }
    }
  }

  private fun setup(context: Context, dirName: String, ids: Identities) =
    PadSetup(PadDirs.dir(context, dirName).absolutePath, ids.mine, ids.peer)

  /** The receiver refused a pad because the phone lacks room for it. Nothing was stored. */
  class NotEnoughSpace(val need: Long, val free: Long) : Exception("pad of $need bytes, $free free")

  /** Room kept free beside a received pad, for the app and the system. */
  private const val SPACE_MARGIN = 256L * 1024 * 1024

  /**
   * The receiver's [TransferObserver]: the pad streams into its directory one chunk at a time
   * (vernam-ffi since core c52e4a2), so the size check runs in [onHeader], before any pad byte is
   * stored, against the free space of the pad directory.
   */
  private class Observer(private val dir: File, private val progress: TransferProgress) : TransferObserver {
    @Volatile var refused: NotEnoughSpace? = null

    override fun onHeader(pad: IncomingPad): Boolean {
      val need = pad.totalLen.toLong()
      val free = (dir.takeIf { it.exists() } ?: dir.parentFile ?: dir).usableSpace
      if (need < 0 || need + SPACE_MARGIN > free) {
        refused = NotEnoughSpace(need, free)
        return false
      }
      return true
    }

    override fun onProgress(done: ULong, total: ULong): Boolean = progress.onProgress(done, total)
  }

  /** Runs one observed receive; a refusal for space surfaces as [NotEnoughSpace]. */
  private fun observed(context: Context, dirName: String, progress: TransferProgress, block: (TransferObserver) -> PendingPad): PendingPad {
    val observer = Observer(PadDirs.dir(context, dirName), progress)
    return guarded(context, dirName) {
      try {
        block(observer)
      } catch (e: TransferException.Cancelled) {
        throw observer.refused ?: e
      }
    }
  }

  private fun <T> guarded(context: Context, dirName: String, block: () -> T): T {
    try {
      return block()
    } catch (e: Exception) {
      // The FFI shreds a sender's local pad on failure; a receiver wrote nothing usable.
      PadDirs.dir(context, dirName).deleteRecursively()
      PadDirs.markConfirmed(context, dirName)
      throw e
    }
  }

  /**
   * The receiver side over TCP (QR or code). Binds `0.0.0.0:0` at once, so [hints] and
   * [qrText] are ready to show. [hotspot], when given, is put in the QR as a Wi-Fi hint.
   */
  class Receiver(private val context: Context, private val ids: Identities, private val peerAci: String, hotspot: LocalNet.Hotspot?) {
    private val listener: TransferListener = TransferListener.bind("0.0.0.0:0")
    val port: Int = listener.port().toInt()
    val hints: List<String> = LocalNet.hints(port)
    val wifi: Pair<String, String>? = hotspot?.let { it.ssid to it.passphrase }
    private val pairing: ReceiverPairing = ReceiverPairing(listOfNotNull(hotspot?.let { wifiHint(it.ssid, it.passphrase) }) + hints)

    /** The QR text. It holds the pairing secret: show it, never log it. */
    val qrText: String get() = pairing.qrText()

    /** The 10-digit code for code mode, shown here and typed on the sender. One attempt each. */
    val code: String = generatePairingCode()

    fun receiveQr(progress: TransferProgress, options: TransferOptions = TransferOptions()): Pending {
      val dir = PadDirs.newUnconfirmed(context)
      val p = observed(context, dir, progress) { listener.receiveQrObserved(pairing, setup(context, dir, ids), options, VernamChats.vault(context), it) }
      return Pending(context, p, dir, peerAci)
    }

    fun receiveCode(progress: TransferProgress, options: TransferOptions = TransferOptions()): Pending {
      val dir = PadDirs.newUnconfirmed(context)
      val p = observed(context, dir, progress) { listener.receiveCodeObserved(code, setup(context, dir, ids), options, VernamChats.vault(context), it) }
      return Pending(context, p, dir, peerAci)
    }

    /** Stops a waiting or running receive. Final. */
    fun cancel() = listener.cancel()
  }

  /** A courier-only pairing (no listener, no hints) for the `*.vpadx` file. Keep it until the file is read. */
  class CourierReceiver(private val context: Context, private val ids: Identities, private val peerAci: String) {
    private val pairing = ReceiverPairing(emptyList())
    val qrText: String get() = pairing.qrText()

    fun read(file: File, progress: TransferProgress, options: TransferOptions = TransferOptions()): Pending {
      val dir = PadDirs.newUnconfirmed(context)
      val p = observed(context, dir, progress) { readCourierObserved(file.absolutePath, pairing, setup(context, dir, ids), options, VernamChats.vault(context), it) }
      return Pending(context, p, dir, peerAci)
    }
  }

  /** Sender, QR mode: [qrText] was scanned from the receiver's screen. */
  @JvmStatic
  fun sendQr(context: Context, qrText: String, source: PadSource, ids: Identities, peerAci: String, progress: TransferProgress): Pending {
    val dir = PadDirs.newUnconfirmed(context)
    val p = guarded(context, dir) { sendPadQr(qrText, source, setup(context, dir, ids), TransferOptions(), VernamChats.vault(context), progress) }
    return Pending(context, p, dir, peerAci)
  }

  /** Sender, code mode: the code and the receiver's `ip:port` were typed. */
  @JvmStatic
  fun sendCode(context: Context, code: String, hints: List<String>, source: PadSource, ids: Identities, peerAci: String, progress: TransferProgress): Pending {
    val dir = PadDirs.newUnconfirmed(context)
    val p = guarded(context, dir) { sendPadCode(code, hints, source, setup(context, dir, ids), TransferOptions(), VernamChats.vault(context), progress) }
    return Pending(context, p, dir, peerAci)
  }

  /** Sender, courier file: writes `out` (ciphertext only) for the receiver whose QR was scanned. */
  @JvmStatic
  fun writeCourierFile(context: Context, out: File, qrText: String, source: PadSource, ids: Identities, peerAci: String, progress: TransferProgress): Pending {
    val dir = PadDirs.newUnconfirmed(context)
    val p = guarded(context, dir) { writeCourier(out.absolutePath, qrText, source, setup(context, dir, ids), VernamChats.vault(context), progress) }
    return Pending(context, p, dir, peerAci)
  }

  // ---- party-internal copy (SPEC-v0 2.10) ---------------------------------------------------

  /*
   * The primary sends linked device `device`'s copy of `pad` (from `VernamPad.addDevice`) to the
   * user's own computer, which shows the QR code or the 10-digit code (Desktop pad panel). The
   * export is marked durably once per device number: after any failure, revoke the number and
   * assign a new one. The result is the verify code; both screens show it, and the computer
   * confirms. Nothing on this phone waits for the compare. The computer listens on the LAN, so no
   * hotspot is involved.
   */

  /** Device copy, QR mode: [qrText] was scanned from the computer's screen. */
  @JvmStatic
  fun sendDeviceByQr(qrText: String, pad: VernamPad, device: UInt, ids: Identities, progress: TransferProgress): VerifyCode =
    sendDeviceQr(qrText, pad, device, ids.mine, ids.peer, TransferOptions(), progress)

  /** Device copy, code mode: the computer's code and one of its `ip:port` addresses were typed. */
  @JvmStatic
  fun sendDeviceByCode(code: String, hints: List<String>, pad: VernamPad, device: UInt, ids: Identities, progress: TransferProgress): VerifyCode =
    sendDeviceCode(code, hints, pad, device, ids.mine, ids.peer, TransferOptions(), progress)

  /** Device copy, courier: writes [out] (ciphertext only) for the computer whose QR was scanned. */
  @JvmStatic
  fun writeDeviceCourierFile(out: File, qrText: String, pad: VernamPad, device: UInt, ids: Identities, progress: TransferProgress): VerifyCode =
    writeDeviceCourier(out.absolutePath, qrText, pad, device, ids.mine, ids.peer, progress)
}
