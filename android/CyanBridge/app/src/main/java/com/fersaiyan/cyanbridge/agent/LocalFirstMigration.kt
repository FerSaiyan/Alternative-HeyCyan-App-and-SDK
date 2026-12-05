package com.fersaiyan.cyanbridge.agent

import android.content.Context
import android.util.Log
import com.fersaiyan.cyanbridge.ai.router.AiProviderPrefs
import com.fersaiyan.cyanbridge.ai.router.AiProviderType
import com.fersaiyan.cyanbridge.localmodels.readiness.LocalModelReadinessMonitor
import com.fersaiyan.cyanbridge.shared.prefs.AgentPrefs
import com.fersaiyan.cyanbridge.shared.prefs.AppPrefs
import com.fersaiyan.cyanbridge.shared.prefs.get
import com.fersaiyan.cyanbridge.shared.prefs.set
import com.fersaiyan.cyanbridge.shared.settings.AgentProviderType

/**
 * 2.6.0 "local first, Live on request", run once at app start (owner-approved). Before 2.6.0 a saved Pro choice
 * without an active plan meant free Gemini Live for every glasses question; now questions answer on the phone and
 * Live starts only when asked for. Such a choice (also the legacy "API_MODELS") becomes Local Models. Pro users keep
 * Pro and their Live mode.
 *
 * The same step marks models installed before 2.6.0 as prepared (LocalModelReadinessMonitor), so questions don't wait
 * for their preparation after the update.
 *
 * Side effect: nightly notes, the daily summary and meeting notes follow the provider, so they move from the Pro
 * relay (which needed a plan anyway) to the local model.
 */
object LocalFirstMigration {
    private const val TAG = "LocalFirstMigration"

    fun runOnce(context: Context) {
        if (AppPrefs.Main.localFirstMigrationDone[context]) return
        runCatching { migrateProWithoutPlan(context) }
            .onFailure { Log.w(TAG, "Provider migration failed", it) }
        // Models installed before 2.6.0 count as prepared: after this update they refresh in the background.
        runCatching { LocalModelReadinessMonitor.markInstalledModelsAsPreparedBefore(context) }
            .onFailure { Log.w(TAG, "Preparation markers not set", it) }
        AppPrefs.Main.localFirstMigrationDone[context] = true
    }

    /** True when the saved provider was changed. */
    internal fun migrateProWithoutPlan(context: Context): Boolean {
        val stored = AgentPrefs.LocalAgent.providerType[context]?.trim()?.uppercase()
        val savedPro = stored == AgentProviderType.PRO_SUBSCRIPTION.name || stored == "API_MODELS"
        if (!savedPro || ProSubscriptionPrefs.isActiveLocally(context)) return false
        LocalAgentPrefs.setProviderType(context, AgentProviderType.LOCAL_AGENT)
        AiProviderPrefs.setProvider(context, AiProviderType.LOCAL_MODELS)
        Log.i(TAG, "Saved provider $stored without an active Pro plan -> LOCAL_AGENT")
        return true
    }
}
