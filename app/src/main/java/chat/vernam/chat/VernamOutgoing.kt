package chat.vernam.chat

import android.content.Context
import chat.vernam.carrier.VernamCarrier
import chat.vernam.chat.VernamMessageDatabase.Label
import chat.vernam.chat.VernamMessageDatabase.Status
import chat.vernam.ffi.PadException
import chat.vernam.ffi.VernamPad
import chat.vernam.ffi.envelopePadTag
import org.signal.core.util.logging.Log
import org.thoughtcrime.securesms.database.model.StoryType
import org.thoughtcrime.securesms.dependencies.AppDependencies
import org.thoughtcrime.securesms.mms.OutgoingMessage
import org.thoughtcrime.securesms.mms.PartAuthority
import org.thoughtcrime.securesms.mms.QuoteModel
import org.thoughtcrime.securesms.recipients.Recipient
import org.thoughtcrime.securesms.util.MediaUtil
import org.whispersystems.signalservice.internal.push.DataMessage

/**
 * The send side of the SPEC-v0 section 3 carrier, for the Signal-Android fork.
 *
 * Two hooks:
 * 1. [prepare], in `MessageSender.send(...)` before the row is inserted: in a chat with a bound,
 *    not retired pad, a user text message is shaped for the pad. The long-text slide is folded
 *    back into the body, and link previews, shared contacts, the quote's attachment and the text
 *    styles are dropped, so nothing of them is stored for upload (`PushSendJob` uploads previews,
 *    contact avatars and quote attachments with the message). It also records the **intent**: a
 *    PAD_PROTECTED/PENDING row for the message. The text goes to Vernam's own store
 *    ([VernamTexts], STATUS gap 2); Signal's row gets only [VernamCarrier.STUB].
 * 2. [seal], at the end of `toDataMessage()` (the wire choke point of `IndividualSendJobV2`):
 *    encrypt the stored text once with the pad, store the envelope, and return the wrapped `DataMessage`.
 *    A retry finds the stored envelope and spends no new pad. The sync transcript to my own linked
 *    devices reuses the same `Content`.
 *
 * **Fail closed.** A message with the intent is sealed or not sent: when the pad is unavailable
 * (device locked, pad error, exhausted, text too large), retired or unbound by the time the job
 * runs, or the long text cannot be read, [seal] returns null and the send fails visibly. It never
 * falls back to plaintext. A text message in a bound chat that did not pass through [prepare]
 * follows the same rule. Content kinds v0 cannot seal (media, stickers, polls, stories, payments,
 * view-once) go Signal-only with the [Label.SIGNAL_ONLY] label, after the explicit choice in
 * [VernamAttachmentChoice]. Edits in a pad chat fail. A pad-protected file ([VernamFiles]) has a
 * FILE row before it is inserted, and [seal] sends it as the bare carrier attachment.
 *
 * **Quotes.** A quote of a pad-protected message never carries its text or attachments on the
 * wire, whatever the quoting message is and whatever the pad state ([stripPadQuote]), and Signal's
 * row stores the stub as its quote text ([prepare]).
 */
object VernamOutgoing {
  private val TAG = Log.tag(VernamOutgoing::class.java)

  private fun app() = AppDependencies.application

  private fun peerAci(message: OutgoingMessage): String? = peerAci(message.threadRecipient)

  private fun peerAci(r: Recipient): String? {
    if (!r.isIndividual || r.isSelf || r.isGroup || r.isDistributionList || r.isReleaseNotes || r.isCallLink) return null
    return r.aci.orElse(null)?.toString()
  }

