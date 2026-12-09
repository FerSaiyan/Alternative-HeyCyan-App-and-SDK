package com.fersaiyan.cyanbridge.ai.speaker

import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlin.concurrent.Volatile
import kotlin.time.TimeSource

/**
 * "Answer only my voice" while the question is recorded, for platforms on [VoiceProfileEngine] (iOS): Android's
 * StreamingSpeakerCheck (on with the latency features, LatencyExperiments). Every 2 s window the check could pick is
 * scored as soon as its audio is in ([StreamingWindows]), so after the endpoint at most the last window (or a short
 * question's single tiled window) is left. [finish] gives the same [SpeakerCheck] as [VoiceProfileEngine.check] on the
 * whole recording: same speech trim, windows, verdict, fail-open reasons and SPEAKER_GATE line.
 */
class StreamingSpeakerScorer(
    private val engine: VoiceProfileEngine,
    /** Scores the windows off the recording's thread (Android: Dispatchers.Default). */
    scope: CoroutineScope,
    private val spec: SpeakerModelSpec = engine.activeSpec(),
    private val log: (String) -> Unit = {},
) {
    private val lock = SynchronizedObject()
    private var buffer = ShortArray(SpeakerMath.SAMPLE_RATE * 8)
    private var size = 0
    private val windows = StreamingWindows(spec.windowSamples)
    private val scores = HashMap<Int, Float>()
    @Volatile private var needed: Set<Int>? = null
    private val queue = Channel<Int>(Channel.UNLIMITED)
    private var scored = 0
    private val worker: Job = scope.launch {
        for (start in queue) {
            // After the endpoint only the windows the check will use are worth scoring.
            val keep = needed
            if (keep != null && start !in keep) continue
            val window = synchronized(lock) { SpeakerMath.window(buffer, start, spec.windowSamples) }
            val score = try {
                engine.windowScore(spec, window)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                log("Window score failed: ${error::class.simpleName}")
                null
            } ?: continue
            synchronized(lock) {
                scores[start] = score
                scored++
            }
        }
    }

    /** 16 kHz PCM16 of the question as it is recorded: the same samples [finish] gets, in order. */
    fun onPcm(samples: ShortArray, count: Int = samples.size) {
        if (count <= 0) return
        synchronized(lock) {
            if (size + count > buffer.size) buffer = buffer.copyOf(maxOf(buffer.size * 2, size + count))
            samples.copyInto(buffer, size, 0, count)
            size += count
            windows.feed(buffer, size).forEach { queue.trySend(it) }
        }
    }

    /** The check of the finished recording [pcm] (the same samples this scorer was fed). */
    suspend fun finish(pcm: ShortArray, flow: String): SpeakerCheck {
        val started = TimeSource.Monotonic.markNow()
        needed = StreamingWindows.picked(pcm, spec.windowSamples).toSet()
        queue.close()
        worker.join()
        val cached = synchronized(lock) { HashMap(scores) }
        val waited = started.elapsedNow().inWholeMilliseconds
        return engine.check(pcm, flow, spec, cached).also {
            log("SPEAKER_GATE_STREAM flow=$flow scoredWhileRecording=$scored waitedMs=$waited reason=${it.reason}")
        }
    }

    /** The question was dropped before [finish]. */
    fun cancel() {
        queue.close()
        worker.cancel()
    }
}
