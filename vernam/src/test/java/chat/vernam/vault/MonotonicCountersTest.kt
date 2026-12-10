package chat.vernam.vault

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Contract of the per-pad counter (SPEC-v0 2.3): it never goes down, and rolling back one store
 * (for example the app's files) does not roll back the counter.
 */
class MonotonicCountersTest {

  private class MapStore : CounterStore {
    val values = HashMap<String, Long>()
    override fun read(padHex: String) = values[padHex] ?: 0L
    override fun raiseTo(padHex: String, value: Long) {
      if (value > read(padHex)) values[padHex] = value
    }
  }

  @Test
  fun neverLowersAndKeepsPadsApart() {
    val counters = MonotonicCounters(listOf(MapStore()))
    counters.advance("a", 5)
    counters.advance("a", 3)
    assertEquals(5L, counters.read("a"))
    assertEquals(0L, counters.read("b"))
  }

  @Test
  fun rollingBackOneStoreDoesNotRollBackTheCounter() {
    val keystore = MapStore()
    val file = MapStore()
    val counters = MonotonicCounters(listOf(keystore, file))
    counters.advance("a", 7)

    file.values["a"] = 2 // a restore of the app's files
    assertEquals(7L, counters.read("a"))

    counters.advance("a", 8) // the lagging store is raised again
    assertEquals(8L, file.values["a"])
    assertEquals(8L, keystore.values["a"])
  }
}
