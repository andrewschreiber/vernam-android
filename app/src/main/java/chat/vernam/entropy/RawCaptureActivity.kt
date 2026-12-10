package chat.vernam.entropy

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.SurfaceTexture
import android.os.Bundle
import android.os.VibrationEffect
import android.os.Vibrator
import android.view.Surface
import android.view.TextureView
import android.view.WindowManager
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContract
import androidx.activity.viewModels
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import chat.vernam.R as VernamR
import chat.vernam.entropy.RawCaptureViewModel.Lighting
import chat.vernam.entropy.RawCaptureViewModel.Phase
import chat.vernam.ffi.EntropyGrade
import chat.vernam.ffi.HealthKind
import chat.vernam.pad.PadBudgets
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import org.signal.core.ui.compose.Scaffolds
import org.signal.core.ui.compose.SignalIcons
import org.signal.core.ui.compose.theme.SignalTheme
import org.signal.core.ui.permissions.Permissions
import org.thoughtcrime.securesms.util.DynamicTheme

/**
 * The camera entropy screen (SPEC-v0 4, docs/integration/android.md 6): it probes for Camera2
 * RAW_SENSOR with manual control and refuses with reasons when there is none; it guides the
 * user to a usable scene, sets ISO and exposure by hand, runs the calibration flow, and shows the
 * live health and entropy report while `vernam-entropy` extracts pad bytes. The result is a
 * `PadSource` left in [EntropyHub] for the pad screen.
 *
 * Face-down mode runs by itself: the front camera looks at white paper lit by this phone's own
 * white screen, and the app steps the screen brightness for the calibration levels. Torch-down mode
 * runs the same way with the back camera on the table under the phone, lit by its own torch.
 */
class RawCaptureActivity : AppCompatActivity() {

  private val vm: RawCaptureViewModel by viewModels()
  private var previewSurface: Surface? = null
  private var resumed = false

