package chat.vernam.entropy

import android.app.Application
import android.os.Build
import android.os.SystemClock
import android.os.Handler
import android.os.Looper
import android.view.Surface
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf
import androidx.lifecycle.AndroidViewModel
import chat.vernam.R as VernamR
import chat.vernam.ffi.CalibrationConfig
import chat.vernam.ffi.CalibrationSummary
import chat.vernam.ffi.Calibrator
import chat.vernam.ffi.CameraFrame
import chat.vernam.ffi.EntropyCalibration
import chat.vernam.ffi.EntropyCollector
import chat.vernam.ffi.EntropyException
import chat.vernam.ffi.EntropyReport
import chat.vernam.ffi.HealthEvent
import org.signal.core.util.logging.Log
import java.util.concurrent.Executors
import kotlin.math.ln
import kotlin.math.exp

/**
 * The RAW capture screen's state ([RawCaptureActivity]): camera probe, manual ISO and exposure,
 * the calibration flow (bursts at [LEVELS] brightness levels, SPEC-v0 4) and the live generator
 * with its health report. Frames arrive on [RawCapture]'s worker thread; Rust calls run there
 * too, and the UI state is updated on the main thread.
 */
class RawCaptureViewModel(application: Application) : AndroidViewModel(application) {

  enum class Lighting {
    /** A flat, evenly lit, featureless surface in front of a back camera. */
    LIT_SCENE,

    /** Front camera, phone face-down on white paper, lit by its own white screen. */
    FACE_DOWN,

    /** Back camera, phone screen-up on a table, looking at the table lit by its own torch. */
    TORCH_DOWN,
    ;

    /** Runs by itself, with no preview: the phone lies on the surface it films. */
    val auto: Boolean get() = this != LIT_SCENE
  }

  /** COLLECTED: a run by itself ended short of grade 0; the camera is off and the choices show. */
  enum class Phase { SETUP, CALIBRATING, CALIBRATED, COLLECTING, COLLECTED, DONE }

  data class Ui(
    val probe: RawProbe.Result? = null,
    val camera: RawProbe.RawCamera? = null,
    val lighting: Lighting = Lighting.LIT_SCENE,
    val iso: Int = 0,
    val exposureNs: Long = 0,
    val phase: Phase = Phase.SETUP,
    val running: Boolean = false,
    val frames: Long = 0,
    /** Mean signal of the last frame as a fraction of (white - black). */
    val level: Double = 0.0,
    /** Fraction of sampled pixels at or above the white level. */
    val clipped: Double = 0.0,
    val calLevel: Int = 0,
    val calFramesAtLevel: Int = 0,
    val capturingLevel: Boolean = false,
    val calibration: CalibrationSummary? = null,
    val report: EntropyReport? = null,
    val events: List<HealthEvent> = emptyList(),
    val targetMiB: Int = 16,
    /** Torch level asked of the capture (TORCH_DOWN only): 0 off. */
    val torch: Int = 0,
    /** TORCH_DOWN: the exposure is being fitted at full torch, before the first burst. */
    val fitting: Boolean = false,
    val error: String? = null,
  )

  private val _ui = mutableStateOf(Ui())
  val ui: State<Ui> = _ui

  private val main = Handler(Looper.getMainLooper())
  private val rust = Executors.newSingleThreadExecutor { r -> Thread(r, "vernam-entropy-ui") }

  private var capture: RawCapture? = null
  private var calibrator: Calibrator? = null
  private var calibration: EntropyCalibration? = null
  private var collector: EntropyCollector? = null

  /**
   * Debug builds only, set from the launch intent: the red planes of the collection frame pairs
   * at [DUMP_PAIRS] (counted after the settle time) go to this directory, for an offline
   * SP 800-90B estimate. Those frames never reach the collector, so no pad byte comes from
   * samples on disk.
   */
  @Volatile var dumpPairDir: java.io.File? = null

  /** Collection frames since the settle time, dumped ones included. */
  private var settledFrames = 0

  /**
   * Debug builds only, set from the launch intent: a test run. Its extractor output goes to this
   * file, marked test-only, and the run never makes a pad source ([takeSource] refuses).
   */
  @Volatile var testBytesFile: java.io.File? = null

  /**
   * Debug builds only, set from the launch intent: a SP 800-90B restart test (section 3.1.4)
   * instead of a run. [runRestartTest] writes its samples here. No collector is made, so nothing
   * from this mode can become a pad, and the normal capture does not start.
   */
  @Volatile var restartDir: java.io.File? = null
  @Volatile var restartCount = RESTARTS
  @Volatile private var restartStop = false

