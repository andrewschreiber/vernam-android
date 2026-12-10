package chat.vernam.push

import android.app.Application
import android.content.Context
import androidx.core.content.edit
import chat.vernam.ffi.MollySocketDevice
import chat.vernam.ffi.PushAction
import chat.vernam.ffi.PushEvent
import chat.vernam.ffi.PushException
import chat.vernam.ffi.PushMachine
import chat.vernam.ffi.PushProvider
import chat.vernam.ffi.PushRequest
import chat.vernam.ffi.PushState
import chat.vernam.ffi.PushTarget
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.signal.core.util.concurrent.SignalExecutors
import org.signal.core.util.logging.Log
import org.thoughtcrime.securesms.BuildConfig
import org.thoughtcrime.securesms.dependencies.AppDependencies
import org.thoughtcrime.securesms.gcm.FcmFetchManager
import org.thoughtcrime.securesms.keyvalue.SignalStore
import org.thoughtcrime.securesms.messages.IncomingMessageObserver
import org.unifiedpush.android.connector.UnifiedPush

/**
 * Vernam push on Android (research 15, section 5.2): the glue around the core's
 * [PushMachine]. The core decides every step (which request, when to link or relink, what to
 * clean up); this object only
 * - picks the token source (Vernam's FCM sender in the `fcm` flavor, a UnifiedPush distributor,
 *   or none) and turns it into a [PushProvider];
 * - runs the machine on one background thread with [PushDriver], over [VernamPushTransport]
 *   (OkHttp) and [VernamMollySocketLinker] (libsignal), and stores its state encrypted
 *   ([VernamPushStore]);
 * - tells Signal's websocket service whether push is healthy ([isActive], read by the
 *   `SettingsValues.shouldStayConnectedInBackground` hook). With no push, or push not healthy,
 *   the websocket foreground service stays: upstream's own no-Play-Services mode.
 *
 * Triggers: app start, the settings screen, a new FCM token or UnifiedPush endpoint, and every
 * wake-up (a `Sync` is `Idle` unless the token changed, the last run failed, or 24 h passed).
 */
object VernamPushManager {

  private val TAG = Log.tag(VernamPushManager::class.java)

  /** Set by the `fcm` flavor's `VernamFcmInit` at process start; null in every other build. */
  @Volatile
  @JvmStatic
  var fcm: VernamFcmSource? = null

  enum class Note {
    /** The UnifiedPush distributor has not given an endpoint yet. */
    WAITING_FOR_DISTRIBUTOR,

    /** No token source: no FCM in this build or phone, and no UnifiedPush distributor installed. */
    NO_PROVIDER,

    /** Firebase gave no token. */
    NO_FCM_TOKEN,

    /** Hosted push is chosen but not available in this build. */
    HOSTED_UNAVAILABLE,

    /** The Signal account is not registered on this phone yet. */
    NOT_REGISTERED,
  }

  enum class ProviderKind { FCM, UNIFIED_PUSH }

  data class Status(
    val running: Boolean = false,
    val settings: VernamPushStore.Settings = VernamPushStore.Settings(),
    val state: PushState? = null,
    val provider: ProviderKind? = null,
    val note: Note? = null,
    val lastWakeMs: Long = 0,
    val active: Boolean = false,
  )

  private val executor = SignalExecutors.newCachedSingleThreadExecutor("vernam-push", Thread.NORM_PRIORITY)

  private val _status = MutableStateFlow(Status())
  val status: StateFlow<Status> = _status.asStateFlow()

  private val app: Application get() = AppDependencies.application
  private val store: VernamPushStore by lazy { VernamPushStore(app) }
  private val prefs by lazy { app.getSharedPreferences("vernam_push", Context.MODE_PRIVATE) }

  /** Opened on the push thread only. */
  private var machine: PushMachine? = null

  private fun machine(): PushMachine {
    machine?.let { return it }
    val opened = try {
      PushMachine(store.stateJson)
    } catch (e: PushException) {
      // Unreadable state: start with push off. A linked device it named stays in the account's
      // Linked devices list until the user removes it.
      Log.w(TAG, "Stored push state unreadable (${e.javaClass.simpleName}); starting with push off.")
      PushMachine(null)
    }
    machine = opened
    return opened
  }

  /**
   * True when MollySocket has this phone's endpoint and the token source is present. Read by the
   * `shouldStayConnectedInBackground` hook on any thread, so it is a plain preference, not the
   * encrypted store (it is not secret).
   */
  @JvmStatic
  fun isActive(): Boolean = try {
    prefs.getBoolean(KEY_ACTIVE, false)
  } catch (e: RuntimeException) {
    false // AppDependencies not set up (unit tests): no push, as upstream
  }

  // ---- triggers ----

  /** `ApplicationContext.onCreate` hook. */
  @JvmStatic
  fun onAppStart() = refresh(explicit = false)

