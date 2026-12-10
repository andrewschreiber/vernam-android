package chat.vernam.pad

import chat.vernam.R
import chat.vernam.ffi.EntropyGrade
import chat.vernam.ffi.PadBudget
import chat.vernam.ffi.RegionId

/**
 * The pad budget split by direction, for the pad screen (SPEC-v0 2.1: each party sends only from
 * its own regions, so "what I can still send" and "what my peer can still send" are separate).
 */
object PadBudgets {

  /** What one direction has left. Bytes are pad bytes; messages are smallest-bucket (256 B) texts. */
  data class Direction(
    val textBytes: ULong,
    val textLen: ULong,
    val textMessages: ULong,
    val bulkBytes: ULong,
    val bulkLen: ULong,
    val controlBytes: ULong,
  ) {
    /** 0.0-1.0 of the text region left. 0 when the region is empty. */
    val textFraction: Float get() = if (textLen == 0uL) 0f else (textBytes.toDouble() / textLen.toDouble()).toFloat()
    val bulkFraction: Float get() = if (bulkLen == 0uL) 0f else (bulkBytes.toDouble() / bulkLen.toDouble()).toFloat()
  }

  data class Split(
    /** My sending regions. `textMessages` includes my reserve slabs (the FFI's own total). */
    val mine: Direction,
    /** My peer's sending regions, as far as my copy of the pad knows. */
    val peer: Direction,
    val reserveSlabsOwned: UInt,
    val reserveBytes: ULong,
  )

  private val TEXT = setOf(RegionId.TEXT_IR, RegionId.TEXT_RI)
  private val BULK = setOf(RegionId.BULK_IR, RegionId.BULK_RI)
  private val CONTROL = setOf(RegionId.CONTROL_IR, RegionId.CONTROL_RI)

  @JvmStatic
  fun split(budget: PadBudget): Split {
    fun direction(mine: Boolean): Direction {
      val rs = budget.regions.filter { it.mine == mine && it.region != RegionId.RESERVE }
      val text = rs.filter { it.region in TEXT }
      val bulk = rs.filter { it.region in BULK }
      val control = rs.filter { it.region in CONTROL }
      return Direction(
        textBytes = text.sumOf { it.remaining },
        textLen = text.sumOf { it.len },
        textMessages = if (mine) budget.textMessagesLeft else text.sumOf { it.messagesLeft },
        bulkBytes = if (mine) budget.bulkBytesRemaining else bulk.sumOf { it.remaining },
        bulkLen = bulk.sumOf { it.len },
        controlBytes = control.sumOf { it.remaining },
      )
    }
    return Split(direction(true), direction(false), budget.ownedSlabs, budget.slabBytesRemaining)
  }

  /**
   * True when this copy burned its sending (SPEC-v0 2.8, "Burn instead of skip"): the core
   * reported a rollback ([rollbackDetected], from `PadInfo` or a control) and every region this
   * copy sends from (text, bulk and control) is spent, and so are its reserve slabs. The budget
   * alone is not enough: a pad used to the end looks the same. Burned slabs stay owned with no
   * bytes left, so the slab test is on bytes. Receiving is unaffected.
   */
  @JvmStatic
  fun stoppedSending(rollbackDetected: Boolean, budget: PadBudget): Boolean {
    if (!rollbackDetected) return false
    val mine = budget.regions.filter { it.mine && it.region != RegionId.RESERVE }
    return mine.any { it.region in CONTROL } &&
      mine.all { it.remaining == 0uL } &&
      budget.textMessagesLeft == 0uL &&
      budget.bulkBytesRemaining == 0uL &&
      budget.slabBytesRemaining == 0uL
  }

  /** SPEC-v0 4 grades, as a string resource. Grade 2 is never called a one-time pad. */
  @JvmStatic
  fun gradeLabel(grade: EntropyGrade): Int = when (grade) {
    EntropyGrade.PHYSICAL_TRNG -> R.string.vernam_grade_0
    EntropyGrade.TRNG_XOR_CSPRNG -> R.string.vernam_grade_1
    EntropyGrade.CSPRNG_ONLY -> R.string.vernam_grade_2
  }

  /** `1.5 MiB`, `312 KiB`, `12 B`. Binary units, one decimal above KiB. */
  @JvmStatic
  fun bytes(n: ULong): String {
    val v = n.toDouble()
    return when {
      n < 1024uL -> "$n B"
      n < 1024uL * 1024uL -> "%.0f KiB".format(v / 1024)
      n < 1024uL * 1024uL * 1024uL -> "%.1f MiB".format(v / (1024 * 1024))
      else -> "%.2f GiB".format(v / (1024.0 * 1024 * 1024))
    }
  }

  /** Pad tag as lowercase hex, for display. */
  @JvmStatic
  fun hex(b: ByteArray): String = b.joinToString("") { "%02x".format(it) }
}
