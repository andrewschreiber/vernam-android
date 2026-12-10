package chat.vernam.pad

import chat.vernam.ffi.PadBudget
import chat.vernam.ffi.RegionBudget
import chat.vernam.ffi.RegionId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The per-direction budget (SPEC-v0 2.1): "you can send" counts only my regions, "peer can send"
 * only the peer's, and the reserve is never counted as either side's region.
 */
class PadBudgetsTest {

  @Test
  fun splitsByDirection() {
    val b = PadBudget(
      regions = listOf(
        RegionBudget(RegionId.TEXT_IR, mine = true, len = 1000uL, remaining = 400uL, messagesLeft = 1uL),
        RegionBudget(RegionId.TEXT_RI, mine = false, len = 1000uL, remaining = 900uL, messagesLeft = 3uL),
        RegionBudget(RegionId.BULK_IR, mine = true, len = 5000uL, remaining = 5000uL, messagesLeft = 0uL),
        RegionBudget(RegionId.BULK_RI, mine = false, len = 5000uL, remaining = 1000uL, messagesLeft = 0uL),
        RegionBudget(RegionId.CONTROL_IR, mine = true, len = 50uL, remaining = 50uL, messagesLeft = 0uL),
        RegionBudget(RegionId.CONTROL_RI, mine = false, len = 50uL, remaining = 10uL, messagesLeft = 0uL),
        RegionBudget(RegionId.RESERVE, mine = true, len = 9000uL, remaining = 9000uL, messagesLeft = 0uL),
      ),
      ownedSlabs = 2u,
      slabBytesRemaining = 2048uL,
      textMessagesLeft = 9uL,
      bulkBytesRemaining = 5000uL,
    )
    val s = PadBudgets.split(b)
    assertEquals(400uL, s.mine.textBytes)
    assertEquals(9uL, s.mine.textMessages) // the FFI total, own slabs included
    assertEquals(5000uL, s.mine.bulkBytes)
    assertEquals(50uL, s.mine.controlBytes)
    assertEquals(900uL, s.peer.textBytes)
    assertEquals(3uL, s.peer.textMessages)
    assertEquals(1000uL, s.peer.bulkBytes)
    assertEquals(10uL, s.peer.controlBytes)
    assertEquals(0.4f, s.mine.textFraction, 1e-6f)
    assertEquals(2u, s.reserveSlabsOwned)
  }

  /**
   * A burned copy (SPEC-v0 2.8) found a rollback and has every send lane spent, control included.
   * A copy that only ran out of text and bulk can still send controls, and a pad used to the end
   * with no rollback is used up, not burned: neither is "stopped sending".
   */
  @Test
  fun stoppedSendingOnlyAfterARollbackWithEveryLaneSpent() {
    fun budget(control: ULong, slabBytes: ULong = 0uL) = PadBudget(
      regions = listOf(
        RegionBudget(RegionId.TEXT_IR, mine = true, len = 1000uL, remaining = 0uL, messagesLeft = 0uL),
        RegionBudget(RegionId.TEXT_RI, mine = false, len = 1000uL, remaining = 900uL, messagesLeft = 3uL),
        RegionBudget(RegionId.BULK_IR, mine = true, len = 5000uL, remaining = 0uL, messagesLeft = 0uL),
        RegionBudget(RegionId.CONTROL_IR, mine = true, len = 50uL, remaining = control, messagesLeft = 0uL),
        RegionBudget(RegionId.CONTROL_RI, mine = false, len = 50uL, remaining = 10uL, messagesLeft = 0uL),
      ),
      ownedSlabs = 0u,
      slabBytesRemaining = slabBytes,
      textMessagesLeft = 0uL,
      bulkBytesRemaining = 0uL,
    )
    assertTrue(PadBudgets.stoppedSending(true, budget(control = 0uL)))
    assertFalse(PadBudgets.stoppedSending(false, budget(control = 0uL)))
    assertFalse(PadBudgets.stoppedSending(true, budget(control = 8uL)))
    assertFalse(PadBudgets.stoppedSending(true, budget(control = 0uL, slabBytes = 256uL)))
    assertFalse(PadBudgets.stoppedSending(true, PadBudget(emptyList(), 0u, 0uL, 0uL, 0uL)))
  }
}
