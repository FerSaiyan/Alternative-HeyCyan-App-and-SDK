package com.fersaiyan.cyanbridge.plugins.speech

import android.content.Context
import android.media.MediaRecorder
import android.util.Log
import com.fersaiyan.cyanbridge.audio.AudioSessionCoordinator
import com.fersaiyan.cyanbridge.audio.AudioSessionGrant
import com.fersaiyan.cyanbridge.audio.AudioSessionHandle
import com.fersaiyan.cyanbridge.audio.AudioSessionListener
import com.fersaiyan.cyanbridge.audio.PcmRecorder
import com.fersaiyan.cyanbridge.plugins.PluginQuestionPause
import com.fersaiyan.cyanbridge.shared.audio.AudioSessionRequest
import com.fersaiyan.cyanbridge.shared.audio.PcmEnergy
import com.fersaiyan.cyanbridge.shared.audio.QuestionEndpoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * The glasses (or phone) microphone as a stream of utterances, for the live plugins on Local Models (instead of
 * Android's SpeechRecognizer, which may send audio to Google). Like PluginVoiceRecognizer it is a
 * [AudioSessionRequest.ContinuousRecognition] session: one plugin listens at a time, and it pauses while a spoken prompt
 * or Gemini Live owns the microphone.
 *
 * Glasses questions (PluginQuestionPause, owner 2026-12-08): when one starts the session is closed (microphone and
 * route released, the utterance still being spoken is dropped: it is usually the wake word); once the question is over
 * a new session opens. Utterances already handed to [onUtterance] are the plugin's to keep. [onPauseChanged] tells the
 * plugin (its notification).
 */
internal class PluginSpeechSource(
    context: Context,
    private val onUtterance: (ShortArray) -> Unit,
    private val onError: (String) -> Unit,
    /** True while the plugin itself speaks (its translation): those frames count as silence, so it never hears itself. */
    private val muted: () -> Boolean = { false },
    private val onPauseChanged: (paused: Boolean) -> Unit = {},
) {
    private val appContext = context.applicationContext
    private val owner = "PluginSpeech"
    private val pauseId = "$owner@${System.identityHashCode(this)}"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Any()
    private var session: AudioSessionHandle? = null
    private var loop: Job? = null
    @Volatile private var started = false
    @Volatile private var suspended = false

    private val listener = object : AudioSessionListener {
        override fun onSuspended() { suspended = true }
        override fun onResumed() { suspended = false }
    }

    private val participant = object : PluginQuestionPause.Participant {
        override fun onPause() {
            if (!started) return
            closeSession()
            onPauseChanged(true)
        }

        override fun onResume() {
            if (!started) return
            if (openSession()) onPauseChanged(false)
        }
    }

    fun start(): Boolean {
        if (started) return true
        started = true
        if (!PluginQuestionPause.register(pauseId, participant)) {
            // A glasses question holds the plugins: the session opens once it is over.
            onPauseChanged(true)
            return true
        }
        if (openSession()) return true
        started = false
        PluginQuestionPause.unregister(pauseId)
        return false
    }

    fun stop() {
        started = false
        PluginQuestionPause.unregister(pauseId)
        closeSession()
        scope.cancel()
    }

    private fun openSession(): Boolean = synchronized(lock) {
        if (session != null) return true
        val handle = when (val grant = AudioSessionCoordinator.open(appContext, AudioSessionRequest.ContinuousRecognition(owner), listener)) {
            is AudioSessionGrant.Granted -> grant.handle
            is AudioSessionGrant.Denied -> {
                onError("Another voice plugin is already listening")
                return false
            }
        }
        suspended = false
        session = handle
        loop = scope.launch { run(handle) }
        true
    }

    private fun closeSession() {
        val (job, handle) = synchronized(lock) {
            (loop to session).also { loop = null; session = null }
        }
        job?.cancel()
        handle?.close()
    }

    private suspend fun run(handle: AudioSessionHandle) {
        while (scope.isActive && !handle.isClosed) {
            if (suspended || !handle.isActive) { delay(200); continue }
            val route = handle.connectRouteNow()
            val recorder = try {
                handle.openRecorder(
                    source = MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                    sampleRateHz = SAMPLE_RATE,
                    bufferBytes = { minBuffer -> maxOf(minBuffer * 2, 2560) },
                    preferredDevice = route.inputDevice,
                )
            } catch (failure: PcmRecorder.OpenException) {
                onError("Microphone could not initialize (${failure.failure})")
                delay(2_000); continue
            } catch (closed: IllegalStateException) {
                // Paused or stopped meanwhile: the session is closed.
                return
            }
            if (!recorder.start()) { handle.closeRecorder(recorder); delay(2_000); continue }
            Log.i(TAG, "Listening bluetooth=${route.bluetoothActive}")
            com.fersaiyan.cyanbridge.ai.image.GlassesQuestionTestHooks.emit("plugin_mic", "open")
            val segmenter = UtteranceSegmenter(SAMPLE_RATE)
            val frame = ShortArray(FRAME)
            try {
                while (scope.isActive && !suspended && handle.isActive) {
                    val n = recorder.read(frame, 0, frame.size, blocking = false)
                    if (n < 0) break
                    if (n == 0) { delay(10); continue }
                    com.fersaiyan.cyanbridge.ai.image.GlassesQuestionTestHooks.fillPluginMicFrame(frame, n)
                    val chunk = if (n == frame.size) frame.copyOf() else frame.copyOf(n)
                    val voiced = !muted() && PcmEnergy.rms(chunk, 0, n) >= QuestionEndpoint.VOICED_RMS_THRESHOLD
                    segmenter.feed(chunk, voiced)?.let(onUtterance)
                }
            } finally {
                handle.closeRecorder(recorder)
                com.fersaiyan.cyanbridge.ai.image.GlassesQuestionTestHooks.emit("plugin_mic", "closed")
            }
        }
    }

    companion object {
        const val SAMPLE_RATE = 16_000
        private const val FRAME = 320 // 20 ms
        private const val TAG = "PluginSpeechSource"
    }
}
