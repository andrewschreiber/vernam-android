package chat.vernam.transfer

import chat.vernam.transfer.LocalNet.Kind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Which interfaces may carry a pad transfer (SPEC-v0 5.11, 5.12): Wi-Fi, hotspot and cable only. */
class LocalNetTest {
  private fun kind(name: String, excluded: Set<String> = emptySet(), wired: Set<String> = emptySet(), wifi: Set<String> = emptySet()) =
    LocalNet.kindOf(name, excluded, wired, wifi)

  @Test
  fun cellularVpnAndTunnelsAreNeverUsed() {
    for (name in listOf("rmnet0", "rmnet_data1", "ccmni0", "tun0", "tap0", "ppp0", "ipsec0", "wg0", "clat4", "v4-rmnet0", "dummy0", "p2p0", "lo", "sit0", "bond0", "radio0")) {
      assertNull(name, kind(name))
    }
  }

  @Test
  fun connectivityManagerVpnOrCellularWinsOverTheName() {
    // A VPN or a mobile network on an interface with a Wi-Fi-like or wired-like name.
    assertNull(kind("wlan0", excluded = setOf("wlan0")))
    assertNull(kind("eth0", excluded = setOf("eth0")))
  }

  @Test
  fun cableHotspotAndWifiAreSorted() {
    for (name in listOf("eth0", "usb0", "rndis0", "ncm0")) assertEquals(name, Kind.WIRED, kind(name))
    assertEquals(Kind.WIRED, kind("enx00e04c", wired = setOf("enx00e04c")))
    for (name in listOf("ap0", "swlan0", "wlan1")) assertEquals(name, Kind.HOTSPOT, kind(name))
    assertEquals(Kind.WIFI, kind("wlan0"))
    assertEquals(Kind.WIFI, kind("wlan1", wifi = setOf("wlan1")))
  }
}
