package chat.vernam.push

import chat.vernam.ffi.MollySocketLink
import chat.vernam.ffi.PushInputException
import chat.vernam.ffi.mollysocketLink
import chat.vernam.ffi.parseMollysocketLink
import chat.vernam.ffi.pushParseServerUrl

/**
 * Push configuration for Android (SPEC-v0 section 6; `~/git/vernam/docs/research/15-push-architecture-2026-12-09.md`).
 *
 * The push contract itself (every request, every parser, the state machine) is
 * in the Vernam core (`crates/vernam-push`, through `vernam-ffi`: [chat.vernam.ffi.PushMachine] and
 * the free functions). This object holds only the Android constants and thin wrappers that turn
 * the core's errors into [InputError].
 *
 * One server mode: the user's own MollySocket URL and VAPID public key. Vernam runs no hosted
 * MollySocket (Andrew, 2026-12-11): it would hold every user's Signal linked-device credentials,
 * and Cloudflare, which ends TLS for Vernam's hosts, would see them too.
 *
 * Three wake paths: Vernam's own FCM sender through the push-gateway (the `fcm` flavor only), a
 * UnifiedPush distributor (every flavor), or none (the websocket foreground service).
 */
object VernamPush {

  /**
   * Off until Vernam's push-gateway sends real pushes. `push.vernam.chat` (the only sender for
   * Vernam's FCM project) runs dry-run since 2026-12-10, with no Firebase key yet. While false,
   * the app offers FCM only in a build that names its own gateway (`-PvernamPushGatewayUrl`).
   * TODO(andrew): set true once the FCM key works (`~/git/vernam/deploy/cloudflare/README.md`).
   */
  const val GATEWAY_LIVE = false

  /** The push-gateway that holds the service account of Vernam's Firebase project. */
  const val DEFAULT_GATEWAY_URL = "https://push.vernam.chat"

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

  private fun PushInputException.toInputError(): InputError = when (this) {
    is PushInputException.BadUrl -> InputError.BAD_URL
    is PushInputException.NotHttps -> InputError.NOT_HTTPS
    is PushInputException.BadVapid -> InputError.BAD_VAPID
  }
}
