package im.vernam.pad

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.FileProvider
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import im.vernam.R as VernamR
import im.vernam.entropy.RawCaptureActivity
import im.vernam.ffi.EntropyGrade
import im.vernam.pad.PadViewModel.PadView
import im.vernam.pad.PadViewModel.Stage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.signal.core.ui.compose.QrCode
import org.signal.core.ui.compose.QrCodeData
import org.signal.core.ui.compose.Scaffolds
import org.signal.core.ui.compose.SignalIcons
import org.signal.core.ui.compose.theme.SignalTheme
import org.thoughtcrime.securesms.BuildConfig
import org.signal.core.models.recipients.RecipientId
import org.thoughtcrime.securesms.util.DynamicTheme
import java.io.File

/**
 * The one-time pad screen of a 1:1 chat: status, budget per direction, create (camera or
 * system generator), transfer (QR / code over TCP or a hotspot, courier file), the verify-code
 * compare and retire. SPEC-v0 sections 2, 4 and 5.
 *
 * The window is FLAG_SECURE: the transfer QR code and the verify code are secrets while shown.
 */
class PadActivity : AppCompatActivity() {

  private val recipientId: RecipientId by lazy { RecipientId.from(intent.getLongExtra(EXTRA_RECIPIENT, -1)) }

  private val vm: PadViewModel by viewModels {
    object : ViewModelProvider.Factory {
      @Suppress("UNCHECKED_CAST")
      override fun <T : ViewModel> create(modelClass: Class<T>): T = PadViewModel(application, recipientId) as T
    }
  }

  private enum class ScanFor { NETWORK, COURIER, DEVICE_NETWORK, DEVICE_COURIER }

