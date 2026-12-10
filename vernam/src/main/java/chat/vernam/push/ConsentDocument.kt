package chat.vernam.push

/**
 * The hosted-push consent text (SPEC-v0 section 6), parsed for display.
 *
 * The source is `deploy/hosted/CONSENT.md` from the Vernam core repo, copied byte for byte to
 * `assets/vernam/hosted-push-consent.md` (a unit test checks the copy). The app shows the part
 * after the first `---` line, word for word. Markdown markers only change the style: `## ` is a
 * heading, `- ` a bullet, `**x**` bold, `` `x` `` monospace. The last line,
 * `[ A ]   [ B ]   [ C ]`, gives the three button labels in this order: use my own server, no
 * push, accept.
 */
class ConsentDocument private constructor(
  val blocks: List<Block>,
  val buttons: List<String>,
) {

  sealed interface Block {
    val text: String

    data class Heading(override val text: String) : Block
    data class Paragraph(override val text: String) : Block
    data class Bullet(override val text: String) : Block
  }

  /** A run of inline text with one style. */
  data class Span(val text: String, val bold: Boolean, val code: Boolean)

  val useOwnServerLabel: String get() = buttons[0]
  val noPushLabel: String get() = buttons[1]
  val acceptLabel: String get() = buttons[2]

  companion object {
    const val ASSET_PATH = "vernam/hosted-push-consent.md"

    private val BUTTON_LINE = Regex("""^\[ .+ ]$""")
    private val BUTTON = Regex("""\[ ([^\]]+?) ]""")

    /** Throws [IllegalArgumentException] when the text has no `---` line or not three buttons. */
    fun parse(markdown: String): ConsentDocument {
      val lines = markdown.replace("\r\n", "\n").split('\n')
      val start = lines.indexOfFirst { it.trim() == "---" }
      require(start >= 0) { "consent text has no --- line" }

      val blocks = ArrayList<Block>()
      var buttons: List<String> = emptyList()
      var current: StringBuilder? = null
      var kind: Char = ' ' // 'p' paragraph, 'b' bullet

      fun flush() {
        val text = current?.toString()
        if (text != null) blocks += if (kind == 'b') Block.Bullet(text) else Block.Paragraph(text)
        current = null
      }

      for (raw in lines.drop(start + 1)) {
        val line = raw.trimEnd()
        val trimmed = line.trim()
        when {
          trimmed.isEmpty() -> flush()
          BUTTON_LINE.matches(trimmed) -> {
            flush()
            buttons = BUTTON.findAll(trimmed).map { it.groupValues[1] }.toList()
          }
          trimmed.startsWith("## ") -> {
            flush()
            blocks += Block.Heading(trimmed.removePrefix("## "))
          }
          trimmed.startsWith("- ") && !line.startsWith(" ") -> {
            flush()
            kind = 'b'
            current = StringBuilder(trimmed.removePrefix("- "))
          }
          current != null -> current!!.append(' ').append(trimmed)
          else -> {
            kind = 'p'
            current = StringBuilder(trimmed)
          }
        }
      }
      flush()

      require(buttons.size == 3) { "consent text needs three buttons, found ${buttons.size}" }
      return ConsentDocument(blocks, buttons)
    }

    /** Splits `**bold**` and `` `code` `` markers out of [text]. The words stay as they are. */
    fun spans(text: String): List<Span> {
      val out = ArrayList<Span>()
      val buf = StringBuilder()
      var bold = false
      var code = false
      var i = 0

      fun emit() {
        if (buf.isNotEmpty()) out += Span(buf.toString(), bold, code)
        buf.setLength(0)
      }

      while (i < text.length) {
        when {
          !code && text.startsWith("**", i) -> {
            emit(); bold = !bold; i += 2
          }
          text[i] == '`' -> {
            emit(); code = !code; i += 1
          }
          else -> {
            buf.append(text[i]); i += 1
          }
        }
      }
      emit()
      return out
    }
  }
}