  @SuppressLint("MissingSuperCall")
  override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
    Permissions.onRequestPermissionsResult(this, requestCode, permissions, grantResults)
  }

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    // Debug builds: `am start ... --ez dump_pair true` saves 4 collection frame pairs' red planes
    // to the cache for an offline SP 800-90B estimate (RawCaptureViewModel.dumpPairDir), and
    // `--ez test_bytes true` makes a test run: its extractor output goes to the cache, marked
    // test-only, and never becomes a pad (RawCaptureViewModel.testBytesFile).
    if (org.thoughtcrime.securesms.BuildConfig.DEBUG && intent.getBooleanExtra("dump_pair", false)) {
      vm.dumpPairDir = java.io.File(cacheDir, "vernam-raw-pair")
    }
    if (org.thoughtcrime.securesms.BuildConfig.DEBUG && intent.getBooleanExtra("test_bytes", false)) {
      vm.testBytesFile = java.io.File(cacheDir, "vernam-test-bytes/TEST-ONLY-not-a-pad.bin")
    }
    // Debug builds: `am start ... --ez restart_test true [--ei restarts N]` runs the SP 800-90B
    // restart test on the front camera with the screen at the collection level, and writes its
    // samples to cache/vernam-restart (RawCaptureViewModel.runRestartTest). No run, no pad.
    if (org.thoughtcrime.securesms.BuildConfig.DEBUG && intent.getBooleanExtra("restart_test", false)) {
      vm.restartDir = java.io.File(cacheDir, "vernam-restart")
      vm.restartCount = intent.getIntExtra("restarts", RawCaptureViewModel.RESTARTS)
      (vm.ui.value.probe as? RawProbe.Result.Supported)?.cameras?.firstOrNull { it.isFront }?.let { if (it != vm.ui.value.camera) vm.selectCamera(it) }
    }

    setContent {
      SignalTheme(isDarkMode = DynamicTheme.isDarkTheme(LocalContext.current)) {
        val ui by vm.ui
        var granted by remember { mutableStateOf(ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) }

        LaunchedEffect(Unit) {
          if (!granted) {
            Permissions.with(this@RawCaptureActivity)
              .request(Manifest.permission.CAMERA)
              .ifNecessary()
              .onAllGranted { granted = true }
              .onAnyDenied { finish() }
              .execute()
          }
        }

        if (vm.restartDir != null) {
          // The restart test: a white screen at the collection level (0.6, as in a run), unchanging.
          ScreenLight(on = true, level = 0.6f)
          Box(modifier = Modifier.fillMaxSize().background(Color.White))
          LaunchedEffect(granted) {
            if (!granted) return@LaunchedEffect
            delay(5_000) // the screen ramps to the level, as before a face-down run
            vm.runRestartTest()
          }
          return@SignalTheme
        }

        // Face-down and torch-down modes: start capture with no preview; the screen or the torch is the light.
        LaunchedEffect(granted, ui.lighting, ui.camera, ui.phase) {
          if (granted && ui.lighting.auto && resumed) vm.startCapture(null)
        }

        val autoActive = ui.lighting.auto && (ui.phase == Phase.CALIBRATING || ui.phase == Phase.COLLECTING)
        ScreenLight(on = autoActive && ui.lighting == Lighting.FACE_DOWN, level = if (ui.phase == Phase.CALIBRATING) FACE_DOWN_LEVELS[ui.calLevel] else 0.6f)
        val torch = vm.torchFor(ui)
        LaunchedEffect(torch) { vm.setTorch(torch) }

        if (autoActive) {
          AutoRun(vm, onDone = { finishWithSource() })
          return@SignalTheme
        }

        Scaffolds.Settings(
          title = stringResource(VernamR.string.vernam_cam_title),
          onNavigationClick = { finish() },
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
            when (val probe = ui.probe) {
              null -> Text(stringResource(VernamR.string.vernam_cam_checking))
              is RawProbe.Result.Refused -> Refused(probe)
              is RawProbe.Result.Supported -> if (granted) Capture(ui, probe, onDone = { finishWithSource() }) else Text(stringResource(VernamR.string.vernam_cam_permission_needed))
            }
          }
          ui.error?.let { msg ->
            AlertDialog(
              onDismissRequest = { vm.dismissError() },
              confirmButton = { TextButton(onClick = { vm.dismissError() }) { Text(stringResource(android.R.string.ok)) } },
              text = { Text(msg) }
            )
          }
        }
      }
    }
  }

  override fun onResume() {
    super.onResume()
    resumed = true
    val ui = vm.ui.value
    if (ui.lighting.auto && ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
      vm.startCapture(null)
    } else {
      previewSurface?.let { vm.startCapture(it) }
    }
  }

  override fun onPause() {
    resumed = false
    vm.stopCapture()
    super.onPause()
  }

  private fun finishWithSource() {
    getSystemService(Vibrator::class.java)?.vibrate(VibrationEffect.createOneShot(300, VibrationEffect.DEFAULT_AMPLITUDE))
    setResult(RESULT_OK)
    finish()
  }

  @Composable
  private fun Capture(ui: RawCaptureViewModel.Ui, probe: RawProbe.Result.Supported, onDone: () -> Unit) {
    val cam = ui.camera ?: return

    if (probe.cameras.size > 1) {
      Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        probe.cameras.forEach { c ->
          FilterChip(
            selected = c.id == cam.id,
            onClick = { vm.selectCamera(c) },
            label = { Text(stringResource(if (c.isFront) VernamR.string.vernam_cam_front else VernamR.string.vernam_cam_back, c.id)) }
          )
        }
      }
    }
    val info = cam.maxFps?.let { fps -> stringResource(VernamR.string.vernam_cam_info_fps, cam.id, cam.width, cam.height, cam.cfa, cam.isoRange.first, cam.maxUsefulIso, fps) }
      ?: stringResource(VernamR.string.vernam_cam_info, cam.id, cam.width, cam.height, cam.cfa, cam.isoRange.first, cam.maxUsefulIso)
    Text(info, style = MaterialTheme.typography.bodySmall)

    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
      FilterChip(selected = ui.lighting == Lighting.LIT_SCENE, onClick = { vm.setLighting(Lighting.LIT_SCENE) }, label = { Text(stringResource(VernamR.string.vernam_cam_lit)) })
      if (cam.isFront) {
        FilterChip(selected = ui.lighting == Lighting.FACE_DOWN, onClick = { vm.setLighting(Lighting.FACE_DOWN) }, label = { Text(stringResource(VernamR.string.vernam_cam_face_down)) })
      }
      if (!cam.isFront && cam.torchMaxLevel > 0) {
        FilterChip(selected = ui.lighting == Lighting.TORCH_DOWN, onClick = { vm.setLighting(Lighting.TORCH_DOWN) }, label = { Text(stringResource(VernamR.string.vernam_cam_torch_down)) })
      }
    }
    Guidance(ui.lighting)

    if (ui.lighting == Lighting.LIT_SCENE) {
      AndroidView(
        modifier = Modifier
          .fillMaxWidth()
          .aspectRatio(4f / 3f)
          .background(Color.Black),
        factory = { ctx ->
          TextureView(ctx).apply {
            surfaceTextureListener = object : TextureView.SurfaceTextureListener {
              override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) {
                RawCapture.previewSizeFor(ctx, cam)?.let { st.setDefaultBufferSize(it.width, it.height) }
                val s = Surface(st)
                previewSurface = s
                if (resumed) vm.startCapture(s)
              }

              override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) = Unit
              override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                vm.stopCapture()
                previewSurface?.release()
                previewSurface = null
                return true
              }

              override fun onSurfaceTextureUpdated(st: SurfaceTexture) = Unit
            }
          }
        }
      )
    } else {
      Text(stringResource(if (ui.lighting == Lighting.TORCH_DOWN) VernamR.string.vernam_cam_torch_down_hint else VernamR.string.vernam_cam_face_down_hint))
    }

    Levels(ui)

    val locked = ui.phase != Phase.SETUP
    Text(stringResource(if (locked) VernamR.string.vernam_cam_iso_fixed else VernamR.string.vernam_cam_iso, ui.iso))
    Slider(
      value = ui.iso.toFloat(),
      onValueChange = { vm.setIso(it.toInt()) },
      valueRange = cam.isoRange.first.toFloat()..cam.maxUsefulIso.toFloat(),
      enabled = !locked
    )
    Text(stringResource(if (locked) VernamR.string.vernam_cam_exposure_fixed else VernamR.string.vernam_cam_exposure, ui.exposureNs / 1e6))
    Slider(
      value = vm.sliderFromExposure(cam, ui.exposureNs),
      onValueChange = { vm.setExposure(vm.exposureFromSlider(cam, it)) },
      enabled = !locked
    )

    when (ui.phase) {
      Phase.SETUP -> {
        Text(stringResource(VernamR.string.vernam_cam_calibration_intro, RawCaptureViewModel.LEVELS))
        Button(onClick = { vm.startCalibration() }, enabled = ui.running || ui.lighting.auto, modifier = Modifier.fillMaxWidth()) { Text(stringResource(VernamR.string.vernam_cam_calibrate)) }
      }
      Phase.CALIBRATING -> Calibrating(ui)
      Phase.CALIBRATED -> {
        ui.calibration?.let { CalibrationCard(it) }
        Target(ui)
        Button(onClick = { vm.startCollecting() }, enabled = ui.running || ui.lighting.auto, modifier = Modifier.fillMaxWidth()) { Text(stringResource(VernamR.string.vernam_cam_start)) }
        TextButton(onClick = { vm.forgetCalibration() }) { Text(stringResource(VernamR.string.vernam_cam_calibrate_again)) }
      }
      Phase.COLLECTING -> Collecting(ui, onDone)
      Phase.COLLECTED -> {
        Collecting(ui, onDone, ended = true)
        TextButton(onClick = { vm.newSession() }) { Text(stringResource(VernamR.string.vernam_cam_new_session)) }
      }
      Phase.DONE -> Text(stringResource(VernamR.string.vernam_cam_done))
    }
  }

  @Composable
  private fun Calibrating(ui: RawCaptureViewModel.Ui) {
    val n = RawCaptureViewModel.LEVELS
    Text(stringResource(VernamR.string.vernam_cam_level, ui.calLevel + 1, n), fontWeight = FontWeight.Bold)
    Text(
      stringResource(
        when (ui.calLevel) {
          0 -> VernamR.string.vernam_cam_level_dim
          n - 1 -> VernamR.string.vernam_cam_level_bright
          else -> VernamR.string.vernam_cam_level_brighter
        }
      )
    )
    LinearProgressIndicator(progress = { ui.calFramesAtLevel / RawCaptureViewModel.FRAMES_PER_LEVEL.toFloat() }, modifier = Modifier.fillMaxWidth())
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
      Button(onClick = { vm.captureLevel() }, enabled = !ui.capturingLevel) { Text(stringResource(VernamR.string.vernam_cam_capture_level)) }
      OutlinedButton(onClick = { vm.nextLevel() }, enabled = !ui.capturingLevel && ui.calFramesAtLevel >= RawCaptureViewModel.FRAMES_PER_LEVEL) {
        Text(stringResource(if (ui.calLevel + 1 < n) VernamR.string.vernam_cam_next_level else VernamR.string.vernam_cam_finish))
      }
    }
  }

  @Composable
  private fun Collecting(ui: RawCaptureViewModel.Ui, onDone: () -> Unit, ended: Boolean = false) {
    val r = ui.report
    val target = ui.targetMiB.toULong() * 1024uL * 1024uL
    Report(ui)
    val ready = r != null && r.bytesAvailable >= target
    if (r?.halted == true && !ended) {
      Text(stringResource(VernamR.string.vernam_cam_halted), color = MaterialTheme.colorScheme.error)
      OutlinedButton(onClick = { vm.resumeAfterHalt() }) { Text(stringResource(VernamR.string.vernam_cam_continue_grade1)) }
    }
    if (ready && r?.grade == EntropyGrade.PHYSICAL_TRNG) {
      Button(onClick = { vm.takeSource(mix = false) { if (it) onDone() } }, modifier = Modifier.fillMaxWidth()) { Text(stringResource(VernamR.string.vernam_cam_use_grade0, ui.targetMiB)) }
    }
    if (ready) {
      OutlinedButton(onClick = { vm.takeSource(mix = true) { if (it) onDone() } }, modifier = Modifier.fillMaxWidth()) { Text(stringResource(VernamR.string.vernam_cam_use_grade1, ui.targetMiB)) }
    }
  }

  @Composable
  private fun Report(ui: RawCaptureViewModel.Ui) {
    val r = ui.report
    val target = ui.targetMiB.toULong() * 1024uL * 1024uL
    Card(modifier = Modifier.fillMaxWidth()) {
      Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(stringResource(VernamR.string.vernam_cam_live_report), fontWeight = FontWeight.Bold)
        if (r == null) {
          Text(stringResource(VernamR.string.vernam_cam_waiting_frames))
        } else {
          Text(stringResource(VernamR.string.vernam_cam_pad_bytes, PadBudgets.bytes(r.bytesAvailable), PadBudgets.bytes(target)))
          LinearProgressIndicator(progress = { (r.bytesAvailable.toDouble() / target.toDouble()).toFloat().coerceAtMost(1f) }, modifier = Modifier.fillMaxWidth())
          Text(stringResource(VernamR.string.vernam_cam_counts, r.frames.toString(), r.pairs.toString(), r.blocksPassed.toString(), r.blocksDropped.toString(), r.failures.toString()))
          Text(dropsLine(r), style = MaterialTheme.typography.bodySmall)
          Text(stringResource(VernamR.string.vernam_cam_per_block, r.minK, r.minM.toString(), r.epsLog2.toInt().toString()))
          Text(
            when (r.grade) {
              EntropyGrade.PHYSICAL_TRNG -> stringResource(VernamR.string.vernam_cam_grade0_so_far)
              null -> stringResource(VernamR.string.vernam_cam_not_grade0)
              else -> stringResource(VernamR.string.vernam_cam_grade, r.grade.toString())
            }
          )
        }
        ui.events.forEach { e -> Text(if (e.kind == HealthKind.REPLAYED) stringResource(VernamR.string.vernam_cam_replayed) else stringResource(VernamR.string.vernam_cam_event, e.kind.toString(), e.detail), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error) }
      }
    }
  }

  @Composable
  private fun Target(ui: RawCaptureViewModel.Ui) {
    Text(stringResource(VernamR.string.vernam_cam_pad_size))
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
      listOf(16, 64, 256).forEach { m ->
        FilterChip(selected = ui.targetMiB == m, onClick = { vm.setTarget(m) }, label = { Text(stringResource(VernamR.string.vernam_cam_mib, m)) })
      }
    }
    Text(stringResource(VernamR.string.vernam_cam_size_note), style = MaterialTheme.typography.bodySmall)
  }

  @Composable
  private fun Levels(ui: RawCaptureViewModel.Ui) {
    val pct = (ui.level * 100).toInt()
    val ok = ui.level in 0.05..0.75 && ui.clipped < 0.001
    Text(
      stringResource(VernamR.string.vernam_cam_brightness, pct).let { if (ui.clipped >= 0.001) stringResource(VernamR.string.vernam_cam_brightness_clipped, pct, ui.clipped * 100) else it }
        .let { if (ui.running) it else stringResource(VernamR.string.vernam_cam_off, it) },
      color = if (ok || !ui.running) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.error
    )
    if (ui.running && !ok) {
      Text(
        stringResource(if (ui.clipped >= 0.001 || ui.level > 0.75) VernamR.string.vernam_cam_too_bright else VernamR.string.vernam_cam_too_dark),
        style = MaterialTheme.typography.bodySmall
      )
    }
  }

  companion object {
    /** Screen brightness per calibration level in face-down mode. */
    val FACE_DOWN_LEVELS = floatArrayOf(0.15f, 0.35f, 0.65f, 1.0f)
  }

  /** Result: OK when a pad source is waiting in [EntropyHub]. */
  class Contract : ActivityResultContract<Unit, Boolean>() {
    override fun createIntent(context: Context, input: Unit): Intent = Intent(context, RawCaptureActivity::class.java)
    override fun parseResult(resultCode: Int, intent: Intent?): Boolean = resultCode == RESULT_OK
  }
}

