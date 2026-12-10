package chat.vernam

/**
 * The HTTP and libsignal user agent: Signal's own format with a ` Vernam/<version>` suffix
 * (launch decision 3, 2026-12-09, `~/git/vernam/docs/research/16-launch-decisions-2026-12-09.md`).
 *
 * Signal's server parses `^Signal-(Android|Desktop|iOS)/([^ ]+)( (.+))?$` and keeps everything after
 * the first space as additional specifiers. The prefix keeps remote config and version checks working;
 * the suffix means this app never passes itself off as Signal's own build. The version after
 * `Signal-Android/` stays upstream's base version. The marker is [VERSION], the Vernam app version
 * (not the Android versionCode).
 */
object VernamUserAgent {
  /** The Vernam version marker. Raise it with a Vernam release. */
  const val VERSION: String = "0.1.0"

  @JvmStatic
  fun build(signalVersionName: String, sdkInt: Int): String {
    // The server's version token is `[^ ]+`: a space in a version name would end it early.
    val signalVersion = signalVersionName.replace(Regex("\\s+"), "_")
    return "Signal-Android/$signalVersion Android/$sdkInt Vernam/$VERSION"
  }
}
