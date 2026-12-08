package com.fersaiyan.cyanbridge.ai.router

import android.content.Context
import android.util.Log
import com.fersaiyan.cyanbridge.agent.LocalAgentPrefs
import com.fersaiyan.cyanbridge.agent.ProSubscriptionPrefs
import com.fersaiyan.cyanbridge.agent.ProSubscriptionRelayClient
import com.fersaiyan.cyanbridge.agent.ProSubscriptionServerPrefs
import com.fersaiyan.cyanbridge.localmodels.readiness.LocalModelReadinessMonitor
import com.fersaiyan.cyanbridge.localmodels.remote.RemoteOpenAiPrefs
import com.fersaiyan.cyanbridge.localmodels.readiness.WeakPhoneNotice
import com.fersaiyan.cyanbridge.shared.diagnostics.DiagnosticEvents
import com.fersaiyan.cyanbridge.shared.diagnostics.DiagnosticSubsystem
import com.fersaiyan.cyanbridge.shared.localmodels.FreeCloudFallback
import com.fersaiyan.cyanbridge.shared.localmodels.FreeCloudLoadDeferral
import com.fersaiyan.cyanbridge.shared.prefs.AppPrefs
import com.fersaiyan.cyanbridge.shared.prefs.get
import com.fersaiyan.cyanbridge.shared.prefs.set
import com.fersaiyan.cyanbridge.shared.prefs.store
import com.fersaiyan.cyanbridge.shared.settings.AgentProviderType

/**
 * Free cloud questions (owner decision 2026-12-07, 2.6.1): without a usable local model and without a paid plan,
 * glasses voice and camera questions use the CyanBridge cloud (cheap router) on the relay's free daily allowance
 * (FreeCloudFallback.DAILY_FREE_QUESTIONS, counted by the server) instead of waiting or opening Gemini Live. A weak
 * phone whose user chose free cloud questions (WeakPhoneNotice, owner 2026-12-08) uses them too while they last.
 * Only glasses questions: in-app chat, meeting notes and transcription keep their routes.
 */
object FreeCloudRoute {
    private const val TAG = "FreeCloudRoute"

    fun active(context: Context): Boolean {
        if (ProSubscriptionPrefs.isActiveLocally(context)) return false
        if (RemoteOpenAiPrefs.isActive(context)) return false
        if (LocalAgentPrefs.getProviderType(context) == AgentProviderType.TASKER) return false
        return FreeCloudFallback.routes(
            readiness = LocalModelReadinessMonitor.current(context),
            weakPhoneChoice = WeakPhoneNotice.choice(context),
            limitReachedToday = limitReachedToday(context),
        )
    }

    /** The relay said today's free questions are used up (402 free_cloud_daily_limit) earlier this UTC day. */
    fun limitReachedToday(context: Context): Boolean =
        FreeCloudLoadDeferral.limitReachedOn(AppPrefs.Main.store(context)[AppPrefs.Main.freeCloudLimitDay], utcToday())

    /**
     * Free cloud questions chosen (weak-phone screen or Settings), today's not used up yet: nothing loads or warms the local
     * model for glasses questions (FreeCloudLoadDeferral, owner 2026-12-08). False for every other user.
     */
    fun loadDeferred(context: Context): Boolean = runCatching {
        FreeCloudLoadDeferral.defers(deferralInputs(context, limitReachedToday(context)))
    }.getOrDefault(false)

    private fun deferralInputs(context: Context, limitReachedToday: Boolean) = FreeCloudLoadDeferral.Inputs(
        choice = WeakPhoneNotice.choice(context),
        source = WeakPhoneNotice.choiceSource(context),
        limitReachedToday = limitReachedToday,
        readiness = LocalModelReadinessMonitor.current(context),
        proActive = ProSubscriptionPrefs.isActiveLocally(context),
        remoteOpenAiActive = RemoteOpenAiPrefs.isActive(context),
        taskerProvider = LocalAgentPrefs.getProviderType(context) == AgentProviderType.TASKER,
    )

    /**
     * The relay refused a free question: today's are used up. Returns true when this phone now answers with its own
     * model (a weak phone that chose free cloud questions and has one) instead of offering a download. When the load
     * was deferred until now (free cloud chosen (weak-phone screen or Settings)), the model is loaded and warmed at once.
     */
    fun onDailyLimit(context: Context): Boolean {
        val wasDeferred = runCatching { FreeCloudLoadDeferral.warmsOnDailyLimit(deferralInputs(context, limitReachedToday(context))) }
            .getOrDefault(false)
        AppPrefs.Main.store(context)[AppPrefs.Main.freeCloudLimitDay] = utcToday()
        val local = FreeCloudFallback.answersLocallyAfterLimit(LocalModelReadinessMonitor.current(context), WeakPhoneNotice.choice(context))
        DiagnosticEvents.info(
            DiagnosticSubsystem.QUESTION,
            "free cloud daily limit",
            mapOf("answers_locally" to local.toString(), "warms_now" to wasDeferred.toString()),
        )
        if (wasDeferred) {
            com.fersaiyan.cyanbridge.localmodels.residency.ModelResidency.post(
                com.fersaiyan.cyanbridge.localmodels.residency.ResidencyEvent.FreeCloudLimitReached,
            )
        }
        return local
    }

    private fun utcToday(): String = java.time.LocalDate.now(java.time.ZoneOffset.UTC).toString()

    /**
     * The relay account the free questions are counted on. Created on first use (the app registers lazily, as for
     * free Live); blocking network call, run it off the main thread. False when there is no account.
     */
    fun ensureAccount(context: Context): Boolean {
        if (ProSubscriptionServerPrefs.getApiToken(context).isNotBlank()) return true
        return ProSubscriptionRelayClient.fetchAccountInfo(context)
            .onFailure { Log.w(TAG, "No relay account for free cloud questions", it) }
            .isSuccess && ProSubscriptionServerPrefs.getApiToken(context).isNotBlank()
    }
}
