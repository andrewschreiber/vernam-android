package chat.vernam.push

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/**
 * Contracts of the push setup (SPEC-v0 section 6): the app's consent text is CONSENT.md byte for
 * byte, and keeps its three buttons.
 *
 * The URL, VAPID and hosted-host rules are the core's now (`vernam-push`, golden vectors in
 * `~/git/vernam/crates/vernam-push/tests/vectors/push.json`); the unit tests have no host build of
 * `libvernam_ffi` to call them through.
 */
class VernamPushContractTest {

  private val asset = File("src/main/assets/${ConsentDocument.ASSET_PATH}")

  @Test
  fun `consent asset is the canonical CONSENT_md`() {
    val core = System.getenv("VERNAM_CORE_DIR") ?: "../../vernam"
    val canonical = File(core, "deploy/hosted/CONSENT.md")
    assumeTrue("Vernam core repo not found at $core", canonical.isFile)
    assertArrayEquals(
      "vernam/src/main/assets/${ConsentDocument.ASSET_PATH} differs from $canonical: copy it again",
      canonical.readBytes(),
      asset.readBytes(),
    )
  }

  @Test
  fun `consent text parses with its three buttons in order`() {
    val doc = ConsentDocument.parse(asset.readText())
    assertEquals("Use my own server", doc.useOwnServerLabel)
    assertEquals("No push", doc.noPushLabel)
    assertEquals("I understand, turn on hosted push", doc.acceptLabel)
    assertEquals(ConsentDocument.Block.Heading("Turn on hosted push?"), doc.blocks.first())
    assertTrue(doc.blocks.any { it is ConsentDocument.Block.Bullet && it.text.startsWith("**Delete your Signal account.**") })
  }
}
