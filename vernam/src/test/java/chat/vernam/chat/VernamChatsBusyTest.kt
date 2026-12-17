package chat.vernam.chat

import chat.vernam.ffi.PadException
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** A lock-busy open is told apart from a broken pad (vernam-otp `store.rs`, `PadStore::lock`). */
class VernamChatsBusyTest {

  @Test
  fun theCoreLockTextIsBusy() {
    val e = PadException.Io(
      "pad directory /data/x/pads/ab is already open in another handle (this process or another one); " +
        "only one handle per pad directory may be open at a time"
    )
    assertTrue(VernamChats.isBusy(e))
  }

  @Test
  fun otherFailuresAreNotBusy() {
    assertFalse(VernamChats.isBusy(PadException.Io("cannot lock the pad directory: Permission denied")))
    assertFalse(VernamChats.isBusy(PadException.Format("bad state")))
    assertFalse(VernamChats.isBusy(PadException.NoState()))
  }
}
