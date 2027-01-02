package se.blick.app

import android.app.Application
import android.os.Build
import android.content.res.Configuration as AndroidConfiguration
import androidx.hilt.work.HiltWorkerFactory
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import androidx.work.Configuration
import dagger.hilt.android.HiltAndroidApp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import se.blick.app.scheduling.NotificationRecoveryCoordinator
import se.blick.app.billing.PremiumEntitlementRepository
import se.blick.app.widget.RoutineWidgetUpdater
import se.blick.app.widget.runWidgetUpdateSafely
import javax.inject.Inject

/** Initializes persisted work and recovers eligible commute schedules when the process starts. */
@HiltAndroidApp
class BlickApplication : Application(), Configuration.Provider {

    @Inject lateinit var hiltWorkerFactory: HiltWorkerFactory

    @Inject lateinit var notificationRecoveryCoordinator: NotificationRecoveryCoordinator
    @Inject lateinit var premiumEntitlementRepository: PremiumEntitlementRepository
    @Inject lateinit var routineWidgetUpdater: RoutineWidgetUpdater

    internal lateinit var entitlementStartup: Job
        private set

    private val applicationScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private lateinit var systemNightModeTransitionTracker: SystemNightModeTransitionTracker

    override val workManagerConfiguration: Configuration
        get() = Configuration.Builder().setWorkerFactory(hiltWorkerFactory).build()

    override fun onCreate() {
        super.onCreate()
        systemNightModeTransitionTracker = SystemNightModeTransitionTracker(resources.configuration.uiMode)
        entitlementStartup = applicationScope.launch {
            premiumEntitlementRepository.refresh()
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
                notificationRecoveryCoordinator.onAppStart()
            }
        }
        registerForegroundRecovery()
    }

    override fun onConfigurationChanged(newConfig: AndroidConfiguration) {
        super.onConfigurationChanged(newConfig)
        refreshWidgetPresentationIfSystemNightModeChanged(systemNightModeEnabled(newConfig.uiMode))
    }

    private fun registerForegroundRecovery() {
        ProcessLifecycleOwner.get().lifecycle.addObserver(
            object : DefaultLifecycleObserver {
                private var firstForeground = true

                override fun onStart(owner: LifecycleOwner) {
                    refreshWidgetPresentationIfSystemNightModeChanged(
                        systemNightModeEnabled(resources.configuration.uiMode),
                    )
                    val recoverOpenWindows = firstForeground && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
                    firstForeground = false
                    applicationScope.launch {
                        refreshPremiumBeforeRecovery(premiumEntitlementRepository) {
                            notificationRecoveryCoordinator.onForeground(recoverOpenWindows)
                        }
                    }
                }
            },
        )
    }

    private fun refreshWidgetPresentationIfSystemNightModeChanged(isNightMode: Boolean) {
        if (!systemNightModeTransitionTracker.record(isNightMode)) return
        applicationScope.launch {
            refreshWidgetPresentationOnly(routineWidgetUpdater, isNightMode)
        }
    }
}

/** Tracks only the night-mode bits, ignoring unrelated configuration changes. */
internal class SystemNightModeTransitionTracker(initialUiMode: Int) {
    private var lastKnownNightMode = systemNightModeEnabled(initialUiMode)

    @Synchronized
    fun record(isNightMode: Boolean): Boolean {
        if (isNightMode == lastKnownNightMode) return false
        lastKnownNightMode = isNightMode
        return true
    }
}

internal fun systemNightModeEnabled(uiMode: Int): Boolean =
    (uiMode and AndroidConfiguration.UI_MODE_NIGHT_MASK) == AndroidConfiguration.UI_MODE_NIGHT_YES

/** Performs the presentation-only widget redraw without allowing a best-effort failure to escape. */
internal suspend fun refreshWidgetPresentationOnly(
    routineWidgetUpdater: RoutineWidgetUpdater,
    isSystemNightMode: Boolean,
) {
    runWidgetUpdateSafely { routineWidgetUpdater.refreshPresentation(isSystemNightMode) }
}

/** Refreshes entitlement to a fresh or cache-aware fail-soft state before tier-sensitive recovery. */
internal suspend fun refreshPremiumBeforeRecovery(
    premiumEntitlementRepository: PremiumEntitlementRepository,
    recover: suspend () -> Unit,
) {
    premiumEntitlementRepository.refresh()
    recover()
}
