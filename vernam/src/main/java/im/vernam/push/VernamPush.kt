package im.vernam.push

import java.net.URI
import java.net.URISyntaxException
import java.net.URLEncoder

/**
 * The two push modes of SPEC-v0 section 6, for Android.
 *
 * Planned Android push: UnifiedPush + MollySocket (not ported yet in the Signal-Android fork;
 * VERNAM.md, Push). Both modes make the same
 * MollySocket linked device (`fetchesMessages = true`) and differ only in the MollySocket URL
 * and VAPID key:
 * 1. **Self-host (default):** the user enters the URL and VAPID public key of their own
 *    MollySocket, or scans its QR code.
 * 2. **Hosted (opt-in):** [HOSTED_MOLLYSOCKET_URL], only after the user accepts
 *    [ConsentDocument].
 *
 * The result of either mode is a `mollysocket://link` URI, the same format as MollySocket's QR
 * code, so a ported MollySocket parser and server check handle it.
 */
object VernamPush {

  // TODO(andrew): the hosted MollySocket is not deployed yet (deploy/hosted/README.md uses the
  // placeholder molly.vernam.example). Set the real URL, and the VAPID public key that matches
  // the hosted MOLLY_VAPID_PRIVKEY (`mollysocket vapid test <endpoint>` prints `k=<key>`).
  // Until both are set, the app shows the consent text but cannot turn hosted push on.
  const val HOSTED_MOLLYSOCKET_URL = "https://molly.vernam.example"
  const val HOSTED_VAPID_PUBLIC_KEY = ""

  // TODO(andrew): the Vernam source repo is not public yet. Point this at the published copy of
  // deploy/self-host/README.md.
  const val SELF_HOST_GUIDE_URL = "https://github.com/andrewschreiber/vernam/blob/main/deploy/self-host/README.md"

  private val VAPID = Regex("^[A-Za-z0-9_-]{87}$")

  enum class InputError { BAD_URL, NOT_HTTPS, BAD_VAPID }

  sealed interface LinkResult {
    data class Ok(val link: String) : LinkResult
    data class Error(val error: InputError) : LinkResult
  }

  /**
   * Builds a `mollysocket://link?type=webserver` URI from a typed URL and VAPID public key.
   * The URL must be https: MollySocket receives the linked-device password over it.
   */
  fun webServerLink(url: String, vapid: String): LinkResult {
    val u = url.trim()
    val v = vapid.trim()
    val uri = try {
      URI(u)
    } catch (e: URISyntaxException) {
      return LinkResult.Error(InputError.BAD_URL)
    }
    if (!uri.isAbsolute || uri.scheme.isNullOrEmpty()) return LinkResult.Error(InputError.BAD_URL)
    if (!uri.scheme.equals("https", ignoreCase = true)) return LinkResult.Error(InputError.NOT_HTTPS)
    if (uri.host.isNullOrEmpty() || uri.rawUserInfo != null || uri.rawFragment != null) {
      return LinkResult.Error(InputError.BAD_URL)
    }
    if (!VAPID.matches(v)) return LinkResult.Error(InputError.BAD_VAPID)
    return LinkResult.Ok("mollysocket://link?vapid=${enc(v)}&type=webserver&url=${enc(u)}")
  }

  /** The hosted link, or null while [HOSTED_MOLLYSOCKET_URL] is a placeholder or has no key. */
  fun hostedLink(): String? {
    if (isPlaceholder(HOSTED_MOLLYSOCKET_URL)) return null
    return (webServerLink(HOSTED_MOLLYSOCKET_URL, HOSTED_VAPID_PUBLIC_KEY) as? LinkResult.Ok)?.link
  }

  /**
   * True when [mollySocketUrl] points at the hosted MollySocket's host: compared by host only
   * (case, a trailing dot, the port and the path ignored), so no spelling of the hosted URL
   * avoids the consent screen.
   */
  fun isHosted(mollySocketUrl: String?): Boolean {
    val host = hostOf(mollySocketUrl ?: return false) ?: return false
    return host == hostOf(HOSTED_MOLLYSOCKET_URL)
  }

  private fun hostOf(url: String): String? {
    val u = url.trim()
    val withScheme = if (u.contains("://")) u else "https://$u"
    val host = try { URI(withScheme).host } catch (e: URISyntaxException) { null } ?: return null
    return host.trimEnd('.').lowercase(java.util.Locale.ROOT).ifEmpty { null }
  }

  private fun isPlaceholder(url: String): Boolean {
    val host = try { URI(url).host } catch (e: URISyntaxException) { null } ?: return true
    return host == "example" || host.endsWith(".example")
  }

  private fun enc(s: String): String = URLEncoder.encode(s, "UTF-8")
}