  private var scanFor = ScanFor.NETWORK

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)

    val scan = registerForActivityResult(VernamQrScanActivity.Contract()) { text ->
      if (text != null) {
        when (scanFor) {
          ScanFor.NETWORK -> vm.sendScanned(text)
          ScanFor.COURIER -> vm.writeCourier(text)
          ScanFor.DEVICE_NETWORK -> vm.sendDeviceScanned(text, courier = false)
          ScanFor.DEVICE_COURIER -> vm.sendDeviceScanned(text, courier = true)
        }
      }
    }
    val capture = registerForActivityResult(RawCaptureActivity.Contract()) { vm.refresh() }
    val pickFile = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> if (uri != null) vm.onCourierFile(uri) }

    setContent {
      SignalTheme(isDarkMode = DynamicTheme.isDarkTheme(LocalContext.current)) {
        val state by vm.state
        BackHandler(enabled = state.stage != Stage.Main) { vm.back() }
        Scaffolds.Settings(
          title = stringResource(VernamR.string.vernam_pad_title),
          onNavigationClick = { if (state.stage != Stage.Main) vm.back() else finish() },
          navigationIcon = SignalIcons.ArrowStart.imageVector,
          navigationContentDescription = stringResource(VernamR.string.vernam_back)
        ) { padding ->
          Column(
            modifier = Modifier
              .padding(padding)
              .verticalScroll(rememberScrollState())
              .padding(horizontal = 24.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
          ) {
            when (val stage = state.stage) {
              Stage.Main -> MainStage(
                state = state,
                onCamera = { capture.launch(Unit) },
                onWithoutCamera = { vm.createWithoutCamera(it) },
                onDiscardSource = { vm.discardSource() },
                onSend = { vm.chooseSend() },
                onReceive = { vm.chooseReceive() },
                onRetire = { vm.retire() },
                onSendControls = { vm.sendControls() },
                onGiveShare = { vm.startDeviceCopy(it) },
                onRevokeShare = { vm.revokeShare(it) },
              )
              Stage.ChooseSend -> ChooseSend(
                onScan = { scanFor = ScanFor.NETWORK; scan.launch(Unit) },
                onCode = { vm.enterCode() },
                onCourier = { scanFor = ScanFor.COURIER; scan.launch(Unit) },
              )
              Stage.ChooseReceive -> ChooseReceive(
                onQr = { vm.startReceive(code = false, withHotspot = false) },
                onQrHotspot = { vm.startReceive(code = false, withHotspot = true) },
                onCode = { vm.startReceive(code = true, withHotspot = false) },
                onCourier = { vm.startCourierReceive() },
              )
              Stage.EnterCode -> EnterCode(onSend = { code, address -> vm.sendWithCode(code, address) })
              is Stage.Receiving -> Receiving(stage)
              is Stage.CourierWaiting -> CourierWaiting(stage, onPick = { pickFile.launch(arrayOf("*/*")) })
              is Stage.Progress -> ProgressStage(stage, onCancel = { vm.back() })
              is Stage.DeviceCopy -> DeviceCopyStage(
                stage = stage,
                onPercent = { vm.setSharePercent(it) },
                onScan = { scanFor = ScanFor.DEVICE_NETWORK; scan.launch(Unit) },
                onCode = { vm.enterDeviceCode() },
                onCourier = { scanFor = ScanFor.DEVICE_COURIER; scan.launch(Unit) },
              )
              is Stage.EnterDeviceCode -> EnterCode(onSend = { code, address -> vm.sendDeviceCode(code, address) })
              is Stage.DeviceVerify -> DeviceVerifyStage(
                stage = stage,
                onShare = { f -> share(f) },
                onMatch = { vm.deviceCodesMatch() },
                onNoMatch = { vm.deviceCodesDiffer() },
              )
              is Stage.Verify -> VerifyStage(
                stage = stage,
                peer = state.name,
                onShare = { f -> share(f) },
                onMatch = { vm.acceptCode() },
                onNoMatch = { vm.rejectCode() },
              )
            }
          }
          state.message?.let { msg ->
            AlertDialog(
              onDismissRequest = { vm.dismissMessage() },
              confirmButton = { TextButton(onClick = { vm.dismissMessage() }) { Text(stringResource(android.R.string.ok)) } },
              text = { Text(msg) }
            )
          }
        }
      }
    }
  }

  override fun onResume() {
    super.onResume()
    vm.refresh()
  }

  private fun share(file: File) {
    val uri = try {
      FileProvider.getUriForFile(this, "${BuildConfig.APPLICATION_ID}.fileprovider", file)
    } catch (e: IllegalArgumentException) {
      Toast.makeText(this, VernamR.string.vernam_xfer_share_failed, Toast.LENGTH_LONG).show()
      return
    }
    val send = Intent(Intent.ACTION_SEND)
      .setType("application/octet-stream")
      .putExtra(Intent.EXTRA_STREAM, uri)
      .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    startActivity(Intent.createChooser(send, getString(VernamR.string.vernam_xfer_share_chooser)))
  }

  companion object {
    private const val EXTRA_RECIPIENT = "vernam_recipient_id"

    @JvmStatic
    fun intent(context: Context, recipientId: RecipientId): Intent =
      Intent(context, PadActivity::class.java).putExtra(EXTRA_RECIPIENT, recipientId.toLong())
  }
}

@Composable
private fun Heading(text: String) = Text(text, style = MaterialTheme.typography.titleMedium)

@Composable
private fun Body(text: String) = Text(text, style = MaterialTheme.typography.bodyMedium)