@Composable
private fun Refused(probe: RawProbe.Result.Refused) {
  Text(stringResource(VernamR.string.vernam_cam_refused_title), style = MaterialTheme.typography.titleMedium)
  Text(stringResource(VernamR.string.vernam_cam_refused_body))
  probe.reasons.forEach { Text(stringResource(VernamR.string.vernam_bullet, it), style = MaterialTheme.typography.bodySmall) }
  Text(stringResource(VernamR.string.vernam_cam_refused_alt))
}

@Composable
private fun Guidance(lighting: Lighting) {
  Card(modifier = Modifier.fillMaxWidth()) {
    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
      Text(stringResource(VernamR.string.vernam_cam_howto), fontWeight = FontWeight.Bold)
      when (lighting) {
        Lighting.LIT_SCENE -> {
          Text(stringResource(VernamR.string.vernam_cam_lit_1))
          Text(stringResource(VernamR.string.vernam_cam_lit_2))
          Text(stringResource(VernamR.string.vernam_cam_lit_3))
          Text(stringResource(VernamR.string.vernam_cam_lit_4))
        }
        Lighting.FACE_DOWN -> {
          Text(stringResource(VernamR.string.vernam_cam_face_1))
          Text(stringResource(VernamR.string.vernam_cam_face_2))
          Text(stringResource(VernamR.string.vernam_cam_face_3))
        }
        Lighting.TORCH_DOWN -> {
          Text(stringResource(VernamR.string.vernam_cam_torch_1))
          Text(stringResource(VernamR.string.vernam_cam_torch_2))
          Text(stringResource(VernamR.string.vernam_cam_face_3))
        }
      }
      Text(stringResource(VernamR.string.vernam_cam_frames_memory), style = MaterialTheme.typography.bodySmall)
    }
  }
}

