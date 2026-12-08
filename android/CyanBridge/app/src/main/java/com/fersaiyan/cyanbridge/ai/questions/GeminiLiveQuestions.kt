package com.fersaiyan.cyanbridge.ai.questions

import com.fersaiyan.cyanbridge.ui.nav.AppRoute
import android.content.Intent
import android.util.Log
import android.widget.Toast
import com.fersaiyan.cyanbridge.agent.ProSubscriptionAiPrefs
import com.fersaiyan.cyanbridge.agent.ProSubscriptionPrefs
import com.fersaiyan.cyanbridge.ai.live.GeminiLiveDestination
import com.fersaiyan.cyanbridge.ai.live.GeminiLiveForegroundService
import com.fersaiyan.cyanbridge.ai.live.GeminiLiveOpeningImage
import com.fersaiyan.cyanbridge.ai.live.GeminiLivePermissionGateActivity
import com.fersaiyan.cyanbridge.ai.live.LiveQuestionTurn
import com.fersaiyan.cyanbridge.ai.live.speaksInitializingCue
import com.fersaiyan.cyanbridge.ai.router.MediaInferenceRoutingPolicy
import com.fersaiyan.cyanbridge.ai.vision.ImageQuestionDefaults
import com.fersaiyan.cyanbridge.ai.vision.ImageQuestionPreferences
import com.fersaiyan.cyanbridge.ai.vision.ImageQuestionPromptResolver
import com.fersaiyan.cyanbridge.shared.ai.GlassesAssistantRoute
import com.fersaiyan.cyanbridge.shared.assistant.AssistantQuestionRouting
import com.fersaiyan.cyanbridge.shared.settings.AgentProviderType
import com.google.android.material.snackbar.Snackbar
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import androidx.lifecycle.lifecycleScope

/**
 * Gemini Live from glasses questions: the decision model's [live] route, Pro users whose questions model is Live, and
 * the dashboard's Start Gemini Live button ([startNow]).
 */