@Composable
private fun MainStage(
  state: PadViewModel.UiState,
  onCamera: () -> Unit,
  onWithoutCamera: (Int) -> Unit,
  onDiscardSource: () -> Unit,
  onSend: () -> Unit,
  onReceive: () -> Unit,
  onRetire: () -> Unit,
  onSendControls: () -> Unit,
  onGiveShare: (PadViewModel.SignalDeviceView) -> Unit,
  onRevokeShare: (UInt) -> Unit,
) {
  if (state.loading) {
    Body(stringResource(VernamR.string.vernam_loading))
    return
  }
  Heading(stringResource(VernamR.string.vernam_pad_chat_with, state.name))
  state.problem?.let {
    Body(it)
    return
  }

  val pad = state.pad
  when (pad.status) {
    PadView.Status.ACTIVE -> ActivePad(pad, state.name)
    PadView.Status.NONE -> Body(stringResource(VernamR.string.vernam_pad_none))
    PadView.Status.RETIRED -> Body(stringResource(VernamR.string.vernam_pad_retired))
    PadView.Status.UNAVAILABLE -> Body(pad.reason ?: stringResource(VernamR.string.vernam_pad_unavailable))
  }

  if (state.outbox > 0 || pad.pendingControls > 0u) {
    Body(stringResource(VernamR.string.vernam_pad_notices_waiting, state.name, state.outbox + pad.pendingControls.toInt()))
    OutlinedButton(onClick = onSendControls) { Text(stringResource(VernamR.string.vernam_pad_send_notices)) }
  }

  // A stopped copy cannot send RETIRE or a device copy; it still receives. Offer the new pad below.
  if (pad.status == PadView.Status.ACTIVE && !pad.stopped) {
    LinkedDevicesSection(state, onGiveShare, onRevokeShare)
    var confirmRetire by remember { mutableStateOf(false) }
    OutlinedButton(onClick = { confirmRetire = true }) { Text(stringResource(VernamR.string.vernam_pad_retire_button)) }
    if (confirmRetire) {
      AlertDialog(
        onDismissRequest = { confirmRetire = false },
        title = { Text(stringResource(VernamR.string.vernam_pad_retire_title)) },
        text = { Text(stringResource(VernamR.string.vernam_pad_retire_body)) },
        confirmButton = { TextButton(onClick = { confirmRetire = false; onRetire() }) { Text(stringResource(VernamR.string.vernam_pad_retire_confirm)) } },
        dismissButton = { TextButton(onClick = { confirmRetire = false }) { Text(stringResource(android.R.string.cancel)) } }
      )
    }
    return
  }

  // No live pad: make one.
  Heading(stringResource(VernamR.string.vernam_pad_make_heading))
  Body(stringResource(VernamR.string.vernam_pad_make_body))
  val src = state.source
  if (src == null) {
    Button(onClick = onCamera, modifier = Modifier.fillMaxWidth()) { Text(stringResource(VernamR.string.vernam_pad_make_camera)) }
    var ask by remember { mutableStateOf(false) }
    TextButton(onClick = { ask = true }) { Text(stringResource(VernamR.string.vernam_pad_make_no_camera)) }
    if (ask) {
      AlertDialog(
        onDismissRequest = { ask = false },
        title = { Text(stringResource(VernamR.string.vernam_pad_grade2_title)) },
        text = { Text(stringResource(VernamR.string.vernam_pad_grade2_body)) },
        confirmButton = { TextButton(onClick = { ask = false; onWithoutCamera(64) }) { Text(stringResource(VernamR.string.vernam_pad_grade2_confirm, 64)) } },
        dismissButton = { TextButton(onClick = { ask = false }) { Text(stringResource(android.R.string.cancel)) } }
      )
    }
  } else {
    Card(modifier = Modifier.fillMaxWidth()) {
      Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(stringResource(VernamR.string.vernam_pad_bytes_ready, PadBudgets.bytes(src.len)), fontWeight = FontWeight.Bold)
        Body(stringResource(src.grade?.let { PadBudgets.gradeLabel(it) } ?: VernamR.string.vernam_grade_unknown))
        Body(stringResource(VernamR.string.vernam_pad_bytes_memory_only))
        TextButton(onClick = onDiscardSource) { Text(stringResource(VernamR.string.vernam_pad_bytes_discard)) }
      }
    }
    Button(onClick = onSend, modifier = Modifier.fillMaxWidth()) { Text(stringResource(VernamR.string.vernam_pad_send_to, state.name)) }
  }
  OutlinedButton(onClick = onReceive, modifier = Modifier.fillMaxWidth()) { Text(stringResource(VernamR.string.vernam_pad_receive_from, state.name)) }
}