@Composable
private fun CalibrationCard(s: chat.vernam.ffi.CalibrationSummary) {
  Card(modifier = Modifier.fillMaxWidth()) {
    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
      Text(stringResource(VernamR.string.vernam_cam_calibrated), fontWeight = FontWeight.Bold)
      Text(stringResource(VernamR.string.vernam_cam_cal_crop, s.device, s.width.toString(), s.height.toString(), s.iso.toString(), s.exposureNs.toDouble() / 1e6))
      Text(stringResource(VernamR.string.vernam_cam_cal_gain, s.gainStep, s.readNoiseE, s.ptcSlope))
      Text(stringResource(VernamR.string.vernam_cam_cal_range, s.signalMin, s.signalMax, s.maskedPixels.toString()))
      Text(stringResource(VernamR.string.vernam_cam_cal_bound, s.hBound))
    }
  }
}

/**
 * Why blocks were dropped (they sum to blocksDropped), and the counted alarms (90B, soft
 * noise-model, soft frame-reuse) against their false-alarm bounds.
 */
@Composable
private fun dropsLine(r: chat.vernam.ffi.EntropyReport): String =
  stringResource(
    VernamR.string.vernam_cam_drops,
    r.drops.failed.toString(), r.drops.rolledBack.toString(), r.drops.partial.toString(), r.drops.extract.toString(),
    r.alarms90b.toString(), r.alarms90bExpected,
    r.modelAlarms.toString(), r.modelAlarmsExpected,
    r.reuseAlarms.toString(), r.reuseAlarmsExpected
  )

