package chat.vernam.pad

import android.app.Application
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import chat.vernam.R as VernamR
import chat.vernam.chat.VernamChats
import chat.vernam.chat.VernamControlSender
import chat.vernam.chat.VernamLinkedShares
import chat.vernam.entropy.EntropyHub
import chat.vernam.ffi.EntropyGrade
import chat.vernam.ffi.PadException
import chat.vernam.ffi.PadSource
import chat.vernam.ffi.Role
import chat.vernam.ffi.TransferException
import chat.vernam.ffi.TransferProgress
import chat.vernam.ffi.VerifyCode
import chat.vernam.ffi.VernamPad
import chat.vernam.ffi.qrWifiHint
import chat.vernam.pad.PadBudgets.Split
import chat.vernam.ffi.opticalFrameBytes
import chat.vernam.transfer.LocalNet
import chat.vernam.transfer.OpticalTransfers
import chat.vernam.transfer.PadTransfers
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import org.signal.core.util.logging.Log
import org.signal.core.util.orNull
import org.thoughtcrime.securesms.dependencies.AppDependencies
import org.thoughtcrime.securesms.keyvalue.SignalStore
import org.thoughtcrime.securesms.linkdevice.LinkDeviceRepository
import org.thoughtcrime.securesms.recipients.Recipient
import org.signal.core.models.recipients.RecipientId
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume

/**
 * State and actions of the one-time pad screen of one 1:1 chat ([PadActivity]).
 *
 * Every vernam-ffi call blocks, so each runs on [Dispatchers.IO]. Objects that hold secrets
 * (the receiver pairing, the pending pad, the waiting pad source) stay in this ViewModel or in
 * Rust, never in saved state, so a process death drops them (the unconfirmed pad directory is
 * then shredded by [PadDirs.shredUnconfirmed] on the next visit).
 */
class PadViewModel(application: Application, private val recipientId: RecipientId) : AndroidViewModel(application) {

  data class PadView(
    val status: Status,
    val tagHex: String = "",
    val role: Role? = null,
    val grade: EntropyGrade? = null,
    val totalLen: ULong = 0uL,
    val rollbackDetected: Boolean = false,
    /** This copy can no longer send after a rollback (SPEC-v0 2.8 burn); receiving still works. */
    val stopped: Boolean = false,
    val pendingControls: UInt = 0u,
    val split: Split? = null,
    val reason: String? = null,
    /** This copy's device number (0 = the primary, SPEC-v0 2.10). */
    val device: UInt = 0u,
    /** The live pad shares of my linked devices (primary only). */
    val shares: List<LinkedDevices.Share> = emptyList(),
  ) {
    enum class Status { NONE, ACTIVE, RETIRED, UNAVAILABLE }
  }

  data class SourceView(val len: ULong, val grade: EntropyGrade?)

  /** A Signal linked device of this account, and the pad share it holds (by pad device number). */
  data class SignalDeviceView(val id: Int, val createdMillis: Long?, val name: String, val padDevice: UInt?)

  sealed interface Stage {
    data object Main : Stage
    data object ChooseSend : Stage
    data object ChooseReceive : Stage
    data object EnterCode : Stage

    /** Receiver over local TCP: a QR, or a code with the addresses to type. [wired]: a cable link is one of them. */
    data class Receiving(val qrText: String?, val code: String?, val hints: List<String>, val wifi: Pair<String, String>?, val wired: Boolean) : Stage

    data class Progress(val label: String, val done: ULong = 0uL, val total: ULong = 0uL) : Stage

    /** The verify-code compare (SPEC-v0 5.8). [wired]: the transfer went over a cable link. */
    data class Verify(val words: List<String>, val digits: String, val wired: Boolean) : Stage

    /** Primary: choose the share and the method for Signal linked device [signalDevice] (SPEC-v0 2.10). */
    data class DeviceCopy(val signalDevice: VernamLinkedShares.SignalDevice, val name: String, val percent: Int) : Stage

    /** Primary, device copy: type the computer's code and address. */
    data class EnterDeviceCode(val copy: DeviceCopy) : Stage

    /** Device copy sent: the verify-code compare with the computer. */
    data class DeviceVerify(val name: String, val words: List<String>, val digits: String) : Stage

    /** The full-screen optical transfer (SPEC-v0 5.13), sender or receiver. */
    data class Optical(val loop: OpticalLoop, val title: String) : Stage
  }

