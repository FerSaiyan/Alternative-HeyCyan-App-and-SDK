package com.fersaiyan.cyanbridge.plugins.handsfreetranslator

import android.content.Context
import android.os.Build
import com.fersaiyan.cyanbridge.ai.image.AudioQuestionRecorder
import com.fersaiyan.cyanbridge.ai.speaker.TranslatorPhrasePolicy
import com.fersaiyan.cyanbridge.ai.speaker.VoiceProfile
import com.fersaiyan.cyanbridge.ai.transcription.OfflineQuestionTranscriber
import com.fersaiyan.cyanbridge.plugins.speech.PluginSpeechMode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale

/**
 * Hands-Free Translator's "Two-way conversation": the source setting is the other person's language, the target is
 * the wearer's. The wearer's phrases (labelled "You") are recognized again in the wearer's language from the phrase's
 * own audio, with Android's on-device recognizer (the session recognizes the other person's language), so both
 * languages must be installed on the phone. On Local Models (plugins/speech, PluginSpeechMode PARAKEET or GEMMA_AUDIO)
 * Parakeet or Gemma, and on Pro (CLOUD) the cloud speech-to-text, hear the wearer's phrase in their language instead:
 * only the voice profile and a fixed "their language" are needed.
 */
internal object TranslatorTwoWay {
    /** Microphone stays muted this long after the loudspeaker stops (room echo, Bluetooth delay). */
    const val ECHO_TAIL_MS = 600L

    /** Why two-way cannot run on this phone with these settings; null when it can. Takes up to ~6 s. */
    suspend fun blocker(context: Context): TranslatorPhrasePolicy.TwoWayBlocker? {
        val app = context.applicationContext
        val enrolled = withContext(Dispatchers.IO) { VoiceProfile.isEnrolled(app) }
        val autoDetect = HandsFreeTranslatorPreferences.isAutoDetect(app)
        val localSpeech = withContext(Dispatchers.IO) {
            PluginSpeechMode.choose(app, HandsFreeTranslatorPreferences.getSourceLanguage(app).takeIf { !autoDetect }) != PluginSpeechMode.ANDROID
        }
        val canCheck = enrolled && Build.VERSION.SDK_INT >= 33 && !autoDetect && !localSpeech
        val transcriber = OfflineQuestionTranscriber(app)
        val theirs = canCheck && transcriber.installedLocale(HandsFreeTranslatorPreferences.getSourceLanguage(app)) != null
        val yours = canCheck && transcriber.installedLocale(HandsFreeTranslatorPreferences.getTargetLanguage(app)) != null
        return TranslatorPhrasePolicy.twoWayBlocker(enrolled, Build.VERSION.SDK_INT, autoDetect, theirs, yours, localSpeech)
    }

    /** [pcm] (16 kHz) recognized on the phone in [languageTag]; null when nothing was recognized. */
    suspend fun recognize(context: Context, pcm: ShortArray, languageTag: String): String? {
        val wav = withContext(Dispatchers.IO) {
            File.createTempFile("own-phrase-", ".wav", context.cacheDir).also { file ->
                val data = ByteBuffer.allocate(pcm.size * 2).order(ByteOrder.LITTLE_ENDIAN)
                pcm.forEach { data.putShort(it) }
                file.outputStream().use { out ->
                    out.write(AudioQuestionRecorder.wavHeader(pcm.size * 2))
                    out.write(data.array())
                }
            }
        }
        return try {
            OfflineQuestionTranscriber(context.applicationContext).transcribe(wav, languageTag)?.trim()?.takeIf { it.isNotBlank() }
        } finally {
            wav.delete()
        }
    }

    /** The TTS locale for one of the translator's language codes. */
    fun locale(language: String): Locale = when (language) {
        "en" -> Locale.US
        "es" -> Locale("es", "ES")
        "fr" -> Locale.FRANCE
        "de" -> Locale.GERMANY
        "it" -> Locale.ITALY
        "pt" -> Locale("pt", "BR")
        "zh" -> Locale.CHINA
        "ja" -> Locale.JAPAN
        "ko" -> Locale.KOREA
        else -> Locale.forLanguageTag(language).takeIf { it.language.isNotBlank() } ?: Locale.US
    }
}
