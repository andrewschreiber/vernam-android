package chat.vernam.entropy

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.ImageFormat
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.TotalCaptureResult
import android.media.Image
import android.media.ImageReader
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.util.Size
import android.view.Surface
import chat.vernam.ffi.CameraFrame
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.ceil

/**
 * A plain Camera2 `RAW_SENSOR` capture loop for `vernam-entropy` (docs/integration/android.md 6).
 *
 * - One `ImageReader(RAW_SENSOR)` at the full RAW size, plus an optional small preview surface.
 * - A `TEMPLATE_MANUAL` repeating request: auto exposure, focus and white balance off; noise
 *   reduction, edge, hot-pixel and shading correction off where the camera allows it; fixed ISO,
 *   exposure and frame duration.
 * - Each `Image` is paired with its `TotalCaptureResult` by sensor timestamp, so the frame carries
 *   the ISO, exposure, black and white level the sensor really used.
 * - A centred crop of `crop` x `crop` pixels with even offsets (the Bayer phase is unchanged) is
 *   copied out, and the `Image` is closed at once. Frames stay in memory and are never written.
 * - [Listener.onFrame] runs on one worker thread. While it is busy, new frames are dropped, so a
 *   slow consumer never queues RAW buffers.
 *
 * Use it only while the screen is in the foreground; [stop] in `onPause`.
 */
