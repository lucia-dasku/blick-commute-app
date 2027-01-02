package se.blick.app.ui.notification

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.widget.Toast
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.LifecycleResumeEffect
import se.blick.app.R
import se.blick.app.scheduling.canScheduleRoutineAlarms

@Composable
internal fun rememberRoutineAlarmAccess(): Boolean {
    val context = LocalContext.current
    var granted by remember(context) { mutableStateOf(canScheduleRoutineAlarms(context)) }
    LifecycleResumeEffect(context) {
        granted = canScheduleRoutineAlarms(context)
        onPauseOrDispose { }
    }
    return granted
}

internal fun openRoutineAlarmSettings(context: Context) {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
    try {
        context.startActivity(
            Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, Uri.fromParts("package", context.packageName, null)),
        )
    } catch (_: ActivityNotFoundException) {
        Toast.makeText(context, R.string.routine_alarm_settings_unavailable, Toast.LENGTH_LONG).show()
    }
}
