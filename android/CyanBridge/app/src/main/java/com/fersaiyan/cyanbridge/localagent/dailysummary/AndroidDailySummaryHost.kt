package com.fersaiyan.cyanbridge.localagent.dailysummary

import android.content.Context
import com.fersaiyan.cyanbridge.agent.LocalAgentPrefs as AutomationPrefs
import com.fersaiyan.cyanbridge.agent.ProSubscriptionAiPrefs
import com.fersaiyan.cyanbridge.ai.router.AiProviderPrefs
import com.fersaiyan.cyanbridge.ai.router.AiProviderType
import com.fersaiyan.cyanbridge.ai.router.BackgroundTextReply
import com.fersaiyan.cyanbridge.ai.router.CliRelayClient
import com.fersaiyan.cyanbridge.localagent.dailyfacts.DailyBulletsSettings
import com.fersaiyan.cyanbridge.localagent.dailyfacts.DailyFactsStorage
import com.fersaiyan.cyanbridge.localagent.memory.LocalAgentMemoryStore
import com.fersaiyan.cyanbridge.localmodels.provider.LocalModelRequestPriority
import com.fersaiyan.cyanbridge.localmodels.provider.LocalModelsProvider
import com.fersaiyan.cyanbridge.notes.NightlyEnrichmentDeferredException
import com.fersaiyan.cyanbridge.shared.ai.VoiceQueryDetails
import com.fersaiyan.cyanbridge.shared.settings.AgentProviderType
import java.io.File
import java.security.MessageDigest

/** The shared [DailySummaryEngine] over the vault-backed memory files, the Local Models provider and the Pro relay. */
object DailySummaryGenerator {
    fun engine(context: Context) = DailySummaryEngine(AndroidDailySummaryHost(context.applicationContext ?: context)) { text ->
        MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
    }

    fun providerHint(context: Context): String = AndroidDailySummaryHost(context).providerHint()

    suspend fun generateAndStore(
        context: Context,
        date: String,
        onBulletProgress: ((DailySummaryEngine.BulletProgress) -> Unit)? = null,
        shouldContinue: () -> Boolean = { true },
    ): Result<File> = engine(context)
        .generateAndStore(date, onBulletProgress, shouldContinue)
        .map { memoryFile(context, it) }
        .recoverCatching { throw if (it is DailySummaryDeferredException) NightlyEnrichmentDeferredException() else it }
}

private fun memoryFile(context: Context, path: String) = File(LocalAgentMemoryStore.userFactsFile(context).parentFile, path)

private class AndroidDailySummaryHost(private val context: Context) : DailySummaryHost {
    private val localModelsProvider = LocalModelsProvider()

    override val usesLocalProvider: Boolean
        get() = AutomationPrefs.getProviderType(context) == AgentProviderType.LOCAL_AGENT

    override fun providerHint(): String = when (AutomationPrefs.getProviderType(context)) {
        AgentProviderType.LOCAL_AGENT -> "local_models"
        AgentProviderType.PRO_SUBSCRIPTION -> "cli_relay"
        AgentProviderType.TASKER ->
            if (AiProviderPrefs.getProvider(context) == AiProviderType.LOCAL_MODELS) "local_models" else "cli_relay"
    }

    override fun route() = BackgroundTextReply.route(context)

    override fun ensureSeedFiles() = LocalAgentMemoryStore.ensureSeedFiles(context)

    override fun exists(path: String) = memoryFile(context, path).exists()

    override fun read(path: String) = LocalAgentMemoryStore.readText(memoryFile(context, path))

    override fun write(path: String, text: String) = LocalAgentMemoryStore.writeText(memoryFile(context, path), text)

    override fun readScreenCaptureLines(date: String, maxLines: Int) =
        LocalAgentMemoryStore.readScreenCaptureLines(context, date, maxLines)

    override fun appendDraftFacts(date: String, facts: List<String>) = DailyFactsStorage.appendDraft(context, date, facts)

    override fun bulletPrompt() = DailyBulletsSettings.getBulletPrompt(context)

    override fun maxTokensPerBullet() = DailyBulletsSettings.getMaxTokensPerBullet(context)

    override suspend fun localReply(prompt: String, maxTokens: Int?, onToken: (String) -> Unit): String {
        val messages = listOf(mapOf("role" to "User", "content" to prompt))
        return if (maxTokens == null) {
            localModelsProvider.streamChat(
                context = context,
                messages = messages,
                onToken = onToken,
                requestPriority = LocalModelRequestPriority.LOW,
            )
        } else {
            localModelsProvider.streamChat(
                context = context,
                messages = messages,
                requestPriority = LocalModelRequestPriority.LOW,
                maxTokens = maxTokens,
            )
        }
    }

    override suspend fun cloudReply(prompt: String): Result<VoiceQueryDetails> = CliRelayClient.voiceQueryDetailed(
        context = context,
        prompt = prompt,
        modelOverride = ProSubscriptionAiPrefs.getTasksModel(context).trim().takeIf { it.isNotBlank() },
    )
}
