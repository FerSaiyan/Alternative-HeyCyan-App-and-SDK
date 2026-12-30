package com.fersaiyan.cyanbridge.ai.questions

import com.fersaiyan.cyanbridge.shared.analytics.UsageAnalytics
import com.fersaiyan.cyanbridge.shared.analytics.UsageFeature
import com.fersaiyan.cyanbridge.ui.nav.AppRoute
import android.app.KeyguardManager
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.util.Log
import android.widget.Toast
import androidx.core.content.FileProvider
import com.fersaiyan.cyanbridge.ai.image.DefaultAssistantResolver
import com.fersaiyan.cyanbridge.ai.image.ExternalAssistantAutomationInspector
import com.fersaiyan.cyanbridge.ai.image.ExternalAssistantAutomationPolicy
import com.fersaiyan.cyanbridge.ai.image.ExternalImageAutomationIntents
import com.fersaiyan.cyanbridge.ai.image.ExternalImageAutomationSession
import com.fersaiyan.cyanbridge.ai.image.ExternalImageAutomationStage
import com.fersaiyan.cyanbridge.ai.image.ExternalImageAutomationStore
import com.fersaiyan.cyanbridge.ai.image.ImageAutomationTarget
import com.fersaiyan.cyanbridge.ai.image.ImageQuestionBroadcast
import com.fersaiyan.cyanbridge.ai.image.ImageQuestionSource
import com.fersaiyan.cyanbridge.ai.image.TaskerImageProfileCompatibility
import com.fersaiyan.cyanbridge.ai.image.TaskerImageProfileStore
import com.fersaiyan.cyanbridge.ai.image.VoiceStartRoute
import com.fersaiyan.cyanbridge.ai.vision.ImageQuestionPreferences
import com.fersaiyan.cyanbridge.ai.vision.ImageQuestionPromptResolver
import com.fersaiyan.cyanbridge.ai.vision.ImageQuestionRoute
import com.fersaiyan.cyanbridge.shared.ai.GlassesAssistantRoute
import com.fersaiyan.cyanbridge.shared.assistant.AssistantQuestionRouting
import com.fersaiyan.cyanbridge.shared.assistant.QuestionProblem
import com.fersaiyan.cyanbridge.ui.dialog.ExpressiveDialogs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File

/**
 * Questions answered outside the app: the phone's own assistant (Gemini, ChatGPT) through Tasker
 * automation or a direct image share, and Tasker's voice automation.
 */