/** One line for the log: grade, drops by reason, failures, and every counted alarm against its bound. */
internal fun runSummary(r: chat.vernam.ffi.EntropyReport?, seconds: Double): String {
  if (r == null) return "no report"
  val mib = r.bytesAvailable.toDouble() / (1024 * 1024)
  return "grade=${r.grade} halted=${r.halted} frames=${r.frames} pairs=${r.pairs} passed=${r.blocksPassed} dropped=${r.blocksDropped}" +
    " (failed=${r.drops.failed} rolledBack=${r.drops.rolledBack} partial=${r.drops.partial} extract=${r.drops.extract}) failures=${r.failures}" +
    " alarms90b=${r.alarms90b}/${"%.2f".format(r.alarms90bExpected)} modelAlarms=${r.modelAlarms}/${"%.2f".format(r.modelAlarmsExpected)}" +
    " reuseAlarms=${r.reuseAlarms}/${"%.2f".format(r.reuseAlarmsExpected)} minK=${"%.1f".format(r.minK)} minM=${r.minM}" +
    " eps=2^-${r.epsLog2} union=2^${"%.1f".format(r.unionEpsLog2)} delta=2^-${r.deltaLog2} seed=${r.seedId}" +
    " MiB=${"%.2f".format(mib)} seconds=${"%.0f".format(seconds)} MiB/min=${"%.2f".format(if (seconds > 0) mib * 60 / seconds else 0.0)}"
}

