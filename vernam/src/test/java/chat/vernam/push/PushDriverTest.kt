package chat.vernam.push

import chat.vernam.ffi.MollySocketCredentials
import chat.vernam.ffi.MollySocketDevice
import chat.vernam.ffi.PushAction
import chat.vernam.ffi.PushEvent
import chat.vernam.ffi.PushException
import chat.vernam.ffi.PushHttpMethod
import chat.vernam.ffi.PushMachineInterface
import chat.vernam.ffi.PushProvider
import chat.vernam.ffi.PushRequest
import chat.vernam.ffi.PushState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The Kotlin half of a push run: dispatch every action, feed every outcome back, and save the
 * state after each `handle`, before acting on it. The decisions are the core's (tested in
 * `~/git/vernam/crates/vernam-push/tests/machine.rs`); a scripted machine stands in for it here,
 * because the unit tests have no host build of `libvernam_ffi`.
 */
class PushDriverTest {

  private val log = ArrayList<String>()

  /** Answers each event with the next scripted action; its state is the number of calls. */
  private inner class ScriptedMachine(private val script: List<PushAction>) : PushMachineInterface {
    var calls = 0
    val events = ArrayList<PushEvent>()

    override fun handle(event: PushEvent): PushAction {
      events += event
      log += "handle:${event::class.simpleName}"
      return script.getOrElse(calls++) { PushAction.Idle }
    }

    override fun stateJson(): String = "state-$calls"
    override fun isBusy(): Boolean = false
    override fun recordHostedConsent(now: ULong) = Unit
    override fun state(): PushState = PushState(null, null, null, null, emptyList(), emptyList(), null, null, null, false)
  }

  private val io = object : PushDriver.Io {
    override fun send(request: PushRequest): PushEvent {
      log += "send:${request.method}"
      return PushEvent.HttpResponse(200u, "{}".toByteArray())
    }

    override fun linkDevice(mollySocketUrl: String): PushEvent {
      log += "link"
      return PushEvent.DeviceLinked(MollySocketCredentials("aci", 7u, "pw"))
    }

    override fun unlinkDevice(device: MollySocketDevice): PushEvent {
      log += "unlink:${device.deviceId}"
      return PushEvent.DeviceUnlinked
    }

    override fun save(stateJson: String) {
      log += "save:$stateJson"
    }
  }

  private fun get(url: String) = PushRequest(PushHttpMethod.GET, url, emptyList(), null)

  @Test
  fun `a run dispatches each action and saves after every handle, before acting`() {
    val old = MollySocketDevice("aci", 3u, "old", "https://ms.example.org", true)
    val machine = ScriptedMachine(
      listOf(
        PushAction.Http(get("https://ms.example.org/discover")),
        PushAction.UnlinkDevice(old),
        PushAction.LinkDevice("https://ms.example.org"),
        PushAction.Http(PushRequest(PushHttpMethod.POST, "https://ms.example.org/", emptyList(), "{}")),
        PushAction.Connected("1.7.1"),
      )
    )

    val end = PushDriver(machine, io).run(PushEvent.Sync(PushProvider.UnifiedPush("https://up.example.org/x"), 1u))

    assertEquals(PushAction.Connected("1.7.1"), end)
    assertEquals(
      listOf(
        "handle:Sync", "save:state-1", "send:GET",
        "handle:HttpResponse", "save:state-2", "unlink:3",
        "handle:DeviceUnlinked", "save:state-3", "link",
        "handle:DeviceLinked", "save:state-4", "send:POST",
        "handle:HttpResponse", "save:state-5",
      ),
      log,
    )
    assertEquals(PushEvent.DeviceLinked(MollySocketCredentials("aci", 7u, "pw")), machine.events[3])
  }

  @Test
  fun `a terminal answer to the trigger ends the run after one save`() {
    for (terminal in listOf(PushAction.Idle, PushAction.Disabled, PushAction.Stopped(PushException.NotPrimary()))) {
      log.clear()
      val end = PushDriver(ScriptedMachine(listOf(terminal)), io).run(PushEvent.Disable)
      assertEquals(terminal, end)
      assertEquals(listOf("handle:Disable", "save:state-1"), log)
    }
  }

  @Test
  fun `a machine that never ends is cut off`() {
    val forever = List(PushDriver.MAX_STEPS + 10) { PushAction.Http(get("https://ms.example.org/discover")) }
    val end = PushDriver(ScriptedMachine(forever), io).run(PushEvent.Disable)
    assertTrue(end is PushAction.Stopped && end.error is PushException.Unexpected)
  }
}
