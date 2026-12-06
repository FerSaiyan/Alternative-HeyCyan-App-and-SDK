package com.fersaiyan.cyanbridge.shared.live

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** One attempt of the platform to build and start its capture engine. */
sealed interface LiveCaptureStart {
    data object Started : LiveCaptureStart

    /** The input reported 0 Hz / 0 channels: the route is still switching. Retried shortly. */
    data class NoInputFormat(val detail: String) : LiveCaptureStart

    data class Failed(val detail: String) : LiveCaptureStart
}

/** Which microphone the supervisor captures from. */
enum class LiveCaptureInput { GLASSES, OTHER_GLASSES_INPUT, PHONE_MICROPHONE }

/** What the platform does for [LiveCaptureSupervisor]; called only from the supervisor's coroutine. */
interface LiveCaptureDriver {
    /** Stops any running engine, then builds and starts a new one (voice processing on its input when asked). */
    fun start(voiceProcessing: Boolean): LiveCaptureStart

    fun stop()

    val isRunning: Boolean

    /** The supervisor's clock time of the newest converted microphone buffer; 0 before any. */
    val lastBufferAtMs: Long

    /** Prefer another HFP input of the same glasses (they can be listed twice); false when there is none. */
    fun useOtherGlassesInput(): Boolean

    /** Prefer the iPhone microphone (Gemini still on the glasses' speakers when possible); false when impossible. */
    fun usePhoneMicrophone(): Boolean

    /** One line about the session and route for the step logs. */
    fun describe(): String
}

data class LiveCaptureSettings(
    /** Buffers must arrive within this after a start, and never stop for longer. */
    val watchdogMs: Long = 1_500L,
    val checkIntervalMs: Long = 250L,
    /** A 0 Hz input is retried this many times, [zeroFormatWaitMs] apart, before the attempt counts as failed. */
    val zeroFormatRetries: Int = 3,
    val zeroFormatWaitMs: Long = 400L,
    val minBackoffMs: Long = 200L,
    val maxBackoffMs: Long = 2_000L,
    /** After this long without audio the glasses' other HFP input is tried (when there is one)... */
    val sameInputMs: Long = 4_500L,
    /** ...and after this long the iPhone microphone. */
    val glassesBudgetMs: Long = 8_000L,
    /** Without audio from the iPhone microphone either for this long, Live ends with an error. */
    val phoneBudgetMs: Long = 8_000L,
    /** Apple voice processing only on the iPhone microphone; over HFP it switched the session to VoiceChat and stopped the engine. */
    val voiceProcessingOnPhoneMic: Boolean = false,
)

/**
 * Keeps the Live microphone delivering audio. One serialized loop owns every engine (re)start, so a
 * failed rebuild always leads to the next attempt (device run 2, 2026-11-25: a rebuild that met a
 * 0 Hz input left the old ladder waiting behind an "already scheduled" flag, and the microphone
 * never came back).
 *
 * While the session runs, the loop checks every [LiveCaptureSettings.checkIntervalMs], and at once
 * on [poke] (engine configuration or route change). With the engine stopped, or no buffer for
 * [LiveCaptureSettings.watchdogMs], it restarts with backoff (200 ms doubling to 2 s). A 0 Hz input
 * is retried after 400 ms up to 3 times within one attempt. Without audio for
 * [LiveCaptureSettings.sameInputMs] it tries the other HFP input, and after
 * [LiveCaptureSettings.glassesBudgetMs] the iPhone microphone; after
 * [LiveCaptureSettings.phoneBudgetMs] more it gives up. Audio that flows again resets the budget.
 * Every step goes to [Listener.onStep].
 */
