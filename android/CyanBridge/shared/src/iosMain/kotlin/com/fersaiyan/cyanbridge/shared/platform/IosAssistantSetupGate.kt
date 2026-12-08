package com.fersaiyan.cyanbridge.shared.platform

import com.fersaiyan.cyanbridge.shared.localmodels.LocalModelReadiness
import com.fersaiyan.cyanbridge.shared.localmodels.LocalModelReadinessCues

/** What a glasses question asks for (Android: AssistantTestKind). */
internal enum class IosQuestionKind { VOICE, IMAGE }

/** Android's AssistantSetupIssue: the dialog text, and what the glasses say instead of answering. */
internal data class IosAssistantSetupIssue(
    val title: String,
    val message: String,
    /** The dialog's action, which opens Local Models; null when there is nothing to open on iOS (only OK). */
    val actionLabel: String?,
    /** The local model is not ready; null for other setup problems. */
    val readiness: LocalModelReadiness? = null,
    /** The installed local model cannot answer photo questions. */
    val noPhotoModel: Boolean = false,
) {
    /** What the glasses say instead of answering (the question waits; it does not go to the cloud or Gemini Live). */
    fun spokenCue(languageTag: String): String? = when {
        readiness != null -> LocalModelReadinessCues.spoken(readiness, languageTag)
        noPhotoModel -> LocalModelReadinessCues.noPhotoModel(languageTag)
        else -> null
    }
}

/**
 * Android 2.6.0 AssistantTestReadiness + GlassesQuestions.announceSetupIssue on iOS. Pro answers only with an active
 * plan (IosProRouting, as GlassesAssistantRoutingPolicy.resolve with proActive); every other question is the Local
 * route, which needs a custom server or a [LocalModelReadiness.Ready] on-device model. While the model downloads, is
 * checked, failed or is missing, glasses questions use free cloud (2.6.1, [IosFreeCloud]); the cue below is left for
 * a model being prepared, or a photo question to a model that can't see. Photo questions also need a model that sees images.
 */
internal object IosAssistantSetupGate {
    private const val TAG = "AssistantSetupGate"

    fun blockingIssue(kind: IosQuestionKind): IosAssistantSetupIssue? {
        if (IosProRouting.isActive) return null
        if (IosRemoteModelSettings.isActive) return null
        // 2.6.1 free cloud: no usable on-device model and no plan -> the relay's free daily questions answer (IosFreeCloud).
        if (IosFreeCloud.isActive) return null
        readinessIssue(IosLocalModelReadiness.current())?.let { return it }
        if (!IosLocalModels.isActive) return readinessIssue(LocalModelReadiness.NotSelected)
        if (kind == IosQuestionKind.VOICE || IosLocalModels.selectedSeesPhotos) return null
        return IosAssistantSetupIssue(
            title = "Select an image-capable model",
            message = "Choose a Gemma LiteRT model for local AI image questions. Other local models can still answer voice questions.",
            actionLabel = "Open Local Models",
            noPhotoModel = true,
        )
    }

    /**
     * A glasses question (wake word, AI button, glasses photo): when it cannot run, says why on the glasses (the speech
     * route iOS allows in the background too) and returns true.
     */
    suspend fun announceIfBlocked(kind: IosQuestionKind, source: String): Boolean {
        val issue = blockingIssue(kind) ?: return false
        announce(issue, kind, source)
        return true
    }

    /**
     * The dashboard's Test voice / Test image: Android shows the setup dialog and the glasses say the cue. Returns true
     * when the question is blocked; [launch] runs the suspending part.
     */
    fun showIfBlocked(kind: IosQuestionKind, launch: (suspend () -> Unit) -> Unit): Boolean {
        val issue = blockingIssue(kind) ?: return false
        launch {
            announce(issue, kind, "test button")
            val action = issue.actionLabel
            val open = if (action == null) {
                IosMediaPlatform.confirm(title = issue.title, message = issue.message, confirmTitle = "OK", cancelTitle = "Not now")
                false
            } else {
                IosMediaPlatform.confirm(title = issue.title, message = issue.message, confirmTitle = action, cancelTitle = "Not now")
            }
            if (open) IosLocalModels.open()
        }
        return true
    }

    private suspend fun announce(issue: IosAssistantSetupIssue, kind: IosQuestionKind, source: String) {
        PlatformLogger.i(TAG, "Question blocked ($source, $kind): ${issue.readiness ?: issue.title}; telling the glasses")
        val cue = issue.spokenCue(platformLanguageTag()) ?: return
        PlatformLogger.i(TAG, "Setup cue: $cue")
        IosChatPlatform.useSpeechPlaybackRoute()
        IosChatPlatform.speak(cue)
        IosChatPlatform.releaseAudioSession()
    }

    private fun readinessIssue(readiness: LocalModelReadiness): IosAssistantSetupIssue? = when (readiness) {
        LocalModelReadiness.Ready -> null
        LocalModelReadiness.NotSelected -> IosAssistantSetupIssue(
            title = "Set up Local Models",
            message = "Download or import a local model and select it before testing AI questions. The model is loaded only when you start a question, not during this check.",
            actionLabel = "Open Local Models",
            readiness = readiness,
        )
        is LocalModelReadiness.Downloading -> IosAssistantSetupIssue(
            title = "Local model downloading",
            message = "Your local AI model is still downloading" +
                (readiness.percent?.let { " ($it%)" } ?: "") + ". Questions work once it is ready; try again in a few minutes.",
            actionLabel = "Open Local Models",
            readiness = readiness,
        )
        LocalModelReadiness.Verifying, LocalModelReadiness.Preparing -> IosAssistantSetupIssue(
            title = "Local model almost ready",
            message = "Your local AI model is being checked and prepared for this phone. Try again in a minute or two.",
            actionLabel = "Open Local Models",
            readiness = readiness,
        )
        is LocalModelReadiness.Failed -> IosAssistantSetupIssue(
            title = "Local model download didn't finish",
            message = "The local AI model download didn't finish (${readiness.reason}). Open Local Models to download it again.",
            actionLabel = "Open Local Models",
            readiness = readiness,
        )
        // Android's action opens the Pro plans; iOS shows them in Settings ▸ Subscription.
        LocalModelReadiness.Unsupported -> IosAssistantSetupIssue(
            title = "On-device AI not available",
            message = "This phone can't run on-device AI models. Cloud answers need CyanBridge Pro (Settings ▸ Subscription). " +
                "You can still start Gemini Live from the Glasses screen.",
            actionLabel = null,
            readiness = readiness,
        )
    }
}
