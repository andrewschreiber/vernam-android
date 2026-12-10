package chat.vernam.vault

/**
 * One place that can hold a per-pad counter. A store never lowers its own value.
 * [read] returns 0 for a pad it has never seen.
 */
interface CounterStore {
  fun read(padHex: String): Long

  /** Raises the counter of [padHex] to [value]. A lower or equal [value] is a no-op. */
  fun raiseTo(padHex: String, value: Long)
}

/**
 * The per-pad monotonic counter of SPEC-v0 2.3 over several stores.
 *
 * [read] is the maximum over all stores, so an attacker must roll back every store to roll back
 * the counter. A restore that rolls back only the app's files (the fallback store) cannot lower a
 * counter that the Keystore store also holds. [advance] raises every store that is behind.
 */
class MonotonicCounters(private val stores: List<CounterStore>) {
  init {
    require(stores.isNotEmpty()) { "at least one counter store" }
  }

  fun read(padHex: String): Long = stores.maxOf { it.read(padHex) }

  fun advance(padHex: String, value: Long) {
    require(value >= 0) { "counter value out of range" }
    for (store in stores) {
      if (store.read(padHex) < value) {
        store.raiseTo(padHex, value)
      }
    }
  }
}
