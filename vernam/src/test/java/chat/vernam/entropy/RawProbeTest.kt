package chat.vernam.entropy

import android.hardware.camera2.CameraMetadata
import chat.vernam.ffi.BayerPattern
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The RAW refusal contract (SPEC-v0 4): a camera feeds the generator only with RAW + manual
 * sensor control and a Bayer filter. Otherwise the device is refused with a reason per camera,
 * never handed processed frames.
 */
class RawProbeTest {

  private fun facts(
    id: String,
    facing: Int = CameraMetadata.LENS_FACING_BACK,
    caps: Set<Int> = setOf(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_RAW, CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR),
    cfa: Int = CameraMetadata.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_GRBG,
  ) = RawProbe.Facts(
    id = id,
    facing = facing,
    capabilities = caps,
    rawSizes = listOf(4000 to 3000, 2000 to 1500),
    rawMinFrameNs = mapOf((4000 to 3000) to 66_666_666L),
    cfa = cfa,
    isoRange = 50..6400,
    maxAnalogIso = 800,
    exposureRangeNs = 10_000L..1_000_000_000L,
    whiteLevel = 1023,
    blackLevelPattern = listOf(64, 64, 65, 64),
    noiseReductionModes = setOf(CameraMetadata.NOISE_REDUCTION_MODE_OFF, CameraMetadata.NOISE_REDUCTION_MODE_FAST),
  )

  @Test
  fun refusesWithoutRawManualOrBayer() {
    val r = RawProbe.evaluate(
      listOf(
        facts("0", caps = setOf(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR)),
        facts("1", caps = setOf(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_RAW)),
        facts("2", cfa = CameraMetadata.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_MONO),
      )
    )
    assertTrue(r is RawProbe.Result.Refused)
    assertEquals(3, (r as RawProbe.Result.Refused).reasons.size)
    assertTrue(RawProbe.evaluate(emptyList()) is RawProbe.Result.Refused)
  }

  @Test
  fun picksBackCameraFirstAtFullSizeWithConservativeLevels() {
    val r = RawProbe.evaluate(listOf(facts("1", facing = CameraMetadata.LENS_FACING_FRONT), facts("0")))
    val cams = (r as RawProbe.Result.Supported).cameras
    assertEquals(listOf("0", "1"), cams.map { it.id })
    val c = cams[0]
    assertEquals(4000 to 3000, c.width to c.height)
    assertEquals(BayerPattern.GRBG, c.cfa)
    // ISO above the analog limit only scales noise; the highest black level under-credits signal.
    assertEquals(800, c.maxUsefulIso)
    assertEquals(65, c.blackLevel)
    assertEquals(66_666_666L, c.minFrameNs)
  }
}
