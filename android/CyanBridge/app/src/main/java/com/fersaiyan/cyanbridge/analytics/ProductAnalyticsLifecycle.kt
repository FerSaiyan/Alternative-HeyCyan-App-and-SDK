package com.fersaiyan.cyanbridge.analytics

import android.app.Activity
import android.app.Application
import android.os.Bundle
import com.fersaiyan.cyanbridge.shared.analytics.UsageAnalytics
import com.fersaiyan.cyanbridge.ui.AcquisitionReasonDialog
import java.util.concurrent.atomic.AtomicBoolean

/** Registers foreground-only product analytics without counting background service process work. */
object ProductAnalyticsLifecycle {
    private val acquisitionPromptInFlight = AtomicBoolean(false)

    fun register(application: Application) {
        application.registerActivityLifecycleCallbacks(ProductAnalyticsLifecycleCallbacks(application))
    }

    /**
     * The glasses screen started: asks why the app was installed, once per process, until answered.
     * MainActivity also hosts onboarding and every other screen now, so the question follows the
     * glasses screen, not the Activity. [onClosed] runs when the question is answered or skipped (the glasses screen's
     * own dialogs wait for it).
     */
    fun onGlassesScreenStarted(activity: Activity, onClosed: () -> Unit = {}) {
        if (
            !AnalyticsPreferences.isAcquisitionComplete(activity) &&
            acquisitionPromptInFlight.compareAndSet(false, true)
        ) {
            AcquisitionReasonDialog.show(activity, onClosed)
        }
    }

    /** The question is on screen (or about to be): other dialogs of the glasses screen wait for [onGlassesScreenStarted]'s onClosed. */
    fun acquisitionPromptShowing(activity: Activity): Boolean =
        acquisitionPromptInFlight.get() && !AnalyticsPreferences.isAcquisitionComplete(activity)
}

private class ProductAnalyticsLifecycleCallbacks(
    private val application: Application,
) : Application.ActivityLifecycleCallbacks {
    override fun onActivityStarted(activity: Activity) {
        AnalyticsClient.recordDailyHeartbeat(application)
        // Daily, deduped glasses usage snapshot of the last selected device (opt-out respected).
        AnalyticsClient.recordGlassesSnapshot(application)
        // Opportunistically deliver any firmware-update counts queued by the OTA path while offline.
        AnalyticsClient.flushFirmwareCensus(application)
        UsageAnalytics.recorder?.onForeground()
    }

    override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
    override fun onActivityResumed(activity: Activity) = Unit
    override fun onActivityPaused(activity: Activity) = Unit
    override fun onActivityStopped(activity: Activity) {
        // Someone who leaves after a failure may never open the app again.
        UsageAnalytics.recorder?.flush()
    }
    override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
    override fun onActivityDestroyed(activity: Activity) = Unit
}
