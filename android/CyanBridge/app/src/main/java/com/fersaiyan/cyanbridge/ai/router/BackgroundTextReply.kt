package com.fersaiyan.cyanbridge.ai.router

import android.content.Context
import com.fersaiyan.cyanbridge.agent.LocalAgentPrefs as AutomationPrefs
import com.fersaiyan.cyanbridge.agent.ProSubscriptionAiPrefs
import com.fersaiyan.cyanbridge.agent.ProSubscriptionPrefs
import com.fersaiyan.cyanbridge.agent.ProSubscriptionServerPrefs
import com.fersaiyan.cyanbridge.localmodels.provider.LocalModelRequestPriority
import com.fersaiyan.cyanbridge.localmodels.provider.LocalModelsProvider
import com.fersaiyan.cyanbridge.localmodels.readiness.LocalModelReadinessMonitor
import com.fersaiyan.cyanbridge.network.InternetRoute
import com.fersaiyan.cyanbridge.shared.ai.AiProviderRouting
import com.fersaiyan.cyanbridge.shared.ai.BackgroundTextModel
import com.fersaiyan.cyanbridge.shared.ai.BackgroundTextRoute
import com.fersaiyan.cyanbridge.shared.ai.BackgroundTextRouting
import com.fersaiyan.cyanbridge.shared.ai.DEFAULT_RELAY_URL
import com.fersaiyan.cyanbridge.shared.localmodels.LocalModelReadiness
import com.fersaiyan.cyanbridge.shared.settings.AgentProviderType

/**
 * App-internal prompts (chat memory extraction, daily summary, daily review) on the provider chosen for chat
 * answers ([BackgroundTextRouting]), unlike [AiAssistantRouter.textReply], which follows the Tasker backend setting.
 * A local model runs only when ready; the cloud only with an active plan and an account token (or the user's own
 * relay) while online. Failures are typed: no localized relay error text, no free-cloud offer, nothing shown.
 */
object BackgroundTextReply {
    private val localModelsProvider = LocalModelsProvider()

    fun route(context: Context): BackgroundTextRoute = BackgroundTextRouting.resolve(
        provider = AutomationPrefs.getProviderType(context),
        taskerBackend = { AiProviderPrefs.getProvider(context) },
        localReady = { LocalModelReadinessMonitor.current(context) == LocalModelReadiness.Ready },
        cloudAllowed = { cloudAllowed(context) },
    )

    /** The chat is answered on the phone (the Local provider, or Tasker set to local models), ready or not. */
    fun chatUsesLocalModels(context: Context): Boolean =
        AiProviderRouting.chatBackend(AutomationPrefs.getProviderType(context)) { AiProviderPrefs.getProvider(context) } ==
            AiProviderType.LOCAL_MODELS

    /** Signed in with an active plan, or a self-hosted relay; and a network. */
    fun cloudAllowed(context: Context): Boolean {
        val ownRelay = AiProviderPrefs.getRelayBaseUrl(context) != DEFAULT_RELAY_URL
        val signedInWithPlan = ProSubscriptionPrefs.isActiveLocally(context) &&
            ProSubscriptionServerPrefs.getApiToken(context).isNotBlank()
        return (ownRelay || signedInWithPlan) && InternetRoute.network(context) != null
    }

    suspend fun reply(
        context: Context,
        prompt: String,
        /** LOW for work that runs behind the user's back, so glasses questions and the chat go first. */
        priority: LocalModelRequestPriority = LocalModelRequestPriority.LOW,
        /** Local chat content (queued turns): skipped unless the local model answers, never sent to the cloud. */
        localOnly: Boolean = false,
    ): Result<String> = BackgroundTextModel(
        route = { route(context).let { if (localOnly && it != BackgroundTextRoute.LOCAL) BackgroundTextRoute.SKIP else it } },
        local = {
            localModelsProvider.streamChat(
                context = context,
                messages = listOf(mapOf("role" to "User", "content" to it)),
                requestPriority = priority,
            )
        },
        cloud = { CliRelayClient.voiceQuery(context, it, modelOverride = tasksModel(context)) },
    ).reply(prompt)

    /** The Pro Tasks model when Pro answers the chat; the relay's default for a Tasker relay. */
    fun tasksModel(context: Context): String? =
        if (AutomationPrefs.getProviderType(context) == AgentProviderType.PRO_SUBSCRIPTION) {
            ProSubscriptionAiPrefs.getTasksModel(context).trim().takeIf { it.isNotBlank() }
        } else {
            null
        }
}
