package chat.vernam.chat

import android.content.Context
import android.view.View
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.fragment.app.Fragment
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import chat.vernam.R as VernamR
import chat.vernam.carrier.VernamCarrier
import chat.vernam.pad.PadActivity
import chat.vernam.pad.PadBudgets
import org.signal.core.util.ThreadUtil
import org.signal.core.util.concurrent.SignalExecutors
import org.signal.core.util.logging.Log
import org.thoughtcrime.securesms.database.SignalDatabase
import org.thoughtcrime.securesms.dependencies.AppDependencies
import org.thoughtcrime.securesms.mms.PartAuthority
import org.thoughtcrime.securesms.mms.Slide
import org.thoughtcrime.securesms.mms.SlideDeck
import org.thoughtcrime.securesms.recipients.Recipient
import org.thoughtcrime.securesms.sms.MessageSender
import org.thoughtcrime.securesms.util.MediaUtil

/**
 * The explicit per-attachment choice in a pad chat (SPEC-v0 2.9: "the UI labels each item"):
 * before files are sent in a chat with a bound pad, the user picks, for each file, pad-protected
 * or Signal-only. Nothing is preselected, so no file goes out by default.
 *
 * - **Pad-protected** files are sealed and sent first, each as its own message with one carrier
 *   attachment ([VernamFiles.send]). If one cannot be sealed, none is sent and the error shows;
 *   the composer keeps everything.
 * - **Signal-only** files then go as one normal message with the text, through Signal's encryption
 *   only, labelled so (`VernamOutgoing.seal` records `SIGNAL_ONLY`).
 * - When every file is pad-protected, the text goes alone, through the pad (the text path).
 *
 * Hook: `ConversationFragment.sendMessage` (`VERNAM:`), which covers the composer attachment and
 * the media-send screen results. Files over the 16 MiB bulk limit can only be Signal-only.
 * The media-send screen does not pre-upload in a chat with a bound pad ([blocksPreUpload]), so a
 * file reaches Signal's CDN only after this choice. If a pre-upload slipped through anyway (the pad
 * was bound while the screen was open), a file chosen pad-protected has its upload cancelled and
 * its pre-upload row deleted once its carrier is sent.
 */
object VernamAttachmentChoice {
  private val TAG = Log.tag(VernamAttachmentChoice::class.java)

  /** The send already approved by the dialog: the next call with the same objects passes. */
  private var approved: Any? = null

  /**
   * Hook (`MessageSender.preUploadPushAttachment`): true when media for [recipient] must not be
   * pre-uploaded, because the chat has a bound pad and the user has not chosen pad-protected or
   * Signal-only yet. The media-send screen then hands the files over un-uploaded, and [ask] runs.
   * A lookup failure counts as bound.
   */
  @JvmStatic
  fun blocksPreUpload(context: Context, recipient: Recipient?): Boolean {
    val r = recipient ?: return false
    return try {
      if (!r.isIndividual || r.isSelf) return false
      val aci = r.aci.orElse(null) ?: return false
      VernamChats.isBound(context, aci.toString())
    } catch (e: Exception) {
      Log.w(TAG, "pad lookup failed: no pre-upload", e)
      true
    }
  }

  /**
   * Hook (`ConversationFragment.sendMessage`): true when the send stops here because the text
   * would go through a pad whose copy on this device stopped sending (SPEC-v0 2.8 burn). Shows why
   * and offers the pad screen, where a new pad is made; the composer keeps the text. Reads only the
   * cached state ([VernamChats.knownStopped]); a send it misses fails with the same reason.
   */
  @JvmStatic
  fun blocksStoppedPad(fragment: Fragment, recipient: Recipient?, hasText: Boolean): Boolean {
    val r = recipient ?: return false
    if (!hasText || !r.isIndividual || r.isSelf) return false
    val aci = r.aci.orElse(null)?.toString() ?: return false
    val context = fragment.requireContext()
    if (!VernamChats.knownStopped(context, aci)) return false
    MaterialAlertDialogBuilder(context)
      .setTitle(VernamR.string.vernam_pad_stopped_title)
      .setMessage(VernamR.string.vernam_pad_stopped_body)
      .setPositiveButton(VernamR.string.vernam_pad_stopped_open) { _, _ -> context.startActivity(PadActivity.intent(context, r.id)) }
      .setNegativeButton(android.R.string.cancel, null)
      .show()
    return true
  }

