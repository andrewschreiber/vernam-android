package chat.vernam.entropy

import android.content.Context
import chat.vernam.VernamStorage
import chat.vernam.ffi.EntropyCalibration
import chat.vernam.ffi.EntropyException
import chat.vernam.ffi.PadSource
import java.io.File
import java.io.FileOutputStream
import java.io.IOException

/**
 * Process-wide hand-off between the RAW capture screen and the pad screen, plus calibration
 * storage.
 *
 * - **Calibration** (`VCAL2`, SPEC-v0 4) is kept per camera in `no_backup/vernam/calibration/`.
 *   It describes the sensor (gain step, photon transfer, masked pixels), not any pad.
 * - **Pad source:** the capture screen leaves one [PadSource] here with [offer]; the pad screen
 *   takes it with [take]. A `PadSource` is a Rust object: its bytes never enter Kotlin memory and
 *   cannot travel in an `Intent`. It lives only in this process; if the process dies, the bytes
 *   are gone and the user captures again. Nothing is written to disk.
 */
object EntropyHub {
  private const val DIR = "calibration"

  @Volatile
  private var source: PadSource? = null

  /** Leaves [s] for the pad screen. A source that was not taken is dropped (zeroized by Rust). */
  @JvmStatic
  @Synchronized
  fun offer(s: PadSource) {
    source?.destroy()
    source = s
  }

  /** The waiting source, or null. The caller owns it afterwards. */
  @JvmStatic
  @Synchronized
  fun take(): PadSource? = source.also { source = null }

  /** Size and grade of the waiting source, without taking it. */
  @JvmStatic
  @Synchronized
  fun peek(): PadSource? = source?.takeIf { !it.isSpent() }

  @JvmStatic
  @Synchronized
  fun discard() {
    source?.destroy()
    source = null
  }

  private fun file(context: Context, cameraId: String): File {
    val safe = cameraId.filter { it.isLetterOrDigit() }.ifEmpty { "0" }
    return File(File(VernamStorage.root(context), DIR).also { it.mkdirs() }, "camera-$safe.vcal")
  }

  /**
   * The stored calibration of [cameraId], or null (none, or it no longer parses). A calibration
   * stored by an older core format (`VCAL1`, [EntropyException.StaleCalibration]) is deleted and
   * passed to [onStale]: the camera must be calibrated again.
   */
  @JvmStatic
  fun loadCalibration(context: Context, cameraId: String, onStale: (EntropyException.StaleCalibration) -> Unit = {}): EntropyCalibration? {
    val f = file(context, cameraId)
    if (!f.isFile) return null
    return try {
      EntropyCalibration.fromBytes(f.readBytes())
    } catch (e: EntropyException.StaleCalibration) {
      f.delete()
      onStale(e)
      null
    } catch (e: EntropyException) {
      null
    }
  }

  /**
   * The device's frame ledger (core SPEC-v0 section 4). One path for the life of the install:
   * app-private no-backup storage next to the calibrations, never a cache dir, and not removed by
   * [deleteCalibration] (a new calibration keeps the frames already seen).
   */
  @JvmStatic
  fun ledgerPath(context: Context): String =
    File(File(VernamStorage.root(context), DIR).also { it.mkdirs() }, "frames.ledger").absolutePath

  @JvmStatic
  fun saveCalibration(context: Context, cameraId: String, calibration: EntropyCalibration) {
    val f = file(context, cameraId)
    val tmp = File(f.parentFile, f.name + ".tmp")
    FileOutputStream(tmp).use {
      it.write(calibration.toBytes())
      it.fd.sync()
    }
    if (!tmp.renameTo(f)) throw IOException("rename $tmp")
  }

  @JvmStatic
  fun deleteCalibration(context: Context, cameraId: String) {
    file(context, cameraId).delete()
  }
}
