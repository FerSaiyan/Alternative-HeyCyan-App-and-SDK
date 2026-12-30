package com.fersaiyan.cyanbridge.analytics

import android.content.Context
import android.os.PowerManager
import com.fersaiyan.cyanbridge.BuildConfig
import com.fersaiyan.cyanbridge.diagnostics.CrashRecorder
import com.fersaiyan.cyanbridge.diagnostics.TestLabEnvironment
import com.fersaiyan.cyanbridge.shared.analytics.UsageAnalytics
import com.fersaiyan.cyanbridge.shared.analytics.UsageFeature
import com.fersaiyan.cyanbridge.shared.analytics.UsageHost
import com.fersaiyan.cyanbridge.shared.analytics.UsageOutcome
import com.fersaiyan.cyanbridge.shared.analytics.UsageRecorder
import com.fersaiyan.cyanbridge.shared.platform.PlatformHttpClient
import com.fersaiyan.cyanbridge.shared.prefs.AppPrefs.Analytics
import com.fersaiyan.cyanbridge.shared.prefs.get
import com.fersaiyan.cyanbridge.shared.prefs.set
import com.fersaiyan.cyanbridge.shared.prefs.store
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/** Starts the anonymous usage counts ([UsageRecorder]) in the app process; not on Firebase Test Lab devices. */
object AndroidUsageAnalytics {
    fun install(context: Context, scope: CoroutineScope) {
        val app = context.applicationContext
        if (TestLabEnvironment.isTestLab(app)) return
        UsageAnalytics.recorder = UsageRecorder(Analytics.store(app), Host(app), scope, System::currentTimeMillis)
        scope.launch(Dispatchers.IO) { runCatching { countLastCrash(app) } }
    }

    /** A crash saved by [CrashRecorder] since this version was installed, counted once. Only that it happened. */
    private fun countLastCrash(app: Context) {
        val crashedAt = CrashRecorder.readSaved(app)?.timeMs ?: return
        val updatedAt = app.packageManager.getPackageInfo(app.packageName, 0).lastUpdateTime
        if (crashedAt <= maxOf(Analytics.usageLastCrash[app], updatedAt)) return
        Analytics.usageLastCrash[app] = crashedAt
        UsageAnalytics.recorder?.record(UsageFeature.APP, UsageOutcome.FAILURE, reason = "crash")
    }

    private class Host(private val app: Context) : UsageHost {
        private val power by lazy { app.getSystemService(Context.POWER_SERVICE) as PowerManager }

        override val platform = "android"
        override val appVersion: String = BuildConfig.VERSION_NAME
        override val distribution: String get() = AnalyticsClient.distribution(app)

        override fun installationId(): String = InstallationIdentity.getOrCreate(app)

        override fun screenOff(): Boolean = !power.isInteractive

        override suspend fun send(body: String): Boolean =
            PlatformHttpClient().post(UsageAnalytics.URL, body, mapOf("Accept" to "application/json")).isSuccessful
    }
}