  /**
   * Hook (`ConversationFragment.sendMessage`): true when the send stops here because [body] is
   * longer than one pad text message ([VernamCarrier.TEXT_LIMIT] bytes of UTF-8) in a chat with a
   * bound pad. Offers to send the text as a pad-protected `text/plain` file ([VernamFiles.send]);
   * [clear] empties the composer after that send. Cancel keeps the text in the composer. A send
   * this misses (a share or a scheduled message) fails at `VernamOutgoing.seal` with
   * [VernamOutgoing.TOO_LONG_REASON]; it is never sent in plaintext or dropped.
   */
  @JvmStatic
  fun blocksTooLongText(fragment: Fragment, recipient: Recipient?, body: String, clear: () -> Unit): Boolean {
    val r = recipient ?: return false
    if (body.isBlank() || VernamCarrier.textFits(body)) return false
    if (!r.isIndividual || r.isSelf) return false
    val aci = r.aci.orElse(null)?.toString() ?: return false
    val context = fragment.requireContext()
    val bound = try {
      VernamChats.isBound(context, aci)
    } catch (e: Exception) {
      Log.w(TAG, "pad lookup failed: treated as bound", e)
      true
    }
    if (!bound) return false
    val bytes = body.toByteArray(Charsets.UTF_8)
    val fmt = java.text.NumberFormat.getIntegerInstance()
    MaterialAlertDialogBuilder(context)
      .setTitle(VernamR.string.vernam_text_too_long_title)
      .setMessage(context.getString(VernamR.string.vernam_text_too_long_body, fmt.format(bytes.size), fmt.format(VernamCarrier.TEXT_LIMIT)))
      .setPositiveButton(VernamR.string.vernam_text_too_long_send_file) { _, _ ->
        val item = Item(context.getString(VernamR.string.vernam_files_label_file), bytes.size.toLong(), "text/plain", null, null)
        sendPad(fragment, r, listOf(item), clear) { java.io.ByteArrayInputStream(bytes) }
      }
      .setNegativeButton(android.R.string.cancel, null)
      .show()
    return true
  }

  private class Item(val name: String, val size: Long, val type: String?, val slide: Slide?, val pre: MessageSender.PreUploadResult?)

  /**
   * Returns true when the send must wait for the dialog, false when it goes on now. After the
   * choice, [proceed] gets what is left for Signal (the Signal-only files, or none), and [clear]
   * empties the composer when nothing is left to send ([hasText] false).
   */
  @JvmStatic
  fun ask(
    fragment: Fragment,
    recipient: Recipient?,
    slideDeck: SlideDeck?,
    preUploadResults: List<MessageSender.PreUploadResult>,
    hasText: Boolean,
    proceed: (SlideDeck?, List<MessageSender.PreUploadResult>) -> Unit,
    clear: () -> Unit,
  ): Boolean {
    val token: Any = slideDeck ?: preUploadResults
    if (approved != null && approved === token) {
      approved = null
      return false
    }
    val r = recipient ?: return false
    if (!r.isIndividual || r.isSelf) return false
    r.aci.orElse(null) ?: return false

    val items = slideDeck?.slides.orEmpty()
      .filter { it.contentType != MediaUtil.LONG_TEXT }
      .map { Item(it.fileName.orElse(null) ?: label(fragment.requireContext(), it.contentType), it.fileSize, it.contentType, it, null) } +
      preUploadResults.map { Item(it.media.fileName ?: label(fragment.requireContext(), it.media.contentType), it.media.size, it.media.contentType, null, it) }
    if (items.isEmpty()) return false
    val aci = r.aci.get().toString()
    if (!VernamChats.isBound(fragment.requireContext(), aci)) return false

    show(fragment.requireContext(), items) { pad ->
      val signalSlides = slideDeck?.slides.orEmpty().filter { s -> items.none { it.slide === s && it in pad } }
      val signalPre = preUploadResults.filter { p -> items.none { it.pre === p && it in pad } }
      val deck = if (pad.isEmpty()) slideDeck else signalSlides.takeIf { it.isNotEmpty() }?.let { SlideDeck().apply { it.forEach(::addSlide) } }
      val pre = if (pad.isEmpty()) preUploadResults else signalPre
      val nothingLeft = (deck == null || deck.slides.isEmpty()) && pre.isEmpty() && !hasText

      fun next() {
        if (!fragment.isAdded) return
        if (nothingLeft) {
          clear()
          return
        }
        val nextToken: Any = deck ?: pre
        if (deck != null || pre.isNotEmpty()) approved = nextToken
        proceed(deck, pre)
      }

      if (pad.isEmpty()) {
        next()
      } else {
        sendPad(fragment, r, pad, ::next)
      }
    }
    return true
  }