  /** `SystemClock.elapsedRealtime()` from which collection frames reach the collector. */
  @Volatile private var collectFrom = 0L

  /** Seconds since collection frames started to reach the collector (for the run's log line). */
  fun collectSeconds(): Double = (SystemClock.elapsedRealtime() - collectFrom).coerceAtLeast(0L) / 1000.0

  private fun post(f: (Ui) -> Ui) = main.post { _ui.value = f(_ui.value) }

  init {
    val probe = RawProbe.probe(application)
    val cam = (probe as? RawProbe.Result.Supported)?.cameras?.firstOrNull()
    _ui.value = Ui(probe = probe)
    if (cam != null) selectCamera(cam)
  }

  fun selectCamera(cam: RawProbe.RawCamera) {
    stopCapture()
    var stale: EntropyException.StaleCalibration? = null
    val stored = EntropyHub.loadCalibration(getApplication(), cam.id) { stale = it }
    stale?.let { Log.w(TAG, "camera ${cam.id}: stored calibration format ${it.found} is stale (current ${it.current}); deleted") }
    calibration = stored
    closeCollector()
    calibrator = null
    val s = stored?.summary()
    val exp = s?.exposureNs?.toLong() ?: defaultExposure(cam)
    _ui.value = _ui.value.copy(
      camera = cam,
      lighting = if (cam.isFront) Lighting.FACE_DOWN else Lighting.LIT_SCENE,
      iso = s?.iso?.toInt() ?: cam.isoRange.first.coerceAtLeast(100).coerceAtMost(cam.maxUsefulIso),
      exposureNs = exp,
      phase = if (stored != null) Phase.CALIBRATED else Phase.SETUP,
      calibration = s,
      report = null,
      events = emptyList(),
      error = stale?.let { getApplication<Application>().getString(VernamR.string.vernam_cam_err_stale_calibration) },
    )
  }

  private fun defaultExposure(cam: RawProbe.RawCamera): Long = 20_000_000L.coerceIn(cam.exposureRangeNs.first, cam.exposureRangeNs.last)

  /** Exposure bounds for the slider: 1 ms to 100 ms, inside the sensor's range. */
  fun exposureBounds(cam: RawProbe.RawCamera): LongRange =
    1_000_000L.coerceAtLeast(cam.exposureRangeNs.first)..100_000_000L.coerceAtMost(cam.exposureRangeNs.last)

  /** Slider position 0..1 on a log scale. */
  fun exposureFromSlider(cam: RawProbe.RawCamera, t: Float): Long {
    val b = exposureBounds(cam)
    return exp(ln(b.first.toDouble()) + t * (ln(b.last.toDouble()) - ln(b.first.toDouble()))).toLong()
  }

  fun sliderFromExposure(cam: RawProbe.RawCamera, ns: Long): Float {
    val b = exposureBounds(cam)
    return ((ln(ns.coerceIn(b.first, b.last).toDouble()) - ln(b.first.toDouble())) / (ln(b.last.toDouble()) - ln(b.first.toDouble()))).toFloat()
  }

  /** ISO and exposure are fixed once calibrated: the generator refuses other settings. */
  val settingsLocked: Boolean get() = _ui.value.phase == Phase.CALIBRATED || _ui.value.phase == Phase.COLLECTING || _ui.value.phase == Phase.CALIBRATING

  fun setIso(iso: Int) {
    if (settingsLocked) return
    _ui.value = _ui.value.copy(iso = iso)
    capture?.update(iso, _ui.value.exposureNs)
  }

  fun setExposure(ns: Long) {
    if (settingsLocked) return
    _ui.value = _ui.value.copy(exposureNs = ns)
    capture?.update(_ui.value.iso, ns)
  }

  /** A new mode closes the camera; the screen for that mode opens it again. The current mode is a no-op. */
  fun setLighting(l: Lighting) {
    if (l == _ui.value.lighting) return
    stopCapture()
    if (_ui.value.phase == Phase.COLLECTED) newSession()
    _ui.value = _ui.value.copy(lighting = l)
  }

