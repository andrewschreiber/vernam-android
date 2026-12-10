package chat.vernam.chat

import android.content.Context
import android.net.Uri
import android.widget.Toast
import androidx.annotation.WorkerThread
import androidx.fragment.app.Fragment
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import chat.vernam.R as VernamR
import org.signal.core.models.media.Media
import org.signal.core.models.recipients.RecipientId
import org.signal.core.util.concurrent.SignalExecutors
import org.signal.core.util.ThreadUtil
import org.signal.core.util.logging.Log
import org.thoughtcrime.securesms.MainActivity
import org.thoughtcrime.securesms.contacts.paged.ContactSearchKey
import org.thoughtcrime.securesms.conversation.ConversationIntents
import org.thoughtcrime.securesms.database.SignalDatabase
import org.thoughtcrime.securesms.mediasend.v3.MediaSendV3ForwardFragment
import org.thoughtcrime.securesms.recipients.Recipient
import org.thoughtcrime.securesms.sharing.MultiShareArgs

/**
 * Media whose chat is picked after the media (audit P6): the camera or gallery first, the share
 * sheet, the media-send contact picker, and forwarding. A pad chat must get the per-file choice
 * of [VernamAttachmentChoice] and no pre-upload, and that choice lives in the chat. So:
 *
 * - **One destination, a pad chat:** the media goes to that chat as a draft, and the chat's own
 *   media-send screen runs. It does not pre-upload in a pad chat
 *   ([VernamAttachmentChoice.blocksPreUpload]) and hands the files to the choice. A draft cannot
 *   carry view-once or a scheduled time, so a send with either is refused, with the reason
 *   ([openChatOrRefuse]); the flag is never dropped.
 * - **A pad chat among other destinations** (or forwarding several messages at once to a pad
 *   chat): refused, with the reason. Nothing is sent and nothing is uploaded.
 * - **No pad chat:** unchanged.
 *
 * A pad chat is a 1:1 chat with a bound pad ([VernamChats.isBound], retired ones included, the
 * same test as the choice). A failed lookup counts as a pad chat (fail closed).
 *
 * Hooks (`VERNAM:`): `MultiselectForwardFragment.onSend` ([interceptForward], every picker),
 * `MediaSelectionRepository.send` ([routeOf], the send of the camera/gallery-first flow and the
 * share interstitial) and `MultiShareSender.sendSync` ([refusesMultiShare], the share and forward
 * send, as a last check).
 */
object VernamMediaRoute {
  private val TAG = Log.tag(VernamMediaRoute::class.java)

  sealed interface Route {
    /** No destination is a pad chat. */
    data object Plain : Route

    /** The only destination is the pad chat [recipientId]. */
    data class PadChat(val recipientId: RecipientId) : Route

    /** A pad chat with other destinations, or the lookup failed. */
    data object Refuse : Route
  }

  /** True when [recipient] is a 1:1 chat with a bound pad. Throws when the lookup fails. */
  private fun isPadChat(context: Context, recipient: Recipient): Boolean {
    if (!recipient.isIndividual || recipient.isSelf) return false
    val aci = recipient.aci.orElse(null) ?: return false
    return VernamChats.isBound(context, aci.toString())
  }

  /** The route of a media send to [keys]. Story destinations are never pad chats but count as destinations. */
  @JvmStatic
  fun routeOf(context: Context, keys: Collection<ContactSearchKey.RecipientSearchKey>): Route {
    val distinct = keys.distinctBy { it.recipientId to it.isStory }
    return try {
      val pad = distinct.filter { !it.isStory && isPadChat(context, Recipient.resolved(it.recipientId)) }
      when {
        pad.isEmpty() -> Route.Plain
        distinct.size == 1 -> Route.PadChat(pad.single().recipientId)
        else -> Route.Refuse
      }
    } catch (e: Exception) {
      Log.w(TAG, "pad lookup failed: refusing the media send", e)
      if (distinct.isEmpty()) Route.Plain else Route.Refuse
    }
  }

  private fun hasMedia(args: MultiShareArgs): Boolean =
    args.media.isNotEmpty() || (args.dataUri != null && args.dataUri != Uri.EMPTY && args.stickerLocator == null)