@Composable
private fun ActivePad(pad: PadView, peer: String) {
  Card(modifier = Modifier.fillMaxWidth()) {
    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
      Text(stringResource(VernamR.string.vernam_pad_active), fontWeight = FontWeight.Bold)
      Body(stringResource(VernamR.string.vernam_pad_active_details, pad.tagHex.take(16), PadBudgets.bytes(pad.totalLen), pad.role.toString()))
      pad.grade?.let { Body(stringResource(PadBudgets.gradeLabel(it))) }
      if (pad.grade == EntropyGrade.CSPRNG_ONLY) Body(stringResource(VernamR.string.vernam_pad_not_otp))
      if (pad.rollbackDetected && !pad.stopped) {
        Text(stringResource(VernamR.string.vernam_pad_rollback), color = MaterialTheme.colorScheme.error)
      }
    }
  }
  if (pad.stopped) {
    Card(modifier = Modifier.fillMaxWidth()) {
      Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(stringResource(VernamR.string.vernam_pad_stopped_title), fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.error)
        Body(stringResource(VernamR.string.vernam_pad_stopped_body))
      }
    }
  }
  pad.split?.let { split ->
    BudgetCard(stringResource(VernamR.string.vernam_pad_you_can_send), split.mine)
    BudgetCard(stringResource(VernamR.string.vernam_pad_peer_can_send, peer), split.peer)
    Body(stringResource(VernamR.string.vernam_pad_reserve, split.reserveSlabsOwned.toString(), PadBudgets.bytes(split.reserveBytes)))
  }
}

@Composable
private fun BudgetCard(title: String, d: PadBudgets.Direction) {
  Card(modifier = Modifier.fillMaxWidth()) {
    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
      Text(title, fontWeight = FontWeight.Bold)
      Body(stringResource(VernamR.string.vernam_budget_text, PadBudgets.bytes(d.textBytes), d.textMessages.toString()))
      LinearProgressIndicator(progress = { d.textFraction }, modifier = Modifier.fillMaxWidth())
      Body(stringResource(VernamR.string.vernam_budget_files, PadBudgets.bytes(d.bulkBytes)))
      LinearProgressIndicator(progress = { d.bulkFraction }, modifier = Modifier.fillMaxWidth())
      Body(stringResource(VernamR.string.vernam_budget_notices, PadBudgets.bytes(d.controlBytes)))
    }
  }
}

@Composable
private fun ChooseSend(onScan: () -> Unit, onCode: () -> Unit, onCourier: () -> Unit) {
  Heading(stringResource(VernamR.string.vernam_xfer_send_heading))
  Body(stringResource(VernamR.string.vernam_xfer_send_first))
  Button(onClick = onScan, modifier = Modifier.fillMaxWidth()) { Text(stringResource(VernamR.string.vernam_xfer_send_scan)) }
  OutlinedButton(onClick = onCode, modifier = Modifier.fillMaxWidth()) { Text(stringResource(VernamR.string.vernam_xfer_send_code)) }
  OutlinedButton(onClick = onCourier, modifier = Modifier.fillMaxWidth()) { Text(stringResource(VernamR.string.vernam_xfer_send_courier)) }
  Body(stringResource(VernamR.string.vernam_xfer_send_courier_note))
}

@Composable
private fun ChooseReceive(onQr: () -> Unit, onQrHotspot: () -> Unit, onCode: () -> Unit, onCourier: () -> Unit) {
  Heading(stringResource(VernamR.string.vernam_xfer_receive_heading))
  Button(onClick = onQr, modifier = Modifier.fillMaxWidth()) { Text(stringResource(VernamR.string.vernam_xfer_receive_qr)) }
  OutlinedButton(onClick = onQrHotspot, modifier = Modifier.fillMaxWidth()) { Text(stringResource(VernamR.string.vernam_xfer_receive_qr_hotspot)) }
  OutlinedButton(onClick = onCode, modifier = Modifier.fillMaxWidth()) { Text(stringResource(VernamR.string.vernam_xfer_receive_code)) }
  OutlinedButton(onClick = onCourier, modifier = Modifier.fillMaxWidth()) { Text(stringResource(VernamR.string.vernam_xfer_receive_courier)) }
}