  /** TORCH_DOWN: the torch level for this phase and calibration level. */
  fun torchFor(u: Ui): Int {
    val cam = u.camera ?: return 0
    if (u.lighting != Lighting.TORCH_DOWN || cam.torchMaxLevel == 0) return 0
    return when (u.phase) {
      Phase.CALIBRATING -> if (u.fitting) cam.torchMaxLevel else torchLevels(cam.torchMaxLevel)[u.calLevel]
      Phase.SETUP, Phase.CALIBRATED, Phase.COLLECTING -> cam.torchMaxLevel
      Phase.COLLECTED, Phase.DONE -> 0
    }
  }

  fun setTorch(level: Int) {
    if (level == _ui.value.torch) return
    _ui.value = _ui.value.copy(torch = level)
    capture?.setTorch(level)
  }

  /**
   * TORCH_DOWN, before the first calibration burst: one step of exposure (then ISO) toward
   * [TARGET_LEVEL] at full torch. True when the brightness is already in range. The settings
   * stay fixed for every level after this.
   */
  fun fitExposure(): Boolean {
    val u = _ui.value
    val cam = u.camera ?: return false
    if (u.phase != Phase.CALIBRATING || !u.fitting) return false
    if (u.clipped < 0.001 && u.level in FIT_LOW..FIT_HIGH) return true
    val want = if (u.clipped >= 0.001) 0.5 else (TARGET_LEVEL / u.level.coerceAtLeast(0.005)).coerceIn(0.25, 8.0)
    // Longer exposures than the slider's 100 ms: a torch through a table gap is dim, and more
    // photons beat more gain. The frame rate falls to 1 / exposure.
    val b = exposureBounds(cam).first..cam.exposureRangeNs.last.coerceAtMost(TORCH_MAX_EXPOSURE_NS)
    val exp = (u.exposureNs * want).toLong().coerceIn(b.first, b.last)
    val rest = want * u.exposureNs / exp
    val iso = if (rest > 1.05 || rest < 0.95) (u.iso * rest).toInt().coerceIn(cam.isoRange.first, cam.maxUsefulIso) else u.iso
    Log.i(TAG, "torch-down exposure: level=${"%.3f".format(u.level)} clipped=${u.clipped} -> iso=$iso exposureNs=$exp")
    if (iso == u.iso && exp == u.exposureNs) return true // at the limit: as bright as it gets
    _ui.value = u.copy(iso = iso, exposureNs = exp)
    capture?.update(iso, exp)
    return false
  }

  /**
   * How long a light change takes to reach every frame: 1 s, plus 6 frame times for the frames
   * already in the camera pipeline. At 400 ms a frame, 1 s left lit frames in the dark burst
   * (moto g, 2026-12-07: neighbour correlation 0.33-0.46, NoCleanPlane).
   */
  fun settleMs(): Long = 1_000L + 6 * _ui.value.exposureNs / 1_000_000L

  /** The exposure fit is over: the torch steps through the calibration levels from here. */
  fun endFit() {
    val u = _ui.value
    Log.i(TAG, "torch-down settings: iso=${u.iso} exposureNs=${u.exposureNs} level=${"%.3f".format(u.level)} clipped=${u.clipped}")
    _ui.value = u.copy(fitting = false)
  }

  /**
   * Closes the collector (it holds the frame ledger's file lock until closed; a garbage-collected
   * one keeps the lock) and forgets it. Every path that drops a collector goes through here.
   */
  private fun closeCollector() {
    val g = collector
    collector = null
    try {
      g?.close()
    } catch (e: Exception) {
      Log.w(TAG, "collector close failed", e)
    }
  }

  /** After a run ended (COLLECTED): drop its collector and go back to the calibrated state. */
  fun newSession() {
    closeCollector()
    _ui.value = _ui.value.copy(phase = if (calibration != null) Phase.CALIBRATED else Phase.SETUP, report = null, events = emptyList())
  }

  /** The ledger failed: stop the camera, close the collector (frees the ledger) and leave the run. */
  private fun abortCollection() {
    stopCapture()
    closeCollector()
    _ui.value = _ui.value.copy(phase = if (calibration != null) Phase.CALIBRATED else Phase.SETUP, report = null, events = emptyList())
  }

  /** A run by itself ended short of grade 0: close the camera and show the choices. */
  fun endCollection() {
    stopCapture()
    _ui.value = _ui.value.copy(phase = Phase.COLLECTED)
  }

  fun setTarget(mib: Int) {
    _ui.value = _ui.value.copy(targetMiB = mib)
  }

  fun dismissError() {
    _ui.value = _ui.value.copy(error = null)
  }

