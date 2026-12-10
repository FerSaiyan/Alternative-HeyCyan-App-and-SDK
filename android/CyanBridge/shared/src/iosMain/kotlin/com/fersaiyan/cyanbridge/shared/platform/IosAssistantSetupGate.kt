package com.fersaiyan.cyanbridge.shared.platform

import com.fersaiyan.cyanbridge.shared.localmodels.LocalModelReadiness
import com.fersaiyan.cyanbridge.shared.localmodels.LocalModelReadinessCues
import com.fersaiyan.cyanbridge.shared.generated.resources.*
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.getString

/** What a glasses question asks for (Android: AssistantTestKind). */
internal enum class IosQuestionKind { VOICE, IMAGE }

/** Android's AssistantSetupIssue: the dialog text (app-language resources), and what the glasses say instead of answering. */
internal data class IosAssistantSetupIssue(
    val title: StringResource,
    val message: StringResource,
    /** The dialog's action, which opens Local Models; null when there is nothing to open on iOS (only OK). */
    val actionLabel: StringResource?,
    /** The local model is not ready; null for other setup problems. */
    val readiness: LocalModelReadiness? = null,
    /** Values for the placeholders in [message]. */
    val messageArgs: List<Any> = emptyList(),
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
            title = Res.string.i18n_ios_setup_image_model_title,
            message = Res.string.i18n_ios_setup_image_model_message,
            actionLabel = Res.string.i18n_ios_setup_open_local_models,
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
            val title = getString(issue.title)
            val message = getString(issue.message, *issue.messageArgs.toTypedArray())
            val notNow = getString(Res.string.i18n_ios_setup_not_now)
            val open = if (action == null) {
                IosMediaPlatform.confirm(title = title, message = message, confirmTitle = getString(Res.string.i18n_ios_app_ok), cancelTitle = notNow)
                false
            } else {
                IosMediaPlatform.confirm(title = title, message = message, confirmTitle = getString(action), cancelTitle = notNow)
            }
            if (open) IosLocalModels.open()
        }
        return true
    }

    private suspend fun announce(issue: IosAssistantSetupIssue, kind: IosQuestionKind, source: String) {
        PlatformLogger.i(TAG, "Question blocked ($source, $kind): ${issue.readiness ?: issue.title.key}; telling the glasses")
        val cue = issue.spokenCue(platformLanguageTag()) ?: return
        PlatformLogger.i(TAG, "Setup cue: $cue")
        IosChatPlatform.useSpeechPlaybackRoute()
        IosChatPlatform.speak(cue)
        IosChatPlatform.releaseAudioSession()
    }

    private fun readinessIssue(readiness: LocalModelReadiness): IosAssistantSetupIssue? = when (readiness) {
        LocalModelReadiness.Ready -> null
        LocalModelReadiness.NotSelected -> IosAssistantSetupIssue(
            title = Res.string.i18n_ios_setup_local_models_title,
            message = Res.string.i18n_ios_setup_local_models_message,
            actionLabel = Res.string.i18n_ios_setup_open_local_models,
            readiness = readiness,
        )
        is LocalModelReadiness.Downloading -> IosAssistantSetupIssue(
            title = Res.string.i18n_ios_setup_downloading_title,
            message = if (readiness.percent != null) {
                Res.string.i18n_ios_setup_downloading_percent_message
            } else {
                Res.string.i18n_ios_setup_downloading_message
            },
            actionLabel = Res.string.i18n_ios_setup_open_local_models,
            readiness = readiness,
            messageArgs = listOfNotNull(readiness.percent),
        )
        LocalModelReadiness.Verifying, LocalModelReadiness.Preparing -> IosAssistantSetupIssue(
            title = Res.string.i18n_ios_setup_almost_ready_title,
            message = Res.string.i18n_ios_setup_almost_ready_message,
            actionLabel = Res.string.i18n_ios_setup_open_local_models,
            readiness = readiness,
        )
        is LocalModelReadiness.Failed -> IosAssistantSetupIssue(
            title = Res.string.i18n_ios_setup_download_failed_title,
            message = Res.string.i18n_ios_setup_download_failed_message,
            actionLabel = Res.string.i18n_ios_setup_open_local_models,
            readiness = readiness,
            messageArgs = listOf(readiness.reason),
        )
        // Android's action opens the Pro plans; iOS shows them in Settings ▸ Subscription.
        LocalModelReadiness.Unsupported -> IosAssistantSetupIssue(
            title = Res.string.i18n_ios_setup_unsupported_title,
            message = Res.string.i18n_ios_setup_unsupported_message,
            actionLabel = null,
            readiness = readiness,
        )
    }
}
