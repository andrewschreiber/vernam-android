package chat.vernam.push

import chat.vernam.ffi.MollySocketDevice
import chat.vernam.ffi.PushAction
import chat.vernam.ffi.PushEvent
import chat.vernam.ffi.PushException
import chat.vernam.ffi.PushMachineInterface
import chat.vernam.ffi.PushRequest

/**
 * Runs one push run of the core's [chat.vernam.ffi.PushMachine]: feed a trigger, do each action,
 * feed the outcome back, until the machine answers `Idle`, `Connected`, `Disabled` or `Stopped`.
 *
 * The decisions are all in the core. This loop only dispatches, and saves `stateJson()` after
 * **every** `handle` call, before it acts: a registration or a linked device is in the stored
 * state from the moment it exists, so a crash never loses one (core `machine.rs`).
 */
class PushDriver(
  private val machine: PushMachineInterface,
  private val io: Io,
) {

  /** What the app does for the machine. Each call blocks and never throws. */
  interface Io {
    /** Sends [request] (no redirects, no cookies) and answers `HttpResponse` or `HttpFailed`. */
    fun send(request: PushRequest): PushEvent

    /** Creates the MollySocket linked device; answers `DeviceLinked` or `DeviceLinkFailed`. */
    fun linkDevice(mollySocketUrl: String): PushEvent

    /** Removes the linked device; answers `DeviceUnlinked` or `DeviceUnlinkFailed`. */
    fun unlinkDevice(device: MollySocketDevice): PushEvent

    /** Stores the state (it holds the linked device's password: encrypted storage only). */
    fun save(stateJson: String)
  }

  /** Runs [trigger] (`Enable`, `Sync` or `Disable`) to its end and returns the final action. */
  fun run(trigger: PushEvent): PushAction {
    var action = handle(trigger)
    var steps = 0
    while (true) {
      val outcome = when (val a = action) {
        is PushAction.Http -> io.send(a.request)
        is PushAction.LinkDevice -> io.linkDevice(a.mollysocketUrl)
        is PushAction.UnlinkDevice -> io.unlinkDevice(a.device)
        is PushAction.Idle, is PushAction.Connected, is PushAction.Disabled, is PushAction.Stopped -> return a
      }
      if (++steps > MAX_STEPS) {
        return PushAction.Stopped(PushException.Unexpected("push run did not end after $MAX_STEPS steps"))
      }
      action = handle(outcome)
    }
  }

  private fun handle(event: PushEvent): PushAction {
    val action = machine.handle(event)
    io.save(machine.stateJson())
    return action
  }

  companion object {
    /** A run is a handful of steps (discover, register, link, post, cleanup); this bounds a bug. */
    const val MAX_STEPS = 64
  }
}