  // ---- capture -------------------------------------------------------------------------

  fun startCapture(preview: Surface?) {
    val cam = _ui.value.camera ?: return
    if (restartDir != null) return // the restart test opens and closes its own captures
    if (capture != null || _ui.value.phase == Phase.COLLECTED) return
    val c = RawCapture(getApplication(), cam, CROP, object : RawCapture.Listener {
      override fun onFrame(frame: CameraFrame) = handleFrame(frame)
      override fun onError(message: String) {
        post { it.copy(error = message, running = false) }
      }
    })
    capture = c
    c.start(preview, _ui.value.iso, _ui.value.exposureNs, _ui.value.torch)
    _ui.value = _ui.value.copy(running = true)
  }

  fun stopCapture() {
    restartStop = true // a restart test in flight ends after its current restart
    capture?.stop()
    capture = null
    _ui.value = _ui.value.copy(running = false, capturingLevel = false)
  }

  /** Runs on the capture worker thread. */
  private fun handleFrame(frame: CameraFrame) {
    val (level, clipped) = stats(frame)
    val u = _ui.value
    var calCount = u.calFramesAtLevel
    var capturing = u.capturingLevel
    var report: EntropyReport? = null
    var events: List<HealthEvent>? = null
    var error: String? = null
    var ledgerFailed = false
    try {
      when (u.phase) {
        Phase.CALIBRATING -> if (capturing) {
          calibrator?.addFrame(u.calLevel.toUInt(), frame)
          calCount++
          if (calCount >= FRAMES_PER_LEVEL) {
            capturing = false
            Log.i(TAG, "calibration level ${u.calLevel}: torch=${u.torch} brightness=${"%.4f".format(level)} clipped=$clipped")
          }
        }
        Phase.COLLECTING -> if (SystemClock.elapsedRealtime() < collectFrom) {
          Unit
        } else if (dumpPairDir != null && (settledFrames / 2) in DUMP_PAIRS) {
          val n = settledFrames++
          dumpRed(dumpPairDir!!, frame, "red${DUMP_PAIRS.indexOf(n / 2)}${if (n % 2 == 0) "a" else "b"}", level)
        } else collector?.let { g ->
          settledFrames++
          g.feed(frame)
          report = g.report()
          events = g.drainEvents()
          // HealthEvent.detail is meant for logs and support (no pad bytes in it). The screen
          // keeps only the last 8 events; the log keeps all of them, by kind, for a device run.
          events?.forEach { e -> Log.i(TAG, "health ${e.kind} frame=${e.frame} block=${e.block}: ${e.detail}") }
          // The scene's brightness during collection, for a device run's record (every 50 frames).
          if (report?.frames?.rem(50uL) == 0uL) Log.i(TAG, "collecting frame=${report?.frames}: brightness=${"%.4f".format(level)} clipped=$clipped")
        }
        else -> Unit
      }
    } catch (e: EntropyException.Halted) {
      report = collector?.report()
    } catch (e: EntropyException.BufferFull) {
      // The buffer holds the whole target (see startCollecting): the frame was not used and no
      // pad byte is lost. Pulling bytes here would throw away what the user is about to take.
      Log.i(TAG, "collector buffer full: available=${e.available} cap=${e.cap}; frame skipped")
    } catch (e: EntropyException.Ledger) {
      Log.w(TAG, "frame ledger failed: ${e.reason}")
      error = getApplication<Application>().getString(VernamR.string.vernam_cam_err_ledger, e.reason)
      ledgerFailed = true
    } catch (e: EntropyException) {
      error = getApplication<Application>().getString(VernamR.string.vernam_cam_err_frame, e.message)
    }
    if (ledgerFailed) main.post { abortCollection() }
    post {
      it.copy(
        frames = it.frames + 1,
        level = level,
        clipped = clipped,
        calFramesAtLevel = calCount,
        capturingLevel = capturing,
        report = report ?: it.report,
        events = events?.let { e -> (it.events + e).takeLast(8) } ?: it.events,
        error = error ?: it.error,
      )
    }
  }

