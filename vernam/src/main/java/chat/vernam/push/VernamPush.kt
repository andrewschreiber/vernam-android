package chat.vernam.push

import chat.vernam.ffi.MollySocketLink
import chat.vernam.ffi.PushInputException
import chat.vernam.ffi.mollysocketLink
import chat.vernam.ffi.parseMollysocketLink
import chat.vernam.ffi.pushIsHosted
import chat.vernam.ffi.pushParseServerUrl

/**
 * Push configuration for Android (SPEC-v0 section 6; `~/git/vernam/docs/research/15-push-architecture-2026-12-09.md`).
 *
 * The push contract itself (every request, every parser, the state machine, the consent text) is
 * in the Vernam core (`crates/vernam-push`, through `vernam-ffi`: [chat.vernam.ffi.PushMachine] and
 * the free functions). This object holds only the Android constants and thin wrappers that turn
 * the core's errors into [InputError].
 *
 * Two server modes, both making the same MollySocket linked device (`fetchesMessages = true`):
 * 1. **Own server (default):** the user's MollySocket URL and VAPID public key.
 * 2. **Hosted (opt-in):** [HOSTED_MOLLYSOCKET_URL], only after the user accepts [ConsentDocument].
 *
 * Three wake paths: Vernam's own FCM sender through the push-gateway (the `fcm` flavor only), a
 * UnifiedPush distributor (every flavor), or none (the websocket foreground service).
 */
object VernamPush {

  /**
   * Off until Vernam runs its servers. `molly.vernam.chat` (hosted MollySocket) and
   * `push.vernam.chat` (push-gateway, the only sender for Vernam's FCM project) do not exist yet
   * (research 15, section 10). While false, the app hides the hosted option and offers FCM only
   * in a build that names its own gateway (`-PvernamPushGatewayUrl`). TODO(andrew): set true
   * after the production deploy (research 15, section 8 step 9).
   */
  const val HOSTED_SERVERS_LIVE = false

  const val HOSTED_MOLLYSOCKET_URL = "https://molly.vernam.chat"

  /** The push-gateway that holds the service account of Vernam's Firebase project. */
  const val DEFAULT_GATEWAY_URL = "https://push.vernam.chat"

  // TODO(andrew): the VAPID public key that matches the hosted MOLLY_VAPID_PRIVKEY
  // (`mollysocket vapid test <endpoint>` prints `k=<key>`). UnifiedPush with the hosted server
  // needs it; FCM does not.
  const val HOSTED_VAPID_PUBLIC_KEY = ""

  // TODO(andrew): the Vernam source repo is not public yet. Point this at the published copy of
  // deploy/self-host/README.md.
  const val SELF_HOST_GUIDE_URL = "https://vernam.chat/self-host"

  enum class InputError { BAD_URL, NOT_HTTPS, BAD_VAPID, AIR_GAPPED }

  /** A MollySocket server the user typed, scanned or pasted. */
  data class Server(val url: String, val vapid: String)

  sealed interface ParseResult {
    data class Ok(val server: Server) : ParseResult
    data class Error(val error: InputError) : ParseResult
  }

  /**
   * Checks a typed URL and VAPID key, or a pasted `mollysocket://link?...` in [urlOrLink] (then
   * [vapid] is ignored). The URL must be https: MollySocket receives the linked-device password
   * over it. An air-gapped link is refused: the core needs a MollySocket URL to post to.
   */
  fun parseServer(urlOrLink: String, vapid: String, allowInsecureLocalhost: Boolean = false): ParseResult {
    val text = urlOrLink.trim()
    if (text.startsWith("mollysocket://", ignoreCase = true)) {
      return when (val link = parseMollysocketLink(text)) {
        is MollySocketLink.WebServer -> ParseResult.Ok(Server(link.url, link.vapid))
        is MollySocketLink.AirGapped -> ParseResult.Error(InputError.AIR_GAPPED)
        null -> ParseResult.Error(InputError.BAD_URL)
      }
    }
    return try {
      val url = pushParseServerUrl(text, allowInsecureLocalhost)
      // The core checks the VAPID format while it builds the link.
      mollysocketLink(url, vapid.trim())
      ParseResult.Ok(Server(url, vapid.trim()))
    } catch (e: PushInputException) {
      ParseResult.Error(e.toInputError())
    }
  }

  /** The hosted server, or null while it is off or not configured. */
  fun hostedServer(): Server? {
    if (!HOSTED_SERVERS_LIVE) return null
    return Server(HOSTED_MOLLYSOCKET_URL, HOSTED_VAPID_PUBLIC_KEY)
  }

  /** Any spelling of the hosted MollySocket's host counts as hosted (core `is_hosted`). */
  fun isHosted(mollySocketUrl: String?): Boolean =
    mollySocketUrl != null && pushIsHosted(mollySocketUrl, HOSTED_MOLLYSOCKET_URL)

  private fun PushInputException.toInputError(): InputError = when (this) {
    is PushInputException.BadUrl -> InputError.BAD_URL
    is PushInputException.NotHttps -> InputError.NOT_HTTPS
    is PushInputException.BadVapid -> InputError.BAD_VAPID
  }
}
