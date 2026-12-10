package chat.vernam.pad

import android.graphics.Bitmap
import androidx.camera.core.ImageProxy
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import chat.vernam.ffi.OpticalCameraFormat
import chat.vernam.ffi.OpticalCameraFrame
import chat.vernam.ffi.OpticalImage
import chat.vernam.ffi.OpticalPhase
import chat.vernam.ffi.OpticalStatus
import chat.vernam.ffi.TransferException
import chat.vernam.transfer.OpticalTransfers
import chat.vernam.transfer.PadTransfers
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import java.nio.ByteBuffer

/**
 * Drives one optical session (SPEC-v0 5.13) at the display rate: the sender shows every data frame
 * [OpticalTransfers.Send.nextFrame] returns, the receiver every acknowledgement frame
 * [OpticalTransfers.Receive.controlFrame] returns, and each camera frame goes to the session
 * ([onCameraFrame], from the camera's analysis thread). [run] ends with the pad for the verify-code
 * compare, or throws. It always closes the session.
 *
 * A side that sees no progress gives up ([Stalled]): [PAIRING_TIMEOUT_MS] while pairing (the users
 * are still placing the phones), [STALL_TIMEOUT_MS] after. A receiver that refuses the existing pad
 * (SPEC-v0 5.14) shows nothing more, so this timeout is how its sender ends.
 */
class OpticalLoop(private val session: OpticalTransfers.Session, private val sidePx: UInt) {

  /** No progress for too long. Nothing was saved. */
  class Stalled : Exception("optical session stalled")

  private val _frame = mutableStateOf<ImageBitmap?>(null)
  val frame: State<ImageBitmap?> = _frame

  private val _status = mutableStateOf<OpticalStatus?>(null)
  val status: State<OpticalStatus?> = _status

  @Volatile private var error: Exception? = null
  @Volatile private var stopped = false

  val sending: Boolean get() = session is OpticalTransfers.Send

  /** A camera frame, on the camera's analysis thread. A session-failing error ends [run]. */
  fun onCameraFrame(frame: OpticalCameraFrame) {
    if (stopped) return
    try {
      session.onCameraFrame(frame)
    } catch (e: TransferException) {
      if (!stopped && error == null) error = e
    } catch (e: IllegalStateException) {
      // The session was closed while this frame was decoding.
    }
  }

  /** Ends [run] with a cancellation. */
  fun stop() {
    stopped = true
  }

  suspend fun run(): PadTransfers.Pending = withContext(Dispatchers.Default) {
    try {
      var lastKey: Pair<OpticalPhase, ULong>? = null
      var lastChange = System.currentTimeMillis()
      var lastStatusPost = 0L
      while (true) {
        if (stopped || !isActive) throw TransferException.Cancelled()
        error?.let { throw it }
        val started = System.currentTimeMillis()
        val image = when (session) {
          is OpticalTransfers.Send -> session.nextFrame(sidePx)
          is OpticalTransfers.Receive -> session.controlFrame(sidePx)
        }
        if (image != null) {
          val bitmap = bitmapOf(image).asImageBitmap()
          withContext(Dispatchers.Main) { _frame.value = bitmap }
        }
        val st = session.status()
        when (st.phase) {
          OpticalPhase.COMPLETE -> {
            withContext(Dispatchers.Main) { _status.value = st }
            return@withContext session.finish()
          }
          OpticalPhase.FAILED -> throw error ?: TransferException.Protocol("the optical session failed")
          else -> Unit
        }
        val key = st.phase to (st.framesConfirmed + st.framesSeen)
        val now = System.currentTimeMillis()
        if (key != lastKey) {
          lastKey = key
          lastChange = now
        } else if (now - lastChange > if (st.phase == OpticalPhase.PAIRING) PAIRING_TIMEOUT_MS else STALL_TIMEOUT_MS) {
          throw Stalled()
        }
        if (now - lastStatusPost > 250) {
          lastStatusPost = now
          withContext(Dispatchers.Main) { _status.value = st }
        }
        delay((FRAME_INTERVAL_MS - (System.currentTimeMillis() - started)).coerceAtLeast(1))
      }
      @Suppress("UNREACHABLE_CODE")
      throw IllegalStateException()
    } finally {
      stopped = true
      session.close()
    }
  }

  companion object {
    /** About 15 frames a second: the low end of the 15-30 Hz the core describes, to start with. */
    const val FRAME_INTERVAL_MS = 66L
    const val PAIRING_TIMEOUT_MS = 180_000L
    const val STALL_TIMEOUT_MS = 60_000L

    /** An [OpticalImage] (opaque RGBA) as a bitmap. `ARGB_8888` is RGBA in memory. */
    @JvmStatic
    fun bitmapOf(image: OpticalImage): Bitmap {
      val b = Bitmap.createBitmap(image.width.toInt(), image.height.toInt(), Bitmap.Config.ARGB_8888)
      b.copyPixelsFromBuffer(ByteBuffer.wrap(image.rgba))
      return b
    }

    /**
     * A CameraX `YUV_420_888` frame as an [OpticalCameraFrame]. The planes are copied: the core
     * copies them again, and the proxy must be closed by the caller right after.
     */
    @JvmStatic
    fun cameraFrameOf(image: ImageProxy): OpticalCameraFrame {
      val (y, u, v) = image.planes
      return OpticalCameraFrame(
        width = image.width.toUInt(),
        height = image.height.toUInt(),
        format = OpticalCameraFormat.YUV420_PLANAR,
        plane0 = y.buffer.bytes(),
        stride0 = y.rowStride.toUInt(),
        plane1 = u.buffer.bytes(),
        plane2 = v.buffer.bytes(),
        uvStride = u.rowStride.toUInt(),
        uvPixelStride = u.pixelStride.toUInt(),
        fullRange = true,
      )
    }

    private fun ByteBuffer.bytes(): ByteArray {
      val b = duplicate()
      b.rewind()
      return ByteArray(b.remaining()).also { b.get(it) }
    }

  }
}