  /** Red-plane samples (u16 little-endian, row-major) and a metadata line. Debug builds only. */
  private fun dumpRed(dir: java.io.File, f: CameraFrame, name: String, level: Double) {
    val w = f.width.toInt()
    val h = f.height.toInt()
    val (ry, rx) = when (f.cfa) {
      chat.vernam.ffi.BayerPattern.RGGB -> 0 to 0
      chat.vernam.ffi.BayerPattern.GRBG -> 0 to 1
      chat.vernam.ffi.BayerPattern.GBRG -> 1 to 0
      chat.vernam.ffi.BayerPattern.BGGR -> 1 to 1
    }
    val out = java.io.ByteArrayOutputStream(w * h / 2)
    for (y in ry until h step 2) {
      for (x in rx until w step 2) {
        val o = y * f.rowStride.toInt() + 2 * x
        out.write(f.data[o].toInt())
        out.write(f.data[o + 1].toInt())
      }
    }
    dir.mkdirs()
    java.io.File(dir, "$name.u16").writeBytes(out.toByteArray())
    java.io.File(dir, "$name.txt").writeText("width=${w / 2} height=${h / 2} cfa=${f.cfa} black=${f.blackLevel} white=${f.whiteLevel} iso=${f.iso} exposureNs=${f.exposureNs} settled_frame=${settledFrames - 1} brightness=${"%.4f".format(level)}\n")
    Log.i(TAG, "debug: wrote $name (settled frame ${settledFrames - 1}) to $dir (not fed to the collector)")
  }

  /** Mean signal and clipped fraction over a 1-in-16 sample of the frame. */
  private fun stats(f: CameraFrame): Pair<Double, Double> {
    val black = f.blackLevel.toInt()
    val range = (f.whiteLevel.toInt() - black).coerceAtLeast(1)
    val d = f.data
    var sum = 0L
    var n = 0
    var clip = 0
    var i = 0
    while (i + 1 < d.size) {
      val v = (d[i].toInt() and 0xff) or ((d[i + 1].toInt() and 0xff) shl 8)
      sum += (v - black).coerceAtLeast(0)
      if (v >= f.whiteLevel.toInt()) clip++
      n++
      i += 32
    }
    if (n == 0) return 0.0 to 0.0
    return (sum.toDouble() / n / range) to (clip.toDouble() / n)
  }

  // ---- calibration ---------------------------------------------------------------------

  fun startCalibration() {
    val cam = _ui.value.camera ?: return
    calibrator = Calibrator(
      CalibrationConfig(device = "${Build.MANUFACTURER} ${Build.MODEL} camera ${cam.id}", onlyPlanes = emptyList(), assessedBound = null)
    )
    calibration = null
    closeCollector()
    _ui.value = _ui.value.copy(phase = Phase.CALIBRATING, calLevel = 0, calFramesAtLevel = 0, capturingLevel = false, calibration = null, report = null, fitting = _ui.value.lighting == Lighting.TORCH_DOWN)
  }

  /** Captures the burst for the current level. */
  fun captureLevel() {
    _ui.value = _ui.value.copy(capturingLevel = true, calFramesAtLevel = 0)
  }

  /** Moves to the next level, or runs the calibration after the last one. */
  fun nextLevel() {
    val u = _ui.value
    if (u.calLevel + 1 < LEVELS) {
      _ui.value = u.copy(calLevel = u.calLevel + 1, calFramesAtLevel = 0)
      return
    }
    val cal = calibrator ?: return
    val cam = u.camera ?: return
    calibrator = null
    _ui.value = u.copy(capturingLevel = false)
    rust.execute {
      try {
        val result = cal.finish()
        EntropyHub.saveCalibration(getApplication(), cam.id, result)
        calibration = result
        val s = result.summary()
        // gainStep is the comb step in DN (1.0 = no digital-gain comb).
        Log.i(TAG, "calibrated: $s")
        post { it.copy(phase = Phase.CALIBRATED, calibration = s) }
      } catch (e: Exception) {
        // The core's refusal reason (e.g. "the light did not change between calibration levels"),
        // without UniFFI's "reason=" prefix.
        val reason = (e as? EntropyException.Calibration)?.reason ?: e.message
        Log.w(TAG, "calibration failed: $reason")
        post { it.copy(phase = Phase.SETUP, error = getApplication<Application>().getString(VernamR.string.vernam_cam_err_calibration, reason)) }
      }
    }
  }

  /** A run by itself stopped during calibration: close the camera and go back to the setup. */
  fun cancelCalibration() {
    stopCapture()
    calibrator = null
    _ui.value = _ui.value.copy(phase = if (calibration != null) Phase.CALIBRATED else Phase.SETUP)
  }

