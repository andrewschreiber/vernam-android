package chat.vernam.transfer

import android.content.Context
import chat.vernam.chat.VernamChats
import chat.vernam.ffi.OpticalCameraFrame
import chat.vernam.ffi.OpticalImage
import chat.vernam.ffi.OpticalReceiver
import chat.vernam.ffi.OpticalSender
import chat.vernam.ffi.OpticalStatus
import chat.vernam.ffi.PadSetup
import chat.vernam.ffi.PadSource
import chat.vernam.ffi.VernamPad
import chat.vernam.ffi.opticalFrameBytes
import chat.vernam.ffi.opticalMinFrames
import chat.vernam.ffi.opticalSourceBytes
import chat.vernam.pad.PadDirs

/**
 * The SPEC-v0 5.13 optical transfer (screen to camera) over vernam-ffi [OpticalSender] and
 * [OpticalReceiver], with the pad-directory bookkeeping of [PadDirs]. The app shows the frames and
 * feeds the camera; this object owns the session objects and turns a finished session into a
 * [PadTransfers.Pending] for the verify-code compare, as the TCP modes do.
 *
 * Both phones face each other: the sender's screen shows data frames and its front camera reads the
 * receiver's acknowledgement frames; the receiver's front camera reads the data frames and its screen
 * shows the acknowledgements. No radio carries anything. The smallest pad is 16 MiB
 * ([opticalMinFrames]); the app caps it at [MAX_PAD_BYTES] (research 19 targets 16-256 MiB).
 *
 * [existing]: re-pairing (SPEC-v0 5.14). Pass the pad this phone already shares with the peer, on
 * both phones or on neither; it burns about 96 bytes of that pad whatever the result.
 *
 * Not quantum-safe if the sender's screen was recorded and no existing pad is passed: the pairing
 * secret is then on the recording and the frames rest on X25519 (SPEC-v0 5.13).
 */
object OpticalTransfers {

  /** The largest pad the app offers optically: 256 MiB. */
  val MAX_PAD_BYTES: ULong = 268_435_456uL

  /** Room kept free beside a received pad, as for the TCP modes. */
  private const val SPACE_MARGIN = 256L * 1024 * 1024

  /**
   * The pad length in frames for a source of [sourceLen] bytes: the largest count whose source need
   * ([sourceBytes]) fits, at most [maxFrames]; null when even [minFrames] does not fit. Pure, for the
   * unit test; [targetFrames] passes the core's numbers.
   */
  @JvmStatic
  fun targetFramesFor(sourceLen: ULong, minFrames: ULong, maxFrames: ULong, sourceBytes: (ULong) -> ULong): ULong? {
    if (maxFrames < minFrames || sourceBytes(minFrames) > sourceLen) return null
    var lo = minFrames
    var hi = maxFrames
    while (lo < hi) {
      val mid = lo + (hi - lo + 1uL) / 2uL
      if (sourceBytes(mid) <= sourceLen) lo = mid else hi = mid - 1uL
    }
    return lo
  }

  /** [targetFramesFor] with the core's frame size and minimum. */
  @JvmStatic
  fun targetFrames(sourceLen: ULong): ULong? {
    val maxFrames = MAX_PAD_BYTES / opticalFrameBytes().toULong()
    return targetFramesFor(sourceLen, opticalMinFrames(), maxFrames) { opticalSourceBytes(it) }
  }

  /** Source bytes needed for the smallest optical pad (16 MiB plus the loss margin). */
  @JvmStatic
  fun minSourceBytes(): ULong = opticalSourceBytes(opticalMinFrames())

  private fun setup(context: Context, dirName: String, ids: PadTransfers.Identities, existing: VernamPad?) =
    PadSetup(PadDirs.dir(context, dirName).absolutePath, ids.mine, ids.peer, existing)

  /** One side of a session. Call [close] when done, whatever happened. */
  sealed class Session(protected val context: Context, protected val dirName: String, protected val peerAci: String) : AutoCloseable {
    @Volatile private var handedOver = false

    abstract fun status(): OpticalStatus

    /** A camera frame from this phone's front camera. Throws a `TransferException` that fails the session. */
    abstract fun onCameraFrame(frame: OpticalCameraFrame): Boolean

    protected abstract fun finishPad(): chat.vernam.ffi.PendingPad

    protected abstract fun release()

    /** After `Complete`: the pad for the verify-code compare. Once only. */
    fun finish(): PadTransfers.Pending {
      val p = finishPad()
      handedOver = true
      return PadTransfers.Pending(context, p, dirName, peerAci)
    }

    /** Ends the session; a pad that was not handed over by [finish] is removed. */
    override fun close() {
      release()
      if (!handedOver) {
        PadDirs.dir(context, dirName).deleteRecursively()
        PadDirs.markConfirmed(context, dirName)
      }
    }
  }

  /** The sending phone. Takes the bytes out of [source] (shown frames are spent, never given back). */
  class Send(context: Context, source: PadSource, ids: PadTransfers.Identities, peerAci: String, existing: VernamPad?, val targetFrames: ULong) :
    Session(context, PadDirs.newUnconfirmed(context), peerAci) {
    private val sender: OpticalSender = try {
      OpticalSender(source, setup(context, dirName, ids, existing), targetFrames)
    } catch (e: Exception) {
      PadDirs.dir(context, dirName).deleteRecursively()
      PadDirs.markConfirmed(context, dirName)
      throw e
    }

    /** The next frame to show, at most [sidePx] square. Show every frame it returns. */
    fun nextFrame(sidePx: UInt): OpticalImage = sender.nextFrame(sidePx)

    override fun status(): OpticalStatus = sender.status()
    override fun onCameraFrame(frame: OpticalCameraFrame): Boolean = sender.onCameraFrame(frame)
    override fun finishPad() = sender.finish(VernamChats.vault(context))
    override fun release() = sender.destroy()
  }

  /** The receiving phone. Refuses a pad larger than the free space allows (less a 256 MiB margin). */
  class Receive(context: Context, ids: PadTransfers.Identities, peerAci: String, existing: VernamPad?) :
    Session(context, PadDirs.newUnconfirmed(context), peerAci) {
    private val receiver: OpticalReceiver = try {
      val dir = PadDirs.dir(context, dirName)
      val free = (dir.takeIf { it.exists() } ?: dir.parentFile ?: dir).usableSpace - SPACE_MARGIN
      val max = minOf(MAX_PAD_BYTES, free.coerceAtLeast(0).toULong())
      OpticalReceiver(setup(context, dirName, ids, existing), max, VernamChats.vault(context))
    } catch (e: Exception) {
      PadDirs.dir(context, dirName).deleteRecursively()
      PadDirs.markConfirmed(context, dirName)
      throw e
    }

    /** The acknowledgement frame to show now, or null before pairing. Each call commits an acknowledgement: show every frame it returns. */
    fun controlFrame(sidePx: UInt): OpticalImage? = receiver.controlFrame(sidePx)

    override fun status(): OpticalStatus = receiver.status()
    override fun onCameraFrame(frame: OpticalCameraFrame): Boolean = receiver.onCameraFrame(frame)
    override fun finishPad() = receiver.finish()
    override fun release() = receiver.destroy()
  }
}
