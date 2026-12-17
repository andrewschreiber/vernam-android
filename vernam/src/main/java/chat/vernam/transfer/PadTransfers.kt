package chat.vernam.transfer

import android.content.Context
import chat.vernam.chat.VernamChats
import chat.vernam.ffi.IncomingPad
import chat.vernam.ffi.PadSetup
import chat.vernam.ffi.PadSource
import chat.vernam.ffi.PendingPad
import chat.vernam.ffi.ReceiverPairing
import chat.vernam.ffi.TransferException
import chat.vernam.ffi.TransferListener
import chat.vernam.ffi.TransferObserver
import chat.vernam.ffi.TransferOptions
import chat.vernam.ffi.TransferProgress
import chat.vernam.ffi.VerifyCode
import chat.vernam.ffi.VernamPad
import chat.vernam.ffi.generatePairingCode
import chat.vernam.ffi.sendDeviceCode
import chat.vernam.ffi.sendDeviceQr
import chat.vernam.ffi.sendPadCode
import chat.vernam.ffi.sendPadQr
import chat.vernam.ffi.wifiHint
import chat.vernam.pad.PadDirs
import java.io.File
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorCompletionService
import java.util.concurrent.Executors

/**
 * The SPEC-v0 5 transfers over local TCP (QR and code; peer pad and party-internal device copy)
 * over vernam-ffi, with the pad-directory bookkeeping of [PadDirs]. The courier file is not offered:
 * a share sheet can send it over the internet, and pad material never crosses the internet
 * (SPEC-v0 5.11). A receiver streams the pad to disk (memory stays about two 1 MiB chunks; the default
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

    /** The local link the transfer used ([onLocalLink]); "wired" only when it is a cable link. */
    var link: LocalNet.Link? = null
      internal set
    val wired: Boolean get() = link?.kind == LocalNet.Kind.WIRED

    /** The users said the codes match: make the pad live and bind it to the chat. */
    fun confirm(): VernamPad {
      val pad = pending.confirm()
      // The confirmed pad holds the directory lock: padFor must reuse it, never open the directory again.
      VernamChats.adopt(dirName, pad)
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

  /**
   * [existing]: re-pairing (SPEC-v0 5.14). The pad this phone already shares with the peer, passed
   * on both phones or on neither (`TransferException.ExistingPad` otherwise). It burns about 96
   * bytes of that pad's control lane on each side that reaches it, whether the transfer succeeds or
   * fails. Never retry without it after an `ExistingPad` failure: that would drop every 5.14 guarantee.
   */
  private fun setup(context: Context, dirName: String, ids: Identities, existing: VernamPad?) =
    PadSetup(PadDirs.dir(context, dirName).absolutePath, ids.mine, ids.peer, existing)

  /** This phone has no Wi-Fi, hotspot or cable link with a usable address. Nothing was sent. */
  class NoLocalLink : Exception("no local link")

  /** A VPN is up. A pad never goes through one (SPEC-v0 5.11), and a VPN on a private range passes the core's address check. */
  class VpnUp : Exception("a VPN is up")

  /**
   * The typed address is on none of this phone's local links, or the finished transfer's local
   * address was not on one (a VPN or a mobile network carried it). A finished pad was shredded.
   */
  class OffLink : Exception("not on a local link")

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
   * Refuses a transfer whose route is not on a local link of [links], and records the link for the
   * "wired" label. Runs after the stream ended, so the pad is shredded here: the bytes were
   * ciphertext, but a pad that crossed a VPN or a mobile network is not used (SPEC-v0 5.11).
   */
  private fun onLocalLink(p: Pending, links: List<LocalNet.Link>): Pending {
    val link = p.pending.route()?.let { LocalNet.linkOf(links, it.localAddress) }
    if (link == null) {
      runCatching { p.discard() }
      throw OffLink()
    }
    p.link = link
    return p
  }

  private fun requireNoVpn(context: Context) {
    if (LocalNet.vpnUp(context)) throw VpnUp()
  }

  /** Sender options: the interface indexes for an IPv6 link-local hint (a cable), cable first. */
  private fun senderOptions(links: List<LocalNet.Link>) = TransferOptions(linkLocalScopes = LocalNet.linkLocalScopes(links))

  /**
   * The receiver side over local TCP (QR or code). Binds this phone's local addresses at once
   * (Wi-Fi, [hotspot], cable: [LocalNet.links]), never `0.0.0.0`, so nothing listens on a mobile
   * or VPN interface; [hints] and [qrText] are then ready to show. QR mode binds every local
   * address (up to 6) on one port and takes the first sender; code mode binds only the first one
   * (cable, else hotspot, else Wi-Fi), because each connection is one guess at the code.
   * [hotspot], when given, is put in the QR as a Wi-Fi hint. Throws [NoLocalLink].
   */
  class Receiver(private val context: Context, private val ids: Identities, private val peerAci: String, hotspot: LocalNet.Hotspot?, code: Boolean, private val existing: VernamPad? = null) {
    private val listeners: List<Pair<TransferListener, LocalNet.Endpoint>>
    val hints: List<String>
    val wifi: Pair<String, String>? = hotspot?.let { it.ssid to it.passphrase }
    private val pairing: ReceiverPairing

    init {
      val links = waitForLinks(context, hotspot != null)
      val endpoints = LocalNet.endpoints(links).let { if (code) it.take(1) else it }
      val bound = ArrayList<Pair<TransferListener, LocalNet.Endpoint>>()
      var port = 0
      for (e in endpoints) {
        try {
          val l = TransferListener.bind(e.bind(port))
          if (port == 0) port = l.port().toInt()
          bound += l to e
        } catch (ex: TransferException) {
          // The address went away, or the port is taken on it: skip that address.
        }
      }
      if (bound.isEmpty()) throw NoLocalLink()
      listeners = bound
      hints = bound.map { it.second.hint(port) }
      pairing = ReceiverPairing(listOfNotNull(hotspot?.let { wifiHint(it.ssid, it.passphrase) }) + hints)
    }

    /** The QR text. It holds the pairing secret: show it, never log it. */
    val qrText: String get() = pairing.qrText()

    /** The 10-digit code for code mode, shown here and typed on the sender. One attempt each. */
    val code: String = generatePairingCode()

    /** The links the listeners are on, cable first. */
    val links: List<LocalNet.Link> get() = listeners.map { it.second.link }.distinct()

    fun receiveQr(progress: TransferProgress, options: TransferOptions = TransferOptions()): Pending =
      race(progress) { l, dir, obs -> l.receiveQrObserved(pairing, setup(context, dir, ids, existing), options, VernamChats.vault(context), obs) }

    fun receiveCode(progress: TransferProgress, options: TransferOptions = TransferOptions()): Pending =
      race(progress) { l, dir, obs -> l.receiveCodeObserved(code, setup(context, dir, ids, existing), options, VernamChats.vault(context), obs) }

    /**
     * Runs the receive on every listener and keeps the first one that ends (a pad or an error);
     * the others are cancelled and their unconfirmed directories removed.
     */
    private fun race(progress: TransferProgress, block: (TransferListener, String, TransferObserver) -> PendingPad): Pending {
      val one = { l: TransferListener ->
        val dir = PadDirs.newUnconfirmed(context)
        val p = observed(context, dir, progress) { block(l, dir, it) }
        Pending(context, p, dir, peerAci)
      }
      if (listeners.size == 1) return onLocalLink(one(listeners[0].first), links)
      val pool = Executors.newFixedThreadPool(listeners.size)
      try {
        val done = ExecutorCompletionService<Pending>(pool)
        val futures = listeners.map { (l, _) -> done.submit(Callable { one(l) }) }
        val first = done.take()
        val winner = futures.indexOf(first)
        listeners.forEachIndexed { i, (l, _) -> if (i != winner) l.cancel() }
        futures.forEachIndexed { i, f ->
          // The pairing is spent by the first pad, so a second pad cannot normally arrive; shred one if it does.
          if (i != winner) runCatching { f.get() }.getOrNull()?.let { runCatching { it.discard() } }
        }
        val p = try {
          first.get()
        } catch (e: ExecutionException) {
          throw (e.cause as? Exception) ?: e
        }
        return onLocalLink(p, links)
      } finally {
        pool.shutdownNow()
      }
    }

    /** Stops a waiting or running receive. Final. */
    fun cancel() = listeners.forEach { it.first.cancel() }
  }

  /** The links, after waiting up to 3 s for a just-started hotspot to get its address. */
  private fun waitForLinks(context: Context, hotspot: Boolean): List<LocalNet.Link> {
    var links = LocalNet.links(context)
    val until = System.currentTimeMillis() + 3_000
    while ((links.isEmpty() || (hotspot && links.none { it.kind == LocalNet.Kind.HOTSPOT })) && System.currentTimeMillis() < until) {
      Thread.sleep(250)
      links = LocalNet.links(context)
    }
    return links
  }

  /**
   * Sender, QR mode: [qrText] was scanned from the receiver's screen. Refuses with [VpnUp] while a
   * VPN is up; the core refuses a QR whose hints are not local (`TransferException.NotLocal`).
   */
  @JvmStatic
  fun sendQr(context: Context, qrText: String, source: PadSource, ids: Identities, peerAci: String, progress: TransferProgress, existing: VernamPad? = null): Pending {
    requireNoVpn(context)
    val links = LocalNet.links(context)
    if (links.isEmpty()) throw NoLocalLink()
    val dir = PadDirs.newUnconfirmed(context)
    val p = guarded(context, dir) { sendPadQr(qrText, source, setup(context, dir, ids, existing), senderOptions(links), VernamChats.vault(context), progress) }
    return onLocalLink(Pending(context, p, dir, peerAci), links)
  }

  /** Sender, code mode: the code and the receiver's `ip:port` were typed. Only addresses on a local link of this phone are tried ([OffLink]). */
  @JvmStatic
  fun sendCode(context: Context, code: String, hints: List<String>, source: PadSource, ids: Identities, peerAci: String, progress: TransferProgress, existing: VernamPad? = null): Pending {
    requireNoVpn(context)
    val links = LocalNet.links(context)
    if (links.isEmpty()) throw NoLocalLink()
    val local = hints.filter { LocalNet.onLink(links, it) }
    if (local.isEmpty()) throw OffLink()
    val dir = PadDirs.newUnconfirmed(context)
    val p = guarded(context, dir) { sendPadCode(code, local, source, setup(context, dir, ids, existing), senderOptions(links), VernamChats.vault(context), progress) }
    return onLocalLink(Pending(context, p, dir, peerAci), links)
  }

  // ---- party-internal copy (SPEC-v0 2.10) ---------------------------------------------------

  /*
   * The primary sends linked device `device`'s copy of `pad` (from `VernamPad.addDevice`) to the
   * user's own computer, which shows the QR code or the 10-digit code (Desktop pad panel). The
   * export is marked durably once per device number: after any failure, revoke the number and
   * assign a new one. The result is the verify code; both screens show it, and the computer
   * confirms. Nothing on this phone waits for the compare. The computer listens on the LAN or a
   * cable, so no hotspot is involved. The same local-only rules apply: no VPN, local hints only.
   * The core returns no route for a device copy, so there is no "wired" label or route check here.
   * No existing pad is passed (SPEC-v0 5.14): each copy goes to a newly assigned device number, the
   * phone cannot know whether the computer still holds an older copy, and the Desktop cannot pass
   * one yet (vernam-node sets none), so passing one would fail every copy with `ExistingPad`.
   */

  /** Device copy, QR mode: [qrText] was scanned from the computer's screen. */
  @JvmStatic
  fun sendDeviceByQr(context: Context, qrText: String, pad: VernamPad, device: UInt, ids: Identities, progress: TransferProgress): VerifyCode {
    requireNoVpn(context)
    val links = LocalNet.links(context)
    if (links.isEmpty()) throw NoLocalLink()
    return sendDeviceQr(qrText, pad, device, ids.mine, ids.peer, senderOptions(links), progress)
  }

  /** Device copy, code mode: the computer's code and one of its `ip:port` addresses were typed. */
  @JvmStatic
  fun sendDeviceByCode(context: Context, code: String, hints: List<String>, pad: VernamPad, device: UInt, ids: Identities, progress: TransferProgress): VerifyCode {
    requireNoVpn(context)
    val links = LocalNet.links(context)
    if (links.isEmpty()) throw NoLocalLink()
    val local = hints.filter { LocalNet.onLink(links, it) }
    if (local.isEmpty()) throw OffLink()
    return sendDeviceCode(code, local, pad, device, ids.mine, ids.peer, senderOptions(links), progress)
  }
}