  /** User text with nothing v0 cannot seal. Long-text slides count as text. */
  private fun isTextKind(message: OutgoingMessage): Boolean =
    !message.isExpirationUpdate &&
      !message.isGroupUpdate &&
      message.storyType == StoryType.NONE &&
      message.parentStoryId == null &&
      !message.isStoryReaction &&
      message.giftBadge == null &&
      !message.isPaymentsNotification &&
      !message.isRequestToActivatePayments &&
      !message.isPaymentsActivated &&
      message.poll == null &&
      message.messageExtras == null &&
      !message.isViewOnce &&
      !message.isMessageEdit &&
      !message.isReportSpam &&
      !message.isMessageRequestAccept &&
      !message.isBlocked &&
      !message.isUnblocked &&
      message.attachments.all { it.contentType == MediaUtil.LONG_TEXT && !it.isSticker }

  /** Hook 1 (`MessageSender.send`). Returns [message] unchanged unless the chat has a pad. */
  @JvmStatic
  fun prepare(context: Context, original: OutgoingMessage): OutgoingMessage {
    val aci = peerAci(original) ?: return original
    val message = stubPadQuote(original)
    if (!isTextKind(message)) return message
    if (message.body.isBlank() && message.attachments.isEmpty()) return message
    when (VernamChats.padFor(context, aci)) {
      VernamChats.PadState.None, VernamChats.PadState.Retired -> return message
      else -> Unit
    }

    // Shaped even when the pad is unavailable now: the send fails then, and a retry after the
    // unlock seals the shaped message. Unreadable long text stays as a slide, and seal() refuses it.
    val out = shape(context, message) ?: message
    val peerId = message.threadRecipient.id.toLong()
    VernamMessageDatabase.get(app()).put(peerId, message.sentTimeMillis, true, Label.PAD_PROTECTED, Status.PENDING, null, null)
    // A shaped message's text moves to Vernam's store. Unshaped (unreadable long text) keeps its
    // slide, which seal() refuses; its body is the user's caption, so it is stubbed as well.
    VernamTexts.write(app(), peerId, message.sentTimeMillis, true, out.body)
    return out.copy(body = VernamCarrier.STUB)
  }

  /**
   * [message] with the stub as its quote text, and no quote thumbnail, when it quotes a
   * pad-protected message: the composer builds the quote from the displayed (opened) text and the
   * opened file, and Signal stores both with the quoting message. The thumbnail of a pad file would
   * be an attachment of a Signal-only message, so it could reach the remote media archive
   * (audit P1); it is never stored. Also a hook on its own (`MessageSender.sendPushWithPreUploadedMedia`),
   * where [prepare] must not run: that message's files are not in its attachment list.
   */
  @JvmStatic
  fun stubPadQuote(message: OutgoingMessage): OutgoingMessage {
    val q = message.outgoingQuote ?: return message
    if (peerAci(message) == null) return message
    if (q.text.isEmpty() && q.attachment == null) return message
    val db = VernamMessageDatabase.get(app())
    if (!db.isPadProtected(message.threadRecipient.id.toLong(), q.id)) return message
    return message.copy(outgoingQuote = QuoteModel(q.id, q.author, if (q.text.isEmpty()) "" else VernamCarrier.STUB, q.isOriginalMissing, null, emptyList(), q.type, null))
  }

  /** The pad form of [message], or null when its long text cannot be read. */
  private fun shape(context: Context, message: OutgoingMessage): OutgoingMessage? {
    var body = message.body
    val longText = message.attachments.firstOrNull()
    if (longText != null) {
      val uri = longText.uri
      if (uri == null) {
        Log.w(TAG, "long-text slide has no data; the send will fail")
        return null
      }
      body = try {
        PartAuthority.getAttachmentStream(context, uri).use { it.readBytes().toString(Charsets.UTF_8) }
      } catch (e: Exception) {
        Log.w(TAG, "long-text slide unreadable; the send will fail", e)
        return null
      }
    }
    if (body.isBlank()) return null

    val quote = message.outgoingQuote?.let {
      QuoteModel(it.id, it.author, it.text, it.isOriginalMissing, null, it.mentions, it.type, it.bodyRanges)
    }
    return message.copy(
      body = body,
      attachments = emptyList(),
      linkPreviews = emptyList(),
      sharedContacts = emptyList(),
      bodyRanges = null,
      mentions = emptyList(),
      outgoingQuote = quote,
    )
  }

