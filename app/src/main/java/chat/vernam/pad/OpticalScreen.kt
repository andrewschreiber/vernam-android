package chat.vernam.pad

import android.app.Activity
import android.util.Size
import android.view.WindowManager
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import chat.vernam.R as VernamR
import chat.vernam.ffi.OpticalPhase
import java.util.concurrent.Executors

/**
 * The full-screen optical transfer (SPEC-v0 5.13): the frame of [loop] on black, drawn with
 * nearest-neighbour filtering, the screen at full brightness and kept on, and the front camera
 * feeding [OpticalLoop.onCameraFrame]. The window must already be FLAG_SECURE (the frames carry the
 * pairing secret and pad bytes); this screen adds the flag too, in case a caller forgot.
 */
@Composable
fun OpticalScreen(loop: OpticalLoop, title: String, onCancel: () -> Unit) {
  FullBrightness()
  FrontCameraFrames(loop)
  val frame by loop.frame
  val status by loop.status
  Box(
    modifier = Modifier
      .fillMaxSize()
      .background(Color.Black)
  ) {
    frame?.let {
      Image(
        bitmap = it,
        contentDescription = null,
        filterQuality = FilterQuality.None,
        contentScale = ContentScale.Fit,
        modifier = Modifier
          .fillMaxWidth()
          .align(Alignment.Center)
      )
    }
    Column(
      modifier = Modifier
        .align(Alignment.BottomCenter)
        .padding(16.dp),
      verticalArrangement = Arrangement.spacedBy(8.dp),
      horizontalAlignment = Alignment.CenterHorizontally
    ) {
      Text(title, color = Color.White)
      status?.let { st ->
        Text(stringResource(phaseLabel(st.phase)), color = Color.White)
        if (st.targetFrames > 0uL) {
          Text(stringResource(VernamR.string.vernam_xfer_optical_progress, st.framesConfirmed.toInt(), st.targetFrames.toInt(), st.framesLost.toInt()), color = Color.White)
        }
      }
      OutlinedButton(onClick = onCancel) { Text(stringResource(android.R.string.cancel), color = Color.White) }
    }
  }
}

private fun phaseLabel(phase: OpticalPhase): Int = when (phase) {
  OpticalPhase.PAIRING -> VernamR.string.vernam_xfer_optical_phase_pairing
  OpticalPhase.META -> VernamR.string.vernam_xfer_optical_phase_meta
  OpticalPhase.STREAMING -> VernamR.string.vernam_xfer_optical_phase_streaming
  OpticalPhase.ENDING, OpticalPhase.COMPLETE, OpticalPhase.FAILED -> VernamR.string.vernam_xfer_optical_phase_ending
}

/** Full screen brightness, screen kept on and FLAG_SECURE while shown; brightness restored after. */
@Composable
private fun FullBrightness() {
  val context = LocalContext.current
  DisposableEffect(Unit) {
    val window = (context as? Activity)?.window
    val before = window?.attributes?.screenBrightness
    window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE or WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    window?.attributes = window?.attributes?.apply { screenBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_FULL }
    onDispose {
      window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
      window?.attributes = window?.attributes?.apply { screenBrightness = before ?: WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE }
    }
  }
}

/**
 * Binds CameraX image analysis on the front camera (the phones face each other) and passes each
 * `YUV_420_888` frame to the loop on one background thread, dropping frames while one decodes.
 * The camera permission must be granted before this screen is shown. Focus, exposure and white
 * balance are left automatic (not locked yet: research 19 asks for locked values; a device test
 * decides).
 */
@Composable
private fun FrontCameraFrames(loop: OpticalLoop) {
  val context = LocalContext.current
  val owner = LocalLifecycleOwner.current
  DisposableEffect(loop) {
    val executor = Executors.newSingleThreadExecutor()
    val analysis = ImageAnalysis.Builder()
      .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
      .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_YUV_420_888)
      .setResolutionSelector(
        ResolutionSelector.Builder()
          .setResolutionStrategy(ResolutionStrategy(Size(1280, 720), ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER))
          .build()
      )
      .build()
    analysis.setAnalyzer(executor) { image ->
      try {
        loop.onCameraFrame(OpticalLoop.cameraFrameOf(image))
      } finally {
        image.close()
      }
    }
    val future = ProcessCameraProvider.getInstance(context)
    var provider: ProcessCameraProvider? = null
    var disposed = false
    future.addListener({
      if (disposed) return@addListener
      val p = runCatching { future.get() }.getOrNull() ?: return@addListener
      provider = p
      runCatching { p.bindToLifecycle(owner, CameraSelector.DEFAULT_FRONT_CAMERA, analysis) }
    }, ContextCompat.getMainExecutor(context))
    onDispose {
      disposed = true
      provider?.unbind(analysis)
      analysis.clearAnalyzer()
      executor.shutdown()
    }
  }
}
