package se.blick.app.scheduling

import android.app.AlarmManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import androidx.core.content.ContextCompat
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import se.blick.app.billing.PremiumEntitlementRepository
import se.blick.app.data.repository.RoutineRepository
import se.blick.app.notification.NotificationAvailability
import se.blick.app.notification.NotificationAvailabilityChecker
import se.blick.app.refreshPremiumBeforeRecovery
import se.blick.app.widget.RoutineWidgetUpdater
import se.blick.app.widget.runWidgetUpdateSafely
import javax.inject.Inject

@AndroidEntryPoint
class RoutineAlarmReceiver : BroadcastReceiver() {
    @Inject lateinit var notificationAvailability: NotificationAvailabilityChecker
    @Inject lateinit var repository: RoutineRepository
    @Inject lateinit var scheduler: AlarmRoutineScheduler
    @Inject lateinit var coordinator: NotificationRecoveryCoordinator
    @Inject lateinit var widgets: RoutineWidgetUpdater

    override fun onReceive(context: Context, intent: Intent) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
            intent.action != AlarmRoutineScheduler.ACTION_ACTIVATE || !canScheduleRoutineAlarms(context)
        ) return
        val routineId = intent.data?.lastPathSegment ?: return
        val windowEnd = intent.getLongExtra(AlarmRoutineScheduler.EXTRA_WINDOW_END, Long.MIN_VALUE)
        if (windowEnd == Long.MIN_VALUE) return

        val notificationsAvailable = notificationAvailability.check() == NotificationAvailability.Available
        if (notificationsAvailable) {
            try {
                // Starting on the alarm callback preserves Android's user-requested alarm
                // exemption. Deferring this to a WorkManager job loses that guarantee.
                ContextCompat.startForegroundService(
                    context,
                    Intent(context, RoutineForegroundService::class.java).setData(intent.data)
                        .putExtra(AlarmRoutineScheduler.EXTRA_WINDOW_END, windowEnd),
                )
            } catch (e: IllegalStateException) {
                Log.w(TAG, "Android declined the foreground launch from a routine alarm", e)
            }
        }

        finishAsync {
            val routine = repository.getById(routineId) ?: return@finishAsync
            val windowWasCurrent = scheduler.rearmAfterDelivery(routine, windowEnd)
            if (windowWasCurrent && !notificationsAvailable) {
                coordinator.reportUnavailable()
                runWidgetUpdateSafely { widgets.showNotificationsUnavailable(routine) }
            }
        }
    }
}

@AndroidEntryPoint
class RoutineAlarmRescheduleReceiver : BroadcastReceiver() {
    @Inject lateinit var coordinator: NotificationRecoveryCoordinator
    @Inject lateinit var entitlements: PremiumEntitlementRepository

    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            AlarmManager.ACTION_SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED ->
                if (!canScheduleRoutineAlarms(context)) return
            Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED,
            Intent.ACTION_TIME_CHANGED, Intent.ACTION_TIMEZONE_CHANGED -> Unit
            else -> return
        }
        finishAsync {
            refreshPremiumBeforeRecovery(entitlements) {
                when (intent.action) {
                    Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED ->
                        coordinator.onAppStart(recoverOpenWindows = false)
                    else -> coordinator.onTimeZoneChanged()
                }
            }
        }
    }
}

private const val TAG = "RoutineAlarmReceiver"

private fun BroadcastReceiver.finishAsync(block: suspend () -> Unit) {
    val result = goAsync()
    CoroutineScope(Dispatchers.IO).launch {
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Routine alarm reconciliation failed", e)
        } finally {
            result.finish()
        }
    }
}
