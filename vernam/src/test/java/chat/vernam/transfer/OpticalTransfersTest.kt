package chat.vernam.transfer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * The optical pad length chosen from a source (SPEC-v0 5.13): the largest frame count whose source
 * need fits, never below the 16 MiB minimum and never above the app's cap. The numbers mirror the
 * core's `optical_source_bytes` (pad + a quarter + 64 frames) with 8 530 bytes per frame.
 */
class OpticalTransfersTest {

  private val frameBytes = 8530uL
  private val minFrames = (16uL * 1024uL * 1024uL + frameBytes - 1uL) / frameBytes
  private val maxFrames = OpticalTransfers.MAX_PAD_BYTES / frameBytes
  private val need = { frames: ULong -> val pad = frames * frameBytes; pad + pad / 4uL + 64uL * frameBytes }

  @Test
  fun tooSmallSourceGivesNull() {
    assertNull(OpticalTransfers.targetFramesFor(need(minFrames) - 1uL, minFrames, maxFrames, need))
  }

  @Test
  fun exactMinimum() {
    assertEquals(minFrames, OpticalTransfers.targetFramesFor(need(minFrames), minFrames, maxFrames, need))
  }

  @Test
  fun largestThatFits() {
    val len = 64uL * 1024uL * 1024uL
    val frames = OpticalTransfers.targetFramesFor(len, minFrames, maxFrames, need)!!
    assert(need(frames) <= len)
    assert(need(frames + 1uL) > len)
  }

  @Test
  fun cappedAtMax() {
    assertEquals(maxFrames, OpticalTransfers.targetFramesFor(ULong.MAX_VALUE / 2uL, minFrames, maxFrames, need))
  }
}