@Composable
private fun QrBox(text: String) {
  val data by produceState<QrCodeData?>(null, text) { value = withContext(Dispatchers.Default) { QrCodeData.forData(text, supportIconOverlay = false) } }
  Box(
    modifier = Modifier
      .fillMaxWidth()
      .aspectRatio(1f)
      .background(Color.White)
      .padding(16.dp)
  ) {
    data?.let { QrCode(data = it, modifier = Modifier.fillMaxWidth().aspectRatio(1f), deadzonePercent = 0f) }
  }
}

@Composable
private fun Receiving(stage: Stage.Receiving) {
  if (stage.qrText != null) {
    Heading(stringResource(VernamR.string.vernam_xfer_scan_this))
    QrBox(stage.qrText)
    Body(stringResource(VernamR.string.vernam_xfer_qr_secret))
  }
  if (stage.code != null) {
    Heading(stringResource(VernamR.string.vernam_xfer_type_this))
    Text(stage.code, fontFamily = FontFamily.Monospace, fontSize = 32.sp, fontWeight = FontWeight.Bold)
    Body(stringResource(VernamR.string.vernam_xfer_address, stage.hints.joinToString(", ").ifEmpty { stringResource(VernamR.string.vernam_xfer_address_none) }))
  }
  stage.wifi?.let { (ssid, pass) ->
    Body(stringResource(VernamR.string.vernam_xfer_hotspot_on, ssid, pass))
  }
  if (stage.qrText != null && stage.hints.isEmpty() && stage.wifi == null) {
    Body(stringResource(VernamR.string.vernam_xfer_no_address))
  }
  Body(stringResource(VernamR.string.vernam_xfer_waiting))
}

@Composable
private fun CourierWaiting(stage: Stage.CourierWaiting, onPick: () -> Unit) {
  Heading(stringResource(VernamR.string.vernam_xfer_courier_step1))
  QrBox(stage.qrText)
  Heading(stringResource(VernamR.string.vernam_xfer_courier_step2))
  Button(onClick = onPick, modifier = Modifier.fillMaxWidth()) { Text(stringResource(VernamR.string.vernam_xfer_courier_choose)) }
  Body(stringResource(VernamR.string.vernam_xfer_courier_stay))
}

@Composable
private fun EnterCode(onSend: (String, String) -> Unit) {
  var code by rememberSaveable { mutableStateOf("") }
  var address by rememberSaveable { mutableStateOf("") }
  Heading(stringResource(VernamR.string.vernam_xfer_code_heading))
  OutlinedTextField(value = code, onValueChange = { code = it }, label = { Text(stringResource(VernamR.string.vernam_xfer_code_label)) }, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), singleLine = true, modifier = Modifier.fillMaxWidth())
  OutlinedTextField(value = address, onValueChange = { address = it }, label = { Text(stringResource(VernamR.string.vernam_xfer_address_label)) }, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri), singleLine = true, modifier = Modifier.fillMaxWidth())
  Body(stringResource(VernamR.string.vernam_xfer_code_once))
  Button(onClick = { onSend(code, address) }, enabled = code.count { it.isDigit() } == 10, modifier = Modifier.fillMaxWidth()) { Text(stringResource(VernamR.string.vernam_xfer_send_heading)) }
}

