package com.fersaiyan.cyanbridge.ai.transcription

import android.content.Context
import android.util.Log
import com.fersaiyan.cyanbridge.ai.router.CliRelayClient
import com.fersaiyan.cyanbridge.shared.transcription.SpeakerDiarization
import com.fersaiyan.cyanbridge.shared.ai.RelayClient
import com.fersaiyan.cyanbridge.shared.ai.RelayTranscribeUnavailable
import java.io.File

/**
 * Cloud transcription through the relay: its dedicated speech-to-text model (POST /api/pro/transcribe, the
 * [transcriptionModel] chosen for the plugins or the relay's default) when the relay has one, else the older path, a
 * general audio model ([modelOverride]) asked to transcribe ([CliRelayClient.audioQuery]).
 */
class RelayAudioTranscriptionProvider(
    private val context: Context,
    private val modelOverride: String? = null,
    override val name: String = "relay_audio",
    private val transcriptionModel: String? = null,
) : TranscriptionProvider {
    override suspend fun transcribe(audioFile: File, mimeType: String, language: String?): String {
        if (fitsTranscribe(audioFile) && !dedicatedUnavailable) {
            try {
                return CliRelayClient.transcribe(
                    context, audioFile.absolutePath, language, timestamps = false, fallbackModel = modelOverride, model = transcriptionModel,
                ).text
            } catch (e: RelayTranscribeUnavailable) {
                Log.i(TAG, "Relay has no dedicated transcription (${e.message}); using audio-query")
                dedicatedUnavailable = true
            }
        }
        return audioQuery(audioFile, language)
    }

    /**
     * Words with their start times (seconds from the start of [audioFile]) from the dedicated model, or null when the
     * relay has none or answered with its fallback model (no times). Other failures throw.
     */
    suspend fun transcribeWords(audioFile: File, language: String?): List<SpeakerDiarization.TimedWord>? {
        if (!fitsTranscribe(audioFile) || dedicatedUnavailable) return null
        val result = try {
            CliRelayClient.transcribe(
                context, audioFile.absolutePath, language, timestamps = true, fallbackModel = modelOverride, model = transcriptionModel,
            )
        } catch (e: RelayTranscribeUnavailable) {
            dedicatedUnavailable = true
            return null
        }
        if (result.usedFallback || result.words.isEmpty()) return null
        return result.words.map { SpeakerDiarization.TimedWord(it.startSec, it.text) }
    }

    private suspend fun audioQuery(audioFile: File, language: String?): String {
        // RAG profile NONE: transcription must depend only on the supplied audio.
        val languageHint = language?.trim()?.takeIf(String::isNotEmpty)
        val prompt = buildString {
            append("Transcribe this audio accurately. Return only the plain transcript without markdown or commentary.")
            if (languageHint != null) append(" Primary language hint: $languageHint.")
        }
        return CliRelayClient.audioQuery(
            context = context,
            audioPath = audioFile.absolutePath,
            prompt = prompt,
            modelOverride = modelOverride,
        ).getOrThrow().trim()
    }

    private fun fitsTranscribe(file: File) = file.length() <= RelayClient.TRANSCRIBE_MAX_BYTES

    companion object {
        private const val TAG = "RelayAudioTranscription"

        /** Set once the relay said it has no dedicated transcription; reset when the app restarts. */
        @Volatile
        private var dedicatedUnavailable = false

        /**
         * Longest chunk (seconds) of a recording of [bytes] lasting [durationSec] that fits one /api/pro/transcribe
         * request, at most 10 minutes (the relay's recommendation) and at least 30 s.
         */
        fun maxChunkSeconds(bytes: Long, durationSec: Long): Long {
            if (bytes <= 0L || durationSec <= 0L) return 120L
            val bytesPerSec = bytes.toDouble() / durationSec
            return (RelayClient.TRANSCRIBE_MAX_BYTES * 0.9 / bytesPerSec).toLong().coerceIn(30L, 600L)
        }
    }
}