  data class UiState(
    val loading: Boolean = true,
    val name: String = "",
    val problem: String? = null,
    val pad: PadView = PadView(PadView.Status.NONE),
    val source: SourceView? = null,
    val outbox: Int = 0,
    /** This account's Signal linked devices; null when the list could not be loaded. */
    val signalDevices: List<SignalDeviceView>? = null,
    val stage: Stage = Stage.Main,
    val message: String? = null,
    /** A cable link (Ethernet adapter, USB tethering, USB network) is up with an address. */
    val wired: Boolean = false,
    val airplaneMode: Boolean = false,
  )

  private val _state = mutableStateOf(UiState())
  val state: State<UiState> = _state

  private val app: Application get() = getApplication()
  private var recipient: Recipient? = null
  private var aci: String? = null
  private var ids: PadTransfers.Identities? = null

  private var receiver: PadTransfers.Receiver? = null
  private var pending: PadTransfers.Pending? = null
  private var hotspot: LocalNet.Hotspot? = null

  /** The device copy whose verify code is shown: its pad device number, for a revoke on "They differ". */
  private var deviceInFlight: UInt? = null
  private var joined: LocalNet.Joined? = null
  private var opticalLoop: OpticalLoop? = null
  private val cancelled = AtomicBoolean(false)

  private fun update(f: (UiState) -> UiState) {
    _state.value = f(_state.value)
  }

  fun dismissMessage() = update { it.copy(message = null) }

  private fun fail(message: String) = update { it.copy(stage = Stage.Main, message = message) }

  /** Reloads everything. Also shreds pads that were never confirmed. */
  fun refresh() {
    viewModelScope.launch {
      val s = withContext(Dispatchers.IO) { load() }
      _state.value = s.copy(stage = _state.value.stage, message = _state.value.message ?: s.message, signalDevices = _state.value.signalDevices)
      refreshLinks()
      if (s.pad.status == PadView.Status.ACTIVE && s.pad.device == 0u) loadSignalDevices()
    }
  }

  /** Signal's list of linked devices (a network call), joined with the pad shares. */
  private suspend fun loadSignalDevices() {
    val devices = withContext(Dispatchers.IO) { runCatching { LinkDeviceRepository.loadDevices() }.getOrNull() }
    val tag = _state.value.pad.tagHex
    val live = _state.value.pad.shares.map { it.padDevice }.toSet()
    val views = devices?.let { list ->
      withContext(Dispatchers.IO) {
        // An entry for a device Signal no longer lists is dropped, so a reused id never inherits a share.
        runCatching { VernamLinkedShares.prune(app, list.map { VernamLinkedShares.SignalDevice(it.id, it.createdMillis) }) }
        list.map { d ->
          val me = VernamLinkedShares.SignalDevice(d.id, d.createdMillis)
          val share = live.firstOrNull { VernamLinkedShares.signalDeviceOf(app, tag, it) == me }
          SignalDeviceView(d.id, d.createdMillis, d.name?.takeIf { it.isNotBlank() } ?: app.getString(VernamR.string.vernam_linked_unnamed, d.id.toString()), share)
        }
      }
    }
    update { it.copy(signalDevices = views) }
  }

