package chat.vernam.entropy

import android.content.Context
import android.graphics.ImageFormat
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.os.Build
import chat.vernam.ffi.BayerPattern

/**
 * Which cameras can feed `vernam-entropy` (SPEC-v0 4): Camera2 `RAW_SENSOR` with manual sensor
 * control, a Bayer colour filter, and noise reduction that can be turned off. A device with none
 * gets a refusal with reasons; the app never falls back to processed (JPEG/YUV) frames, whose
 * noise is no longer the sensor's shot noise.
 *
 * [evaluate] is pure (tested); [probe] reads `CameraCharacteristics`.
 */
object RawProbe {

  /** What the probe reads from one camera. Plain values, so [evaluate] runs in a unit test. */
  data class Facts(
    val id: String,
    val facing: Int?,
    val capabilities: Set<Int>,
    /** RAW_SENSOR output sizes (width, height). */
    val rawSizes: List<Pair<Int, Int>>,
    /** Min frame duration per RAW size, ns (0 when unknown). */
    val rawMinFrameNs: Map<Pair<Int, Int>, Long>,
    val cfa: Int?,
    val isoRange: IntRange?,
    val maxAnalogIso: Int?,
    val exposureRangeNs: LongRange?,
    val whiteLevel: Int?,
    val blackLevelPattern: List<Int>,
    val noiseReductionModes: Set<Int>,
    /** 0: no flash unit. 1: a torch that is only on or off. More: torch strength levels 1..n. */
    val torchMaxLevel: Int = 0,
  )

  /** A camera that passed: the values the capture screen needs. */
  data class RawCamera(
    val id: String,
    val facing: Int?,
    val width: Int,
    val height: Int,
    val cfa: BayerPattern,
    val isoRange: IntRange,
    /** ISO at or under the analog limit: digital gain adds no new noise, only scales it. */
    val maxUsefulIso: Int,
    val exposureRangeNs: LongRange,
    val minFrameNs: Long,
    val whiteLevel: Int,
    /** The highest black level of the four CFA channels (the FFI takes one level). */
    val blackLevel: Int,
    /** 0: no torch. 1: on or off only. More: `FLASH_STRENGTH_LEVEL` 1..n (Android 15+). */
    val torchMaxLevel: Int = 0,
  ) {
    val isFront: Boolean get() = facing == CameraMetadata.LENS_FACING_FRONT

    /** Frames per second at the shortest frame duration, or null when unknown. */
    val maxFps: Double? get() = if (minFrameNs > 0) 1e9 / minFrameNs else null
  }

  sealed interface Result {
    data class Supported(val cameras: List<RawCamera>) : Result
    data class Refused(val reasons: List<String>) : Result
  }

  /** Why one camera cannot be used, or null when it can. */
  @JvmStatic
  fun check(f: Facts): String? {
    val raw = CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_RAW
    val manual = CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR
    return when {
      raw !in f.capabilities -> "camera ${f.id}: no RAW capture capability"
      manual !in f.capabilities -> "camera ${f.id}: no manual sensor control (ISO and exposure)"
      f.rawSizes.isEmpty() -> "camera ${f.id}: no RAW_SENSOR output size"
      bayer(f.cfa) == null -> "camera ${f.id}: not a Bayer RGGB/BGGR/GRBG/GBRG sensor (monochrome, NIR or RGB)"
      f.isoRange == null || f.exposureRangeNs == null -> "camera ${f.id}: no ISO or exposure range"
      f.whiteLevel == null || f.whiteLevel <= 0 -> "camera ${f.id}: no white level"
      f.blackLevelPattern.size != 4 -> "camera ${f.id}: no black level pattern"
      CameraMetadata.NOISE_REDUCTION_MODE_OFF !in f.noiseReductionModes && f.noiseReductionModes.isNotEmpty() ->
        "camera ${f.id}: noise reduction cannot be turned off"
      else -> null
    }
  }