  fun forgetCalibration() {
    val cam = _ui.value.camera ?: return
    EntropyHub.deleteCalibration(getApplication(), cam.id)
    calibration = null
    closeCollector()
    _ui.value = _ui.value.copy(phase = Phase.SETUP, calibration = null, report = null)
  }

  // ---- generator -----------------------------------------------------------------------

  fun startCollecting() {
    val cal = calibration ?: return
    val s = cal.summary()
    closeCollector() // never two collectors on one ledger
    try {
      // The buffer must hold the whole target, or a 256 MiB target could never fill (the default cap is 64 MiB).
      val cap = (_ui.value.targetMiB.toULong() + 1uL) * 1024uL * 1024uL
      collector = EntropyCollector(cal, EPS_LOG2, EntropyHub.ledgerPath(getApplication()), cap)
    } catch (e: EntropyException) {
      _ui.value = _ui.value.copy(error = getApplication<Application>().getString(VernamR.string.vernam_cam_err_generator, e.message))
      return
    }
    // Frames before the light settles do not reach the collector. In face-down mode the screen
    // ramps to the collection brightness over ~0.5 s; on the moto g (2026-12-07) frame 6 of every
    // run failed SCENE_CHANGE or DUPLICATE_FRAME, a non-90B failure that cost the session grade 0.
    collectFrom = SystemClock.elapsedRealtime() + SETTLE_MS
    settledFrames = 0
    _ui.value = _ui.value.copy(phase = Phase.COLLECTING, iso = s.iso.toInt(), exposureNs = s.exposureNs.toLong(), report = null, events = emptyList())
    capture?.update(s.iso.toInt(), s.exposureNs.toLong())
  }

  /** After a halt: continue, knowing the session can no longer give grade 0. */
  fun resumeAfterHalt() {
    collector?.resetHalt()
    _ui.value = _ui.value.copy(report = collector?.report())
  }

  /**
   * Hands `targetMiB` of pad bytes to the pad screen. [mix] = XOR with the system generator
   * (grade 1); without it the call fails unless the whole session is grade 0.
   */
  fun takeSource(mix: Boolean, done: (Boolean) -> Unit) {
    if (testBytesFile != null) return // a test run's bytes never become a pad
    val g = collector ?: return
    val len = _ui.value.targetMiB.toULong() * 1024uL * 1024uL
    rust.execute {
      try {
        val src = g.takePadSource(len, mix)
        EntropyHub.offer(src)
        closeCollector() // the run is over; frees the ledger for the next session
        post { it.copy(phase = Phase.DONE) }
        main.post { done(true) }
      } catch (e: EntropyException.NotGradeZero) {
        post { it.copy(error = getApplication<Application>().getString(VernamR.string.vernam_cam_err_health)) }
      } catch (e: EntropyException.Ledger) {
        Log.w(TAG, "frame ledger failed on read: ${e.reason}")
        post { it.copy(error = getApplication<Application>().getString(VernamR.string.vernam_cam_err_ledger, e.reason)) }
        main.post { abortCollection() }
      } catch (e: EntropyException) {
        post { it.copy(error = getApplication<Application>().getString(VernamR.string.vernam_cam_err_not_ready, e.message)) }
      }
    }
  }

  /**
   * Debug test run: moves [len] extractor bytes out of the collector into [testBytesFile] (and a
   * TEST-ONLY note beside it), then ends the run. No pad source is made from this collector.
   */
  fun saveTestBytes(len: ULong) {
    val file = testBytesFile ?: return
    val g = collector ?: return
    rust.execute {
      file.parentFile?.mkdirs()
      var left = len
      try {
        file.outputStream().use { o ->
          while (left > 0uL) {
            val b = g.pullBytes(minOf(left, 1uL shl 20))
            if (b.isEmpty()) break
            o.write(b)
            b.fill(0)
            left -= b.size.toULong()
          }
        }
      } catch (e: EntropyException.Ledger) {
        Log.w(TAG, "frame ledger failed on read: ${e.reason}")
        post { it.copy(error = getApplication<Application>().getString(VernamR.string.vernam_cam_err_ledger, e.reason)) }
        main.post { abortCollection() }
        return@execute
      }
      java.io.File(file.parentFile, file.name + ".txt").writeText("TEST ONLY. Extractor output of a debug test run, for statistical tests. Never a pad. ${file.length()} bytes. ${g.report()}\n")
      Log.i(TAG, "debug: wrote ${file.length()} TEST-ONLY extractor bytes to $file")
      val r = g.report()
      main.post { endCollection(); _ui.value = _ui.value.copy(report = r) }
    }
  }

