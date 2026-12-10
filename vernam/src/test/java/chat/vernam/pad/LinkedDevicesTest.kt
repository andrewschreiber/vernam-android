package chat.vernam.pad

import chat.vernam.ffi.Assignment
import chat.vernam.ffi.DeviceInfo
import chat.vernam.ffi.LinkedDevice
import chat.vernam.ffi.RegionId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The pad screen's share list: live shares only, sized by my text entries of that device. */
class LinkedDevicesTest {
  private fun a(region: RegionId, ownParty: Boolean, device: UInt, start: ULong, end: ULong, revoked: Boolean = false) =
    Assignment(region, ownParty, device, start, end, 0uL, 1uL, revoked, 0uL)

  @Test
  fun sharesCountOwnTextEntriesOfLiveDevices() {
    val info = DeviceInfo(
      device = 0u,
      assignments = listOf(
        a(RegionId.TEXT_IR, true, 0u, 0uL, 700uL),
        a(RegionId.TEXT_IR, true, 2u, 700uL, 1000uL),
        a(RegionId.BULK_IR, true, 2u, 0uL, 5000uL), // not text
        a(RegionId.TEXT_RI, false, 2u, 0uL, 9999uL), // the peer's device 2
        a(RegionId.TEXT_IR, true, 1u, 1000uL, 1100uL, revoked = true),
      ),
      linked = listOf(LinkedDevice(2u, exported = true, revoked = false), LinkedDevice(1u, exported = false, revoked = true)),
    )
    assertTrue(LinkedDevices.isPrimary(info))
    assertEquals(listOf(LinkedDevices.Share(2u, true, 300uL)), LinkedDevices.shares(info))
    assertFalse(LinkedDevices.isPrimary(info.copy(device = 3u)))
    assertEquals(1, LinkedDevices.clampShare(0))
    assertEquals(90, LinkedDevices.clampShare(100))
  }
}
