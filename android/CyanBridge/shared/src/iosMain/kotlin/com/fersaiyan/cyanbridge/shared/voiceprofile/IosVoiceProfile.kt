package com.fersaiyan.cyanbridge.shared.voiceprofile

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import com.fersaiyan.cyanbridge.ai.speaker.SpeakerCheck
import com.fersaiyan.cyanbridge.ai.speaker.VoiceFilterCues
import com.fersaiyan.cyanbridge.ai.speaker.VoiceProfileEngine
import com.fersaiyan.cyanbridge.ai.speaker.VoiceprintStore
import com.fersaiyan.cyanbridge.shared.litert.LiteRtModelRegistry
import com.fersaiyan.cyanbridge.shared.platform.PlatformLogger
import com.fersaiyan.cyanbridge.shared.platform.platformCurrentTimeMillis
import com.fersaiyan.cyanbridge.shared.platform.platformLanguageTag
import com.fersaiyan.cyanbridge.shared.prefs.AssistantPrefs.QuestionRouting
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * The wearer's voice profile on iOS (Android: the VoiceProfile object). Enrollment, the "Answer only my voice" switch
 * and the per-question check, all on the common [VoiceProfileEngine]: same model files, math, thresholds, fail-open
 * reasons and numbers-only log lines as Android. The voiceprint stays on this iPhone ([IosVoiceprintFiles]).
 */
object IosVoiceProfile {
    private const val TAG = "VoiceProfile"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    internal val models = IosSpeakerModels()
    internal val engine = VoiceProfileEngine(
        store = VoiceprintStore(IosVoiceprintFiles()),
        host = models,
        now = ::platformCurrentTimeMillis,
        log = { PlatformLogger.i(TAG, it) },
    )

    /** Bumped when the profile or switch changes, so open screens (Settings) reload. Compose state. */
    var revision by mutableIntStateOf(0)
        private set

    internal fun changed() {
        revision++
    }

    /** The speaker model runs here: the Swift host registered its LiteRT bridge. */
    val available: Boolean get() = LiteRtModelRegistry.bridge != null

    fun isEnrolled(): Boolean = engine.isEnrolled()

    /** The user's "Answer only my voice" switch (meaningful only while enrolled). */
    fun answerOnlyMyVoice(): Boolean = QuestionRouting.answerOnlyMyVoice.get()

    fun setAnswerOnlyMyVoice(enabled: Boolean) {
        QuestionRouting.answerOnlyMyVoice.set(enabled)
        changed()
    }

    /** Questions are checked: a profile is enrolled and "Answer only my voice" is on. Reads disk. */
    fun filterActive(): Boolean = available && answerOnlyMyVoice() && isEnrolled()

    /** Scores one spoken question (16 kHz mono PCM16). Call only while [filterActive]. */
    suspend fun check(pcm: ShortArray, flow: String): SpeakerCheck = engine.check(pcm, flow)

    /** Loads the model and template while the question is being recorded, so the check after it only embeds. */
    fun prewarm() {
        scope.launch { if (filterActive()) engine.prewarm() }
    }

    /** "Not your voice." in the app language. */
    fun notWearerCue(): String = VoiceFilterCues.notWearer(platformLanguageTag())

    fun delete() {
        scope.launch { engine.release() }
        engine.store.deleteAll()
        PlatformLogger.i(TAG, "Voice profile deleted")
        changed()
    }

    /** The model questions will be checked with, and its state, for Settings. */
    internal fun modelStatus(): ModelStatus {
        val spec = models.preferred()
        return ModelStatus(
            name = spec.displayName,
            installed = models.isInstalled(spec),
            downloading = models.isDownloading,
            downloadBytes = spec.totalBytes,
        )
    }

    internal data class ModelStatus(val name: String, val installed: Boolean, val downloading: Boolean, val downloadBytes: Long)

    /** Fetches the preferred speaker model (Settings ▸ "Download voice model"). */
    fun downloadModel() {
        models.startDownload { ok ->
            changed()
            // Build the template now, so the first question after the download only embeds.
            if (ok && isEnrolled()) scope.launch { engine.ensureTemplate() }
        }
        changed()
    }
}