  /** One restart's first frame pair with the locked settings. */
  private class Shot(val a: CameraFrame, val b: CameraFrame, val openToFirstMs: Double, val gapMs: Double, val skipped: Int)

  private var restartStarted = false

  /**
   * Debug restart test (SP 800-90B 3.1.4), on its own thread. [restartCount] times: open the
   * camera with the current ISO and exposure, keep the first two consecutive frames whose capture
   * result carries those settings, close the camera, and append [RESTART_SAMPLES] signed bytes:
   * the red-plane difference b - a at the first red positions of the crop in row-major order.
   * restart.i8 holds one row per restart; restart.csv holds each restart's mean above black.
   * The screen light stays at the collection level throughout. No frame reaches a collector.
   */
  fun runRestartTest() {
    val dir = restartDir ?: return
    if (restartStarted) return
    restartStarted = true
    val u = _ui.value
    val cam = u.camera ?: return
    val iso = u.iso
    val exp = u.exposureNs
    val n = restartCount
    restartStop = false
    Thread({
      dir.mkdirs()
      java.io.File(dir, "done.txt").delete()
      val samples = java.io.File(dir, "restart.i8").also { it.delete() }
      val csv = java.io.File(dir, "restart.csv")
      csv.writeText("restart,mean_a_dn,mean_b_dn,black,iso,exposure_ns,open_to_first_ms,frame_gap_ms,skipped\n")
      Log.i(TAG, "restart test: $n restarts, camera ${cam.id} front=${cam.isFront} iso=$iso exposureNs=$exp")
      val t0 = SystemClock.elapsedRealtime()
      var i = 0
      var failures = 0
      var offLight = 0
      var reason = "complete"
      while (i < n) {
        if (restartStop) { reason = "stopped (activity paused)"; break }
        val s = restartOnce(cam, iso, exp)
        if (s == null) {
          failures++
          if (failures > 20) { reason = "aborted: 20 failed opens"; break }
          SystemClock.sleep(500)
          continue
        }
        val (ry, rx) = redPhase(s.a)
        val ma = redMean(s.a, ry, rx)
        val mb = redMean(s.b, ry, rx)
        // Face down in the dark the frame is about 11-15 DN above black (doc 07). Far off means the
        // phone is not face down, or light leaks in: the samples would not be the source under test.
        offLight = if (ma < 3.0 || ma > 40.0) offLight + 1 else 0
        if (offLight >= 3) { reason = "aborted: mean %.2f DN above black, not face down in the dark".format(ma); break }
        val row = ByteArray(RESTART_SAMPLES)
        val half = s.a.width.toInt() / 2
        val stride = s.a.rowStride.toInt()
        for (k in 0 until RESTART_SAMPLES) {
          val o = (ry + 2 * (k / half)) * stride + 2 * (rx + 2 * (k % half))
          row[k] = (u16(s.b.data, o) - u16(s.a.data, o)).coerceIn(-128, 127).toByte()
        }
        samples.appendBytes(row)
        csv.appendText("$i,${"%.3f".format(ma)},${"%.3f".format(mb)},${s.a.blackLevel},${s.a.iso},${s.a.exposureNs},${"%.1f".format(s.openToFirstMs)},${"%.1f".format(s.gapMs)},${s.skipped}\n")
        if (i % 50 == 0) Log.i(TAG, "restart test $i: mean above black a=${"%.2f".format(ma)} b=${"%.2f".format(mb)} DN, open to first frame ${"%.0f".format(s.openToFirstMs)} ms, gap ${"%.1f".format(s.gapMs)} ms, skipped ${s.skipped}")
        i++
      }
      val secs = (SystemClock.elapsedRealtime() - t0) / 1000
      java.io.File(dir, "done.txt").writeText("$reason: $i of $n restarts in $secs s, $failures failed opens. iso=$iso exposureNs=$exp camera=${cam.id}\n")
      Log.i(TAG, "restart test $reason: $i of $n restarts in $secs s, $failures failed opens")
    }, "vernam-restart-test").start()
  }