  /**
   * True when [message] was meant for the pad: its row is PAD_PROTECTED (written by [prepare] or
   * an earlier [seal]; a scheduled message's row moved with it, [VernamTexts.onScheduledSend]),
   * or its body is the stub (its text can only be in Vernam's store).
   */
  private fun hasIntent(db: VernamMessageDatabase, peerId: Long, message: OutgoingMessage): Boolean {
    val row = db.get(peerId, message.sentTimeMillis, true)
    if (row != null) return row.label == Label.PAD_PROTECTED
    return message.body == VernamCarrier.STUB
  }

  /**
   * True when the job will seal [message] or fail it, so its body may exceed Signal's 2 KiB
   * inline limit (it never goes out as a long plaintext body).
   */
  @JvmStatic
  fun willSeal(message: OutgoingMessage): Boolean {
    val aci = peerAci(message) ?: return false
    if (!isTextKind(message)) return false
    return when (VernamChats.padFor(app(), aci)) {
      is VernamChats.PadState.Active, is VernamChats.PadState.Unavailable -> true
      else -> hasIntent(VernamMessageDatabase.get(app()), message.threadRecipient.id.toLong(), message)
    }
  }

  private fun isSealable(message: OutgoingMessage): Boolean =
    isTextKind(message) && message.attachments.isEmpty() && message.body.isNotBlank()

  /**
   * Hook 2 (`toDataMessage`). Returns the message to send: [dataMessage] (not a pad chat, or a
   * Signal-only kind, with any pad-protected quote text removed), the wrapped message, or null
   * when the send must fail.
   */
  @JvmStatic
  fun seal(message: OutgoingMessage, dataMessage: DataMessage): DataMessage? {
    val aci = peerAci(message) ?: return dataMessage
    val app = app()
    val db = VernamMessageDatabase.get(app)
    val peerId = message.threadRecipient.id.toLong()
    val ts = message.sentTimeMillis
    val plain = stripPadQuote(db, peerId, dataMessage)

    fun fail(reason: String): DataMessage? {
      Log.w(TAG, "pad send refused: $reason")
      db.put(peerId, ts, true, Label.PAD_PROTECTED, Status.FAILED, null, reason)
      return null
    }

    val state = VernamChats.padFor(app, aci)

    // A pad-protected file (VernamFiles.send): the carrier was sealed before the row existed.
    val fileRow = db.get(peerId, ts, true)
    if (fileRow != null && fileRow.kind == VernamMessageDatabase.Kind.FILE) {
      fun failFile(reason: String): DataMessage? {
        Log.w(TAG, "pad file send refused: $reason")
        db.put(peerId, ts, true, Label.PAD_PROTECTED, Status.FAILED, null, reason, kind = VernamMessageDatabase.Kind.FILE, fileRef = fileRow.fileRef)
        return null
      }
      return when {
        message.isMessageEdit -> failFile("edit")
        state == VernamChats.PadState.None -> failFile("pad removed")
        state == VernamChats.PadState.Retired -> failFile("pad retired")
        else -> VernamCarrier.wrapFile(dataMessage)?.also {
          if (fileRow.status != Status.OK) {
            db.put(peerId, ts, true, Label.PAD_PROTECTED, Status.OK, null, null, kind = VernamMessageDatabase.Kind.FILE, fileRef = fileRow.fileRef)
          }
        } ?: failFile("no carrier attachment")
      }
    }

    val intended = hasIntent(db, peerId, message)
    when (state) {
      VernamChats.PadState.None -> return if (intended) fail("pad removed") else plain
      VernamChats.PadState.Retired -> {
        if (intended) return fail("pad retired")
        db.put(peerId, ts, true, Label.SIGNAL_ONLY, Status.OK, null, null)
        return plain
      }
      else -> Unit
    }

    if (message.isMessageEdit) return fail("edit")
    val textKind = intended || isTextKind(message)
    if (state is VernamChats.PadState.Unavailable) {
      if (textKind) return fail(if (state.locked) "locked" else state.reason)
      db.put(peerId, ts, true, Label.SIGNAL_ONLY, Status.OK, null, null)
      return plain
    }
    if (!isSealable(message)) {
      if (textKind) return fail("not sealable (unreadable long text)")
      db.put(peerId, ts, true, Label.SIGNAL_ONLY, Status.OK, null, null)
      return plain
    }
    val active = state as VernamChats.PadState.Active

    val stored = db.get(peerId, ts, true)?.envelope
    val envelope = if (stored != null && envelopePadTag(stored)?.contentEquals(active.padTag) == true) {
      stored
    } else {
      // The text is in Vernam's store; a body other than the stub is a message from before it
      // (or one that did not pass prepare), whose text Signal's row still holds.
      val text = VernamTexts.read(app, peerId, ts, true)
        ?: message.body.takeIf { it != VernamCarrier.STUB }
        ?: return fail("text missing")
      // Checked before the core so no pad is touched; the core's MessageTooLarge is the backstop.
      if (!VernamCarrier.textFits(text)) return fail(TOO_LONG_REASON)
      try {
        active.pad.encryptText(text)
      } catch (e: PadException) {
        return fail(
          when {
            e is PadException.MessageTooLarge -> TOO_LONG_REASON
            stoppedSending(app, aci, active.pad, e) -> STOPPED_REASON
            else -> e.javaClass.simpleName
          }
        )
      }.also {
        // Stored before the message leaves, so every retry reuses it.
        db.put(peerId, ts, true, Label.PAD_PROTECTED, Status.OK, it, null)
        VernamControls.afterTraffic(app, aci)
      }
    }
    return VernamCarrier.wrap(dataMessage, envelope)
  }

