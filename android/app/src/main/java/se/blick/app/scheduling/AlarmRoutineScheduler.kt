package se.blick.app.scheduling

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.util.Log
import dagger.hilt.android.qualifiers.ApplicationContext
import se.blick.app.domain.model.CommuteRoutine
import se.blick.app.domain.usecase.RoutineDurationValidationResult
import se.blick.app.domain.usecase.RoutineDurationValidator
import java.time.Clock
import java.time.ZonedDateTime
import javax.inject.Inject
import javax.inject.Singleton

internal fun canScheduleRoutineAlarms(context: Context): Boolean =
    Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
        context.getSystemService(AlarmManager::class.java).canScheduleExactAlarms()

/** One wakeup per opted-in window. Only alarm delivery starts the modern foreground service. */
@Singleton
class AlarmRoutineScheduler @Inject constructor(
    @ApplicationContext private val context: Context,
    private val clock: Clock,
    private val deviceZoneProvider: DeviceZoneProvider,
    private val legacyScheduler: WorkManagerRoutineScheduler,
    private val session: RoutineServiceSession,
) : RoutineScheduler {
    private val alarms = context.getSystemService(AlarmManager::class.java)

    override fun scheduleActivation(routine: CommuteRoutine) = schedule(routine, includeOpenWindow = true)

    override fun scheduleFutureActivation(routine: CommuteRoutine) = schedule(routine, includeOpenWindow = false)

    @Synchronized
    private fun schedule(routine: CommuteRoutine, includeOpenWindow: Boolean) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            legacyScheduler.scheduleActivation(routine)
            return
        }

        // Cancel persisted activation work from installations that predate exact alarm scheduling.
        legacyScheduler.cancelActivation(routine.id)
        if (!routine.enabled || !canScheduleRoutineAlarms(context) ||
            RoutineDurationValidator.validateSelf(routine) is RoutineDurationValidationResult.ExceedsDailyLimit
        ) {
            cancelAlarm(routine.id)
            session.cancel(routine.id)
            return
        }

        val now = ZonedDateTime.ofInstant(clock.instant(), deviceZoneProvider.currentZone())
        when (val next = NextOccurrenceCalculator.nextOccurrence(routine, now, routine.pausedDate)) {
            is NextOccurrence.ActiveNow -> {
                val end = next.windowEnd.toInstant().toEpochMilli()
                if (!includeOpenWindow) {
                    armFollowingOccurrence(routine, next.windowEnd)
                } else if (!session.isRunning(routine.id, end)) {
                    session.cancel(routine.id)
                    arm(routine.id, now, next.windowEnd)
                }
            }
            is NextOccurrence.Upcoming -> {
                arm(routine.id, next.windowStart, next.windowEnd)
                session.cancel(routine.id, ifEndingAfter = now.toInstant().toEpochMilli())
            }
            NextOccurrence.None -> {
                cancelAlarm(routine.id)
                session.cancel(routine.id)
            }
        }
    }

    /** Keep recurrence armed even if the running service is later killed or times out. */
    @Synchronized
    internal fun armFollowingOccurrence(routine: CommuteRoutine, windowEnd: ZonedDateTime) {
        val next = NextOccurrenceCalculator.nextOccurrence(routine, windowEnd, routine.pausedDate)
        if (next is NextOccurrence.Upcoming) {
            arm(routine.id, next.windowStart, next.windowEnd)
        }
    }

    /** Called even if Android declines promotion, so this alarm never consumes recurrence. */
    @Synchronized
    internal fun rearmAfterDelivery(routine: CommuteRoutine, expectedEnd: Long): Boolean {
        if (!routine.enabled) return false
        val now = ZonedDateTime.ofInstant(clock.instant(), deviceZoneProvider.currentZone())
        val current = NextOccurrenceCalculator.nextOccurrence(routine, now, routine.pausedDate)
        if (current is NextOccurrence.ActiveNow && current.windowEnd.toInstant().toEpochMilli() == expectedEnd) {
            armFollowingOccurrence(routine, current.windowEnd)
            return true
        }
        // An expired or superseded alarm cannot revive the old window.
        if (current is NextOccurrence.Upcoming) {
            arm(routine.id, current.windowStart, current.windowEnd)
        }
        return false
    }

    override fun cancelActivation(routineId: String) {
        cancelActivation(routineId, RoutineCancellationReason.EXPLICIT_APP_CANCELLATION)
    }

    @Synchronized
    override fun cancelActivation(routineId: String, reason: RoutineCancellationReason) {
        legacyScheduler.cancelActivation(routineId, reason)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) cancelAlarm(routineId)
        session.cancel(routineId)
    }

    override suspend fun isActivationRunning(routineId: String): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) session.isRunning(routineId)
        else legacyScheduler.isActivationRunning(routineId)

    private fun arm(routineId: String, whenToStart: ZonedDateTime, windowEnd: ZonedDateTime) {
        if (!canScheduleRoutineAlarms(context)) return
        val intent = alarmIntent(routineId).putExtra(EXTRA_WINDOW_END, windowEnd.toInstant().toEpochMilli())
        val pending = PendingIntent.getBroadcast(
            context, 0, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        try {
            alarms.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, whenToStart.toInstant().toEpochMilli(), pending)
        } catch (e: SecurityException) {
            // Access can be revoked between the permission check and scheduling.
            pending.cancel()
            Log.w(TAG, "Exact alarm access unavailable while scheduling a routine", e)
        }
    }

    private fun cancelAlarm(routineId: String) {
        val pending = PendingIntent.getBroadcast(
            context, 0, alarmIntent(routineId), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_NO_CREATE,
        ) ?: return
        alarms.cancel(pending)
        pending.cancel()
    }

    private fun alarmIntent(routineId: String) = Intent(context, RoutineAlarmReceiver::class.java).apply {
        action = ACTION_ACTIVATE
        data = Uri.Builder().scheme("blick-routine").appendPath(routineId).build()
    }

    internal companion object {
        const val ACTION_ACTIVATE = "se.blick.app.ACTIVATE_ROUTINE"
        const val EXTRA_WINDOW_END = "windowEnd"
        private const val TAG = "AlarmRoutineScheduler"
    }
}
