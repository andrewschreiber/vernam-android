package chat.vernam

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Signal's server parses the user agent with this pattern (UserAgentUtil in Signal-Server). */
class VernamUserAgentTest {

  private val serverPattern = Regex("^Signal-(Android|Desktop|iOS)/([^ ]+)( (.+))?$")

  @Test
  fun keepsSignalFormatAndAppendsVernamSuffix() {
    val ua = VernamUserAgent.build("8.37.3", 34)
    assertEquals("Signal-Android/8.37.3 Android/34 Vernam/${VernamUserAgent.VERSION}", ua)
  }

  @Test
  fun serverPatternStillParsesIt() {
    val m = serverPattern.matchEntire(VernamUserAgent.build("8.37.3", 27))!!
    assertEquals("Android", m.groupValues[1])
    assertEquals("8.37.3", m.groupValues[2])
    assertEquals("Android/27 Vernam/${VernamUserAgent.VERSION}", m.groupValues[4])
  }

  @Test
  fun aSpaceInTheVersionNameDoesNotBreakTheVersionToken() {
    val m = serverPattern.matchEntire(VernamUserAgent.build("8.37.3 nightly", 30))!!
    assertEquals("8.37.3_nightly", m.groupValues[2])
    assertTrue(m.groupValues[4].endsWith("Vernam/${VernamUserAgent.VERSION}"))
  }
}
