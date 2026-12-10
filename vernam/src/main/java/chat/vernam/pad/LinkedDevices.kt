package chat.vernam.pad

import chat.vernam.ffi.DeviceInfo
import chat.vernam.ffi.RegionId

/**
 * The primary's view of its linked devices' pad shares (SPEC-v0 2.10), from `VernamPad.deviceInfo`.
 * Pure, tested by `LinkedDevicesTest`.
 */
object LinkedDevices {
  /** The share a new linked device gets unless the user picks another (1..90 %). */
  const val DEFAULT_SHARE_PERCENT = 20
  const val MIN_SHARE_PERCENT = 1
  const val MAX_SHARE_PERCENT = 90

  /** One live (not revoked) share. [textBytes]: the keystream of my text region it was given. */
  data class Share(val padDevice: UInt, val exported: Boolean, val textBytes: ULong)

  fun clampShare(percent: Int): Int = percent.coerceIn(MIN_SHARE_PERCENT, MAX_SHARE_PERCENT)

  /** True when this copy is the primary (device 0), the only one that gives and revokes shares. */
  fun isPrimary(info: DeviceInfo): Boolean = info.device == 0u

  /** The live shares, in device order. */
  fun shares(info: DeviceInfo): List<Share> = info.linked.filter { !it.revoked }.sortedBy { it.device }.map { l ->
    val text = info.assignments
      .filter { it.ownParty && it.device == l.device && !it.revoked && (it.region == RegionId.TEXT_IR || it.region == RegionId.TEXT_RI) }
      .fold(0uL) { sum, a -> sum + (a.ksEnd - a.ksStart) }
    Share(l.device, l.exported, text)
  }
}
