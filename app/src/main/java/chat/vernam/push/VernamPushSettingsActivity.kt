package chat.vernam.push

import android.os.Bundle
import android.text.format.DateUtils
import androidx.activity.compose.setContent
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import chat.vernam.R as VernamR
import chat.vernam.push.VernamPushStore.Mode
import chat.vernam.push.VernamPushStore.ProviderChoice
import org.signal.core.ui.compose.Scaffolds
import org.signal.core.ui.compose.SignalIcons
import org.signal.core.ui.compose.theme.SignalTheme
import org.thoughtcrime.securesms.util.CommunicationActions
import org.thoughtcrime.securesms.util.DynamicTheme
import org.unifiedpush.android.connector.UnifiedPush

/**
 * Settings, Notifications, Push server (SPEC-v0 section 6; research 15, section 5.3). A port of
 * the Molly fork's `VernamPushSetupActivity`, now over the core:
 * 1. **No push** (the default until set): the websocket foreground service.
 * 2. **Use my own server:** a MollySocket URL and VAPID key, or a pasted `mollysocket://` link.
 *
 * There is no hosted option: Vernam runs no hosted MollySocket (Andrew, 2026-12-11). It would
 * hold every user's Signal linked-device credentials.
 *
 * Plus the wake path (automatic or UnifiedPush) and the status the core keeps (`last_status`).
 */
class VernamPushSettingsActivity : AppCompatActivity() {

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    VernamPushManager.load()

    setContent {
      SignalTheme(isDarkMode = DynamicTheme.isDarkTheme(LocalContext.current)) {
        val status by VernamPushManager.status.collectAsState()
        val saved = status.settings

        var initialized by rememberSaveable { mutableStateOf(false) }
        var mode by rememberSaveable { mutableStateOf(Mode.OFF) }
        var provider by rememberSaveable { mutableStateOf(ProviderChoice.AUTO) }
        var url by rememberSaveable { mutableStateOf("") }
        var vapid by rememberSaveable { mutableStateOf("") }
        var error by remember { mutableStateOf<String?>(null) }

        // The first published status carries the stored settings.
        LaunchedEffect(status.state) {
          if (!initialized && status.state != null) {
            mode = saved.mode
            provider = saved.provider
            url = saved.mollySocketUrl.orEmpty()
            vapid = saved.vapid.orEmpty()
            initialized = true
          }
        }

        fun save() {
          error = null
          when (mode) {
            Mode.OFF -> VernamPushManager.apply(VernamPushStore.Settings(Mode.OFF, saved.mollySocketUrl, saved.vapid, provider))
            Mode.OWN -> when (val r = VernamPush.parseServer(url, vapid)) {
              is VernamPush.ParseResult.Error -> error = getString(r.error.message())
              is VernamPush.ParseResult.Ok -> {
                url = r.server.url
                vapid = r.server.vapid
                VernamPushManager.apply(VernamPushStore.Settings(Mode.OWN, r.server.url, r.server.vapid, provider))
              }
            }
          }
        }

        Scaffolds.Settings(
          title = stringResource(VernamR.string.vernam_push_title),
          onNavigationClick = { finish() },
          navigationIcon = SignalIcons.ArrowStart.imageVector,
          navigationContentDescription = stringResource(android.R.string.cancel)
        ) { padding ->
          Column(
            modifier = Modifier
              .padding(padding)
              .verticalScroll(rememberScrollState())
              .padding(horizontal = 24.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
          ) {
            StatusCard(status)
            ChooseScreen(
              mode = mode,
              onMode = { mode = it; error = null },
              provider = provider,
              onProvider = { provider = it },
              url = url,
              onUrl = { url = it; error = null },
              vapid = vapid,
              onVapid = { vapid = it; error = null },
              error = error,
              onSave = { save() },
            )
          }
        }
      }
    }
  }

  private fun openGuide() {
    CommunicationActions.openBrowserLink(this, VernamPush.SELF_HOST_GUIDE_URL)
  }

  private fun pickDistributor() {
    UnifiedPush.tryPickDistributor(this) { ok ->
      if (ok) VernamPushManager.refresh()
    }
  }

  private fun VernamPush.InputError.message(): Int = when (this) {
    VernamPush.InputError.BAD_URL -> VernamR.string.vernam_push_error_bad_url
    VernamPush.InputError.NOT_HTTPS -> VernamR.string.vernam_push_error_not_https
    VernamPush.InputError.BAD_VAPID -> VernamR.string.vernam_push_error_bad_vapid
    VernamPush.InputError.AIR_GAPPED -> VernamR.string.vernam_push_error_air_gapped
  }