  /**
   * The stored failure reason of a text over [VernamCarrier.TEXT_LIMIT] bytes (no compression in
   * the core since 2026-12-16). The composer offers a pad-protected file first
   * ([VernamAttachmentChoice.blocksTooLongText]); this covers the sends it does not see.
   */
  const val TOO_LONG_REASON = "Text too long for one pad message (over 16380 bytes); send it as a file"

  /** The stored failure reason of a send refused by a burned copy. Stored reasons stay English. */
  const val STOPPED_REASON = "Pad stopped sending"

  /**
   * True when [e], from a text send on [pad], means this copy stopped sending after a rollback
   * (SPEC-v0 2.8 burn, [VernamChats.checkStopped]). A `PadExhausted` after a rollback skip that is
   * not a burn, or at the end of the pad, keeps its own reason. Off the UI thread.
   */
  @JvmStatic
  fun stoppedSending(context: Context, aci: String, pad: VernamPad, e: PadException): Boolean =
    e is PadException.PadExhausted && VernamChats.checkStopped(context, aci, pad)

  /**
   * [dataMessage] without the text, ranges and attachments of its quote when the quoted message
   * is pad-protected. Signal-Android builds the quote from the stored body, which is the plaintext.
   */
  private fun stripPadQuote(db: VernamMessageDatabase, peerId: Long, dataMessage: DataMessage): DataMessage {
    val quote = dataMessage.quote ?: return dataMessage
    val target = quote.id ?: return dataMessage
    if (!db.isPadProtected(peerId, target)) return dataMessage
    return dataMessage.copy(quote = quote.copy(text = "", attachments = emptyList(), bodyRanges = emptyList()))
  }

  /**
   * Hook (`ConversationFragment`): true when the composer must not fetch link previews for
   * [recipient]. A preview fetch sends the URL of a pad message to a third-party host before the
   * message is sealed. Reads a cached file: cheap enough for the main thread.
   */
  @JvmStatic
  fun blocksLinkPreviews(recipient: Recipient?): Boolean {
    val r = recipient ?: return false
    val aci = peerAci(r) ?: return false
    return VernamChats.isBound(app(), aci)
  }
}