internal class GeminiLiveQuestions(
    private val env: QuestionEnvironment,
    private val speaker: AssistantSpeaker,
    private val route: () -> GlassesAssistantRoute,
    private val languageTag: () -> String,
) {
    fun shouldUseForQuestions(providerType: AgentProviderType): Boolean {
        if (providerType != AgentProviderType.PRO_SUBSCRIPTION) return false
        // Owner, 2026-12-03: questions stay on the Non-live route while Walking Aid runs. Live would open its own
        // glasses stream next to Walking Aid's and listen continuously over its narration.
        if (com.fersaiyan.cyanbridge.plugins.walkingaid.WalkingAidService.isRunning()) {
            Log.i("GeminiLive", "shouldUseGeminiLiveQuestions result=false (Walking Aid is running)")
            return false
        }
        val context = env.context
        val isProActive = ProSubscriptionPrefs.isActiveLocally(context)
        val questionsModel = ProSubscriptionAiPrefs.getQuestionsModel(context)
        val result = ProSubscriptionAiPrefs.shouldUseGeminiLiveForQuestions(
            isProActive = isProActive,
            questionsModel = questionsModel,
        )
        Log.i("GeminiLive", "shouldUseGeminiLiveQuestions isProActive=$isProActive questionsModel=$questionsModel result=$result")
        return result
    }

    /** True when the *image* question button would route to Gemini Live (voice+vision). */
    fun isRoutedForImageQuestion(): Boolean {
        val provider = AssistantQuestionRouting.liveCandidateProvider(route()) {
            MediaInferenceRoutingPolicy.resolve(env.context)
        } ?: return false
        return shouldUseForQuestions(provider)
    }

    /**
     * The dashboard's "Start Gemini Live now": a session with no first question, in the user's usual Live mode (the
     * free relay without a paid plan, the plan's Economy/Private mode with one).
     */
    /** Free Live for non-paid users, the Pro mode for paid plans. [source] names the caller in the log. */
    fun startNow(source: String = "dashboard") {
        val context = env.host?.activity ?: env.appContext
        val baseImagePrompt = ImageQuestionPromptResolver.baseQuestion(
            settings = ImageQuestionPreferences.get(context),
            userQuestion = null,
        )
        val useRelay = !hasPaidPlan(context)
        Log.i("GeminiLive", "Live started from $source useRelay=$useRelay")
        GeminiLivePermissionGateActivity.launch(
            context = context,
            language = languageTag(),
            imagePrompt = baseImagePrompt,
            initialPrompt = null,
            useRelay = useRelay,
        )
    }

    private fun hasPaidPlan(context: android.content.Context): Boolean =
        ProSubscriptionPrefs.isActiveLocally(context) &&
            ProSubscriptionPrefs.getPlan(context).lowercase() in setOf("cheap", "standard", "max")

    fun launch(
        prompt: String,
        imagePath: String? = null,
        onLaunched: (() -> Unit)? = null,
        /** A photo still on its way that should open the session (see GeminiLiveOpeningImage); Live does not wait for it. */
        openingImage: GeminiLiveOpeningImage.Pending? = null,
    ) {
        val context = env.context
        if (openingImage != null && GeminiLiveForegroundService.sessionRunning) {
            // Live already runs: the photo joins that session once it is in (a start without one would be ignored).
            env.scope.launch {
                val turn = with(GeminiLiveOpeningImage) { openingImage.openingTurn() }
                turn.imagePath?.let { launch(prompt = turn.prompt ?: prompt, imagePath = it, onLaunched = onLaunched) }
            }
            return
        }
        openingImage?.let(GeminiLiveOpeningImage::expect)
        val languageTag = languageTag()
        // Base image question without strict "Answer only in X" - Live systemInstruction handles 97-language switching permissively.
        // Single-shot paths keep strict Resolver; Live uses baseQuestion as imagePrompt, while initialPrompt is the user's actual turn.
        val baseImagePrompt = ImageQuestionPromptResolver.baseQuestion(
            settings = ImageQuestionPreferences.get(context),
            userQuestion = null,
        )
        val initialPrompt = prompt.trim().ifBlank { baseImagePrompt }
        // Foreground service keeps mic+vision alive with screen off/locked.
        // The dedicated GeminiLiveActivity is now optional debug UI; the image
        // button path prefers the notification-driven service with a Stop action.
        val launch: () -> Unit = {
            val screen = env.host
            val launchContext = screen?.activity ?: env.appContext
            try {
                val isPro = hasPaidPlan(launchContext)
                GeminiLivePermissionGateActivity.launch(
                    context = launchContext,
                    language = languageTag,
                    imagePrompt = baseImagePrompt,
                    initialImagePath = imagePath,
                    initialPrompt = initialPrompt,
                    useRelay = !isPro,
                )
                Log.i(
                    "GeminiLive",
                    "Requested Live launch initialImage=${!imagePath.isNullOrBlank()} useRelay=${!isPro}",
                )
                // Keep a visible in-app stop action when MainActivity is open; the
                // foreground service notification remains the background Stop control.
                // Best effort and outside the start's failure path: binding.root has no
                // Snackbar-suitable parent in the single-Activity layout, and that
                // IllegalArgumentException used to be reported as "Could not start Gemini Live".
                if (screen != null) {
                    runCatching {
                        val stopBar = Snackbar
                            .make(screen.activity.findViewById(android.R.id.content), "Gemini Live: microphone may be active", Snackbar.LENGTH_INDEFINITE)
                            .setAction("Stop Live") {
                                GeminiLiveForegroundService.stop(launchContext)
                            }
                        stopBar.show()
                        // Live also ends by itself (goodbye via end_session, idle timeout, time cap,
                        // errors); the stop action must not outlive the session.
                        screen.activity.lifecycleScope.launch {
                            val started = withTimeoutOrNull(LIVE_START_WAIT_MS) {
                                GeminiLiveForegroundService.running.first { it }
                            }
                            if (started != null) GeminiLiveForegroundService.running.first { !it }
                            stopBar.dismiss()
                        }
                    }.onFailure { Log.w("GeminiLive", "Live stop snackbar unavailable", it) }
                }
            } catch (error: Exception) {
                Log.e("GeminiLive", "Could not start Live foreground service", error)
                Toast.makeText(launchContext, "Could not start Gemini Live.", Toast.LENGTH_LONG).show()
                // Fallback to legacy activity path
                try {
                    launchContext.startActivity(
                        AppRoute.GEMINI_LIVE.intent(launchContext)
                            .putExtra(GeminiLiveDestination.EXTRA_AUTO_START, true)
                            .putExtra(GeminiLiveDestination.EXTRA_INITIAL_PROMPT, prompt)
                            .apply {
                                if (screen == null) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                imagePath?.takeIf { it.isNotBlank() }?.let {
                                    putExtra(GeminiLiveDestination.EXTRA_INITIAL_IMAGE_PATH, it)
                                }
                            },
                    )
                } catch (_: Exception) {}
            } finally {
                onLaunched?.invoke()
            }
        }
        env.runOnUiThread {
            val turn = LiveQuestionTurn(imagePath?.takeIf { it.isNotBlank() }, initialPrompt)
            if (!turn.speaksInitializingCue(GeminiLiveForegroundService.sessionRunning)) {
                Log.i("GeminiLive", "Live session running: question goes in without the Initializing Live cue")
                launch()
                return@runOnUiThread
            }
            speaker.speak(
                text = ImageQuestionDefaults.initializingLiveCueForLanguage(languageTag),
                languageTag = languageTag,
                utteranceId = "initializing_live_${System.nanoTime()}",
                streamType = null,
                // TTS reports completion on a binder thread; the launch touches UI (Snackbar, Toast).
                onDone = { env.runOnUiThread(launch) },
            )
        }
    }

    private companion object {
        /** A Live start that never reports running (failed, or still at the permission gate) drops the stop action. */
        const val LIVE_START_WAIT_MS = 60_000L
    }
}