  /**
   * Hook (`MultiselectForwardFragment.onSend`): true when the send stops here. A refused
   * selection shows why and stays in the picker. A forward of one media message to one pad chat
   * opens that chat with the media, then [exit] closes the picker.
   */
  @JvmStatic
  fun interceptForward(
    fragment: Fragment,
    selected: Collection<ContactSearchKey>,
    multiShareArgs: List<MultiShareArgs>,
    selectionOnly: Boolean,
    additionalMessage: String,
    isViewOnce: Boolean,
    exit: () -> Unit,
  ): Boolean {
    val mediaPicker = multiShareArgs.isEmpty() && fragment.parentFragment is MediaSendV3ForwardFragment
    if (!mediaPicker && multiShareArgs.none(::hasMedia)) return false
    val keys = selected.filterIsInstance<ContactSearchKey.RecipientSearchKey>()
    val context = fragment.requireContext()
    return when (val route = routeOf(context, keys)) {
      Route.Plain -> false
      Route.Refuse -> refuse(context)
      is Route.PadChat -> when {
        // A draft in the chat cannot be view-once: say so here, and the selection stays.
        mediaPicker && isViewOnce -> refuse(context, VernamR.string.vernam_route_view_once)
        // The media-send flow routes it at its send (routeOf); the share sheet opens the chat itself.
        mediaPicker || selectionOnly -> false
        multiShareArgs.size != 1 -> refuse(context)
        else -> {
          val args = multiShareArgs.single()
          val text = listOfNotNull(args.draftText?.takeIf { it.isNotBlank() }, additionalMessage.takeIf { it.isNotBlank() }).joinToString("\n").ifEmpty { null }
          val app = context.applicationContext
          SignalExecutors.BOUNDED.execute { openChat(app, route.recipientId, args.media, text, args.dataUri, args.dataType, args.isBorderless) }
          exit()
          true
        }
      }
    }
  }

  private fun refuse(context: Context, message: Int = VernamR.string.vernam_route_refused_body): Boolean {
    MaterialAlertDialogBuilder(context)
      .setTitle(VernamR.string.vernam_route_refused_title)
      .setMessage(message)
      .setPositiveButton(android.R.string.ok, null)
      .show()
    return true
  }

  /**
   * Opens the chat with [recipientId] with the media as a draft, so the chat's media-send screen
   * and the per-file choice run there. Off the UI thread (it reads the thread table).
   */
  @WorkerThread
  @JvmStatic
  fun openChat(context: Context, recipientId: RecipientId, media: List<Media>, text: String?, dataUri: Uri? = null, dataType: String? = null, borderless: Boolean = false) {
    val app = context.applicationContext
    val threadId = SignalDatabase.threads.getOrCreateThreadIdFor(Recipient.resolved(recipientId))
    val conversation = ConversationIntents.createBuilderSync(app, recipientId, threadId)
      .withMedia(media)
      .withDataUri(if (media.isEmpty()) dataUri else null)
      .withDataType(if (media.isEmpty()) dataType else null)
      .withDraftText(text)
      .asBorderless(borderless)
      .withShareDataTimestamp(System.currentTimeMillis())
      .build()
    app.startActivity(
      MainActivity.clearTop(app).apply {
        action = ConversationIntents.ACTION
        putExtras(conversation)
      }
    )
  }

  /**
   * The media-send flow's send to one pad chat (`MediaSelectionRepository.send`): opens the chat
   * with the media ([openChat]) and returns true. A view-once or scheduled send is refused
   * instead, with a short notice, and returns false: the chat's draft cannot carry either flag,
   * and a draft sent from there would be a plain, immediate file. Off the UI thread.
   */
  @WorkerThread
  @JvmStatic
  fun openChatOrRefuse(context: Context, recipientId: RecipientId, media: List<Media>, text: String?, isViewOnce: Boolean, scheduledTime: Long): Boolean {
    if (isViewOnce || scheduledTime != -1L) {
      val app = context.applicationContext
      val message = if (isViewOnce) VernamR.string.vernam_route_view_once else VernamR.string.vernam_route_scheduled
      Log.w(TAG, "view-once or scheduled media to a pad chat outside the chat: refused")
      ThreadUtil.runOnMain { Toast.makeText(app, message, Toast.LENGTH_LONG).show() }
      return false
    }
    openChat(context, recipientId, media, text)
    return true
  }

  /**
   * Hook (`MultiShareSender.sendSync`): true when media in [args] would go to a pad chat. The
   * pickers route or refuse those sends first, so this is the last check: the send is refused,
   * never sent Signal-only without the choice.
   */
  @WorkerThread
  @JvmStatic
  fun refusesMultiShare(context: Context, args: MultiShareArgs): Boolean {
    if (!hasMedia(args)) return false
    return when (routeOf(context, args.recipientSearchKeys)) {
      Route.Plain -> false
      else -> {
        Log.w(TAG, "media to a pad chat outside the chat: refused")
        true
      }
    }
  }
}