  /** `FcmReceiveService.onNewToken` hook (the `fcm` flavor's Firebase is Vernam's sender). */
  @JvmStatic
  fun onFcmToken() {
    if (fcm != null) refresh(explicit = false)
  }

  /**
   * `FcmReceiveService.onMessageReceived` hook, and every UnifiedPush message. The fetch itself is
   * upstream's: FCM goes through `FcmReceiveService` already; UnifiedPush starts it here.
   */
  @JvmStatic
  fun onWake(context: Context, fromUnifiedPush: Boolean) {
    if (fromUnifiedPush && SignalStore.account.isRegistered) {
      // Upstream's high-priority path (FcmReceiveService.handleReceivedNotification). The fetch
      // service shows a notification, so every wake is user-visible.
      try {
        FcmFetchManager.startForegroundService(context)
      } catch (e: Exception) {
        Log.w(TAG, "Could not start the fetch service: ${e.javaClass.simpleName}")
      }
      FcmFetchManager.enqueueFetch(context, true)
    }
    executor.execute {
      store.lastWakeMs = System.currentTimeMillis()
      runRefresh(explicit = false)
    }
  }

  fun onUnifiedPushEndpoint(endpoint: String) {
    executor.execute {
      store.unifiedPushEndpoint = endpoint
      runRefresh(explicit = false)
    }
  }

  /**
   * The distributor refused or dropped the registration. No re-register here (that would loop on
   * a distributor that keeps refusing): the websocket service comes back, and the next explicit
   * save on the settings screen registers again.
   */
  fun onUnifiedPushLost() {
    executor.execute {
      store.unifiedPushEndpoint = null
      if (status.value.provider == ProviderKind.UNIFIED_PUSH || fcm == null) setActive(false)
      publish(running = false, provider = null, note = Note.WAITING_FOR_DISTRIBUTOR)
    }
  }

  /** The settings screen saved [settings]; [hostedConsent] is true when the user just accepted the consent text. */
  fun apply(settings: VernamPushStore.Settings, hostedConsent: Boolean) {
    executor.execute {
      store.settings = settings
      if (hostedConsent) {
        machine().recordHostedConsent(nowSecs())
        store.stateJson = machine().stateJson()
      }
      runRefresh(explicit = true)
    }
  }

  /** Re-run now: re-check MollySocket, relink if it says `forbidden`, clean up leftovers. */
  fun refresh(explicit: Boolean = true) {
    executor.execute { runRefresh(explicit) }
  }

  /** Publishes the current state for the settings screen without running anything. */
  fun load() {
    executor.execute { publish(running = false, provider = null, note = null) }
  }

  // ---- the run ----

  private sealed interface Resolved {
    data class Ready(val provider: PushProvider, val gatewayUrl: String?, val kind: ProviderKind) : Resolved
    data class NotReady(val note: Note) : Resolved
  }

  private fun runRefresh(explicit: Boolean) {
    try {
      runRefreshUnsafe(explicit)
    } catch (e: Exception) {
      // Never take the app down from the push thread.
      Log.w(TAG, "Push run failed: ${e.javaClass.simpleName}")
      publish(running = false, provider = null, note = null)
    }
  }

  private fun runRefreshUnsafe(explicit: Boolean) {
    val settings = store.settings
    if (!SignalStore.account.isRegistered) {
      publish(running = false, provider = null, note = Note.NOT_REGISTERED)
      return
    }

    if (settings.mode == VernamPushStore.Mode.OFF) {
      val st = machine().state()
      if (st.target != null || st.registration != null || st.device != null || st.staleRegistrations.isNotEmpty() || st.staleDevices.isNotEmpty()) {
        publish(running = true, provider = null, note = null)
        val end = driver().run(PushEvent.Disable)
        Log.i(TAG, "Push off: ${end.javaClass.simpleName}")
      }
      unregisterUnifiedPush()
      setActive(false)
      publish(running = false, provider = null, note = null)
      return
    }

    val server = when (settings.mode) {
      VernamPushStore.Mode.HOSTED -> VernamPush.hostedServer()
      else -> settings.mollySocketUrl?.let { VernamPush.Server(it, settings.vapid.orEmpty()) }
    }
    if (server == null) {
      setActive(false)
      publish(running = false, provider = null, note = Note.HOSTED_UNAVAILABLE)
      return
    }

    publish(running = true, provider = null, note = null)
    when (val resolved = resolveProvider(settings, server, explicit)) {
      is Resolved.NotReady -> {
        setActive(false)
        publish(running = false, provider = null, note = resolved.note)
      }
      is Resolved.Ready -> {
        if (resolved.kind != ProviderKind.UNIFIED_PUSH) unregisterUnifiedPush()
        val target = PushTarget(
          hosted = settings.mode == VernamPushStore.Mode.HOSTED,
          mollysocketUrl = server.url,
          gatewayUrl = resolved.gatewayUrl,
          provider = resolved.provider,
        )
        val current = machine().state().target
        val enable = explicit || current == null || current.hosted != target.hosted ||
          current.mollysocketUrl != target.mollysocketUrl || current.gatewayUrl != target.gatewayUrl
        val event = if (enable) PushEvent.Enable(target, nowSecs()) else PushEvent.Sync(resolved.provider, nowSecs())
        val end = driver().run(event)
        when (end) {
          is PushAction.Connected -> Log.i(TAG, "Push connected (MollySocket ${end.version}, ${resolved.kind})")
          is PushAction.Stopped -> Log.w(TAG, "Push run stopped: ${end.error.javaClass.simpleName}")
          else -> Unit
        }
        setActive(machine().state().connected)
        publish(running = false, provider = resolved.kind, note = null)
      }
    }
  }

