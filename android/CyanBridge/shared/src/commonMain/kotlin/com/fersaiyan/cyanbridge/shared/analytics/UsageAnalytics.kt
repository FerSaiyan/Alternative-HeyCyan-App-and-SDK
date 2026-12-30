package com.fersaiyan.cyanbridge.shared.analytics

import com.fersaiyan.cyanbridge.shared.plugins.NativePluginIds
import kotlin.concurrent.Volatile

/** The app's [UsageRecorder]. Null (tests, before the app's start finished): nothing is counted. */
object UsageAnalytics {
    const val URL = "https://cyanbridgelabs.com/api/analytics/usage"

    @Volatile
    var recorder: UsageRecorder? = null

    val shouldAsk: Boolean get() = recorder?.shouldAsk == true

    /** A setup step is on screen. */
    fun setupStep(step: String) {
        recorder?.record(UsageFeature.ONBOARDING, UsageOutcome.START, step)
    }

    fun setupFinished() {
        recorder?.record(UsageFeature.ONBOARDING, UsageOutcome.SUCCESS, "done")
    }

    /** "Skip all" on [step]. */
    fun setupSkipped(step: String) {
        recorder?.record(UsageFeature.ONBOARDING, UsageOutcome.CANCEL, step)
    }

    /** A native plugin runs ([NativePluginIds]). */
    fun pluginStarted(pluginId: String) {
        recorder?.record(pluginFeature(pluginId) ?: return, UsageOutcome.SUCCESS)
    }

    fun pluginFailed(pluginId: String, reason: String) {
        recorder?.record(pluginFeature(pluginId) ?: return, UsageOutcome.FAILURE, reason = reason)
    }

    private fun pluginFeature(pluginId: String): UsageFeature? = when (pluginId) {
        NativePluginIds.WALKING_AID -> UsageFeature.WALKING_AID
        NativePluginIds.LIVE_CAPTION_RELAY -> UsageFeature.CAPTIONS
        NativePluginIds.HANDS_FREE_TRANSLATOR -> UsageFeature.TRANSLATOR
        else -> null
    }
}