class RawCapture(
  context: Context,
  private val camera: RawProbe.RawCamera,
  crop: Int,
  private val listener: Listener,
) {
  interface Listener {
    /** On the worker thread. */
    fun onFrame(frame: CameraFrame)

    /** On the camera thread. */
    fun onError(message: String)
  }

  private val app = context.applicationContext
  private val manager = app.getSystemService(CameraManager::class.java)
  private val characteristics = manager.getCameraCharacteristics(camera.id)

  /** Crop side, even, at most the sensor's shorter side. */
  val crop: Int = (crop.coerceAtMost(minOf(camera.width, camera.height)) / 2) * 2

  private val thread = HandlerThread("vernam-raw").also { it.start() }
  private val handler = Handler(thread.looper)
  private val worker: ExecutorService = Executors.newSingleThreadExecutor { r -> Thread(r, "vernam-entropy") }
  private val busy = AtomicBoolean(false)

  private var device: CameraDevice? = null
  private var session: CameraCaptureSession? = null
  private var reader: ImageReader? = null
  private var previewSurface: Surface? = null

  @Volatile private var iso: Int = camera.maxUsefulIso
  @Volatile private var exposureNs: Long = camera.exposureRangeNs.first.coerceAtLeast(10_000_000L).coerceAtMost(camera.exposureRangeNs.last)
  /** 0: torch off. 1..[RawProbe.RawCamera.torchMaxLevel]: torch on (at that strength when it has levels). */
  @Volatile private var torch: Int = 0
  @Volatile private var closed = false

  private val pendingImages = HashMap<Long, Image>()
  private val pendingResults = HashMap<Long, TotalCaptureResult>()

  /** Opens the camera and starts the repeating request. Needs the CAMERA permission. */
  @SuppressLint("MissingPermission")
  fun start(preview: Surface?, iso: Int, exposureNs: Long, torch: Int = 0) {
    this.iso = iso
    this.exposureNs = exposureNs
    this.torch = torch
    this.previewSurface = preview
    handler.post {
      try {
        manager.openCamera(camera.id, object : CameraDevice.StateCallback() {
          override fun onOpened(d: CameraDevice) {
            if (closed) {
              d.close()
              return
            }
            device = d
            createSession(d)
          }

          override fun onDisconnected(d: CameraDevice) {
            d.close()
            device = null
            listener.onError("the camera was disconnected (another app may use it)")
          }

          override fun onError(d: CameraDevice, error: Int) {
            d.close()
            device = null
            listener.onError("camera error $error")
          }
        }, handler)
      } catch (e: CameraAccessException) {
        listener.onError("camera access failed: ${e.reason}")
      } catch (e: SecurityException) {
        listener.onError("no camera permission")
      }
    }
  }

  /** Changes ISO and exposure. Frames after the change carry the new values. */
  fun update(iso: Int, exposureNs: Long) {
    this.iso = iso
    this.exposureNs = exposureNs
    handler.post { repeat() }
  }

  /** Torch off (0) or on at [level]; it goes off when the camera closes. */
  fun setTorch(level: Int) {
    if (level == torch) return
    torch = level
    handler.post { repeat() }
  }

  /** Closes the camera. [onClosed] runs on the camera thread once the device is closed. */
  fun stop(onClosed: (() -> Unit)? = null) {
    closed = true
    handler.post {
      try {
        session?.close()
      } catch (_: Exception) {
      }
      session = null
      device?.close()
      device = null
      synchronized(pendingImages) {
        pendingImages.values.forEach { it.close() }
        pendingImages.clear()
        pendingResults.clear()
      }
      reader?.close()
      reader = null
      onClosed?.invoke()
      thread.quitSafely()
    }
    worker.shutdown()
  }

  @Suppress("DEPRECATION")
  private fun createSession(d: CameraDevice) {
    val r = ImageReader.newInstance(camera.width, camera.height, ImageFormat.RAW_SENSOR, 4)
    r.setOnImageAvailableListener({ onImage(it) }, handler)
    reader = r
    val surfaces = listOfNotNull(r.surface, previewSurface)
    try {
      d.createCaptureSession(surfaces, object : CameraCaptureSession.StateCallback() {
        override fun onConfigured(s: CameraCaptureSession) {
          if (closed) {
            s.close()
            return
          }
          session = s
          repeat()
        }

        override fun onConfigureFailed(s: CameraCaptureSession) {
          listener.onError("this camera cannot stream RAW frames with a preview")
        }
      }, handler)
    } catch (e: CameraAccessException) {
      listener.onError("camera access failed: ${e.reason}")
    }
  }

  private fun repeat() {
    val d = device ?: return
    val s = session ?: return
    val r = reader ?: return
    try {
      val b = d.createCaptureRequest(CameraDevice.TEMPLATE_MANUAL)
      b.addTarget(r.surface)
      previewSurface?.let { b.addTarget(it) }
      b.set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_OFF)
      b.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_OFF)
      b.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_OFF)
      b.set(CaptureRequest.CONTROL_AWB_MODE, CameraMetadata.CONTROL_AWB_MODE_OFF)
      val t = torch.coerceIn(0, camera.torchMaxLevel)
      if (t > 0) {
        // FLASH_MODE applies with AE off (CONTROL_MODE_OFF): the torch is on for every frame.
        b.set(CaptureRequest.FLASH_MODE, CameraMetadata.FLASH_MODE_TORCH)
        if (camera.torchMaxLevel > 1 && Build.VERSION.SDK_INT >= 35) b.set(CaptureRequest.FLASH_STRENGTH_LEVEL, t)
      } else {
        b.set(CaptureRequest.FLASH_MODE, CameraMetadata.FLASH_MODE_OFF)
      }
      if (offAllowed(CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES, CameraMetadata.NOISE_REDUCTION_MODE_OFF)) {
        b.set(CaptureRequest.NOISE_REDUCTION_MODE, CameraMetadata.NOISE_REDUCTION_MODE_OFF)
      }
      if (offAllowed(CameraCharacteristics.EDGE_AVAILABLE_EDGE_MODES, CameraMetadata.EDGE_MODE_OFF)) {
        b.set(CaptureRequest.EDGE_MODE, CameraMetadata.EDGE_MODE_OFF)
      }
      if (offAllowed(CameraCharacteristics.HOT_PIXEL_AVAILABLE_HOT_PIXEL_MODES, CameraMetadata.HOT_PIXEL_MODE_OFF)) {
        b.set(CaptureRequest.HOT_PIXEL_MODE, CameraMetadata.HOT_PIXEL_MODE_OFF)
      }
      if (Build.VERSION.SDK_INT >= 28 && offAllowed(CameraCharacteristics.SHADING_AVAILABLE_MODES, CameraMetadata.SHADING_MODE_OFF)) {
        b.set(CaptureRequest.SHADING_MODE, CameraMetadata.SHADING_MODE_OFF)
      }
      b.set(CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE, CameraMetadata.STATISTICS_LENS_SHADING_MAP_MODE_OFF)
      val exp = exposureNs.coerceIn(camera.exposureRangeNs.first, camera.exposureRangeNs.last)
      b.set(CaptureRequest.SENSOR_SENSITIVITY, iso.coerceIn(camera.isoRange.first, camera.isoRange.last))
      b.set(CaptureRequest.SENSOR_EXPOSURE_TIME, exp)
      b.set(CaptureRequest.SENSOR_FRAME_DURATION, maxOf(exp, camera.minFrameNs))
      s.setRepeatingRequest(b.build(), object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(session: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult) {
          val ts = result.get(android.hardware.camera2.CaptureResult.SENSOR_TIMESTAMP) ?: return
          match(ts, null, result)
        }
      }, handler)
    } catch (e: CameraAccessException) {
      listener.onError("camera access failed: ${e.reason}")
    } catch (e: IllegalStateException) {
      Log.w(TAG, "session closed while updating the request")
    }
  }

  private fun offAllowed(key: CameraCharacteristics.Key<IntArray>, off: Int): Boolean =
    characteristics.get(key)?.contains(off) == true

  private fun onImage(r: ImageReader) {
    val image = try {
      r.acquireNextImage()
    } catch (e: IllegalStateException) {
      null
    } ?: return
    match(image.timestamp, image, null)
  }

  /** Pairs an image with its result by timestamp. Runs on the camera thread. */
  private fun match(ts: Long, image: Image?, result: TotalCaptureResult?) {
    val pair: Pair<Image, TotalCaptureResult>? = synchronized(pendingImages) {
      if (image != null) {
        val res = pendingResults.remove(ts)
        if (res != null) image to res else {
          pendingImages[ts] = image
          null
        }
      } else {
        val img = pendingImages.remove(ts)
        if (img != null) img to result!! else {
          pendingResults[ts] = result!!
          null
        }
      }
    }
    // Drop stale halves: an image whose result never came holds a RAW buffer.
    synchronized(pendingImages) {
      while (pendingImages.size > 2) {
        val oldest = pendingImages.keys.min()
        pendingImages.remove(oldest)?.close()
      }
      while (pendingResults.size > 8) pendingResults.remove(pendingResults.keys.min())
    }
    pair ?: return
    val (img, res) = pair
    if (closed || !busy.compareAndSet(false, true)) {
      img.close()
      return
    }
    val frame = try {
      toFrame(img, res)
    } catch (e: Exception) {
      Log.w(TAG, "frame copy failed", e)
      null
    } finally {
      img.close()
    }
    if (frame == null) {
      busy.set(false)
      return
    }
    try {
      worker.execute {
        try {
          listener.onFrame(frame)
        } finally {
          busy.set(false)
        }
      }
    } catch (e: java.util.concurrent.RejectedExecutionException) {
      busy.set(false)
    }
  }

  private fun toFrame(img: Image, res: TotalCaptureResult): CameraFrame {
    val plane = img.planes[0]
    val buf = plane.buffer
    val stride = plane.rowStride
    val pixelStride = plane.pixelStride
    require(pixelStride == 2) { "RAW_SENSOR pixel stride $pixelStride, expected 2" }
    val x0 = ((img.width - crop) / 4) * 2
    val y0 = ((img.height - crop) / 4) * 2
    val rowBytes = crop * 2
    val out = ByteArray(rowBytes * crop)
    for (row in 0 until crop) {
      buf.position((y0 + row) * stride + x0 * 2)
      buf.get(out, row * rowBytes, rowBytes)
    }
    val black: Int = if (Build.VERSION.SDK_INT >= 28) {
      res.get(android.hardware.camera2.CaptureResult.SENSOR_DYNAMIC_BLACK_LEVEL)?.maxOrNull()?.let { ceil(it.toDouble()).toInt() } ?: camera.blackLevel
    } else {
      camera.blackLevel
    }
    val white: Int = if (Build.VERSION.SDK_INT >= 28) {
      res.get(android.hardware.camera2.CaptureResult.SENSOR_DYNAMIC_WHITE_LEVEL) ?: camera.whiteLevel
    } else {
      camera.whiteLevel
    }
    return CameraFrame(
      width = crop.toUInt(),
      height = crop.toUInt(),
      rowStride = rowBytes.toUInt(),
      cfa = camera.cfa,
      blackLevel = black.coerceIn(0, 65535).toUShort(),
      whiteLevel = white.coerceIn(0, 65535).toUShort(),
      iso = (res.get(android.hardware.camera2.CaptureResult.SENSOR_SENSITIVITY) ?: iso).toUInt(),
      exposureNs = (res.get(android.hardware.camera2.CaptureResult.SENSOR_EXPOSURE_TIME) ?: exposureNs).toULong(),
      data = out,
    )
  }

  companion object {
    private const val TAG = "VernamRawCapture"

    /** A small `SurfaceTexture` preview size for [camera], or null. */
    @JvmStatic
    fun previewSizeFor(context: Context, camera: RawProbe.RawCamera): Size? {
      val c = context.getSystemService(CameraManager::class.java).getCameraCharacteristics(camera.id)
      val map = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: return null
      return map.getOutputSizes(SurfaceTexture::class.java)
        ?.filter { it.width <= 1280 && it.height <= 960 }
        ?.maxByOrNull { it.width.toLong() * it.height }
    }
  }
}