@Composable
private fun ProgressStage(stage: Stage.Progress, onCancel: () -> Unit) {
  Heading(stage.label)
  if (stage.total > 0uL) {
    LinearProgressIndicator(progress = { (stage.done.toDouble() / stage.total.toDouble()).toFloat() }, modifier = Modifier.fillMaxWidth())
    Body(stringResource(VernamR.string.vernam_bytes_of, PadBudgets.bytes(stage.done), PadBudgets.bytes(stage.total)))
  } else {
    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
  }
  KeepScreenOn()
  OutlinedButton(onClick = onCancel) { Text(stringResource(android.R.string.cancel)) }
}

@Composable
private fun VerifyStage(stage: Stage.Verify, peer: String, onShare: (File) -> Unit, onMatch: () -> Unit, onNoMatch: () -> Unit) {
  if (stage.courierFile != null) {
    Heading(stringResource(VernamR.string.vernam_verify_send_file_to, peer))
    Button(onClick = { onShare(stage.courierFile) }, modifier = Modifier.fillMaxWidth()) { Text(stringResource(VernamR.string.vernam_verify_share)) }
    Body(stringResource(VernamR.string.vernam_verify_then, peer))
  }
  Heading(stringResource(VernamR.string.vernam_verify_compare, peer))
  Body(stringResource(VernamR.string.vernam_verify_how))
  Card(modifier = Modifier.fillMaxWidth()) {
    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
      Text(stage.words.joinToString("  "), fontSize = 26.sp, fontWeight = FontWeight.Bold)
      Text(stage.digits.chunked(4).joinToString(" "), fontFamily = FontFamily.Monospace, fontSize = 20.sp)
    }
  }
  Body(stringResource(VernamR.string.vernam_verify_differ_note))
  Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
    Button(onClick = onMatch) { Text(stringResource(VernamR.string.vernam_verify_match)) }
    OutlinedButton(onClick = onNoMatch) { Text(stringResource(VernamR.string.vernam_verify_differ)) }
  }
}

@Composable
private fun KeepScreenOn() {
  val context = LocalContext.current
  DisposableEffect(Unit) {
    val window = (context as? android.app.Activity)?.window
    window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    onDispose { window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
  }
}

/**
 * "Linked devices" (SPEC-v0 2.10): the account's Signal linked devices, the pad share each holds,
 * and the shares of devices Signal no longer lists. Primary only.
 */
@Composable
private fun LinkedDevicesSection(
  state: PadViewModel.UiState,
  onGive: (PadViewModel.SignalDeviceView) -> Unit,
  onRevoke: (UInt) -> Unit,
) {
  val pad = state.pad
  Heading(stringResource(VernamR.string.vernam_linked_heading))
  if (pad.device != 0u) {
    Body(stringResource(VernamR.string.vernam_linked_this_copy, pad.device.toString()))
    return
  }
  Body(stringResource(VernamR.string.vernam_linked_body))
  var revoking by remember { mutableStateOf<UInt?>(null) }
  val devices = state.signalDevices
  when {
    devices == null -> Body(stringResource(VernamR.string.vernam_linked_not_loaded))
    devices.isEmpty() -> Body(stringResource(VernamR.string.vernam_linked_none))
  }
  devices?.forEach { d ->
    val share = pad.shares.firstOrNull { it.padDevice == d.padDevice }
    Card(modifier = Modifier.fillMaxWidth()) {
      Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(d.name, fontWeight = FontWeight.Bold)
        if (share == null) {
          Body(stringResource(VernamR.string.vernam_linked_no_share))
          TextButton(onClick = { onGive(d) }) { Text(stringResource(VernamR.string.vernam_linked_give)) }
        } else {
          ShareLine(share)
          TextButton(onClick = { revoking = share.padDevice }) { Text(stringResource(VernamR.string.vernam_linked_revoke)) }
        }
      }
    }
  }
  // Shares whose Signal device is gone or unknown (unlinked, or the list did not load).
  val named = devices?.mapNotNull { it.padDevice }?.toSet().orEmpty()
  pad.shares.filter { it.padDevice !in named }.forEach { share ->
    Card(modifier = Modifier.fillMaxWidth()) {
      Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(stringResource(VernamR.string.vernam_linked_orphan, share.padDevice.toString()), fontWeight = FontWeight.Bold)
        ShareLine(share)
        TextButton(onClick = { revoking = share.padDevice }) { Text(stringResource(VernamR.string.vernam_linked_revoke)) }
      }
    }
  }
  revoking?.let { device ->
    AlertDialog(
      onDismissRequest = { revoking = null },
      title = { Text(stringResource(VernamR.string.vernam_linked_revoke_title)) },
      text = { Text(stringResource(VernamR.string.vernam_linked_revoke_body, state.name)) },
      confirmButton = { TextButton(onClick = { revoking = null; onRevoke(device) }) { Text(stringResource(VernamR.string.vernam_linked_revoke)) } },
      dismissButton = { TextButton(onClick = { revoking = null }) { Text(stringResource(android.R.string.cancel)) } }
    )
  }
}