  @Composable
  private fun StatusCard(status: VernamPushManager.Status) {
    val st = status.state
    val text = when {
      status.running -> stringResource(VernamR.string.vernam_push_status_running)
      status.note == VernamPushManager.Note.NOT_REGISTERED -> stringResource(VernamR.string.vernam_push_status_not_registered)
      status.settings.mode == Mode.OFF -> stringResource(VernamR.string.vernam_push_status_off)
      status.note == VernamPushManager.Note.WAITING_FOR_DISTRIBUTOR -> stringResource(VernamR.string.vernam_push_status_waiting_distributor)
      status.note == VernamPushManager.Note.NO_PROVIDER -> stringResource(VernamR.string.vernam_push_status_no_provider)
      status.note == VernamPushManager.Note.NO_FCM_TOKEN -> stringResource(VernamR.string.vernam_push_status_no_fcm_token)
      st?.target == null -> stringResource(VernamR.string.vernam_push_status_off)
      st.connected && status.provider == VernamPushManager.ProviderKind.FCM ->
        stringResource(VernamR.string.vernam_push_status_connected_fcm, st.mollysocketVersion.orEmpty())
      st.connected -> stringResource(VernamR.string.vernam_push_status_connected_unifiedpush, st.mollysocketVersion.orEmpty())
      else -> stringResource(VernamR.string.vernam_push_status_error, st.lastStatus ?: "?")
    }
    Card(modifier = Modifier.fillMaxWidth()) {
      Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(stringResource(VernamR.string.vernam_push_status), style = MaterialTheme.typography.titleMedium)
        Text(text, style = MaterialTheme.typography.bodyMedium)
        if (st?.target != null) {
          val wake = if (status.lastWakeMs > 0) {
            DateUtils.getRelativeTimeSpanString(status.lastWakeMs).toString()
          } else {
            stringResource(VernamR.string.vernam_push_never)
          }
          Text(stringResource(VernamR.string.vernam_push_last_wake, wake), style = MaterialTheme.typography.bodySmall)
          OutlinedButton(onClick = { VernamPushManager.refresh() }, enabled = !status.running) {
            Text(stringResource(VernamR.string.vernam_push_check_now))
          }
        }
      }
    }
  }

  @Composable
  private fun ChooseScreen(
    mode: Mode,
    onMode: (Mode) -> Unit,
    provider: ProviderChoice,
    onProvider: (ProviderChoice) -> Unit,
    url: String,
    onUrl: (String) -> Unit,
    vapid: String,
    onVapid: (String) -> Unit,
    error: String?,
    onSave: () -> Unit,
  ) {
    Text(stringResource(VernamR.string.vernam_push_intro), style = MaterialTheme.typography.bodyMedium)

    ChoiceRow(mode == Mode.OFF, stringResource(VernamR.string.vernam_push_off), stringResource(VernamR.string.vernam_push_off_summary)) { onMode(Mode.OFF) }
    ChoiceRow(mode == Mode.OWN, stringResource(VernamR.string.vernam_push_own_server), stringResource(VernamR.string.vernam_push_own_server_summary)) { onMode(Mode.OWN) }

    if (mode == Mode.OWN) {
      OutlinedTextField(
        value = url,
        onValueChange = onUrl,
        label = { Text(stringResource(VernamR.string.vernam_push_url)) },
        placeholder = { Text(stringResource(VernamR.string.vernam_push_url_hint)) },
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
        modifier = Modifier.fillMaxWidth()
      )
      OutlinedTextField(
        value = vapid,
        onValueChange = onVapid,
        label = { Text(stringResource(VernamR.string.vernam_push_vapid)) },
        placeholder = { Text(stringResource(VernamR.string.vernam_push_vapid_hint)) },
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii),
        modifier = Modifier.fillMaxWidth()
      )
      TextButton(onClick = { openGuide() }) {
        Text(stringResource(VernamR.string.vernam_push_setup_guide))
      }
    }

    if (mode != Mode.OFF) {
      Text(stringResource(VernamR.string.vernam_push_delivery), style = MaterialTheme.typography.titleSmall)
      // Without Vernam's FCM sender in this build, "automatic" is UnifiedPush anyway.
      if (VernamPushManager.fcm != null) {
        ChoiceRow(provider == ProviderChoice.AUTO, stringResource(VernamR.string.vernam_push_delivery_auto), stringResource(VernamR.string.vernam_push_delivery_auto_summary)) { onProvider(ProviderChoice.AUTO) }
        ChoiceRow(provider == ProviderChoice.UNIFIED_PUSH, stringResource(VernamR.string.vernam_push_delivery_unifiedpush), stringResource(VernamR.string.vernam_push_delivery_unifiedpush_summary)) { onProvider(ProviderChoice.UNIFIED_PUSH) }
      } else {
        Text(stringResource(VernamR.string.vernam_push_delivery_unifiedpush_summary), style = MaterialTheme.typography.bodyMedium)
      }
      OutlinedButton(onClick = { pickDistributor() }, modifier = Modifier.fillMaxWidth()) {
        Text(stringResource(VernamR.string.vernam_push_choose_distributor))
      }
    }

    if (error != null) {
      Text(error, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
    }
    Button(onClick = onSave, modifier = Modifier.fillMaxWidth()) {
      Text(stringResource(VernamR.string.vernam_push_save))
    }
  }

  @Composable
  private fun ChoiceRow(selected: Boolean, title: String, summary: String, onClick: () -> Unit) {
    Row(
      modifier = Modifier
        .fillMaxWidth()
        .clickable(onClick = onClick),
      verticalAlignment = Alignment.CenterVertically
    ) {
      RadioButton(selected = selected, onClick = onClick)
      Column(modifier = Modifier.padding(start = 8.dp)) {
        Text(title, style = MaterialTheme.typography.bodyLarge)
        Text(summary, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
      }
    }
  }
}