  private fun load(): UiState {
    val r = Recipient.resolved(recipientId)
    recipient = r
    val name = r.getDisplayName(app)
    val peerAci = r.aci.orElse(null)?.toString()
    aci = peerAci
    if (!r.isIndividual || r.isSelf || peerAci == null) {
      return UiState(loading = false, name = name, problem = app.getString(VernamR.string.vernam_pad_not_1to1))
    }
    val mine = SignalStore.account.aciIdentityKey.publicKey.serialize()
    val peer = AppDependencies.protocolStore.aci().identities().getIdentityRecord(r.id).orNull()?.identityKey?.serialize()
    ids = peer?.let { PadTransfers.Identities(mine, it) }

    val vault = VernamChats.vault(app)
    if (!vault.isDeviceLocked() && pending == null) PadDirs.shredUnconfirmed(app, vault)
    // Courier files written by older builds (ciphertext only; the courier is gone, SPEC-v0 5.11).
    for (base in listOfNotNull(app.externalCacheDir, app.cacheDir)) File(base, "vernam-courier").deleteRecursively()

    val pad = when (val st = VernamChats.padFor(app, peerAci)) {
      VernamChats.PadState.None -> PadView(PadView.Status.NONE)
      VernamChats.PadState.Retired -> PadView(PadView.Status.RETIRED)
      is VernamChats.PadState.Unavailable -> PadView(PadView.Status.UNAVAILABLE, reason = if (st.locked) app.getString(VernamR.string.vernam_pad_unlock) else app.getString(VernamR.string.vernam_pad_did_not_open, st.reason))
      is VernamChats.PadState.Active -> try {
        val info = st.pad.info()
        val devices = st.pad.deviceInfo()
        PadView(
          status = PadView.Status.ACTIVE,
          tagHex = PadBudgets.hex(info.padTag),
          role = info.role,
          grade = info.entropyGrade,
          totalLen = info.totalLen,
          rollbackDetected = info.rollbackDetected,
          stopped = VernamChats.checkStopped(app, peerAci, st.pad),
          pendingControls = info.pendingControls,
          split = PadBudgets.split(st.pad.budget()),
          device = devices.device,
          shares = if (LinkedDevices.isPrimary(devices)) LinkedDevices.shares(devices) else emptyList(),
        )
      } catch (e: PadException) {
        PadView(PadView.Status.UNAVAILABLE, reason = app.getString(VernamR.string.vernam_pad_did_not_open, e.javaClass.simpleName))
      }
    }
    val src = EntropyHub.peek()?.let { SourceView(it.byteLen(), it.grade()) }
    return UiState(
      loading = false,
      name = name,
      problem = if (peer == null) app.getString(VernamR.string.vernam_pad_no_safety_number_first) else null,
      pad = pad,
      source = src,
      outbox = VernamControlSender.waiting(app, peerAci),
    )
  }

  // ---- entropy -------------------------------------------------------------------------

  /** Grade 2 (system generator only). The screen labels it: never "one-time pad". */
  fun createWithoutCamera(lenMiB: Int) {
    viewModelScope.launch {
      try {
        val src = withContext(Dispatchers.IO) { PadSource.csprng(lenMiB.toULong() * MIB) }
        EntropyHub.offer(src)
        refresh()
      } catch (e: PadException) {
        fail(app.getString(VernamR.string.vernam_pad_make_failed, e.javaClass.simpleName))
      }
    }
  }

  fun discardSource() {
    EntropyHub.discard()
    refresh()
  }

  // ---- navigation ----------------------------------------------------------------------

  fun chooseSend() {
    update { it.copy(stage = Stage.ChooseSend) }
    refreshLinks()
  }

  fun chooseReceive() {
    update { it.copy(stage = Stage.ChooseReceive) }
    refreshLinks()
  }

  /** The "Wired" label and the airplane-mode hint (SPEC-v0 5.12). */
  fun refreshLinks() {
    viewModelScope.launch {
      val (wired, airplane) = withContext(Dispatchers.IO) { LocalNet.wiredUp(app) to LocalNet.airplaneModeOn(app) }
      update { it.copy(wired = wired, airplaneMode = airplane) }
    }
  }
  fun enterCode() = update { it.copy(stage = Stage.EnterCode) }

  /** Back from any stage: cancels a running transfer and discards an unconfirmed pad. */
  fun back() {
    when (val stage = _state.value.stage) {
      is Stage.Verify -> rejectCode()
      // The device compare must be answered: back neither keeps the share silently nor retires the pad.
      is Stage.DeviceVerify -> update { it.copy(message = app.getString(VernamR.string.vernam_device_verify_answer_first)) }
      is Stage.EnterDeviceCode -> update { it.copy(stage = stage.copy) }
      else -> {
        cancelTransport()
        update { it.copy(stage = Stage.Main) }
      }
    }
  }

  private fun cancelTransport() {
    cancelled.set(true)
    opticalLoop?.stop()
    opticalLoop = null
    receiver?.cancel()
    receiver = null
    hotspot?.stop()
    hotspot = null
    joined?.leave()
    joined = null
  }

  private fun progress(label: String) = object : TransferProgress {
    override fun onProgress(done: ULong, total: ULong): Boolean {
      viewModelScope.launch { update { it.copy(stage = Stage.Progress(label, done, total)) } }
      return !cancelled.get()
    }
  }

  private fun toVerify(p: PadTransfers.Pending) {
    pending = p
    update { it.copy(stage = Stage.Verify(p.words, p.digits, p.wired)) }
  }

