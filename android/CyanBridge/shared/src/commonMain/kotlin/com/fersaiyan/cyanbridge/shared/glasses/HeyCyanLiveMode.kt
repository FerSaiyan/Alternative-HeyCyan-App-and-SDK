package com.fersaiyan.cyanbridge.shared.glasses

import com.fersaiyan.cyanbridge.glasses.offlineauth.HeyCyanAuthProtocol
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** How the glasses took a live video start. */
enum class HeyCyanLiveStart { STARTED, LOW_BATTERY, NO_ANSWER }

/**
 * The HeyCyan glasses' live mode, from the start command to the answered stop. The glasses acknowledge a start after
 * 3.5 to 4.2 seconds (93 recorded starts) and lose a stop that comes before that; their camera then stays on until they
 * are switched off. So a stop waits for the acknowledgement, and is sent again when that comes only after it.
 *
 * One per process: a stop outlives the screen that asked for it, and the next start waits for it. One thread.
 */
class HeyCyanLiveMode(
    private val clockMs: () -> Long,
    private val isConnected: () -> Boolean,
    private val sendStart: () -> Unit,
    private val sendStop: () -> Unit,
    private val log: (String) -> Unit = {},
) {
    private val turn = Mutex()

    /** When the start that no stop followed yet was sent. */
    private var startedAtMs: Long? = null
    private var startReply = CompletableDeferred<HeyCyanLiveStart>()
    private var stopReply = CompletableDeferred<Unit>()

    /** The last stop went out without an acknowledged start, so the glasses may have lost it. */
    private var stopAgain = false

    /** Bluetooth was gone when the stop was due. */
    private var stopOwed = false

    /** A reply frame of the glasses, or its first piece. */
    fun onFrame(frame: ByteArray) {
        if (frame.size < 9 || (frame[0].toInt() and 0xFF) != 0xBC || (frame[1].toInt() and 0xFF) != HeyCyanAuthProtocol.CMD_CAMERA) return
        onReply(dataType = frame[7].toInt(), workType = frame[8].toInt())
    }

    fun onReply(dataType: Int, workType: Int) {
        if (dataType != HeyCyanControlReply.WORK_MODE) return
        when {
            HeyCyanControlReply.isLowBattery(dataType, workType) -> if (startedAtMs != null && startReply.complete(HeyCyanLiveStart.LOW_BATTERY)) {
                startedAtMs = null // Nothing runs, so there is nothing to stop.
            }
            workType == HeyCyanControlReply.LIVE_START -> {
                startReply.complete(HeyCyanLiveStart.STARTED)
                if (stopAgain) {
                    stopAgain = false
                    log("live mode started after its stop; stopping it again")
                    send(sendStop)
                }
            }
            workType == HeyCyanControlReply.LIVE_STOP -> stopReply.complete(Unit)
        }
    }

    /** Pictures came: live mode runs, whether or not its acknowledgement was seen. */
    fun onPictures() {
        if (startedAtMs != null) startReply.complete(HeyCyanLiveStart.STARTED)
    }

    /**
     * Starts live mode and waits for the acknowledgement. Without one it is stopped and started once more; on
     * [HeyCyanLiveStart.NO_ANSWER] and after a cancellation [stop] still has to follow. Throws when the command cannot
     * be sent. [beforeStop] ends whatever still talks to the glasses' camera.
     */
    suspend fun start(beforeStop: suspend () -> Unit = {}): HeyCyanLiveStart = turn.withLock {
        repeat(STARTS) { attempt ->
            stopAgain = false
            stopOwed = false
            startReply = CompletableDeferred()
            startedAtMs = clockMs()
            try {
                sendStart()
            } catch (error: Exception) {
                startedAtMs = null
                throw error
            }
            withTimeoutOrNull(START_REPLY_MS) { startReply.await() }?.let { return it }
            log("no acknowledgement of the live start ${attempt + 1} of $STARTS")
            if (attempt + 1 < STARTS) {
                beforeStop()
                sendStopAndWait()
                // An acknowledgement now brings a second stop ([onReply]); the pause is meant to follow the last one.
                if (withTimeoutOrNull(RESTART_PAUSE_MS) { startReply.await() } != null) delay(RESTART_PAUSE_MS)
            }
        }
        HeyCyanLiveStart.NO_ANSWER
    }

    /** Ends live mode, also for a cancelled caller. Does nothing when it was not started. */
    suspend fun stop() = withContext(NonCancellable) {
        turn.withLock {
            val startedAt = startedAtMs ?: return@withLock
            while (!startReply.isCompleted && isConnected() && clockMs() - startedAt < START_REPLY_MS) delay(POLL_MS)
            if (startedAtMs == null) return@withLock // Low battery.
            if (isConnected()) return@withLock sendStopAndWait()
            log("no Bluetooth for the live stop; it follows with the next connection")
            startedAtMs = null
            stopOwed = true
        }
    }

    /** The glasses are back and take commands: sends the stop that a lost Bluetooth link held back. */
    suspend fun onReconnected() = turn.withLock {
        if (!stopOwed || !isConnected()) return@withLock
        stopOwed = false
        sendStopAndWait()
    }

    private suspend fun sendStopAndWait() {
        stopReply = CompletableDeferred()
        stopAgain = !startReply.isCompleted
        startedAtMs = null
        send(sendStop)
        if (withTimeoutOrNull(STOP_REPLY_MS) { stopReply.await() } == null) log("no answer to the live stop")
    }

    private fun send(command: () -> Unit) {
        try {
            command()
        } catch (error: Exception) {
            log("live stop not sent: ${error.message}")
        }
    }

    companion object {
        /** Twice the latest acknowledgement seen. */
        const val START_REPLY_MS = 8_000L
        const val STOP_REPLY_MS = 2_000L
        const val RESTART_PAUSE_MS = 2_000L
        private const val STARTS = 2
        private const val POLL_MS = 50L
    }
}