internal class ExternalAssistantHandoff(
    private val env: QuestionEnvironment,
    private val speaker: AssistantSpeaker,
    private val route: () -> GlassesAssistantRoute,
    private val stopGlassesAiAudio: (source: String) -> Unit,
    private val wakeScreen: () -> Unit,
    private val prepareForLockScreen: () -> Unit,
    /** Main-thread scope that outlives the screen: the checks whether the assistant opened. */
    private val watchScope: CoroutineScope,
) {
    private val launchWatch = AssistantLaunchWatch(AndroidPhoneState(env.appContext) { env.host?.activity })
    private val headsetStart = HeadsetAssistantStart(watchScope, AndroidHeadsets(env.appContext))

    private val context: Context get() = env.context

    /** The assistant name sent with Tasker broadcasts. */
    fun effectiveAssistantMode(): String = when (route()) {
        GlassesAssistantRoute.PHONE_ASSISTANT -> AI_MODE_PHONE_ASSISTANT
        GlassesAssistantRoute.TASKER_EXTERNAL_UI -> AI_MODE_TASKER
        GlassesAssistantRoute.LOCAL,
        GlassesAssistantRoute.PRO -> AI_MODE_CUSTOM_AI_PROVIDER
    }

    fun usesExternalAssistantUi(): Boolean = AssistantQuestionRouting.usesExternalAssistantUi(route())

    fun selectedImageAutomationTarget(): ImageAutomationTarget =
        ImageAutomationTarget.forDefaultAssistant(DefaultAssistantResolver.packageName(context))

    fun imageAutomationUnsupportedReason(): String? {
        if (!usesExternalAssistantUi()) return null
        return ExternalAssistantAutomationPolicy.imageBlockingReason(
            ExternalAssistantAutomationInspector.inspect(context),
        )
    }

    /** Explains why the phone assistant cannot take a photo question; true when it cannot. */
    fun showImageRequirementsWarningIfNeeded(): Boolean {
        if (!usesExternalAssistantUi()) return false

        val capability = ExternalAssistantAutomationInspector.inspect(context)
        val msg = ExternalAssistantAutomationPolicy.imageBlockingReason(capability) ?: return false
        val activity = env.host?.activity
        if (capability.phoneLocked || activity == null) {
            Toast.makeText(context, msg, Toast.LENGTH_LONG).show()
            speaker.speak(msg)
            return true
        }

        // The question may have come from the glasses, with nobody looking at the phone.
        speaker.speak(msg)
        ExpressiveDialogs.alert(
            activity = activity,
            title = "AI image setup required",
            message = msg,
            dismiss = ExpressiveDialogs.Action("Not now"),
            confirm = ExpressiveDialogs.Action("Open setup") {
                activity.startActivity(AppRoute.EXTERNAL_ASSISTANT_SETUP.intent(activity))
            },
        )

        return true
    }

    fun sendAiBroadcast(
        type: String,
        path: String? = null,
        prompt: String? = null,
        imageUri: Uri? = null,
        imageSource: ImageQuestionSource? = null,
        handoffMode: String? = null,
        callbackSession: String? = null,
        callbackToken: String? = null,
        assistantMode: String = effectiveAssistantMode(),
    ) {
        val context = context
        val payload = ImageQuestionBroadcast.Payload(
            type = type,
            imagePath = path,
            imageUri = imageUri?.toString(),
            question = prompt,
            assistant = assistantMode,
            source = imageSource,
            handoffMode = handoffMode,
            callbackAction = ExternalImageAutomationIntents.statusAction(context.packageName),
            callbackSession = callbackSession,
            callbackToken = callbackToken,
        )
        val target = ImageAutomationTarget.entries.firstOrNull { it.label == assistantMode } ?: ImageAutomationTarget.NONE
        val intent = Intent(ExternalImageAutomationIntents.eventAction(context, target)).apply {
            payload.extras().forEach { (key, value) -> putExtra(key, value) }
            // Kept for profiles created before the explicit question extra existed.
            prompt?.let { putExtra("prompt", it) }
            setPackage(ExternalImageAutomationIntents.TASKER_PACKAGE)
            addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES)
        }
        context.sendBroadcast(intent)
        Log.i(
            "AIHijack",
            "Sent Broadcast to Tasker: type=$type source=${imageSource?.wireName.orEmpty()} handoff=${handoffMode.orEmpty()}",
        )
    }

    /** The setup screen's voice test: the start a wake word makes in the chosen assistant mode. */
    suspend fun testVoiceStart() {
        if (route() == GlassesAssistantRoute.PHONE_ASSISTANT) startPhoneAssistant() else startTaskerVoice()
    }

    /** How the chosen assistant mode starts the assistant's voice. */
    fun voiceStartRoute(): VoiceStartRoute =
        if (route() == GlassesAssistantRoute.PHONE_ASSISTANT) VoiceStartRoute.DIRECT else VoiceStartRoute.TASKER

    fun triggerTaskerVoiceAutomation() {
        prepareForLockScreen()
        watchScope.launch {
            delay(350L)
            startTaskerVoice()
        }
    }

    private suspend fun startTaskerVoice() {
        UsageAnalytics.recorder?.started(UsageFeature.VOICE_QUESTION, OTHER_APP)
        val capability = ExternalAssistantAutomationInspector.inspect(context)
        val blockingReason = ExternalAssistantAutomationPolicy.voiceBlockingReason(capability)
        if (blockingReason != null) {
            UsageAnalytics.recorder?.questionFailed("setup_assistant")
            Toast.makeText(context, blockingReason, Toast.LENGTH_LONG).show()
            speaker.speak(blockingReason)
            return
        }

        stopGlassesAiAudio("Tasker voice-query command")
        val answersBefore = TaskerImageProfileStore.answers
        val start = launchWatch.beforeStart()
        sendAiBroadcast(type = "voice", assistantMode = capability.target.label)
        if (start.opened(countRecording = true, countAway = !showsAppChooser(Intent(Intent.ACTION_VOICE_COMMAND))) == true) {
            recordVoiceStart(VoiceStartRoute.TASKER, opened = true)
            return
        }
        recordVoiceStart(VoiceStartRoute.TASKER, opened = false)
        val problem = if (TaskerImageProfileStore.answers == answersBefore) QuestionProblem.TASKER_SILENT else voiceRefusal(capability.target)
        env.tellUser(problem, capability.target.label)
    }

    fun launchPhoneAssistant() {
        UsageAnalytics.recorder?.started(UsageFeature.VOICE_QUESTION, OTHER_APP)
        // Wake up screen if locked. Android's selected assistant remains the authority for
        // whether voice interaction itself is allowed over the keyguard.
        wakeScreen()

        stopGlassesAiAudio("phone-assistant voice command")
        // Undispatched: the start itself happens now, only the check for its result waits.
        watchScope.launch(start = CoroutineStart.UNDISPATCHED) { startPhoneAssistant() }
    }

    /** As the held button of a headset; an assistant that also takes a plain start gets that when it did not open. */
    private suspend fun startPhoneAssistant() {
        val watch = launchWatch.beforeStart()
        val result = headsetStart.start { watch.opened(countRecording = true) == true }
        Log.i("AIHijack", "Assistant start through the glasses' headset: $result")
        val target = selectedImageAutomationTarget()
        when (result) {
            HeadsetAssistantStart.Result.OPENED -> recordVoiceStart(VoiceStartRoute.DIRECT, opened = true)
            HeadsetAssistantStart.Result.ALREADY_RUNNING -> UsageAnalytics.recorder?.questionAnswered() ?: Unit
            HeadsetAssistantStart.Result.BUSY -> env.tellUser(QuestionProblem.ASSISTANT_DID_NOT_OPEN, assistantName(target))
            HeadsetAssistantStart.Result.NO_HEADSET, HeadsetAssistantStart.Result.NOT_OPENED ->
                if (target == ImageAutomationTarget.GEMINI) {
                    // Google refuses the plain start in any case.
                    recordVoiceStart(VoiceStartRoute.DIRECT, opened = false)
                    val noHeadset = result == HeadsetAssistantStart.Result.NO_HEADSET
                    env.tellUser(
                        if (noHeadset) QuestionProblem.ASSISTANT_NEEDS_HEADSET else QuestionProblem.ASSISTANT_DID_NOT_OPEN,
                        assistantName(target),
                    )
                } else {
                    startPhoneAssistantDirectly()
                }
        }
    }

    private suspend fun startPhoneAssistantDirectly() {
        val start = launchWatch.beforeStart()
        // Straight to the default assistant when it takes the command: Tasker also registers for it, and Android would
        // ask which app to use.
        val intent = Intent(Intent.ACTION_VOICE_COMMAND).setPackage(DefaultAssistantResolver.packageName(context))
        if (intent.resolveActivity(context.packageManager) == null) intent.setPackage(null)
        intent.flags = Intent.FLAG_ACTIVITY_NEW_TASK
        val chooser = showsAppChooser(intent)
        try {
            context.startActivity(intent)
        } catch (e: Exception) {
            Log.e("AIHijack", "Failed to trigger phone assistant: ${e.message}")
            env.tellUser(QuestionProblem.NO_ASSISTANT)
            return
        }
        val opened = start.opened(countRecording = true, countAway = !chooser) == true
        recordVoiceStart(VoiceStartRoute.DIRECT, opened)
        if (opened) return
        val target = selectedImageAutomationTarget()
        val problem = if (start.blocked) QuestionProblem.ASSISTANT_BLOCKED_IN_BACKGROUND else voiceRefusal(target)
        env.tellUser(problem, assistantName(target))
    }

    private fun showsAppChooser(intent: Intent): Boolean =
        intent.resolveActivity(context.packageManager)?.packageName == "android"

    private fun recordVoiceStart(route: VoiceStartRoute, opened: Boolean) {
        Log.i("AIHijack", "Assistant voice start route=${route.key} opened=$opened")
        // The other app answers; that it opened is all the app can know.
        if (opened) UsageAnalytics.recorder?.questionAnswered()
        TaskerImageProfileStore.recordVoiceStart(context, selectedImageAutomationTarget().wireName, route, opened)
    }

    /** Google's assistant answers voice starts of other apps, Tasker included, by closing again. */
    private fun voiceRefusal(target: ImageAutomationTarget): QuestionProblem =
        if (target == ImageAutomationTarget.GEMINI) QuestionProblem.ASSISTANT_VOICE_REFUSED else QuestionProblem.ASSISTANT_DID_NOT_OPEN

    private fun assistantName(target: ImageAutomationTarget): String =
        if (target != ImageAutomationTarget.NONE) target.label else DefaultAssistantResolver.label(context)

    fun isDeviceLocked(): Boolean {
        val keyguardManager = context.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager ?: return false
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            keyguardManager.isDeviceLocked
        } else {
            keyguardManager.isKeyguardLocked
        }
    }

    private fun stageImageForShare(source: File): File? {
        if (!source.isFile || source.length() <= 0L) return null
        val authority = "${context.packageName}.fileprovider"
        if (runCatching { FileProvider.getUriForFile(context, authority, source) }.isSuccess) {
            return source
        }

        return runCatching {
            val dir = (context.getExternalFilesDir("image-questions") ?: File(context.filesDir, "image-questions"))
                .apply { mkdirs() }
            val extension = source.extension.ifBlank { "jpg" }
            File(dir, "AI_Share_${System.currentTimeMillis()}.$extension").also { target ->
                source.copyTo(target, overwrite = true)
            }
        }.onFailure { error ->
            Log.e("ImageQuestion", "Could not stage image for FileProvider sharing", error)
        }.getOrNull()
    }

    private fun startImageShare(
        targetPackage: String,
        imageUri: Uri,
        question: String,
    ): Boolean {
        val context = context
        val shareIntent = Intent(Intent.ACTION_SEND).apply {
            type = "image/jpeg"
            setPackage(targetPackage)
            putExtra(Intent.EXTRA_STREAM, imageUri)
            putExtra(Intent.EXTRA_TEXT, question)
            clipData = ClipData.newRawUri("CyanBridge image", imageUri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            if (env.host == null) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return runCatching {
            context.grantUriPermission(targetPackage, imageUri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            context.startActivity(shareIntent)
            true
        }.onFailure { error ->
            Log.w("ImageQuestion", "Direct image share failed for $targetPackage", error)
        }.getOrDefault(false)
    }

    fun handOffImage(
        imagePath: String,
        userQuestion: String?,
        source: ImageQuestionSource,
    ) {
        val context = context
        val capability = ExternalAssistantAutomationInspector.inspect(context)
        ExternalAssistantAutomationPolicy.imageBlockingReason(capability)?.let { reason ->
            showToast(reason)
            speaker.speak(reason)
            return
        }
        val stagedFile = stageImageForShare(File(imagePath))
        if (stagedFile == null) {
            Log.e("ImageQuestion", "External handoff image is unavailable: $imagePath")
            showToast("The image file is unavailable for the phone assistant.")
            return
        }
        val imageUri = runCatching {
            FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", stagedFile)
        }.getOrElse { error ->
            Log.e("ImageQuestion", "Could not create image content URI", error)
            showToast("Could not share the image with the phone assistant.")
            return
        }
        val question = ImageQuestionPromptResolver.resolve(
            settings = ImageQuestionPreferences.get(context),
            userQuestion = userQuestion,
        ).forRoute(ImageQuestionRoute.TASKER_GEMINI)
        val session = ExternalImageAutomationStore.begin(
            context = context,
            imagePath = stagedFile.absolutePath,
            imageUri = imageUri.toString(),
            question = question,
            source = source,
        )
        val target = capability.target
        val sharePackage = capability.imageSharePackage
        val start = launchWatch.beforeStart()
        val answersBefore = TaskerImageProfileStore.answers
        if (sharePackage == null || isDeviceLocked() || !startImageShare(sharePackage, imageUri, question)) {
            // The bundled profiles only fill in a shared photo; a user's own profile may still take it from here.
            sendImageBroadcast(target, stagedFile, question, imageUri, source, session, ImageQuestionBroadcast.HANDOFF_AUTOINPUT_FALLBACK)
            photoQuestionFailed(target, QuestionProblem.PHOTO_NOT_SHARED)
            return
        }
        Log.i("ImageQuestion", "Started direct image share to $sharePackage")
        ExternalImageAutomationStore.recordLocalStage(context, ExternalImageAutomationStage.IMAGE_ATTACHED)
        if (!capability.sharedPhotoReachesAssistant) {
            // Google Lens has no question box for Tasker to fill.
            photoQuestionFailed(target, QuestionProblem.PHOTO_IN_LENS)
            return
        }
        // The selectors run only after the image has reached this explicit package.
        sendImageBroadcast(target, stagedFile, question, imageUri, source, session, ImageQuestionBroadcast.HANDOFF_DIRECT_SHARE)
        watchScope.launch { watchPhotoQuestion(target, start, session, answersBefore) }
    }

    /** Says so when the assistant does not come up, Tasker is silent, or the profile could not send the question. */
    private suspend fun watchPhotoQuestion(
        target: ImageAutomationTarget,
        start: AssistantLaunchWatch.Start,
        session: ExternalImageAutomationSession,
        answersBefore: Int,
    ) {
        if (start.opened(countRecording = false) == false) {
            photoQuestionFailed(target, if (start.blocked) QuestionProblem.ASSISTANT_BLOCKED_IN_BACKGROUND else QuestionProblem.ASSISTANT_DID_NOT_OPEN)
            return
        }
        if (withTimeoutOrNull(TASKER_ANSWER_MS) { while (TaskerImageProfileStore.answers == answersBefore) delay(250L) } == null) {
            photoQuestionFailed(target, QuestionProblem.TASKER_SILENT)
            return
        }
        val version = TaskerImageProfileStore.version(context, target.wireName)
        if (!TaskerImageProfileCompatibility.reportsPhotoQuestions(target, version)) {
            UsageAnalytics.recorder?.questionAnswered(OTHER_APP)
            return
        }
        val stage = withTimeoutOrNull(PHOTO_SENT_MS) { awaitPhotoQuestionResult(session) }
        when (stage) {
            ExternalImageAutomationStage.IDLE -> Unit
            null, ExternalImageAutomationStage.FAILED -> photoQuestionFailed(target, QuestionProblem.PHOTO_QUESTION_NOT_SENT)
            else -> {
                Log.i("ImageQuestion", "Photo question sent in ${target.label}")
                UsageAnalytics.recorder?.questionAnswered(OTHER_APP)
                TaskerImageProfileStore.recordPhotoQuestion(context, target.wireName, sent = true)
            }
        }
    }

    /** Sent or failed, as the profile reported it; IDLE when a newer question took over (its own watch reports it). */
    private suspend fun awaitPhotoQuestionResult(session: ExternalImageAutomationSession): ExternalImageAutomationStage {
        while (true) {
            val current = ExternalImageAutomationStore.current(context)
            if (current?.sessionId != session.sessionId) return ExternalImageAutomationStage.IDLE
            when (val stage = current.state.stage) {
                ExternalImageAutomationStage.PROMPT_SENT, ExternalImageAutomationStage.ANSWER_READY, ExternalImageAutomationStage.FAILED -> return stage
                else -> delay(500L)
            }
        }
    }

    private fun photoQuestionFailed(target: ImageAutomationTarget, problem: QuestionProblem) {
        Log.w("ImageQuestion", "Photo question for ${target.label} failed: $problem")
        TaskerImageProfileStore.recordPhotoQuestion(context, target.wireName, sent = false)
        env.tellUser(problem, target.label)
    }

    private fun sendImageBroadcast(
        target: ImageAutomationTarget,
        file: File,
        question: String,
        imageUri: Uri,
        source: ImageQuestionSource,
        session: ExternalImageAutomationSession,
        handoffMode: String,
    ) = sendAiBroadcast(
        type = ImageQuestionBroadcast.TYPE_IMAGE,
        path = file.absolutePath,
        prompt = question,
        imageUri = imageUri,
        imageSource = source,
        handoffMode = handoffMode,
        callbackSession = session.sessionId,
        callbackToken = session.callbackToken,
        assistantMode = target.label,
    )

    /** The image question hands off from a background thread, where a Toast crashes. */
    private fun showToast(message: String) =
        env.runOnUiThread { Toast.makeText(context, message, Toast.LENGTH_LONG).show() }

    /** The phone assistant reported its progress (Tasker callback); shown while the screen is open. */
    fun handleImageAutomationStatus() {
        val activity = env.host?.activity ?: return
        val session = ExternalImageAutomationStore.current(activity) ?: return
        when (session.state.stage) {
            ExternalImageAutomationStage.ANSWER_READY -> {
                if (session.followUpPromptShown || activity.isFinishing || activity.isDestroyed) return
                ExternalImageAutomationStore.markFollowUpPromptShown(activity)
                Toast.makeText(
                    activity,
                    "${selectedImageAutomationTarget().label} owns response playback.",
                    Toast.LENGTH_SHORT,
                ).show()
            }

            // A failure is told by the question's own watch (watchPhotoQuestion).
            else -> Unit
        }
    }

    companion object {
        /** Usage step of a question another app answers (the phone assistant, Tasker). */
        const val OTHER_APP = "other_app"
        const val AI_MODE_PHONE_ASSISTANT = "PhoneAssistant"
        const val AI_MODE_TASKER = "Tasker"
        const val AI_MODE_CUSTOM_AI_PROVIDER = "CustomAiProvider"

        fun aiEventAction(appPackageName: String): String = ExternalImageAutomationIntents.legacyEventAction(appPackageName)

        /** The profile answers an event at once; Tasker itself may need a moment to wake up. */
        private const val TASKER_ANSWER_MS = 5_000L

        /** Longer than the profile's own 60 s wait for the question box (a consent question may come first). */
        private const val PHOTO_SENT_MS = 75_000L
    }
}