  private fun describe(e: Exception): String = when (e) {
    is PadTransfers.NotEnoughSpace ->
      app.getString(VernamR.string.vernam_xfer_err_space, PadBudgets.bytes(e.need.toULong()), PadBudgets.bytes(e.free.coerceAtLeast(0).toULong()))
    is TransferException.Auth -> app.getString(VernamR.string.vernam_xfer_err_auth)
    is TransferException.BadCode -> app.getString(VernamR.string.vernam_xfer_err_bad_code)
    is TransferException.BadQr -> app.getString(VernamR.string.vernam_xfer_err_bad_qr)
    is TransferException.NoRoute -> app.getString(VernamR.string.vernam_xfer_err_no_route)
    is TransferException.TimedOut -> app.getString(VernamR.string.vernam_xfer_err_timed_out)
    is TransferException.Cancelled -> app.getString(VernamR.string.vernam_xfer_err_cancelled)
    is TransferException.IdentityMismatch -> app.getString(VernamR.string.vernam_xfer_err_identity)
    is TransferException.PadTooLarge -> app.getString(VernamR.string.vernam_xfer_err_too_large)
    is TransferException.Spent -> app.getString(VernamR.string.vernam_xfer_err_spent)
    is TransferException.NotLocal -> app.getString(VernamR.string.vernam_xfer_err_not_local)
    // SPEC-v0 5.14: never retried without the existing pad, which would drop the re-pairing guarantees.
    is TransferException.ExistingPad -> app.getString(VernamR.string.vernam_xfer_err_existing_pad)
    is OpticalTooSmall -> app.getString(VernamR.string.vernam_xfer_optical_too_small, PadBudgets.bytes(e.need), PadBudgets.bytes(e.have))
    is OpticalLoop.Stalled -> app.getString(VernamR.string.vernam_xfer_optical_stalled)
    is PadTransfers.NoLocalLink -> app.getString(VernamR.string.vernam_xfer_err_no_local_link)
    is PadTransfers.VpnUp -> app.getString(VernamR.string.vernam_xfer_err_vpn)
    is PadTransfers.OffLink -> app.getString(VernamR.string.vernam_xfer_err_off_link)
    else -> app.getString(VernamR.string.vernam_xfer_err_failed, e.javaClass.simpleName)
  }

  // ---- re-pairing (SPEC-v0 5.14) ---------------------------------------------------------

  /**
   * The live pad this phone shares with the peer, passed to every transfer as the existing pad
   * (QR, code and optical; sender and receiver), or null at a first meeting. Both phones decide the
   * same way from their own pad state, so a phone that lost or retired its copy makes the transfer
   * fail with `ExistingPad`, never fall back to a plain transfer. Off the main thread.
   */
  private fun existingPad(peerAci: String): VernamPad? =
    (VernamChats.padFor(app, peerAci) as? VernamChats.PadState.Active)?.pad

  // ---- receiver ------------------------------------------------------------------------

  /** Receiver over TCP. [code] = code mode, else QR. [withHotspot] starts a LocalOnlyHotspot first. */
  fun startReceive(code: Boolean, withHotspot: Boolean) {
    val ids = ids ?: return fail(app.getString(VernamR.string.vernam_pad_no_safety_number))
    val peerAci = aci ?: return
    cancelled.set(false)
    update { it.copy(stage = Stage.Progress(app.getString(if (withHotspot) VernamR.string.vernam_xfer_starting_hotspot else VernamR.string.vernam_xfer_starting))) }
    if (withHotspot) {
      LocalNet.startHotspot(app) { h, why ->
        if (h == null) fail(app.getString(VernamR.string.vernam_xfer_hotspot_failed, why)) else {
          hotspot = h
          listen(ids, peerAci, code, h)
        }
      }
    } else {
      listen(ids, peerAci, code, null)
    }
  }

  private fun listen(ids: PadTransfers.Identities, peerAci: String, code: Boolean, h: LocalNet.Hotspot?) {
    viewModelScope.launch {
      try {
        val r = withContext(Dispatchers.IO) { PadTransfers.Receiver(app, ids, peerAci, h, code, existingPad(peerAci)) }
        receiver = r
        val wired = r.links.any { it.kind == LocalNet.Kind.WIRED }
        update { it.copy(stage = Stage.Receiving(if (code) null else r.qrText, if (code) r.code else null, r.hints, r.wifi, wired)) }
        val p = withContext(Dispatchers.IO) {
          if (code) r.receiveCode(progress(app.getString(VernamR.string.vernam_xfer_receiving))) else r.receiveQr(progress(app.getString(VernamR.string.vernam_xfer_receiving)))
        }
        toVerify(p)
      } catch (e: Exception) {
        Log.w(TAG, "receive failed: ${e.javaClass.simpleName}")
        if (!cancelled.get()) fail(describe(e))
      } finally {
        receiver = null
        hotspot?.stop()
        hotspot = null
      }
    }
  }

