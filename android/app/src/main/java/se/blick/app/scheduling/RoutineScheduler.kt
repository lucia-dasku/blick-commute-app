package se.blick.app.scheduling

import se.blick.app.domain.model.CommuteRoutine

/** Maintains the next eligible activation for each routine and cancels superseded activations. */
interface RoutineScheduler {
    /** Schedules (or reschedules, replacing any existing pending activation for this routine
     * id) the routine's next eligible active window. A disabled routine, or one with no
     * [CommuteRoutine.activeDays], has any existing scheduled work cancelled instead — there
     * is nothing to activate. A routine whose own configured duration exceeds
     * [se.blick.app.domain.usecase.MAX_DAILY_ACTIVE_MINUTES] (see
     * [se.blick.app.domain.usecase.RoutineDurationValidator]) is treated the same way —
     * scheduling is refused and any existing work cancelled — as a defensive backstop against
     * an old database, corrupted data, or a future code change, since ordinary create/edit
     * validation should already have rejected it. The stored routine itself is never modified
     * either way. */
    fun scheduleActivation(routine: CommuteRoutine)

    /** Restores recurring alarms after a reboot without starting a service for an open window. */
    fun scheduleFutureActivation(routine: CommuteRoutine) = scheduleActivation(routine)

    /** Cancels any pending or in-flight scheduled activation for this routine id — a no-op if
     * none exists. Does not stop an already-running worker's current notification loop by
     * itself; [se.blick.app.notification.RoutineNotifier.remove] plus the worker's own
     * mid-run enabled/existence re-check (see [RoutineActiveWindowWorker]) handle that. */
    fun cancelActivation(routineId: String)

    /** Diagnostic overload for callers that know why cancellation is deliberate. Existing
     * implementations and test fakes remain source-compatible through the default delegation. */
    fun cancelActivation(routineId: String, reason: RoutineCancellationReason) {
        cancelActivation(routineId)
    }

    /** Reports whether this routine's active-window worker is genuinely `RUNNING` right now —
     * used by [NotificationRecoveryCoordinator] to decide whether it is safe to call
     * [scheduleActivation] at all: that call's `ExistingWorkPolicy.REPLACE` (see
     * [WorkManagerRoutineScheduler]'s own doc) would otherwise cancel and replace an
     * already-running worker merely because something else wanted to make sure a routine's
     * active window is covered. Callers must treat a `false` result as "safe to schedule", not
     * as a hard guarantee — there is an inherent, unavoidable race between this query and any
     * subsequent [scheduleActivation] call, since WorkManager exposes no atomic
     * "replace-unless-running" primitive (see [NotificationRecoveryCoordinator]'s own doc on why
     * this is an accepted, narrow risk rather than one this method can eliminate outright). */
    suspend fun isActivationRunning(routineId: String): Boolean
}