  private fun resolveProvider(settings: VernamPushStore.Settings, server: VernamPush.Server, explicit: Boolean): Resolved {
    val fcm = fcm
    val fcmLive = fcm != null && (VernamPush.HOSTED_SERVERS_LIVE || fcm.gatewayUrl != VernamPush.DEFAULT_GATEWAY_URL)
    if (settings.provider == VernamPushStore.ProviderChoice.AUTO && fcm != null && fcmLive && fcm.isAvailable(app)) {
      val token = fcm.token(app) ?: return Resolved.NotReady(Note.NO_FCM_TOKEN)
      return Resolved.Ready(PushProvider.Fcm(token, BuildConfig.APPLICATION_ID), fcm.gatewayUrl, ProviderKind.FCM)
    }

    // UnifiedPush: the distributor's endpoint goes to MollySocket directly, with no gateway.
    // A distributor is picked only on an explicit save (the screen may let the user choose first),
    // never by a background run after the distributor dropped us.
    if (UnifiedPush.getAckDistributor(app) == null && UnifiedPush.getSavedDistributor(app) == null) {
      if (!explicit) return Resolved.NotReady(Note.NO_PROVIDER)
      val first = UnifiedPush.getDistributors(app).firstOrNull() ?: return Resolved.NotReady(Note.NO_PROVIDER)
      UnifiedPush.saveDistributor(app, first)
    }
    val endpoint = store.unifiedPushEndpoint
    if (endpoint == null || explicit) {
      // The distributor answers with onNewEndpoint (the same endpoint if nothing changed), which
      // runs the machine again. The VAPID key lets the distributor accept only our MollySocket.
      UnifiedPush.register(app, vapid = server.vapid.ifBlank { null })
    }
    if (endpoint == null) return Resolved.NotReady(Note.WAITING_FOR_DISTRIBUTOR)
    return Resolved.Ready(PushProvider.UnifiedPush(endpoint), null, ProviderKind.UNIFIED_PUSH)
  }

  private fun unregisterUnifiedPush() {
    if (store.unifiedPushEndpoint == null && UnifiedPush.getAckDistributor(app) == null) return
    try {
      UnifiedPush.unregister(app)
    } catch (e: Exception) {
      Log.w(TAG, "UnifiedPush unregister failed: ${e.javaClass.simpleName}")
    }
    // The receiver's onUnregistered is not called for our own request.
    store.unifiedPushEndpoint = null
  }

  private fun driver() = PushDriver(
    machine(),
    object : PushDriver.Io {
      override fun send(request: PushRequest): PushEvent = VernamPushTransport.send(request)
      override fun linkDevice(mollySocketUrl: String): PushEvent = VernamMollySocketLinker.link()
      override fun unlinkDevice(device: MollySocketDevice): PushEvent = VernamMollySocketLinker.unlink(device)
      override fun save(stateJson: String) {
        store.stateJson = stateJson
      }
    }
  )

  /** Starts or stops the websocket foreground service when push health changes. */
  private fun setActive(active: Boolean) {
    if (isActive() == active) return
    prefs.edit(commit = true) { putBoolean(KEY_ACTIVE, active) }
    Log.i(TAG, "Push active: $active; restarting the message connection")
    AppDependencies.resetNetwork()
    AppDependencies.startNetwork()
    if (active && !SignalStore.settings.shouldStayConnectedInBackground()) {
      IncomingMessageObserver.stopForegroundService(app)
    }
  }

  private fun publish(running: Boolean, provider: ProviderKind?, note: Note?) {
    _status.value = Status(
      running = running,
      settings = store.settings,
      state = machine().state(),
      provider = provider ?: _status.value.provider.takeIf { note == null },
      note = note,
      lastWakeMs = store.lastWakeMs,
      active = isActive(),
    )
  }

  private fun nowSecs(): ULong = (System.currentTimeMillis() / 1000).toULong()

  private const val KEY_ACTIVE = "active"
}