  // ---- sender --------------------------------------------------------------------------

  private fun takeSource(): PadSource? = EntropyHub.take().also {
    if (it == null) fail(app.getString(VernamR.string.vernam_xfer_no_source))
  }

  /** Puts a source back when a transfer failed before any pad byte left (the FFI restores it). */
  private fun giveBack(src: PadSource) {
    if (!src.isSpent()) EntropyHub.offer(src) else src.destroy()
  }

  /** Sender, after scanning the receiver's QR: over TCP, joining its hotspot when the QR names one. */
  fun sendScanned(qrText: String) {
    val ids = ids ?: return fail(app.getString(VernamR.string.vernam_pad_no_safety_number))
    val peerAci = aci ?: return
    val src = takeSource() ?: return
    cancelled.set(false)
    viewModelScope.launch {
      try {
        val wifi = withContext(Dispatchers.IO) { qrWifiHint(qrText) }
        if (wifi != null) {
          update { it.copy(stage = Stage.Progress(app.getString(VernamR.string.vernam_xfer_joining, wifi.ssid))) }
          val (j, why) = suspendCancellableCoroutine<Pair<LocalNet.Joined?, String?>> { cont ->
            LocalNet.joinHotspot(app, wifi.ssid, wifi.passphrase) { j, why -> if (cont.isActive) cont.resume(j to why) }
          }
          if (j == null) {
            giveBack(src)
            return@launch fail(app.getString(VernamR.string.vernam_xfer_join_failed, why, wifi.ssid))
          }
          joined = j
        }
        update { it.copy(stage = Stage.Progress(app.getString(VernamR.string.vernam_xfer_sending))) }
        val p = withContext(Dispatchers.IO) { PadTransfers.sendQr(app, qrText, src, ids, peerAci, progress(app.getString(VernamR.string.vernam_xfer_sending)), existingPad(peerAci)) }
        src.destroy()
        toVerify(p)
      } catch (e: Exception) {
        Log.w(TAG, "send failed: ${e.javaClass.simpleName}")
        giveBack(src)
        if (!cancelled.get()) fail(describe(e))
      } finally {
        joined?.leave()
        joined = null
      }
    }
  }

  /** Sender, code mode: the code and the receiver's address as shown on its screen. */
  fun sendWithCode(code: String, address: String) {
    val ids = ids ?: return fail(app.getString(VernamR.string.vernam_pad_no_safety_number))
    val peerAci = aci ?: return
    val hints = address.split(',', ' ', '\n').map { it.trim() }.filter { it.isNotEmpty() }
    if (hints.isEmpty()) return update { it.copy(message = app.getString(VernamR.string.vernam_xfer_type_address)) }
    val src = takeSource() ?: return
    cancelled.set(false)
    update { it.copy(stage = Stage.Progress(app.getString(VernamR.string.vernam_xfer_sending))) }
    viewModelScope.launch {
      try {
        val p = withContext(Dispatchers.IO) { PadTransfers.sendCode(app, code, hints, src, ids, peerAci, progress(app.getString(VernamR.string.vernam_xfer_sending)), existingPad(peerAci)) }
        src.destroy()
        toVerify(p)
      } catch (e: Exception) {
        Log.w(TAG, "code send failed: ${e.javaClass.simpleName}")
        giveBack(src)
        if (!cancelled.get()) fail(describe(e))
      }
    }
  }

  // ---- optical (SPEC-v0 5.13) -----------------------------------------------------------

  /** The pad source is smaller than the smallest optical pad needs. Nothing was spent. */
  class OpticalTooSmall(val need: ULong, val have: ULong) : Exception("optical source too small")

