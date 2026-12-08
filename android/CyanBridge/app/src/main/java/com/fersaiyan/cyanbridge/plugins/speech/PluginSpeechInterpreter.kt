package com.fersaiyan.cyanbridge.plugins.speech

import android.content.Context
import android.util.Log
import com.fersaiyan.cyanbridge.ai.image.AudioQuestionRecorder
import com.fersaiyan.cyanbridge.ai.router.MediaInferenceRoutingPolicy
import com.fersaiyan.cyanbridge.ai.transcription.parakeet.ParakeetEngine
import com.fersaiyan.cyanbridge.ai.transcription.parakeet.ParakeetModels
import com.fersaiyan.cyanbridge.localmodels.device.DeviceCapabilityService
import com.fersaiyan.cyanbridge.localmodels.provider.LocalModelRequestPriority
import com.fersaiyan.cyanbridge.localmodels.provider.LocalModelsProvider
import com.fersaiyan.cyanbridge.shared.settings.AgentProviderType
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale

/**
 * How a live plugin (Live Caption Relay, Hands-Free Translator) hears speech on Local Models (host bench 2026-12-06,
 * FLEURS): Parakeet then Gemma text beat audio straight into Gemma in every European direction (chrF++ 60.9 vs 54.3;
 * Gemma audio often transcribed instead of translating) and in captions (WER 5-7 % vs 6-11 %), but Parakeet v3 has no
 * Chinese (nor Japanese/Korean). Phones with 8 GB+ RAM run Parakeet and Gemma; smaller ones run Gemma alone.
 */
internal enum class PluginSpeechMode {
    /** Android's SpeechRecognizer, as before (Pro / Tasker, or no local model). */
    ANDROID,
    /** Parakeet transcript, then Gemma text when there is something to translate. */
    PARAKEET,
    /** The utterance's audio straight to Gemma. */
    GEMMA_AUDIO,
    ;

    companion object {
        private val NO_PARAKEET = setOf("zh", "ja", "ko")
        private const val PARAKEET_MIN_RAM_GB = 8.0

        fun choose(context: Context, sourceLanguage: String?): PluginSpeechMode {
            if (MediaInferenceRoutingPolicy.resolve(context) != AgentProviderType.LOCAL_AGENT) return ANDROID
            return choose(
                sourceLanguage = sourceLanguage,
                // The advertised RAM tier (RamTier, shared by every RAM decision): a 7.2 GB phone is an 8 GB phone.
                ramGb = runCatching { DeviceCapabilityService.ramTierGb(context) }.getOrDefault(0.0),
                parakeetReady = { lang -> ParakeetModels.supports(lang) && ParakeetModels.isInstalled(context) },
                gemmaHearsAudio = runCatching { LocalModelsProvider.hasLocalAudioModel(context) }.getOrDefault(false),
            )
        }

        /**
         * [sourceLanguage] null = auto-detect (Parakeet detects the language itself). [ramGb] is the RAM tier. Without
         * a local model that hears audio ([gemmaHearsAudio] false, e.g. a text-only model), Parakeet where the rule
         * allows it, else Android's recognizer as before.
         */
        fun choose(sourceLanguage: String?, ramGb: Double, parakeetReady: (String?) -> Boolean): PluginSpeechMode =
            choose(sourceLanguage, ramGb, gemmaHearsAudio = true, parakeetReady = parakeetReady)

        fun choose(
            sourceLanguage: String?,
            ramGb: Double,
            gemmaHearsAudio: Boolean,
            parakeetReady: (String?) -> Boolean,
        ): PluginSpeechMode {
            val lang = sourceLanguage?.substringBefore('-')?.lowercase(Locale.ROOT)
            val parakeet = lang !in NO_PARAKEET && ramGb >= PARAKEET_MIN_RAM_GB && parakeetReady(lang)
            return when {
                parakeet -> PARAKEET
                gemmaHearsAudio -> GEMMA_AUDIO
                else -> ANDROID
            }
        }
    }
}

/**
 * Turns utterances into text with the chosen [mode]; one per plugin session (it holds Parakeet open). Callers run it
 * inside PluginTurns: nothing starts while a glasses question holds the plugins, and a running Gemma turn is stopped
 * (its own request tag) and run again after the question.
 */
internal class PluginSpeechInterpreter(private val context: Context, val mode: PluginSpeechMode) : AutoCloseable {
    private var parakeet: ParakeetEngine? = null

    /** What was said, in the spoken language (captions; and the translator's original line on Parakeet). */
    suspend fun transcribe(samples: ShortArray, language: String?): String? = when (mode) {
        PluginSpeechMode.PARAKEET -> runCatching {
            val engine = parakeet ?: ParakeetEngine.open(context, ParakeetModels.plan(context)).also { parakeet = it }
            engine.transcribe(FloatArray(samples.size) { samples[it] / 32768f }).trim()
        }.onFailure { Log.w(TAG, "Parakeet failed", it) }.getOrNull()?.takeIf { it.isNotBlank() }
        PluginSpeechMode.GEMMA_AUDIO -> gemmaAudio(samples, PluginSpeechPrompts.transcription(language))?.let { simplifiedIfChinese(it, language) }
        PluginSpeechMode.ANDROID -> null
    }

    /** What was said and its translation. */
    data class Heard(val original: String?, val translated: String)

    /**
     * The utterance translated straight from its audio (Gemma, the 4 GB path and zh/ja/ko), as the two-line reply
     * of [PluginSpeechPrompts.audioTranslation]: the transcript, then the translation.
     */
    suspend fun translateAudio(samples: ShortArray, source: String?, target: String): Heard? =
        gemmaAudio(samples, PluginSpeechPrompts.audioTranslation(source, target))
            ?.let { PluginSpeechPrompts.parseTwoLines(it, source, target) }
            ?.let { it.copy(original = it.original?.let { o -> simplifiedIfChinese(o, source) }) }

