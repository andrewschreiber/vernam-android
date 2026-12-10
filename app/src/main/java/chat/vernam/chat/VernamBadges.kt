package chat.vernam.chat

import android.content.res.ColorStateList
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.core.widget.TextViewCompat
import chat.vernam.chat.VernamMessageDatabase.Label
import chat.vernam.chat.VernamMessageDatabase.Status
import org.signal.core.util.concurrent.SignalExecutors
import org.signal.core.util.logging.Log
import org.thoughtcrime.securesms.database.model.MessageRecord
import org.thoughtcrime.securesms.dependencies.AppDependencies
import java.util.concurrent.ConcurrentHashMap
import org.signal.core.ui.R as CoreUiR

/**
 * The lock badge on pad-protected messages (docs/integration/android.md 5.2). It is a small lock
 * drawn before the time in the message footer, through one hook line in each renderer
 * (`V2ConversationItemTextOnlyViewHolder.presentDate` and `ConversationItemFooter.setMessageRecord`),
 * so no upstream layout changes.
 *
 * Binding runs on the main thread, so it reads only an in-memory cache. The cache for a peer is
 * loaded once per process on a background thread (the first bind of that chat starts it, then
 * the conversation is refreshed), and every [VernamMessageDatabase.put] updates it.
 */
object VernamBadges {
  private val TAG = Log.tag(VernamBadges::class.java)

  private val cache = ConcurrentHashMap<Long, ConcurrentHashMap<Pair<Long, Boolean>, Pair<Label, Status>>>()
  private val loading = ConcurrentHashMap.newKeySet<Long>()

  /** Called by [VernamMessageDatabase.put]. */
  @JvmStatic
  fun onPut(peerId: Long, sentTimestamp: Long, outgoing: Boolean, label: Label, status: Status) {
    cache[peerId]?.put(sentTimestamp to outgoing, label to status)
  }

  /** True when the message went through the pad and opened (or was sealed) without error. */
  @JvmStatic
  fun isPadProtected(record: MessageRecord): Boolean {
    val outgoing = record.isOutgoing
    val peer = if (outgoing) record.toRecipient else record.fromRecipient
    if (!peer.isIndividual || peer.isSelf) return false
    val peerId = peer.id.toLong()
    val map = cache[peerId]
    if (map == null) {
      load(peerId, record.threadId)
      return false
    }
    val (label, status) = map[record.dateSent to outgoing] ?: return false
    return label == Label.PAD_PROTECTED && status == Status.OK
  }

  private fun load(peerId: Long, threadId: Long) {
    if (!loading.add(peerId)) return
    SignalExecutors.BOUNDED.execute {
      try {
        val rows = VernamMessageDatabase.get(AppDependencies.application).labelsFor(peerId)
        cache[peerId] = ConcurrentHashMap(rows)
        if (rows.values.any { it.first == Label.PAD_PROTECTED }) {
          AppDependencies.databaseObserver.notifyConversationListeners(threadId)
        }
      } catch (e: Exception) {
        Log.w(TAG, "badge load failed", e)
        loading.remove(peerId)
      }
    }
  }

  /** Hook: shows or clears the lock before the footer time. Views are recycled, so always set it. */
  @JvmStatic
  fun present(view: TextView, record: MessageRecord) {
    if (isPadProtected(record)) {
      val lock = ContextCompat.getDrawable(view.context, CoreUiR.drawable.symbol_lock_fill_24)?.mutate()
      val size = (view.textSize * 1.0f).toInt().coerceAtLeast(1)
      lock?.setBounds(0, 0, size, size)
      view.setCompoundDrawablesRelative(lock, null, null, null)
      view.compoundDrawablePadding = (size / 4)
      TextViewCompat.setCompoundDrawableTintList(view, ColorStateList.valueOf(view.currentTextColor))
    } else if (view.compoundDrawablesRelative[0] != null) {
      view.setCompoundDrawablesRelative(null, null, null, null)
    }
  }
}
