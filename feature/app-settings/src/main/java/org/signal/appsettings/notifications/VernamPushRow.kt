package org.signal.appsettings.notifications

import android.content.Intent
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import org.signal.appsettings.R
import org.signal.core.ui.compose.Rows

/**
 * VERNAM: the entry to the push server screen, `chat.vernam.push.VernamPushSettingsActivity` in the
 * app module. This module cannot see the app's classes, so the activity is named by its class
 * name; a rename there breaks this row at run time, not at compile time.
 */
@Composable
internal fun VernamPushRow() {
  val context = LocalContext.current
  Rows.TextRow(
    text = stringResource(R.string.vernam_push_row_title),
    label = stringResource(R.string.vernam_push_row_summary),
    onClick = { context.startActivity(Intent().setClassName(context, VERNAM_PUSH_ACTIVITY)) }
  )
}

internal const val VERNAM_PUSH_ACTIVITY = "chat.vernam.push.VernamPushSettingsActivity"