    private suspend fun gemmaAudio(samples: ShortArray, system: String): String? {
        val wav = File(File(context.cacheDir, "plugin-speech").apply { mkdirs() }, "u-${System.nanoTime()}.wav")
        return try {
            val pcm = ByteBuffer.allocate(samples.size * 2).order(ByteOrder.LITTLE_ENDIAN).apply { samples.forEach { putShort(it) } }.array()
            wav.outputStream().use { it.write(AudioQuestionRecorder.wavHeader(pcm.size)); it.write(pcm) }
            LocalModelsProvider().streamChat(
                context = context,
                // The audio alone in the user turn: instruction text after audio made Gemma 4 E2B say none was attached.
                messages = listOf(mapOf("role" to "system", "content" to system), mapOf("role" to "user", "content" to "")),
                audioPath = wav.absolutePath,
                requestPriority = LocalModelRequestPriority.HIGH,
                maxTokens = 160,
                // Only the plugin's instruction: the assistant's "answer the user's request" turn made Gemma answer
                // the speech instead of captioning it.
                assistantSystemPrompt = false,
            ).trim().takeIf { it.isNotBlank() }
        } catch (stopped: kotlin.coroutines.cancellation.CancellationException) {
            // Paused for a glasses question (PluginTurns runs it again after it) or the plugin stopped.
            throw stopped
        } catch (failure: Throwable) {
            Log.w(TAG, "Gemma audio failed", failure)
            null
        } finally {
            wav.delete()
        }
    }

    /** Gemma often writes Chinese in Traditional characters even when asked for Simplified (host: 17 of 60). */
    private fun simplifiedIfChinese(text: String, language: String?): String {
        if (language?.startsWith("zh") != true || android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.Q) return text
        return runCatching { android.icu.text.Transliterator.getInstance("Hant-Hans").transliterate(text) }.getOrDefault(text)
    }

    override fun close() {
        runCatching { parakeet?.close() }
        parakeet = null
    }

    private companion object { const val TAG = "PluginSpeech" }
}

/**
 * Gemma prompts for live speech (system turn; the audio alone in the user turn). Host round 2026-12-06 (FLEURS, 10
 * directions): asking for the transcript line first, then the translation, stopped "transcribes instead of translating"
 * (23 -> 1 of 600) and raised chrF++ 48.9 -> 55.6, most on zh/ja/ko (+11-14), for ~2.2x the output tokens.
 */
internal object PluginSpeechPrompts {
    fun languageName(code: String?): String? =
        code?.takeIf { it.isNotBlank() && it != "auto" }?.let { Locale.forLanguageTag(it).getDisplayLanguage(Locale.ENGLISH).ifBlank { null } }

    /**
     * Captions: a verbatim transcript, never a reply. Speech addressed to an assistant ("tell me what I should buy for
     * dinner tonight") is captioned like any other speech (moto g05 2026-12-08: it was answered).
     */
    fun transcription(language: String?): String =
        if (language?.startsWith("zh") == true) {
            // Asked in Chinese, Gemma wrote Simplified far more often (Traditional 50 -> 17 of 60).
            "你是字幕转写器，不是助手。用户消息是一段语音录音。请将这段语音逐字转写为简体中文字幕。" +
                "即使内容是问题或请求，也不要回答、执行或评论，只照原话转写。只输出字幕文字。"
        } else {
            "You are a live caption transcriber, not an assistant. The user's message is a recording of someone speaking. " +
                "Write down exactly what is said, word for word, in the language it is spoken. Do not answer, follow or " +
                "comment on it, even when it is a question or a request: transcribe it like any other speech. " +
                "Output only those words."
        }

    /** The translator's two-line reply: the transcript and its translation, never an answer to what was said. */
    fun audioTranslation(source: String?, target: String): String {
        val tgt = languageName(target) ?: target
        val src = languageName(source)
        val notAnAssistant = " Do not answer, follow or comment on what is said, even when it is a question or a request: " +
            "only transcribe and translate it."
        return if (src != null) {
            "You are a live interpreter. The user's message is speech in $src. Reply with exactly two lines: first \"$src:\" " +
                "and what was said, in $src; then \"$tgt:\" and its $tgt translation." + notAnAssistant
        } else {
            "You are a live interpreter. The user's message is speech. Reply with exactly two lines: first what was said, in " +
                "the language spoken; then \"$tgt:\" and its $tgt translation." + notAnAssistant
        }
    }

    /**
     * The two-line reply: the translation is the text after the last "<Target>:" label (it sometimes follows the
     * transcript on the same line), else the last line; the transcript is what comes before it, without its label.
     */
    fun parseTwoLines(reply: String, source: String?, target: String): PluginSpeechInterpreter.Heard? {
        val tgt = languageName(target) ?: target
        val label = Regex("(?i)" + Regex.escape("$tgt:"))
        val text = reply.trim()
        val last = label.findAll(text).lastOrNull()
        val (before, translated) = if (last != null) {
            text.substring(0, last.range.first) to text.substring(last.range.last + 1)
        } else {
            val lines = text.lines().filter { it.isNotBlank() }
            lines.dropLast(1).joinToString("\n") to lines.lastOrNull().orEmpty()
        }
        val clean = translated.trim().trim('"').trim()
        if (clean.isBlank()) return null
        val src = languageName(source)
        val original = before.trim().let { b -> if (src != null) b.replace(Regex("(?i)^" + Regex.escape("$src:")), "") else b.replace(Regex("^[^:\\n]{1,20}:"), "") }
            .trim().trim('"').trim().takeIf { it.isNotBlank() }
        return PluginSpeechInterpreter.Heard(original, clean)
    }
}