  /**
   * Sender, optical: this screen shows the frames. The pad is as long as the source allows
   * (16 to 256 MiB, [OpticalTransfers.targetFrames]). [sidePx]: the screen's shorter side.
   */
  fun startOpticalSend(sidePx: Int) {
    val ids = ids ?: return fail(app.getString(VernamR.string.vernam_pad_no_safety_number))
    val peerAci = aci ?: return
    val src = takeSource() ?: return
    cancelled.set(false)
    update { it.copy(stage = Stage.Progress(app.getString(VernamR.string.vernam_xfer_starting))) }
    viewModelScope.launch {
      val session = try {
        withContext(Dispatchers.IO) {
          val frames = OpticalTransfers.targetFrames(src.byteLen()) ?: throw OpticalTooSmall(OpticalTransfers.minSourceBytes(), src.byteLen())
          OpticalTransfers.Send(app, src, ids, peerAci, existingPad(peerAci), frames)
        }
      } catch (e: Exception) {
        Log.w(TAG, "optical send did not start: ${e.javaClass.simpleName}")
        giveBack(src)
        return@launch fail(describe(e))
      }
      src.destroy()
      val size = PadBudgets.bytes(session.targetFrames * opticalFrameBytes().toULong())
      runOptical(OpticalLoop(session, sidePx.toUInt()), app.getString(VernamR.string.vernam_xfer_optical_sending, size))
    }
  }

  /** Receiver, optical: this camera reads the frames, this screen shows the acknowledgements. */
  fun startOpticalReceive(sidePx: Int) {
    val ids = ids ?: return fail(app.getString(VernamR.string.vernam_pad_no_safety_number))
    val peerAci = aci ?: return
    cancelled.set(false)
    update { it.copy(stage = Stage.Progress(app.getString(VernamR.string.vernam_xfer_starting))) }
    viewModelScope.launch {
      val session = try {
        withContext(Dispatchers.IO) { OpticalTransfers.Receive(app, ids, peerAci, existingPad(peerAci)) }
      } catch (e: Exception) {
        Log.w(TAG, "optical receive did not start: ${e.javaClass.simpleName}")
        return@launch fail(describe(e))
      }
      runOptical(OpticalLoop(session, sidePx.toUInt()), app.getString(VernamR.string.vernam_xfer_optical_receiving))
    }
  }

  private suspend fun runOptical(loop: OpticalLoop, title: String) {
    if (cancelled.get()) {
      // Back was pressed while the session started: close it without showing it.
      loop.stop()
      runCatching { loop.run() }
      return
    }
    opticalLoop = loop
    update { it.copy(stage = Stage.Optical(loop, title)) }
    try {
      toVerify(loop.run())
    } catch (e: kotlinx.coroutines.CancellationException) {
      throw e
    } catch (e: Exception) {
      Log.w(TAG, "optical transfer failed: ${e.javaClass.simpleName}")
      if (!cancelled.get()) fail(describe(e))
    } finally {
      if (opticalLoop === loop) opticalLoop = null
    }
  }

  // ---- linked devices (SPEC-v0 2.10) ----------------------------------------------------

  /** Primary: start giving Signal linked device [device] a pad share. */
  fun startDeviceCopy(device: SignalDeviceView) =
    update { it.copy(stage = Stage.DeviceCopy(VernamLinkedShares.SignalDevice(device.id, device.createdMillis), device.name, LinkedDevices.DEFAULT_SHARE_PERCENT)) }

  fun setSharePercent(percent: Int) = update { s ->
    val st = s.stage as? Stage.DeviceCopy ?: return@update s
    s.copy(stage = st.copy(percent = LinkedDevices.clampShare(percent)))
  }

  fun enterDeviceCode() = update { s ->
    val st = s.stage as? Stage.DeviceCopy ?: return@update s
    s.copy(stage = Stage.EnterDeviceCode(st))
  }

  /** Device copy after scanning the computer's QR, over local TCP. */
  fun sendDeviceScanned(qrText: String) {
    val copy = _state.value.stage as? Stage.DeviceCopy ?: return
    sendDeviceCopy(copy) { pad, device, ids, progress -> PadTransfers.sendDeviceByQr(app, qrText, pad, device, ids, progress) }
  }

  /** Device copy, code mode: the code and an address as the computer shows them. */
  fun sendDeviceCode(code: String, address: String) {
    val copy = (_state.value.stage as? Stage.EnterDeviceCode)?.copy ?: return
    val hints = address.split(',', ' ', '\n').map { it.trim() }.filter { it.isNotEmpty() }
    if (hints.isEmpty()) return update { it.copy(message = app.getString(VernamR.string.vernam_xfer_type_address)) }
    sendDeviceCopy(copy) { pad, device, ids, progress -> PadTransfers.sendDeviceByCode(app, code, hints, pad, device, ids, progress) }
  }

