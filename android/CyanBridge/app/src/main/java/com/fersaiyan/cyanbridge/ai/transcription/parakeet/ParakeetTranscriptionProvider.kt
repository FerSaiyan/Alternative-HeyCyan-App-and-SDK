package com.fersaiyan.cyanbridge.ai.transcription.parakeet

import com.fersaiyan.cyanbridge.shared.transcription.ParakeetMel
import android.content.Context
import android.os.SystemClock
import android.util.Log
import com.fersaiyan.cyanbridge.ai.transcription.AudioPcmDecoder
import com.fersaiyan.cyanbridge.ai.transcription.TranscriptionProvider
import com.fersaiyan.cyanbridge.shared.transcription.SpeakerDiarization
import com.fersaiyan.cyanbridge.ai.vision.ImageQuestionPreferences
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale
import kotlin.coroutines.coroutineContext

/**
 * Local transcription with Parakeet-TDT v3 ([ParakeetEngine]) for its 25 European languages, [fallback] (the Gemma
 * transcription) otherwise: another language, Parakeet files not installed yet (their download starts here on an
 * unmetered network), or a Parakeet failure. The engine is opened per chunk and closed after it, so no NPU
 * high-performance vote is held between jobs.
 */
class ParakeetTranscriptionProvider(
    private val context: Context,
    private val fallback: TranscriptionProvider,
) : TranscriptionProvider {
    override val name: String = "local_parakeet"

    /** True when the next chunk will be transcribed by Parakeet (language supported and files installed). */
    fun willUseParakeet(language: String?): Boolean =
        ParakeetModels.supports(language ?: appLanguage()) && ParakeetModels.isInstalled(context)

    override suspend fun transcribe(audioFile: File, mimeType: String, language: String?): String {
        val tag = language ?: appLanguage()
        if (!ParakeetModels.supports(tag)) {
            Log.i(TAG, "Language $tag is not one of Parakeet's; using ${fallback.name}")
            return fallback.transcribe(audioFile, mimeType, language)
        }
        val plan = ParakeetModels.plan(context)
        if (!ParakeetModels.isInstalled(context, plan)) {
            ParakeetModels.ensureDownloadStarted(context)
            Log.i(TAG, "Parakeet ${plan.encoder} files not installed yet; using ${fallback.name}")
            return fallback.transcribe(audioFile, mimeType, language)
        }
        return try {
            withContext(Dispatchers.Default) {
                val started = SystemClock.elapsedRealtime()
                val samples = AudioPcmDecoder.decodeMonoFloat(audioFile, ParakeetMel.SAMPLE_RATE)
                val ctx = coroutineContext
                ParakeetEngine.open(context, plan).use { engine ->
                    val text = engine.transcribe(samples, cancelled = { runCatching { ctx.ensureActive() }.isFailure })
                    val ms = SystemClock.elapsedRealtime() - started
                    Log.i(TAG, "Parakeet ${engine.kind}: %.1f s of audio in %d ms (RTF %.3f; encoder %d ms, decoder %d ms)".format(
                        Locale.US, samples.size / 16000.0, ms, ms / (samples.size / 16.0).coerceAtLeast(1.0),
                        engine.encoderNanos / 1_000_000, engine.decoderNanos / 1_000_000))
                    text
                }
            }
        } catch (c: kotlin.coroutines.cancellation.CancellationException) {
            throw c
        } catch (t: Throwable) {
            Log.w(TAG, "Parakeet failed (${t.message}); using ${fallback.name}", t)
            fallback.transcribe(audioFile, mimeType, language)
        }
    }

    /**
     * Words of mono 16 kHz [samples] with their start times, or null when Parakeet cannot do it here: another language,
     * files not installed yet (their download starts) or a failure. The caller then uses [transcribe] / the fallback.
     */
    suspend fun transcribeWords(samples: FloatArray, language: String?): List<SpeakerDiarization.TimedWord>? {
        val tag = language ?: appLanguage()
        if (!ParakeetModels.supports(tag)) return null
        val plan = ParakeetModels.plan(context)
        if (!ParakeetModels.isInstalled(context, plan)) {
            ParakeetModels.ensureDownloadStarted(context)
            return null
        }
        return try {
            withContext(Dispatchers.Default) {
                val ctx = coroutineContext
                ParakeetEngine.open(context, plan).use { engine ->
                    engine.transcribeWords(samples, cancelled = { runCatching { ctx.ensureActive() }.isFailure })
                }
            }
        } catch (c: kotlin.coroutines.cancellation.CancellationException) {
            throw c
        } catch (t: Throwable) {
            Log.w(TAG, "Parakeet timed transcription failed (${t.message})", t)
            null
        }
    }

    private fun appLanguage(): String =
        ImageQuestionPreferences.get(context).appLanguageTag.ifBlank {
            context.resources.configuration.locales[0]?.toLanguageTag().orEmpty().ifBlank { Locale.getDefault().toLanguageTag() }
        }

    companion object {
        private const val TAG = "ParakeetTranscribe"

        /**
         * The Parakeet provider for a recording on [route] (meeting notes, Media's Transcribe), or null when it is not
         * used there. Local Agent: always (it starts the files' download on an unmetered network and falls back to the
         * Gemma transcription). Pro / Tasker (owner decision 2026-12-11): only when Parakeet's files are already on the
         * phone and the app language is one of its 25, so speaker labels work there too and nothing large is downloaded
         * for a cloud user; [cloud] (the relay) is its fallback.
         */
        fun forRoute(
            context: Context,
            route: com.fersaiyan.cyanbridge.shared.settings.AgentProviderType,
            local: () -> TranscriptionProvider,
            cloud: () -> TranscriptionProvider,
        ): ParakeetTranscriptionProvider? =
            if (route == com.fersaiyan.cyanbridge.shared.settings.AgentProviderType.LOCAL_AGENT) {
                ParakeetTranscriptionProvider(context, local())
            } else {
                ParakeetTranscriptionProvider(context, cloud()).takeIf { it.willUseParakeet(null) }
            }
    }
}