  /** Opens the camera, waits for the first frame pair with the locked settings, closes it. */
  private fun restartOnce(cam: RawProbe.RawCamera, iso: Int, exp: Long): Shot? {
    val frames = ArrayList<Pair<CameraFrame, Long>>(2)
    var skipped = 0
    var err: String? = null
    val got = java.util.concurrent.CountDownLatch(1)
    val opened = SystemClock.elapsedRealtimeNanos()
    val c = RawCapture(getApplication(), cam, CROP, object : RawCapture.Listener {
      override fun onFrame(frame: CameraFrame) {
        val locked = frame.iso.toInt() == iso && kotlin.math.abs(frame.exposureNs.toLong() - exp) <= exp / 100
        synchronized(frames) {
          if (frames.size >= 2) return
          if (!locked) {
            skipped++
            frames.clear() // the pair must be two consecutive frames with the locked settings
            return
          }
          frames += frame to SystemClock.elapsedRealtimeNanos()
          if (frames.size == 2) got.countDown()
        }
      }

      override fun onError(message: String) {
        err = message
        got.countDown()
      }
    })
    c.start(null, iso, exp)
    got.await(5, java.util.concurrent.TimeUnit.SECONDS)
    val closed = java.util.concurrent.CountDownLatch(1)
    c.stop { closed.countDown() }
    closed.await(5, java.util.concurrent.TimeUnit.SECONDS)
    synchronized(frames) {
      if (frames.size < 2) {
        Log.w(TAG, "restart test: no frame pair (${err ?: "timeout"}), skipped $skipped")
        return null
      }
      return Shot(frames[0].first, frames[1].first, (frames[0].second - opened) / 1e6, (frames[1].second - frames[0].second) / 1e6, skipped)
    }
  }

  private fun redPhase(f: CameraFrame): Pair<Int, Int> = when (f.cfa) {
    chat.vernam.ffi.BayerPattern.RGGB -> 0 to 0
    chat.vernam.ffi.BayerPattern.GRBG -> 0 to 1
    chat.vernam.ffi.BayerPattern.GBRG -> 1 to 0
    chat.vernam.ffi.BayerPattern.BGGR -> 1 to 1
  }

  private fun u16(d: ByteArray, o: Int): Int = (d[o].toInt() and 0xff) or ((d[o + 1].toInt() and 0xff) shl 8)

  /** Mean of the whole red plane above the black level, in DN. */
  private fun redMean(f: CameraFrame, ry: Int, rx: Int): Double {
    val stride = f.rowStride.toInt()
    var sum = 0L
    var n = 0
    for (y in ry until f.height.toInt() step 2) {
      for (x in rx until f.width.toInt() step 2) {
        sum += u16(f.data, y * stride + 2 * x)
        n++
      }
    }
    return sum.toDouble() / n - f.blackLevel.toInt()
  }

  override fun onCleared() {
    stopCapture()
    // Close on the rust thread after queued work (a pull or takePadSource in flight), then stop it.
    rust.execute { closeCollector() }
    rust.shutdown()
  }

  companion object {
    private val TAG = Log.tag(RawCaptureViewModel::class.java)
    const val LEVELS = 4
    const val FRAMES_PER_LEVEL = 8

    /** Frames are dropped for this long after a collection starts, while the light settles. */
    const val SETTLE_MS = 2_000L
    const val CROP = 1024
    const val EPS_LOG2 = 64u

    /** TORCH_DOWN exposure fit: aim for this brightness, accept [FIT_LOW]..[FIT_HIGH]. */
    const val TARGET_LEVEL = 0.35
    const val FIT_LOW = 0.2
    const val FIT_HIGH = 0.5
    const val TORCH_MAX_EXPOSURE_NS = 400_000_000L

    /** Debug dump: these collection pair indices (after the settle time) are saved, not fed. */
    val DUMP_PAIRS = listOf(10, 40, 70, 100)

    /** Debug restart test: restarts, and samples per restart (SP 800-90B 3.1.4: 1000 x 1000). */
    const val RESTARTS = 1000
    const val RESTART_SAMPLES = 1000

    /**
     * Torch level per calibration level. With strength levels, four steps up to the maximum.
     * With an on-off torch, level 1 is dark (torch off) and the rest are lit: the core needs one
     * exposure and ISO for every level (calibration.rs `same_settings`), so the exposure cannot
     * stand in for the light. The lit levels' spread across the crop gives the curve its middle.
     */
    @JvmStatic
    fun torchLevels(max: Int): IntArray =
      if (max > 1) {
        floatArrayOf(0.15f, 0.35f, 0.65f, 1.0f).map { (it * max).toInt().coerceIn(1, max) }.toIntArray()
      } else {
        IntArray(LEVELS) { if (it == 0) 0 else 1 }
      }
  }
}