  /**
   * SPEC-v0 2.10 order: assign (`addDevice`, one state write with the queued `SPLIT`s), send the
   * queued controls to the peer and to my devices, then export the copy. A failed export is never
   * retried with the same device number: the number is revoked (`reclaim = 0`) and the next try
   * assigns a new one.
   */
  private fun sendDeviceCopy(copy: Stage.DeviceCopy, transfer: (VernamPad, UInt, PadTransfers.Identities, TransferProgress) -> VerifyCode) {
    val ids = ids ?: return fail(app.getString(VernamR.string.vernam_pad_no_safety_number))
    val peerAci = aci ?: return
    val r = recipient ?: return
    cancelled.set(false)
    val label = app.getString(VernamR.string.vernam_device_copy_sending)
    update { it.copy(stage = Stage.Progress(label)) }
    viewModelScope.launch {
      var assigned: UInt? = null
      var pad: VernamPad? = null
      var tag = ""
      try {
        val splitLeft = withContext(Dispatchers.IO) {
          val st = VernamChats.padFor(app, peerAci) as? VernamChats.PadState.Active ?: throw IllegalStateException("no active pad")
          pad = st.pad
          tag = PadBudgets.hex(st.padTag)
          val device = st.pad.addDevice(copy.percent.toUByte())
          assigned = device
          VernamLinkedShares.put(app, tag, device, copy.signalDevice)
          VernamControlSender.send(app, r, peerAci, st.pad.takeDueControls())
        }
        if (splitLeft > 0) Log.w(TAG, "SPLIT not sent yet; $splitLeft control envelopes wait")
        val code = withContext(Dispatchers.IO) { transfer(pad!!, assigned!!, ids, progress(label)) }
        deviceInFlight = assigned
        update {
          it.copy(
            stage = Stage.DeviceVerify(copy.name, code.words, code.digits),
            message = if (splitLeft > 0) app.getString(VernamR.string.vernam_device_copy_split_waiting, it.name) else null,
          )
        }
      } catch (e: Exception) {
        Log.w(TAG, "device copy failed: ${e.javaClass.simpleName}")
        val failed = assigned
        // NonCancellable: when the screen closes, the scope is already cancelled here, and SPEC-v0
        // 2.10 still requires the failed (or never exported) number to be revoked.
        if (failed != null) withContext(NonCancellable + Dispatchers.IO) { revokeQuietly(pad, tag, failed) }
        val why = describe(e)
        update { it.copy(stage = Stage.Main, message = if (failed != null) app.getString(VernamR.string.vernam_device_copy_failed, why) else why) }
      }
      refresh()
    }
  }

  /** Revokes pad device [device] and sends the `REVOKE` envelopes; never throws. Returns the envelopes left waiting, or null on failure. */
  private suspend fun revokeQuietly(pad: VernamPad?, tag: String, device: UInt): Int? {
    val peerAci = aci ?: return null
    val r = recipient ?: return null
    return try {
      val p = pad ?: (VernamChats.padFor(app, peerAci) as? VernamChats.PadState.Active)?.pad ?: return null
      val envelopes = p.revokeDevice(device)
      VernamLinkedShares.remove(app, tag, device)
      VernamControlSender.send(app, r, peerAci, envelopes)
    } catch (e: Exception) {
      Log.w(TAG, "revoke of pad device $device failed: ${e.javaClass.simpleName}")
      null
    }
  }

  /** The computer shows the same code: the share stays. */
  fun deviceCodesMatch() {
    val name = (_state.value.stage as? Stage.DeviceVerify)?.name ?: ""
    deviceInFlight = null
    update { it.copy(stage = Stage.Main, message = app.getString(VernamR.string.vernam_device_copy_done, name)) }
    refresh()
  }

  /**
   * The codes differ: the transfer is untrusted (SPEC-v0 5.8). The copy stream carries the whole
   * pad, both parties' regions (2.10), so whoever holds it can read all later pad traffic. A REVOKE
   * only stops that holder's sends, so the pad itself is retired: revoke the share, then RETIRE.
   */
  fun deviceCodesDiffer() {
    val device = deviceInFlight
    deviceInFlight = null
    val peerAci = aci ?: return update { it.copy(stage = Stage.Main) }
    val r = recipient ?: return update { it.copy(stage = Stage.Main) }
    viewModelScope.launch {
      val left = withContext(NonCancellable + Dispatchers.IO) {
        if (device != null) revokeQuietly(null, _state.value.pad.tagHex, device)
        try {
          val st = VernamChats.padFor(app, peerAci) as? VernamChats.PadState.Active ?: throw IllegalStateException("no active pad")
          VernamControlSender.send(app, r, peerAci, listOf(st.pad.retire()))
        } catch (e: Exception) {
          Log.w(TAG, "retire after a device-copy mismatch failed: ${e.javaClass.simpleName}")
          null
        }
      }
      val message = when (left) {
        null -> app.getString(VernamR.string.vernam_device_copy_differ_retire_failed)
        0 -> app.getString(VernamR.string.vernam_device_copy_differ_done)
        else -> app.getString(VernamR.string.vernam_device_copy_differ_not_told)
      }
      update { it.copy(stage = Stage.Main, message = message) }
      refresh()
    }
  }

