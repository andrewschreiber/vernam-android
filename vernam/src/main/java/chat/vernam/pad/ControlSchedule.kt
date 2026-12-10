package chat.vernam.pad

/**
 * When the app sends the automatic launch `ACK`s of a pad (SPEC-v0 2.8, "Rollback"): a peer `ACK`
 * is how a phone finds that its own pad state went back (Android cannot request rollback-resistant
 * Keystore keys, STATUS gap 7). Each `ACK` spends one control block, and Android starts the process
 * for every push, so the rate is bounded by time, not by process starts:
 * - the first foreground of a process sends when the last `ACK` is at least [LAUNCH_FLOOR_MS] old;
 * - later foregrounds send when it is at least [FOREGROUND_INTERVAL_MS] old.
 */
object ControlSchedule {
  const val LAUNCH_FLOOR_MS: Long = 60 * 60 * 1000L
  const val FOREGROUND_INTERVAL_MS: Long = 6 * 60 * 60 * 1000L

  /** [lastAck]: when this pad's last launch `ACK` was sent, or null for never. */
  fun ackDue(now: Long, lastAck: Long?, ackedThisProcess: Boolean): Boolean {
    if (lastAck == null || now < lastAck) return true // never, or the clock went back
    val age = now - lastAck
    return age >= if (ackedThisProcess) FOREGROUND_INTERVAL_MS else LAUNCH_FLOOR_MS
  }

}