  /** Seals and sends the [pad] files off the main thread, then [then] on the main thread, or shows why not. */
  private fun sendPad(fragment: Fragment, recipient: Recipient, pad: List<Item>, then: () -> Unit, inline: (() -> java.io.InputStream)? = null) {
    val context = fragment.requireContext()
    val progress = MaterialAlertDialogBuilder(context)
      .setMessage(context.resources.getQuantityString(VernamR.plurals.vernam_files_sealing, pad.size, pad.size))
      .setCancelable(false)
      .show()
    val app = context.applicationContext
    val files = pad.map { item ->
      val slide = item.slide
      val pre = item.pre
      VernamFiles.Item(
        name = slide?.fileName?.orElse(null) ?: pre?.media?.fileName ?: if (inline != null) "message.txt" else null,
        contentType = item.type ?: "application/octet-stream",
        open = {
          when {
            inline != null -> inline()
            slide != null -> PartAuthority.getAttachmentStream(app, slide.uri ?: throw java.io.IOException("no data"))
            pre != null -> SignalDatabase.attachments.getAttachmentStream(pre.attachmentId, 0)
            else -> throw java.io.IOException("no data")
          }
        },
      )
    }
    SignalExecutors.UNBOUNDED.execute {
      val error = try {
        VernamFiles.send(app, recipient, files)
      } catch (e: Exception) {
        Log.w(TAG, "pad file send failed", e)
        app.getString(VernamR.string.vernam_files_err_generic, e.javaClass.simpleName)
      }
      if (error == null) {
        for (pre in pad.mapNotNull { it.pre }) {
          pre.jobIds.forEach(AppDependencies.jobManager::cancel)
          SignalDatabase.attachments.deleteAttachment(pre.attachmentId)
        }
      }
      ThreadUtil.runOnMain {
        progress.dismiss()
        if (error == null) {
          then()
        } else if (fragment.isAdded) {
          MaterialAlertDialogBuilder(fragment.requireContext())
            .setTitle(VernamR.string.vernam_files_not_sent_title)
            .setMessage(fragment.getString(VernamR.string.vernam_files_not_sent_body, error))
            .setPositiveButton(android.R.string.ok, null)
            .show()
        }
      }
    }
  }

  private fun label(context: Context, type: String?): String = context.getString(
    when {
      type == null -> VernamR.string.vernam_files_label_file
      MediaUtil.isImageType(type) -> VernamR.string.vernam_files_label_photo
      MediaUtil.isVideoType(type) -> VernamR.string.vernam_files_label_video
      MediaUtil.isAudioType(type) -> VernamR.string.vernam_files_label_audio
      else -> VernamR.string.vernam_files_label_file
    }
  )

  private fun show(context: Context, items: List<Item>, onChoice: (pad: List<Item>) -> Unit) {
    val pad = context.resources.displayMetrics.density
    val root = LinearLayout(context).apply {
      orientation = LinearLayout.VERTICAL
      setPadding((24 * pad).toInt(), (8 * pad).toInt(), (24 * pad).toInt(), 0)
    }
    root.addView(
      TextView(context).apply {
        setText(VernamR.string.vernam_files_intro)
      }
    )
    val groups = ArrayList<RadioGroup>()
    for (item in items) {
      root.addView(
        TextView(context).apply {
          text = "${item.name} · ${PadBudgets.bytes(item.size.coerceAtLeast(0).toULong())}"
          setPadding(0, (12 * pad).toInt(), 0, 0)
        }
      )
      val group = RadioGroup(context).apply { orientation = RadioGroup.HORIZONTAL }
      val tooLarge = item.size > VernamCarrier.FILE_LIMIT
      group.addView(RadioButton(context).apply { id = View.generateViewId(); setText(VernamR.string.vernam_files_pad_protected); isEnabled = !tooLarge; tag = PAD })
      group.addView(RadioButton(context).apply { id = View.generateViewId(); setText(VernamR.string.vernam_files_signal_only); tag = SIGNAL })
      root.addView(group)
      if (tooLarge) root.addView(TextView(context).apply { setText(VernamR.string.vernam_files_too_large) })
      groups += group
    }

    val dialog = MaterialAlertDialogBuilder(context)
      .setTitle(VernamR.string.vernam_files_title)
      .setView(ScrollView(context).apply { addView(root) })
      .setPositiveButton(VernamR.string.vernam_files_send, null)
      .setNegativeButton(android.R.string.cancel, null)
      .create()
    dialog.setOnShowListener {
      val send = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
      fun choices() = groups.map { g -> g.findViewById<RadioButton>(g.checkedRadioButtonId)?.tag }
      send.isEnabled = false
      groups.forEach { g -> g.setOnCheckedChangeListener { _, _ -> send.isEnabled = choices().all { it != null } } }
      send.setOnClickListener {
        val chosen = choices()
        dialog.dismiss()
        onChoice(items.filterIndexed { i, _ -> chosen[i] == PAD })
      }
    }
    dialog.show()
  }

  private const val PAD = "pad"
  private const val SIGNAL = "signal"
}