@Composable
private fun ShareLine(share: LinkedDevices.Share) {
  if (share.exported) {
    Body(stringResource(VernamR.string.vernam_linked_share, share.padDevice.toString(), PadBudgets.bytes(share.textBytes)))
  } else {
    Body(stringResource(VernamR.string.vernam_linked_share_not_sent, share.padDevice.toString()))
  }
}

@Composable
private fun DeviceCopyStage(stage: Stage.DeviceCopy, onPercent: (Int) -> Unit, onScan: () -> Unit, onCode: () -> Unit, onCourier: () -> Unit) {
  Heading(stringResource(VernamR.string.vernam_device_copy_heading, stage.name))
  Body(stringResource(VernamR.string.vernam_device_copy_share, stage.percent.toString()))
  Slider(
    value = stage.percent.toFloat(),
    onValueChange = { onPercent(it.toInt()) },
    valueRange = LinkedDevices.MIN_SHARE_PERCENT.toFloat()..LinkedDevices.MAX_SHARE_PERCENT.toFloat(),
    modifier = Modifier.fillMaxWidth()
  )
  Body(stringResource(VernamR.string.vernam_device_copy_first))
  Button(onClick = onScan, modifier = Modifier.fillMaxWidth()) { Text(stringResource(VernamR.string.vernam_device_copy_scan)) }
  OutlinedButton(onClick = onCode, modifier = Modifier.fillMaxWidth()) { Text(stringResource(VernamR.string.vernam_device_copy_code)) }
  OutlinedButton(onClick = onCourier, modifier = Modifier.fillMaxWidth()) { Text(stringResource(VernamR.string.vernam_device_copy_courier)) }
  Body(stringResource(VernamR.string.vernam_device_copy_retry_note))
}

@Composable
private fun DeviceVerifyStage(stage: Stage.DeviceVerify, onShare: (File) -> Unit, onMatch: () -> Unit, onNoMatch: () -> Unit) {
  if (stage.courierFile != null) {
    Heading(stringResource(VernamR.string.vernam_device_send_file_to, stage.name))
    Button(onClick = { onShare(stage.courierFile) }, modifier = Modifier.fillMaxWidth()) { Text(stringResource(VernamR.string.vernam_verify_share)) }
  }
  Heading(stringResource(VernamR.string.vernam_device_verify_compare, stage.name))
  Body(stringResource(VernamR.string.vernam_device_verify_how))
  Card(modifier = Modifier.fillMaxWidth()) {
    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
      Text(stage.words.joinToString("  "), fontSize = 26.sp, fontWeight = FontWeight.Bold)
      Text(stage.digits, fontFamily = FontFamily.Monospace, fontSize = 20.sp)
    }
  }
  Body(stringResource(VernamR.string.vernam_device_verify_differ_note))
  Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
    Button(onClick = onMatch) { Text(stringResource(VernamR.string.vernam_verify_match)) }
    OutlinedButton(onClick = onNoMatch) { Text(stringResource(VernamR.string.vernam_verify_differ)) }
  }
}