  /** Primary: unlinks pad device [device] from this pad ("Revoke pad share"). */
  fun revokeShare(device: UInt) {
    viewModelScope.launch {
      val left = withContext(Dispatchers.IO) { revokeQuietly(null, _state.value.pad.tagHex, device) }
      update {
        it.copy(
          message = when (left) {
            null -> app.getString(VernamR.string.vernam_linked_revoke_failed, "pad")
            0 -> app.getString(VernamR.string.vernam_linked_revoked)
            else -> app.getString(VernamR.string.vernam_linked_revoked_not_told)
          }
        )
      }
      refresh()
    }
  }

  // ---- verify --------------------------------------------------------------------------

  fun acceptCode() {
    val p = pending ?: return
    pending = null
    viewModelScope.launch {
      try {
        withContext(Dispatchers.IO) { p.confirm() }
        update { it.copy(stage = Stage.Main, message = app.getString(VernamR.string.vernam_pad_ready)) }
      } catch (e: PadException) {
        withContext(Dispatchers.IO) { runCatching { p.discard() } }
        fail(app.getString(VernamR.string.vernam_pad_save_failed, e.javaClass.simpleName))
      }
      refresh()
    }
  }

  fun rejectCode() {
    val p = pending
    pending = null
    viewModelScope.launch {
      if (p != null) withContext(Dispatchers.IO) { runCatching { p.discard() } }
      update { it.copy(stage = Stage.Main, message = if (p != null) app.getString(VernamR.string.vernam_pad_shredded) else null) }
      refresh()
    }
  }

  // ---- retire and controls -------------------------------------------------------------

  /** SPEC-v0 2.8 RETIRE: this phone stops using the pad and tells the peer. Not undoable. */
  fun retire() {
    val peerAci = aci ?: return
    val r = recipient ?: return
    viewModelScope.launch {
      try {
        val left = withContext(Dispatchers.IO) {
          val st = VernamChats.padFor(app, peerAci) as? VernamChats.PadState.Active ?: throw IllegalStateException("no active pad")
          val envelope = st.pad.retire()
          VernamControlSender.send(app, r, peerAci, listOf(envelope))
        }
        update { it.copy(message = if (left == 0) app.getString(VernamR.string.vernam_pad_retired_told) else app.getString(VernamR.string.vernam_pad_retired_not_told)) }
      } catch (e: Exception) {
        fail(app.getString(VernamR.string.vernam_pad_retire_failed, e.javaClass.simpleName))
      }
      refresh()
    }
  }

  /** Sends due control envelopes (queued EPOCH/GIFT, a due LOW) and anything left in the outbox. */
  fun sendControls() {
    val peerAci = aci ?: return
    val r = recipient ?: return
    viewModelScope.launch {
      val left = withContext(Dispatchers.IO) {
        try {
          val st = VernamChats.padFor(app, peerAci)
          val controls = (st as? VernamChats.PadState.Active)?.let { runCatching { it.pad.takeDueControls() }.getOrDefault(emptyList()) }.orEmpty()
          VernamControlSender.send(app, r, peerAci, controls)
        } catch (e: Exception) {
          Log.w(TAG, "sending controls failed: ${e.javaClass.simpleName}")
          maxOf(1, VernamControlSender.waiting(app, peerAci))
        }
      }
      update { it.copy(message = if (left == 0) app.getString(VernamR.string.vernam_pad_notices_sent) else app.resources.getQuantityString(VernamR.plurals.vernam_pad_notices_left, left, left)) }
      refresh()
    }
  }

  override fun onCleared() {
    cancelTransport()
    pending?.let { p -> runCatching { p.discard() } }
    pending = null
  }

  companion object {
    private val TAG = Log.tag(PadViewModel::class.java)
    val MIB: ULong = 1024uL * 1024uL
  }
}
