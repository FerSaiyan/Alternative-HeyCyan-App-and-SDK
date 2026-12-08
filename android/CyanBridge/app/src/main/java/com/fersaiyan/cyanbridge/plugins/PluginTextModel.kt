package com.fersaiyan.cyanbridge.plugins

import android.content.Context
import com.fersaiyan.cyanbridge.ai.router.CliRelayClient
import com.fersaiyan.cyanbridge.ai.router.MediaInferenceRoutingPolicy
import com.fersaiyan.cyanbridge.localmodels.provider.LocalModelRequestPriority
import com.fersaiyan.cyanbridge.localmodels.provider.LocalModelsProvider
import com.fersaiyan.cyanbridge.shared.settings.AgentProviderType

/**
 * One text turn for a plugin (Hands-Free Translator, Live Caption Relay translation) on the model the user chose,
 * like Meeting Spark Notes (MediaInferenceRoutingPolicy): the local model with Local Models, else the relay with the
 * plugin's own model picker ([cloudModelId], Pro). Run it inside [PluginTurns] (paused during glasses questions).
 */
internal object PluginTextModel {
    suspend fun complete(
        context: Context,
        chatIdPrefix: String,
        prompt: String,
        cloudModelId: String?,
        maxTokens: Int = 256,
    ): Result<String> = runCatching {
        when (MediaInferenceRoutingPolicy.resolve(context)) {
            AgentProviderType.LOCAL_AGENT -> {
                // Glasses questions first: callers run this in PluginTurns, which waits while a question holds the
                // plugins and stops this turn (by its own request tag) when one starts.
                LocalModelsProvider().streamChat(
                    context = context,
                    messages = listOf(mapOf("role" to "user", "content" to prompt)),
                    // Live speech: ahead of background work such as meeting notes.
                    requestPriority = LocalModelRequestPriority.HIGH,
                    maxTokens = maxTokens,
                    // The plugin's own instruction only (translate this caption / speech), not the assistant's
                    // "answer the user's request" system turn.
                    assistantSystemPrompt = false,
                )
            }
            AgentProviderType.PRO_SUBSCRIPTION -> CliRelayClient.chat(
                context = context,
                chatId = "${chatIdPrefix}_${System.currentTimeMillis()}",
                prompt = prompt,
                messages = listOf(mapOf("role" to "user", "content" to prompt)),
                modelOverride = cloudModelId?.takeIf { it.isNotBlank() },
            ).getOrThrow()
            AgentProviderType.TASKER -> CliRelayClient.chat(
                context = context,
                chatId = "${chatIdPrefix}_${System.currentTimeMillis()}",
                prompt = prompt,
                messages = listOf(mapOf("role" to "user", "content" to prompt)),
            ).getOrThrow()
        }.trim().also { check(it.isNotBlank()) { "The model returned nothing" } }
    }.onFailure { if (it is kotlin.coroutines.cancellation.CancellationException) throw it }
}
