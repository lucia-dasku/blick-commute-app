package se.blick.app.scheduling

import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import androidx.core.app.ServiceCompat
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import se.blick.app.BlickApplication
import se.blick.app.notification.RoutineNotificationBuilder
import se.blick.app.notification.RoutineNotificationIds
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference
import javax.inject.Inject
import javax.inject.Singleton

/** Shares the current service job with schedule edits and Stop Today in this process. */
@Singleton
class RoutineServiceSession @Inject constructor() {
    internal data class Run(val routineId: String, val windowEnd: Long, val job: Job)

    private val current = AtomicReference<Run?>()

    internal fun replace(run: Run): Run? = current.getAndSet(run)
    internal fun finish(run: Run) = current.compareAndSet(run, null)

    internal fun isRunning(routineId: String, windowEnd: Long? = null): Boolean =
        current.get()?.let {
            it.routineId == routineId && (windowEnd == null || it.windowEnd == windowEnd) && !it.job.isCancelled
        } == true

    internal fun cancel(routineId: String, ifEndingAfter: Long = Long.MIN_VALUE) {
        current.get()?.takeIf { it.routineId == routineId && it.windowEnd > ifEndingAfter }?.job?.cancel()
    }
}

@AndroidEntryPoint
class RoutineForegroundService : Service() {
    @Inject lateinit var runner: RoutineActiveWindowRunner
    @Inject lateinit var session: RoutineServiceSession
    @Inject lateinit var notifications: RoutineNotificationBuilder

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val mainHandler = Handler(Looper.getMainLooper())
    private var destroyed = false
    private var startId = 0

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            stopSelf(startId)
            return START_NOT_STICKY
        }
        this.startId = startId
        val routineId = intent?.data?.lastPathSegment
        val windowEnd = intent?.getLongExtra(AlarmRoutineScheduler.EXTRA_WINDOW_END, Long.MIN_VALUE)
        if (routineId == null || windowEnd == null || windowEnd == Long.MIN_VALUE) {
            stopSelf(startId)
            return START_NOT_STICKY
        }
        if (session.isRunning(routineId, windowEnd)) return START_NOT_STICKY

        // Promote synchronously while handling the alarm launch. Room and network work happens
        // after promotion, and the runner replaces this notification under the same ID.
        try {
            ServiceCompat.startForeground(
                this, RoutineNotificationIds.NOTIFICATION_ID, notifications.buildStarting(),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
            )
        } catch (e: IllegalStateException) {
            // Includes an exhausted Android dataSync budget or an expired launch exemption.
            Log.w(TAG, "Android declined scheduled foreground execution", e)
            stopSelf(startId)
            return START_NOT_STICKY
        }

        var previous: RoutineServiceSession.Run? = null
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                previous?.job?.cancelAndJoin()
                (application as BlickApplication).entitlementStartup.join()
                runner.run(
                    routineId, UUID.randomUUID(), expectedWindowEnd = windowEnd,
                ) { foregroundInfo ->
                    ServiceCompat.startForeground(
                        this@RoutineForegroundService, foregroundInfo.notificationId,
                        foregroundInfo.notification, foregroundInfo.foregroundServiceType,
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Scheduled routine could not run", e)
            }
        }
        val run = RoutineServiceSession.Run(routineId, windowEnd, job)
        previous = session.replace(run)
        job.invokeOnCompletion {
            mainHandler.post {
                if (session.finish(run) && !destroyed) {
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf(this@RoutineForegroundService.startId)
                }
            }
        }
        job.start()
        return START_NOT_STICKY
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        destroyed = true
        scope.cancel()
        super.onDestroy()
    }

    private companion object {
        const val TAG = "RoutineForeground"
    }
}
