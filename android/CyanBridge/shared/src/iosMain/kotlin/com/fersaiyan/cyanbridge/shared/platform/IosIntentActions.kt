package com.fersaiyan.cyanbridge.shared.platform

import com.fersaiyan.cyanbridge.shared.generated.resources.Res
import com.fersaiyan.cyanbridge.shared.generated.resources.ios_voice_intent_live_unavailable
import com.fersaiyan.cyanbridge.shared.generated.resources.ios_voice_intent_not_open
import com.fersaiyan.cyanbridge.shared.generated.resources.ios_voice_intent_no_camera
import com.fersaiyan.cyanbridge.shared.generated.resources.ios_voice_intent_setup
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.jetbrains.compose.resources.getString

/** What Siri, Shortcuts and the Action button can ask the app to do; the app controller registers it. */
internal class IosAssistantActions(
    /** The dashboard's Test voice. */
    val askByVoice: () -> Unit,
    /** The dashboard's Test image: a glasses photo, then the question about it (silence describes it). */
    val askAboutView: () -> Unit,
    val canTakePhoto: () -> Boolean,
    /** False when Live cannot start now. */
    val startLive: () -> Boolean,
    /** Ends the running question. */
    val stopQuestion: () -> Unit,
)

/**
 * The app's App Intents (CyanBridgeIntents.swift). An intent can come before the app is ready: it waits a moment, and
 * every path ends in [run]'s onResult with "" (started) or the sentence that says why it could not run.
 */
object IosIntentActions {
    const val ASK = "ask"
    const val LOOK = "look"
    const val LIVE = "live"
    const val STOP = "stop"

    private const val TAG = "AppIntents"
    private const val READY_WAIT_MS = 6_000L

    /** Siri or the Shortcuts banner still holds the audio session when the app comes to the front. */
    private const val AUDIO_SETTLE_MS = 600L

    private val scope = MainScope()
    private var actions: IosAssistantActions? = null

    internal fun register(actions: IosAssistantActions) {
        this.actions = actions
    }

    fun run(action: String, onResult: (String) -> Unit) {
        scope.launch {
            val problem = try {
                perform(action)
            } catch (failure: Exception) {
                failure.message ?: failure::class.simpleName.orEmpty()
            }
            PlatformLogger.i(TAG, "App Intent $action: ${problem.ifEmpty { "started" }} (${IosBackgroundExecution.describe()})")
            onResult(problem)
        }
    }

    /**
     * "Set my ride" from the user's own automation: a ride app's notification or a picture of its screen. It runs without
     * opening the app, also with the phone locked. What holds no ride changes nothing and is no error, since every
     * notification of the ride app comes here; a running Walking Aid says the car it now looks for.
     */
    fun setRide(title: String?, subtitle: String?, message: String?, picture: platform.Foundation.NSData?, onDone: () -> Unit) {
        scope.launch {
            try {
                val taken = IosWalkingAidRide.fromShortcut(listOfNotNull(title, subtitle, message))
                if (!taken && picture != null) IosWalkingAidRide.fromScreenshot(picture)
            } catch (failure: Exception) {
                PlatformLogger.w(TAG, "Set my ride failed: ${failure::class.simpleName}")
            }
            onDone()
        }
    }

    private suspend fun perform(action: String): String {
        if (action == STOP) return stop()
        // Finishes setup first: the microphone, the glasses and the AI are chosen there.
        if (!iosOnboardingFlow().isCompleted) return getString(Res.string.ios_voice_intent_setup)
        if (actions == null) IosAppHost.startWithoutView("App Intent $action")
        val ready = withTimeoutOrNull(READY_WAIT_MS) {
            // iOS lets only an app in front start the iPhone or call microphone; the intent opens the app.
            while (actions == null || (IosBackgroundExecution.isInBackground && !IosGlassesVoiceStream.isAvailable)) delay(100L)
            true
        }
        val current = actions
        if (ready == null || current == null) return getString(Res.string.ios_voice_intent_not_open)
        // Live already listens and answers: a question would open a second microphone on top of it.
        if (com.fersaiyan.cyanbridge.shared.live.IosGeminiLive.isRunning) return ""
        delay(AUDIO_SETTLE_MS)
        return when (action) {
            ASK -> {
                current.askByVoice()
                ""
            }
            LOOK -> if (awaitCamera(current)) {
                current.askAboutView()
                ""
            } else {
                getString(Res.string.ios_voice_intent_no_camera)
            }
            LIVE -> if (current.startLive()) {
                ""
            } else {
                getString(Res.string.ios_voice_intent_live_unavailable)
            }
            else -> "Unknown action $action"
        }
    }

    /** The glasses reconnect when the app starts: gives them a moment. */
    private suspend fun awaitCamera(current: IosAssistantActions): Boolean =
        current.canTakePhoto() || withTimeoutOrNull(READY_WAIT_MS) {
            while (!current.canTakePhoto()) delay(200L)
            true
        } == true

    /** Nothing runs in an app that was not started, so there is nothing to wait for. */
    private fun stop(): String {
        com.fersaiyan.cyanbridge.shared.live.IosGeminiLive.takeIf { it.isRunning }?.stop()
        IosLockedQuestions.drop()
        actions?.stopQuestion?.invoke()
        return ""
    }
}