/** Full-screen white light at [level] (0-1) while [on]. */
@Composable
private fun ScreenLight(on: Boolean, level: Float) {
  val context = LocalContext.current
  LaunchedEffect(on, level) {
    val window = (context as? android.app.Activity)?.window ?: return@LaunchedEffect
    val lp = window.attributes
    lp.screenBrightness = if (on) level else WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
    window.attributes = lp
  }
}

/**
 * Face-down and torch-down modes: the calibration and the generator run by themselves. Face-down
 * shows a white screen (the light); torch-down shows the progress on the upturned screen.
 */
@Composable
private fun AutoRun(vm: RawCaptureViewModel, onDone: () -> Unit) {
  val ui by vm.ui
  val faceDown = ui.lighting == Lighting.FACE_DOWN
  val fg = if (faceDown) Color.Black else MaterialTheme.colorScheme.onSurface
  Box(
    modifier = Modifier
      .fillMaxSize()
      .background(if (faceDown) Color.White else MaterialTheme.colorScheme.surface)
      .padding(32.dp)
  ) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
      Text(
        when (ui.phase) {
          Phase.CALIBRATING -> stringResource(if (faceDown) VernamR.string.vernam_cam_fd_calibrating else VernamR.string.vernam_cam_td_calibrating, ui.calLevel + 1, RawCaptureViewModel.LEVELS)
          else -> stringResource(if (faceDown) VernamR.string.vernam_cam_fd_making else VernamR.string.vernam_cam_td_making, ui.report?.bytesAvailable?.let { PadBudgets.bytes(it) } ?: "0 B", ui.targetMiB)
        },
        color = fg
      )
      if (!faceDown) {
        Text(stringResource(VernamR.string.vernam_cam_brightness, (ui.level * 100).toInt()), color = fg)
        ui.report?.let { r ->
          Text(stringResource(VernamR.string.vernam_cam_counts, r.frames.toString(), r.pairs.toString(), r.blocksPassed.toString(), r.blocksDropped.toString(), r.failures.toString()), color = fg)
          Text(dropsLine(r), color = fg)
        }
      }
      if (ui.report?.halted == true || ui.error != null) {
        Text(stringResource(if (faceDown) VernamR.string.vernam_cam_fd_stopped else VernamR.string.vernam_cam_td_stopped, ui.error ?: stringResource(VernamR.string.vernam_cam_fd_health)), color = Color.Red)
        OutlinedButton(onClick = { vm.dismissError(); if (vm.ui.value.phase == Phase.COLLECTING) vm.endCollection() else vm.cancelCalibration() }) { Text(stringResource(VernamR.string.vernam_cam_fd_options)) }
      }
    }
  }
  LaunchedEffect(Unit) {
    delay(if (faceDown) 5_000 else 2_000)
    val stateFlow = snapshotFlow { vm.ui.value }
    if (vm.ui.value.phase == Phase.CALIBRATING) {
      if (!faceDown) {
        // The torch is at full strength now: fit the exposure to it once, for every level.
        for (step in 0 until 8) {
          delay(vm.settleMs())
          if (vm.fitExposure()) break
        }
        vm.endFit()
      }
      for (level in 0 until RawCaptureViewModel.LEVELS) {
        delay(vm.settleMs()) // the screen brightness or the torch settles, and frames in flight drain
        vm.captureLevel()
        stateFlow.first { !it.capturingLevel && it.calFramesAtLevel >= RawCaptureViewModel.FRAMES_PER_LEVEL || it.error != null }
        if (vm.ui.value.error != null) return@LaunchedEffect
        vm.nextLevel()
      }
      stateFlow.first { it.phase != Phase.CALIBRATING }
      if (vm.ui.value.phase != Phase.CALIBRATED) return@LaunchedEffect
      vm.startCollecting()
    }
    val target = vm.ui.value.targetMiB.toULong() * 1024uL * 1024uL
    val s = stateFlow.first { (it.report?.bytesAvailable ?: 0uL) >= target || it.report?.halted == true || it.error != null }
    org.signal.core.util.logging.Log.i("RawCaptureActivity", "${s.lighting} run ended: ${runSummary(s.report, vm.collectSeconds())} error=${s.error}")
    org.signal.core.util.logging.Log.i("RawCaptureActivity", "${s.lighting} run ended (full report): ${s.report}")
    if (s.report?.halted == true || s.error != null) return@LaunchedEffect
    if (vm.testBytesFile != null) {
      vm.saveTestBytes(target) // a debug test run: the bytes go to a test-only file, never a pad
    } else if (s.report?.grade == EntropyGrade.PHYSICAL_TRNG) {
      vm.takeSource(mix = false) { if (it) onDone() }
    } else {
      // Not grade 0: never mix without asking. Stop collecting and show both choices.
      vm.endCollection()
    }
  }
}