class LiveCaptureSupervisor(
    private val scope: CoroutineScope,
    private val driver: LiveCaptureDriver,
    private val clock: () -> Long,
    private val settings: LiveCaptureSettings = LiveCaptureSettings(),
    private val listener: Listener,
) {
    interface Listener {
        /** A log line for every decision. */
        fun onStep(message: String)

        /** The first buffers after a (re)start: "Microphone OK (start #k)". */
        fun onHealthy(message: String) {}

        /** Shown to the user (the iPhone microphone fallback). */
        fun onNotice(detail: String) {}

        /** No microphone audio at all: the session ends with this. */
        fun onGaveUp(detail: String) {}
    }

    private val pokes = Channel<String>(Channel.CONFLATED)
    private var job: Job? = null
    private var paused = false
    private var voiceProcessing = false
    private var problemSinceMs = 0L
    private var triedOtherInput = false

    var input: LiveCaptureInput = LiveCaptureInput.GLASSES
        private set

    /** Engine start attempts this session (a 0 Hz retry is an attempt too). */
    var starts: Int = 0
        private set

    var healthy: Boolean = false
        private set

    val isRunning: Boolean get() = job?.isActive == true

    fun begin(onPhoneMicrophone: Boolean = false) {
        job?.cancel()
        input = if (onPhoneMicrophone) LiveCaptureInput.PHONE_MICROPHONE else LiveCaptureInput.GLASSES
        voiceProcessing = input == LiveCaptureInput.PHONE_MICROPHONE && settings.voiceProcessingOnPhoneMic
        starts = 0
        healthy = false
        paused = false
        triedOtherInput = false
        problemSinceMs = clock()
        job = scope.launch { loop() }
    }

    /** A hint (route or configuration change): the loop checks the engine now instead of at its next tick. */
    fun poke(reason: String) {
        pokes.trySend(reason)
    }

    /** An audio interruption (call, Siri): nothing is restarted until [resume]. */
    fun pause(reason: String) {
        paused = true
        listener.onStep("Capture paused: $reason")
    }

    fun resume(reason: String) {
        paused = false
        problemSinceMs = clock()
        healthy = false
        pokes.trySend("resume: $reason")
    }

    fun end() {
        job?.cancel()
        job = null
    }

    private suspend fun loop() {
        var needsStart = true
        var startedAtMs = 0L
        var backoffMs = 0L
        var reason = "begin"
        while (true) {
            if (paused) {
                val why = pokes.receive()
                if (why.startsWith("resume")) {
                    needsStart = true
                    reason = why
                }
                continue
            }
            if (needsStart) {
                val result = startWithRetries(reason)
                if (result == LiveCaptureStart.Started) {
                    needsStart = false
                    startedAtMs = clock()
                } else {
                    when (advanceIfDue(lookAheadMs = nextBackoff(backoffMs) + settings.watchdogMs)) {
                        Ladder.GAVE_UP -> return
                        Ladder.SWITCHED -> backoffMs = 0L
                        Ladder.SAME -> Unit
                    }
                    backoffMs = nextBackoff(backoffMs)
                    listener.onStep("Capture start failed (${describeResult(result)}); next attempt on $input in $backoffMs ms")
                    delay(backoffMs)
                    reason = "retry after a failed start"
                    continue
                }
            }
            val hint = withTimeoutOrNull(settings.checkIntervalMs) { pokes.receive() }
            if (paused) continue
            if (hint != null && hint.startsWith("resume")) {
                needsStart = true
                reason = hint
                continue
            }
            val now = clock()
            val last = driver.lastBufferAtMs
            val flowing = last > 0L && last >= startedAtMs && now - last <= settings.watchdogMs
            if (flowing) {
                if (!healthy) {
                    healthy = true
                    backoffMs = 0L
                    problemSinceMs = now
                    listener.onHealthy(
                        "Microphone OK (start #$starts): first buffer ${last - startedAtMs} ms after the start on $input, " +
                            "voiceProcessing=$voiceProcessing | ${driver.describe()}",
                    )
                }
                continue
            }
            if (healthy) {
                healthy = false
                problemSinceMs = now
                listener.onStep("Microphone stalled: no buffer for ${now - last} ms, engine running=${driver.isRunning} | ${driver.describe()}")
            }
            val running = driver.isRunning
            val quietMs = now - maxOf(startedAtMs, last)
            if (running && quietMs < settings.watchdogMs) {
                if (hint != null) listener.onStep("Capture check after $hint: engine running, waiting for buffers (${quietMs} ms)")
                continue
            }
            val why = if (!running) "engine not running" + (hint?.let { " after $it" } ?: "") else "no microphone buffer for $quietMs ms"
            when (advanceIfDue(lookAheadMs = nextBackoff(backoffMs) + settings.watchdogMs)) {
                Ladder.GAVE_UP -> return
                Ladder.SWITCHED -> backoffMs = 0L
                Ladder.SAME -> Unit
            }
            if (input == LiveCaptureInput.PHONE_MICROPHONE && voiceProcessing && running) {
                voiceProcessing = false
                listener.onStep("Voice processing gave no audio on the iPhone microphone; turning it off")
            }
            backoffMs = nextBackoff(backoffMs)
            listener.onStep("Capture step: $why -> restart on $input in $backoffMs ms (start #${starts + 1})")
            delay(backoffMs)
            needsStart = true
            reason = why
        }
    }

    /** One attempt: a 0 Hz input is waited for and retried before it counts as failed. */
    private suspend fun startWithRetries(reason: String): LiveCaptureStart {
        var result: LiveCaptureStart = LiveCaptureStart.Failed("not started")
        for (attempt in 0..settings.zeroFormatRetries) {
            starts++
            result = driver.start(voiceProcessing)
            when (result) {
                LiveCaptureStart.Started -> {
                    listener.onStep("Capture start #$starts ($reason): input=$input voiceProcessing=$voiceProcessing | ${driver.describe()}")
                    return result
                }
                is LiveCaptureStart.NoInputFormat -> {
                    if (attempt == settings.zeroFormatRetries) return result
                    listener.onStep(
                        "Capture start #$starts: input format 0 Hz (${result.detail}); retry ${attempt + 1}/${settings.zeroFormatRetries} " +
                            "in ${settings.zeroFormatWaitMs} ms",
                    )
                    delay(settings.zeroFormatWaitMs)
                }
                is LiveCaptureStart.Failed -> return result
            }
        }
        return result
    }

    private enum class Ladder { SAME, SWITCHED, GAVE_UP }

    /**
     * Moves down the ladder when the current input would use up its time before the next verdict
     * ([lookAheadMs] = next backoff + watchdog), so the iPhone microphone comes within about
     * [LiveCaptureSettings.glassesBudgetMs] of the last audio, not one more round later.
     */
    private fun advanceIfDue(lookAheadMs: Long): Ladder {
        val elapsed = clock() - problemSinceMs
        val byNextVerdict = elapsed + lookAheadMs
        var switched = false
        if (input == LiveCaptureInput.GLASSES && byNextVerdict >= settings.sameInputMs && !triedOtherInput) {
            triedOtherInput = true
            if (driver.useOtherGlassesInput()) {
                input = LiveCaptureInput.OTHER_GLASSES_INPUT
                switched = true
                listener.onStep("No microphone audio for $elapsed ms: switching to the glasses' other HFP input | ${driver.describe()}")
            } else {
                listener.onStep("No microphone audio for $elapsed ms; the glasses have no other HFP input")
            }
        }
        if (input != LiveCaptureInput.PHONE_MICROPHONE && byNextVerdict >= settings.glassesBudgetMs) {
            if (!driver.usePhoneMicrophone()) {
                giveUp("the glasses microphone sent no audio for $elapsed ms and the iPhone microphone is unavailable")
                return Ladder.GAVE_UP
            }
            input = LiveCaptureInput.PHONE_MICROPHONE
            voiceProcessing = settings.voiceProcessingOnPhoneMic
            problemSinceMs = clock()
            listener.onStep("No glasses microphone audio for $elapsed ms: switching to the iPhone microphone | ${driver.describe()}")
            listener.onNotice("Using the iPhone microphone: the glasses microphone sent no audio")
            return Ladder.SWITCHED
        }
        if (input == LiveCaptureInput.PHONE_MICROPHONE && elapsed >= settings.phoneBudgetMs) {
            giveUp("no audio from the iPhone microphone either for $elapsed ms")
            return Ladder.GAVE_UP
        }
        return if (switched) Ladder.SWITCHED else Ladder.SAME
    }

    private fun giveUp(detail: String) {
        listener.onStep("Capture gave up after $starts starts: $detail")
        driver.stop()
        listener.onGaveUp("No microphone audio reached Live ($detail). Check the glasses' Bluetooth connection and start Live again.")
    }

    private fun nextBackoff(previous: Long): Long =
        if (previous <= 0L) settings.minBackoffMs else (previous * 2).coerceAtMost(settings.maxBackoffMs)

    private fun describeResult(result: LiveCaptureStart): String = when (result) {
        LiveCaptureStart.Started -> "started"
        is LiveCaptureStart.NoInputFormat -> "input format 0 Hz: ${result.detail}"
        is LiveCaptureStart.Failed -> result.detail
    }
}
