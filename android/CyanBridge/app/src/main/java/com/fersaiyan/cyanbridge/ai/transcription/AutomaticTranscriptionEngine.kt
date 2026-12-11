package com.fersaiyan.cyanbridge.ai.transcription

import android.content.Context
import com.fersaiyan.cyanbridge.agent.ProSubscriptionAiPrefs
import com.fersaiyan.cyanbridge.ai.router.MediaInferenceRoutingPolicy
import com.fersaiyan.cyanbridge.ai.transcription.parakeet.ParakeetTranscriptionProvider
import com.fersaiyan.cyanbridge.ai.transcription.retry.RetryPolicy
import com.fersaiyan.cyanbridge.shared.settings.AgentProviderType

data class AutomaticTranscriptionSelection(
    val route: AgentProviderType,
    val provider: TranscriptionProvider,
    val chunker: AudioChunker,
    val chunkDurationSec: Long = 45L,
)

object AutomaticTranscriptionEngine {
    fun select(context: Context): AutomaticTranscriptionSelection {
        val route = MediaInferenceRoutingPolicy.resolve(context)
        val cloud: TranscriptionProvider? = when (route) {
            AgentProviderType.LOCAL_AGENT -> null
            AgentProviderType.PRO_SUBSCRIPTION -> RelayAudioTranscriptionProvider(
                context = context,
                modelOverride = ProSubscriptionAiPrefs.getQuestionsModel(context),
                name = "pro_audio",
            )
            AgentProviderType.TASKER -> RelayAudioTranscriptionProvider(context)
        }
        // Parakeet-TDT v3 for its 25 languages: on Local once its files are installed (it starts their download), the
        // Gemma transcription otherwise; on Pro/Tasker only when its files are already here, the relay otherwise.
        val parakeet = ParakeetTranscriptionProvider.forRoute(
            context, route, local = { LocalMultimodalTranscriptionProvider(context) }, cloud = { cloud!! },
        )
        val provider = parakeet ?: cloud ?: LocalMultimodalTranscriptionProvider(context)
        return AutomaticTranscriptionSelection(
            route = route,
            provider = RetryingTranscriptionProvider(provider, RetryPolicy(maxAttempts = 1)),
            chunker = Mp4AudioChunker(context),
            // Parakeet runs its own 5 s windows, so long chunks only mean fewer seams; the Gemma path keeps 45 s chunks.
            chunkDurationSec = if (parakeet?.willUseParakeet(null) == true) 300L else 45L,
        )
    }
}
