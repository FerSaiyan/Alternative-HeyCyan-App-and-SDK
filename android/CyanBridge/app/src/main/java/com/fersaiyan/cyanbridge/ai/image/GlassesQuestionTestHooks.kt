package com.fersaiyan.cyanbridge.ai.image

import com.fersaiyan.cyanbridge.BuildConfig
import java.io.File

/**
 * Debug-build seams that let emulator tests drive the real glasses question flow (wake word or
 * photo button → question capture → routing → photo → local model → speech) with fixture audio
 * and photos instead of a microphone and glasses. Every hook is ignored in release builds.
 */
object GlassesQuestionTestHooks {
    /**
     * While set, supplies a 16 kHz mono PCM16 WAV in place of each recorded question; returning
     * null means "nobody spoke" (for example the follow-up window). The microphone is never used.
     */
    @Volatile var questionAudio: (() -> File?)? = null

    val questionAudioActive: Boolean get() = BuildConfig.DEBUG && questionAudio != null

    /**
     * While set, supplies 16 kHz mono PCM16 samples that the real capture loop (endpoint, early start, scoring while
     * recording) reads in real time instead of the microphone, followed by silence; null means "nobody spoke".
     * No session, route, beep or cue (latency benches).
     */
    @Volatile var pacedQuestionAudio: (() -> ShortArray?)? = null

    val pacedQuestionAudioActive: Boolean get() = BuildConfig.DEBUG && pacedQuestionAudio != null

    /**
     * While set, a listening plugin's microphone chunk (PluginSpeechSource: Live Captions, Translator on Local Models)
     * is overwritten with the next fixture samples after each read. The real microphone is still opened, paced and
     * released, so pause/resume around glasses questions is exercised as on a phone (release-check tests).
     */
    @Volatile var pluginMicFrames: ((frame: ShortArray, count: Int) -> Unit)? = null

    fun fillPluginMicFrame(frame: ShortArray, count: Int) {
        if (BuildConfig.DEBUG) pluginMicFrames?.invoke(frame, count)
    }

    /** Supplies a JPEG in place of a glasses photo capture. */
    @Volatile var photo: (() -> File?)? = null

    /** Observes flow events such as "speak", "route", "image_query" and "reply". */
    @Volatile var events: ((event: String, detail: String) -> Unit)? = null

    fun takeQuestionAudio(cacheDir: File): File? {
        if (!BuildConfig.DEBUG) return null
        val fixture = questionAudio?.invoke() ?: return null
        val copy = File.createTempFile("question-test-", ".wav", File(cacheDir, "audio-questions").apply { mkdirs() })
        fixture.copyTo(copy, overwrite = true)
        return copy
    }

    fun takePhoto(cacheDir: File): File? {
        if (!BuildConfig.DEBUG) return null
        val fixture = photo?.invoke() ?: return null
        return File(cacheDir, "Test_AI_${System.currentTimeMillis()}.jpg").also { fixture.copyTo(it, overwrite = true) }
    }

    val photoActive: Boolean get() = BuildConfig.DEBUG && photo != null

    /** Drops the web search's AI answer and info box, leaving only the results (the no-AI-Overview path). */
    @Volatile var webResultsOnly: Boolean = false
        get() = BuildConfig.DEBUG && field

    fun emit(event: String, detail: String) {
        if (BuildConfig.DEBUG) events?.invoke(event, detail)
    }

    fun reset() {
        questionAudio = null
        pacedQuestionAudio = null
        photo = null
        pluginMicFrames = null
        events = null
        webResultsOnly = false
    }
}