  /** Every usable camera, back cameras first, or every reason when there is none. */
  @JvmStatic
  fun evaluate(all: List<Facts>): Result {
    if (all.isEmpty()) return Result.Refused(listOf("this device reports no camera"))
    val reasons = ArrayList<String>()
    val ok = ArrayList<RawCamera>()
    for (f in all) {
      val why = check(f)
      if (why != null) {
        reasons += why
        continue
      }
      val size = f.rawSizes.maxBy { it.first.toLong() * it.second }
      val iso = f.isoRange!!
      ok += RawCamera(
        id = f.id,
        facing = f.facing,
        width = size.first,
        height = size.second,
        cfa = bayer(f.cfa)!!,
        isoRange = iso,
        maxUsefulIso = (f.maxAnalogIso ?: iso.last).coerceIn(iso.first, iso.last),
        exposureRangeNs = f.exposureRangeNs!!,
        minFrameNs = f.rawMinFrameNs[size] ?: 0L,
        whiteLevel = f.whiteLevel!!,
        blackLevel = f.blackLevelPattern.max(),
        torchMaxLevel = f.torchMaxLevel,
      )
    }
    return if (ok.isEmpty()) Result.Refused(reasons) else Result.Supported(ok.sortedBy { if (it.facing == CameraMetadata.LENS_FACING_BACK) 0 else 1 })
  }

  @JvmStatic
  fun bayer(cfa: Int?): BayerPattern? = when (cfa) {
    CameraMetadata.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_RGGB -> BayerPattern.RGGB
    CameraMetadata.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_GRBG -> BayerPattern.GRBG
    CameraMetadata.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_GBRG -> BayerPattern.GBRG
    CameraMetadata.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_BGGR -> BayerPattern.BGGR
    else -> null
  }

  /** Reads every camera's characteristics. Needs no permission. */
  @JvmStatic
  fun probe(context: Context): Result {
    val manager = context.getSystemService(CameraManager::class.java) ?: return Result.Refused(listOf("no camera service"))
    val facts = try {
      manager.cameraIdList.map { id -> facts(id, manager.getCameraCharacteristics(id)) }
    } catch (e: CameraAccessException) {
      return Result.Refused(listOf("camera access failed: ${e.reason}"))
    }
    return evaluate(facts)
  }

  private fun torchMaxLevel(c: CameraCharacteristics): Int {
    if (c.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) != true) return 0
    val levels = if (Build.VERSION.SDK_INT >= 35) c.get(CameraCharacteristics.FLASH_TORCH_STRENGTH_MAX_LEVEL) else null
    return (levels ?: 1).coerceAtLeast(1)
  }

  private fun facts(id: String, c: CameraCharacteristics): Facts {
    val map = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
    val sizes = map?.getOutputSizes(ImageFormat.RAW_SENSOR)?.toList().orEmpty()
    val black = c.get(CameraCharacteristics.SENSOR_BLACK_LEVEL_PATTERN)
    val blackList = if (black == null) emptyList() else {
      val arr = IntArray(4)
      black.copyTo(arr, 0)
      arr.toList()
    }
    val iso = c.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)
    val exp = c.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
    return Facts(
      id = id,
      facing = c.get(CameraCharacteristics.LENS_FACING),
      capabilities = c.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)?.toSet().orEmpty(),
      rawSizes = sizes.map { it.width to it.height },
      rawMinFrameNs = sizes.associate { (it.width to it.height) to (map?.getOutputMinFrameDuration(ImageFormat.RAW_SENSOR, it) ?: 0L) },
      cfa = c.get(CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT),
      isoRange = iso?.let { it.lower..it.upper },
      maxAnalogIso = c.get(CameraCharacteristics.SENSOR_MAX_ANALOG_SENSITIVITY),
      exposureRangeNs = exp?.let { it.lower..it.upper },
      whiteLevel = c.get(CameraCharacteristics.SENSOR_INFO_WHITE_LEVEL),
      blackLevelPattern = blackList,
      noiseReductionModes = c.get(CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES)?.toSet().orEmpty(),
      torchMaxLevel = torchMaxLevel(c),
    )
  }
}
