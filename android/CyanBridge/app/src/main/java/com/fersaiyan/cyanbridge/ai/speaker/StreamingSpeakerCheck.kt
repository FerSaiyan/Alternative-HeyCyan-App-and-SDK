package com.fersaiyan.cyanbridge.ai.speaker

import android.content.Context
import android.util.Log
import com.fersaiyan.cyanbridge.ai.image.AudioQuestionRecorder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch

/**
 * "Answer only my voice" while the question is recorded (LatencyExperiments, test flag): every 2 s window that
 * [VoiceProfile.score] could pick is scored as soon as its audio is in, so after the endpoint at most the last
 * window (or a short question's single tiled window) is left. [finish] gives the same [SpeakerCheck] as
 * [VoiceProfile.check] on the whole recording: same speech trim, same windows (at most
 * [SpeakerGatePolicy.MAX_WINDOWS], spread over the question), same verdict, fail-open reasons and SPEAKER_GATE line.
 *
 * Which windows can be scored early is [StreamingWindows]; a window past the final speech end is simply not used. The
 * end-aligned tail window and the tiled window of a short question are scored by [finish].
 */
class StreamingSpeakerCheck(
    private val context: Context,
    private val spec: SpeakerModelSpec = VoiceProfile.activeSpec(context),
) : AudioQuestionRecorder.RecordingObserver {
    private val lock = Any()
    private var buffer = ShortArray(16_000 * 8)
    private var size = 0
    private val windows = StreamingWindows(spec.windowSamples)
    private val scores = HashMap<Int, Float>()
    @Volatile private var needed: Set<Int>? = null
    private val queue = Channel<Int>(Channel.UNLIMITED)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var scored = 0
    private val worker: Job = scope.launch {
        for (start in queue) {
            // After the endpoint only the windows the check will use are worth scoring.
            val keep = needed
            if (keep != null && start !in keep) continue
            val window = synchronized(lock) { SpeakerMath.window(buffer, start, spec.windowSamples) }
            val score = runCatching { VoiceProfile.windowScore(context, spec, window) }
                .onFailure { Log.w(TAG, "Window score failed: ${it.javaClass.simpleName}") }.getOrNull() ?: continue
            synchronized(lock) { scores[start] = score; scored++ }
        }
    }

    override fun onPcm(samples: ShortArray, count: Int) {
        synchronized(lock) {
            if (size + count > buffer.size) buffer = buffer.copyOf(maxOf(buffer.size * 2, size + count))
            System.arraycopy(samples, 0, buffer, size, count)
            size += count
            windows.feed(buffer, size).forEach { queue.trySend(it) }
        }
    }

    /** The check of the finished recording [pcm] (the same samples this observer was fed). */
    suspend fun finish(pcm: ShortArray, flow: String): SpeakerCheck {
        val started = System.nanoTime()
        needed = StreamingWindows.picked(pcm, spec.windowSamples).toSet()
        queue.close()
        worker.join()
        val cached = synchronized(lock) { HashMap(scores) }
        val waited = (System.nanoTime() - started) / 1_000_000
        return try {
            VoiceProfile.check(context, pcm, flow, spec, cached).also {
                Log.i(TAG, "SPEAKER_GATE_STREAM flow=$flow scoredWhileRecording=$scored waitedMs=$waited reason=${it.reason}")
            }
        } finally {
            scope.cancel()
        }
    }

    /** The question was dropped before [finish]. */
    fun cancel() {
        queue.close()
        scope.cancel()
    }

    private companion object {
        const val TAG = "StreamingSpeakerCheck"
    }
}
