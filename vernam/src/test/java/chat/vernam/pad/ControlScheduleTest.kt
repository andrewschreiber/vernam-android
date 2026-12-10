package chat.vernam.pad

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The launch `ACK` rate: Android starts the process for every push, so a process start alone
 * must not spend a control block each time. (Which lanes an `ACK` covers is the core's `encryptAcks`.)
 */
class ControlScheduleTest {
  private val h = 60 * 60 * 1000L

  @Test
  fun ackRate() {
    val now = 100 * h
    assertTrue(ControlSchedule.ackDue(now, null, ackedThisProcess = false))
    assertFalse(ControlSchedule.ackDue(now, now - h / 2, ackedThisProcess = false)) // a push-started process
    assertTrue(ControlSchedule.ackDue(now, now - h, ackedThisProcess = false))
    assertFalse(ControlSchedule.ackDue(now, now - 5 * h, ackedThisProcess = true))
    assertTrue(ControlSchedule.ackDue(now, now - 6 * h, ackedThisProcess = true))
    assertTrue(ControlSchedule.ackDue(now, now + h, ackedThisProcess = true)) // clock went back
  }
}
