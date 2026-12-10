package chat.vernam.pad

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContract
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.viewmodel.compose.viewModel
import chat.vernam.R as VernamR
import org.signal.camera.CameraCaptureMode
import org.signal.camera.CameraScreen
import org.signal.camera.CameraScreenViewModel
import org.signal.core.ui.compose.Scaffolds
import org.signal.core.ui.compose.SignalIcons
import org.signal.core.ui.compose.theme.SignalTheme
import org.signal.core.ui.permissions.Permissions
import org.thoughtcrime.securesms.qr.QrCrosshair
import org.thoughtcrime.securesms.util.DynamicTheme

/**
 * Scans the receiver's pad-transfer QR code (`vernam-xfer:2:...`, SPEC-v0 5.1) with the app's
 * CameraX QR scanner. Any other QR code is ignored. The result text holds the pairing secret: it
 * is passed back in memory and never logged. The window is FLAG_SECURE (research 17 B6): the
 * camera preview shows the other phone's QR code, which is a secret, so no screenshot, screen
 * recording or recents thumbnail may hold it.
 */
class VernamQrScanActivity : AppCompatActivity() {

  @SuppressLint("MissingSuperCall")
  override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
    Permissions.onRequestPermissionsResult(this, requestCode, permissions, grantResults)
  }

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
    setContent {
      SignalTheme(isDarkMode = DynamicTheme.isDarkTheme(LocalContext.current)) {
        var granted by remember { mutableStateOf(ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) }
        val cameraViewModel: CameraScreenViewModel = viewModel { CameraScreenViewModel() }
        val cameraState by cameraViewModel.state

        LaunchedEffect(Unit) {
          if (!granted) {
            Permissions.with(this@VernamQrScanActivity)
              .request(Manifest.permission.CAMERA)
              .ifNecessary()
              .onAllGranted { granted = true }
              .onAnyDenied {
                Toast.makeText(this@VernamQrScanActivity, VernamR.string.vernam_qr_camera_needed, Toast.LENGTH_LONG).show()
                finish()
              }
              .execute()
          }
        }

        LaunchedEffect(cameraViewModel) {
          cameraViewModel.qrCodeDetected.collect { text ->
            if (text.trim().startsWith(PREFIX)) {
              setResult(RESULT_OK, Intent().putExtra(EXTRA_TEXT, text.trim()))
              finish()
            }
          }
        }

        Scaffolds.Settings(
          title = stringResource(VernamR.string.vernam_qr_title),
          onNavigationClick = { finish() },
          navigationIcon = SignalIcons.ArrowStart.imageVector,
          navigationContentDescription = stringResource(VernamR.string.vernam_back)
        ) { padding ->
          Box(
            modifier = Modifier
              .padding(padding)
              .fillMaxSize()
              .background(Color.Black)
          ) {
            if (granted) {
              CameraScreen(
                state = cameraState,
                emitter = cameraViewModel::onEvent,
                enableQrScanning = true,
                captureMode = CameraCaptureMode.ImageOnly,
                roundCorners = false,
                fillViewport = true,
                modifier = Modifier.fillMaxSize()
              ) {
                QrCrosshair(modifier = Modifier.fillMaxSize())
                Text(
                  text = stringResource(VernamR.string.vernam_qr_prompt),
                  style = MaterialTheme.typography.bodyMedium,
                  color = Color.White,
                  textAlign = TextAlign.Center,
                  modifier = Modifier
                    .align(Alignment.TopCenter)
                    .padding(top = 24.dp)
                    .background(color = Color.Black.copy(alpha = 0.5f), shape = CircleShape)
                    .padding(horizontal = 16.dp, vertical = 8.dp)
                )
              }
            }
          }
        }
      }
    }
  }

  /** Result: the scanned `vernam-xfer:2:` text, or null. */
  class Contract : ActivityResultContract<Unit, String?>() {
    override fun createIntent(context: Context, input: Unit): Intent = Intent(context, VernamQrScanActivity::class.java)

    override fun parseResult(resultCode: Int, intent: Intent?): String? =
      if (resultCode == RESULT_OK) intent?.getStringExtra(EXTRA_TEXT) else null
  }

  companion object {
    private const val PREFIX = "vernam-xfer:2:"
    private const val EXTRA_TEXT = "vernam_qr_text"
  }
}
