package se.blick.app.scheduling

import android.app.AlarmManager
import androidx.work.Configuration
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.WorkManagerTestInitHelper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowAlarmManager
import se.blick.app.domain.model.CommuteRoutine
import se.blick.app.domain.model.TransportMode
import java.time.Clock
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZoneOffset

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class AlarmRoutineSchedulerTest {
    private val zoneProvider = object : DeviceZoneProvider {
        override fun currentZone(): ZoneId = ZoneId.of("Europe/Stockholm")
    }
    private val routine = CommuteRoutine(
        id = "commute", name = "Morning", siteId = 9192, siteName = "Slussen",
        transportMode = TransportMode.METRO, lineId = 14, lineDesignation = "14",
        directionCode = 1, destinationLabel = "Mörby Centrum",
        activeDays = setOf(DayOfWeek.MONDAY, DayOfWeek.TUESDAY),
        startTime = LocalTime.of(7, 0), endTime = LocalTime.of(8, 0),
    )

    private lateinit var alarms: ShadowAlarmManager

    @Before
    fun setUp() {
        val context = RuntimeEnvironment.getApplication()
        WorkManagerTestInitHelper.initializeTestWorkManager(
            context, Configuration.Builder().setExecutor(SynchronousExecutor()).build(),
        )
        alarms = shadowOf(context.getSystemService(AlarmManager::class.java))
        ShadowAlarmManager.setCanScheduleExactAlarms(true)
    }

    private fun scheduler(now: String = "2026-07-27T03:00:00Z"): AlarmRoutineScheduler {
        val context = RuntimeEnvironment.getApplication()
        val clock = Clock.fixed(Instant.parse(now), ZoneOffset.UTC)
        return AlarmRoutineScheduler(
            context, clock, zoneProvider,
            WorkManagerRoutineScheduler(context, clock, zoneProvider), RoutineServiceSession(),
        )
    }

    @Test
    fun replacesAlarmAtLocalTime() {
        val scheduler = scheduler()
        scheduler.scheduleActivation(routine)
        scheduler.scheduleActivation(routine.copy(startTime = LocalTime.of(7, 15)))

        val alarm = alarms.scheduledAlarms.single()
        assertEquals(AlarmManager.RTC_WAKEUP, alarm.type)
        assertEquals(Instant.parse("2026-07-27T05:15:00Z").toEpochMilli(), alarm.triggerAtMs)
        assertEquals(0L, alarm.windowLengthMs)
        assertEquals(0L, alarm.intervalMs)
        assertTrue(alarm.isAllowWhileIdle)
        val operation = requireNotNull(alarm.operation)
        assertTrue(operation.isImmutable)
        val intent = shadowOf(operation).savedIntent
        assertEquals(RoutineAlarmReceiver::class.java.name, intent.component?.className)
        assertEquals(routine.id, intent.data?.lastPathSegment)
        assertEquals(
            Instant.parse("2026-07-27T06:00:00Z").toEpochMilli(),
            intent.getLongExtra(AlarmRoutineScheduler.EXTRA_WINDOW_END, -1),
        )
    }

    @Test
    fun doesNotArmWithoutAccessAndCancelsAfterRevocation() {
        val scheduler = scheduler()
        ShadowAlarmManager.setCanScheduleExactAlarms(false)
        scheduler.scheduleActivation(routine)
        assertTrue(alarms.scheduledAlarms.isEmpty())

        ShadowAlarmManager.setCanScheduleExactAlarms(true)
        scheduler.scheduleActivation(routine)
        assertFalse(alarms.scheduledAlarms.isEmpty())

        ShadowAlarmManager.setCanScheduleExactAlarms(false)
        scheduler.scheduleActivation(routine)
        assertTrue(alarms.scheduledAlarms.isEmpty())
    }

    @Test
    fun stopTodayArmsNextOccurrenceAndDisableCancelsIt() {
        val scheduler = scheduler("2026-07-27T05:30:00Z")
        scheduler.scheduleActivation(routine.copy(pausedDate = LocalDate.of(2026, 7, 27)))
        assertEquals(
            Instant.parse("2026-07-28T05:00:00Z").toEpochMilli(),
            alarms.scheduledAlarms.single().triggerAtMs,
        )

        scheduler.scheduleActivation(routine.copy(enabled = false))
        assertTrue(alarms.scheduledAlarms.isEmpty())
    }

    @Test
    fun rearmsOnDeliveryEvenWhenTheServiceCannotRun() {
        val scheduler = scheduler("2026-07-27T05:30:00Z")
        assertTrue(scheduler.rearmAfterDelivery(routine, Instant.parse("2026-07-27T06:00:00Z").toEpochMilli()))
        assertEquals(
            Instant.parse("2026-07-28T05:00:00Z").toEpochMilli(),
            alarms.scheduledAlarms.single().triggerAtMs,
        )
    }

    @Test
    fun bootSkipsAnOpenWindow() {
        scheduler("2026-07-27T05:30:00Z").scheduleFutureActivation(routine)
        assertEquals(
            Instant.parse("2026-07-28T05:00:00Z").toEpochMilli(),
            alarms.scheduledAlarms.single().triggerAtMs,
        )
    }
}
