package com.fersaiyan.cyanbridge.ai.router

import android.content.Context
import com.fersaiyan.cyanbridge.agent.ProSubscriptionVerifier
import com.fersaiyan.cyanbridge.localmodels.readiness.LocalModelReadinessMonitor
import com.fersaiyan.cyanbridge.localmodels.remote.RemoteOpenAiPrefs
import com.fersaiyan.cyanbridge.localmodels.settings.LocalModelRuntime
import com.fersaiyan.cyanbridge.localmodels.settings.LocalModelSettingsRepository
import com.fersaiyan.cyanbridge.localmodels.storage.LocalModelProjectorStore
import com.fersaiyan.cyanbridge.localmodels.storage.LocalModelStorageRepository
import com.fersaiyan.cyanbridge.shared.ai.GlassesAssistantRoute
import com.fersaiyan.cyanbridge.shared.localmodels.LocalModelReadiness
import com.fersaiyan.cyanbridge.shared.localmodels.LocalModelReadinessCues
import java.util.Locale

enum class AssistantTestKind {
    VOICE,
    IMAGE,
}

enum class AssistantSetupDestination {
    LOCAL_MODELS,
    PRO_SUBSCRIPTION,
}

data class AssistantSetupIssue(
    val title: String,
    val message: String,
    val actionLabel: String,
    val destination: AssistantSetupDestination,
    /** The local model is not ready ([LocalModelReadiness]); null for other setup problems. */
    val readiness: LocalModelReadiness? = null,
    /** The installed local model cannot answer photo questions. */
    val noPhotoModel: Boolean = false,
) {
    /** What the glasses say instead of answering (the question waits; it does not go to Gemini Live). */
    fun spokenCue(languageTag: String): String? = when {
        readiness != null -> LocalModelReadinessCues.spoken(readiness, languageTag)
        noPhotoModel -> LocalModelReadinessCues.noPhotoModel(languageTag)
        else -> null
    }
}

object AssistantTestReadiness {
    /** Fast metadata-only preflight. Model loading and warmup remain first-use operations. */
    fun blockingIssue(
        context: Context,
        route: GlassesAssistantRoute,
        kind: AssistantTestKind,
    ): AssistantSetupIssue? = when (route) {
        GlassesAssistantRoute.LOCAL -> localIssue(context, kind)
        GlassesAssistantRoute.PRO -> proIssue(context)
        GlassesAssistantRoute.PHONE_ASSISTANT,
        GlassesAssistantRoute.TASKER_EXTERNAL_UI -> null
    }

    /**
     * The local model must be [LocalModelReadiness.Ready]: while it downloads, is checked or prepared, failed or is
     * missing, questions wait (no fallback to Gemini Live, owner decision for 2.6.0). Photo questions also need a
     * Gemma LiteRT model or a GGUF with its projector.
     */
    private fun localIssue(context: Context, kind: AssistantTestKind): AssistantSetupIssue? {
        if (RemoteOpenAiPrefs.isActive(context)) return null

        readinessIssue(LocalModelReadinessMonitor.current(context))?.let { return it }
        val selected = LocalModelStorageRepository.resolveSelectedModel(context)
            ?: return readinessIssue(LocalModelReadiness.NotSelected)
        if (kind == AssistantTestKind.VOICE) return null

        val settings = LocalModelSettingsRepository.getForModel(context, selected.id)
        // A GGUF with its projector (mmproj) answers photos through llama.cpp, as LocalModelsProvider sends them.
        if (settings.modelRuntime == LocalModelRuntime.LLAMA_CPP && LocalModelProjectorStore.get(context, selected) != null) {
            return null
        }
        if (settings.modelRuntime != LocalModelRuntime.LITERT) {
            return AssistantSetupIssue(
                title = "Configure local image AI",
                message = "AI image questions require Local Runtime = LiteRT. Open Local Models and change the selected model's runtime.",
                actionLabel = "Open Local Models",
                destination = AssistantSetupDestination.LOCAL_MODELS,
                noPhotoModel = true,
            )
        }
        val modelHint = "${selected.displayName} ${selected.catalogId.orEmpty()} ${selected.fileName}"
            .lowercase(Locale.US)
        if (!modelHint.contains("gemma")) {
            return AssistantSetupIssue(
                title = "Select an image-capable model",
                message = "Choose a Gemma LiteRT model for local AI image questions. Other local models can still answer voice questions.",
                actionLabel = "Open Local Models",
                destination = AssistantSetupDestination.LOCAL_MODELS,
                noPhotoModel = true,
            )
        }
        return null
    }

    private fun readinessIssue(readiness: LocalModelReadiness): AssistantSetupIssue? = when (readiness) {
        LocalModelReadiness.Ready -> null
        LocalModelReadiness.NotSelected -> AssistantSetupIssue(
            title = "Set up Local Models",
            message = "Download or import a local model and select it before testing AI questions. The model is loaded only when you start a question, not during this check.",
            actionLabel = "Open Local Models",
            destination = AssistantSetupDestination.LOCAL_MODELS,
            readiness = readiness,
        )
        is LocalModelReadiness.Downloading -> AssistantSetupIssue(
            title = "Local model downloading",
            message = "Your local AI model is still downloading" +
                (readiness.percent?.let { " ($it%)" } ?: "") + ". Questions work once it is ready; try again in a few minutes.",
            actionLabel = "Open Local Models",
            destination = AssistantSetupDestination.LOCAL_MODELS,
            readiness = readiness,
        )
        LocalModelReadiness.Verifying, LocalModelReadiness.Preparing -> AssistantSetupIssue(
            title = "Local model almost ready",
            message = "Your local AI model is being checked and prepared for this phone. Try again in a minute or two.",
            actionLabel = "Open Local Models",
            destination = AssistantSetupDestination.LOCAL_MODELS,
            readiness = readiness,
        )
        is LocalModelReadiness.Failed -> AssistantSetupIssue(
            title = "Local model download didn't finish",
            message = "The local AI model download didn't finish (${readiness.reason}). Open Local Models to download it again.",
            actionLabel = "Open Local Models",
            destination = AssistantSetupDestination.LOCAL_MODELS,
            readiness = readiness,
        )
        LocalModelReadiness.Unsupported -> AssistantSetupIssue(
            title = "On-device AI not available",
            message = "This phone can't run on-device AI models. Glasses questions get " +
                "${com.fersaiyan.cyanbridge.shared.localmodels.FreeCloudFallback.DAILY_FREE_QUESTIONS} free cloud answers a day; " +
                "the free trial or CyanBridge Pro removes the limit.",
            actionLabel = "View Pro plans",
            destination = AssistantSetupDestination.PRO_SUBSCRIPTION,
            readiness = readiness,
        )
    }

    /**
     * The route is PRO only with an active plan (GlassesAssistantRoutingPolicy); without one questions answer locally,
     * never through free Gemini Live. This only catches a plan that lapsed between the route check and now.
     */
    private fun proIssue(context: Context): AssistantSetupIssue? {
        if (ProSubscriptionVerifier.localStatus(context).active) return null
        // No usable local model and no plan: the relay's free daily cloud questions (it says when they run out).
        if (FreeCloudRoute.active(context)) return null
        return AssistantSetupIssue(
            title = "Pro subscription required",
            message = "The selected Pro provider has no active subscription. Choose Local Models instead or activate a Pro plan.",
            actionLabel = "View Pro plans",
            destination = AssistantSetupDestination.PRO_SUBSCRIPTION,
        )
    }
}
