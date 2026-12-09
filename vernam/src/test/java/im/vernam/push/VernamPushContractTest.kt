package im.vernam.push

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/**
 * Contracts of the push setup (SPEC-v0 section 6):
 * - the app's consent text is CONSENT.md byte for byte, and keeps its three buttons;
 * - a typed MollySocket URL must be https (MollySocket gets a linked-device password over it).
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

  @Test
  fun `typed MollySocket URL must be https`() {
    val vapid = "B".repeat(87)
    assertEquals(
      VernamPush.LinkResult.Error(VernamPush.InputError.NOT_HTTPS),
      VernamPush.webServerLink("http://molly.example.org", vapid),
    )
    assertEquals(
      VernamPush.LinkResult.Error(VernamPush.InputError.BAD_VAPID),
      VernamPush.webServerLink("https://molly.example.org", "short"),
    )
    assertEquals(
      VernamPush.LinkResult.Ok("mollysocket://link?vapid=$vapid&type=webserver&url=https%3A%2F%2Fmolly.example.org%2Fms"),
      VernamPush.webServerLink(" https://molly.example.org/ms ", vapid),
    )
  }

  @Test
  fun `any spelling of the hosted MollySocket counts as hosted`() {
    val host = java.net.URI(VernamPush.HOSTED_MOLLYSOCKET_URL).host
    for (url in listOf("https://$host", "https://${host.uppercase()}/", "https://$host.:443/ms?x=1", host)) {
      assertTrue(url, VernamPush.isHosted(url))
    }
    assertEquals(false, VernamPush.isHosted("https://molly.example.org"))
  }
}
