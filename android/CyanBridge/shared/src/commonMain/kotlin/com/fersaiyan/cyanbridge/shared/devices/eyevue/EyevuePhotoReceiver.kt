package com.fersaiyan.cyanbridge.shared.devices.eyevue

import com.fersaiyan.cyanbridge.shared.platform.platformElapsedRealtimeMillis
import kotlin.concurrent.Volatile
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The AA15 photo stream with its deadlines applied: every photo that was asked for ([arm]) or started arriving ends in
 * exactly one [onFinished], also when the glasses never answer or the end of the stream is lost.
 */
class EyevuePhotoReceiver(
    scope: CoroutineScope,
    private val clock: () -> Long = ::platformElapsedRealtimeMillis,
    /** Image frames start arriving; runs before the first one is added. */
    private val onStreamStart: () -> Unit = {},
    private val onFinished: (EyevuePhotoResult) -> Unit,
) {
    private val assembler = EyevuePhotoAssembler(clock = clock)

    /** Wakes the deadline loop when a transfer is armed or starts. */
    private val kick = Channel<Unit>(Channel.CONFLATED)
    private val _transferActive = MutableStateFlow(false)

    /** An AI photo was requested or is arriving; false once it completed, failed or timed out. */
    val transferActive: StateFlow<Boolean> = _transferActive.asStateFlow()

    /** Image frames are arriving. */
    val receiving: Boolean get() = assembler.receiving

    /** The last finished transfer. */
    @Volatile var lastResult: EyevuePhotoResult? = null
        private set

    init {
        scope.launch {
            while (true) {
                val deadline = assembler.nextDeadline()
                if (deadline == null) {
                    kick.receive()
                    continue
                }
                val wait = deadline - clock()
                if (wait > 0) {
                    withTimeoutOrNull(wait) { kick.receive() }
                } else {
                    assembler.expire()?.let(::finish)
                }
            }
        }
    }

    /** Before the photo command is sent. */
    fun arm() {
        assembler.arm()
        _transferActive.value = true
        kick.trySend(Unit)
    }

    /** Feeds one AA15 notification. */
    fun append(packet: ByteArray) {
        val starting = !assembler.receiving &&
            EyevuePhotoAssembler.parseFrame(packet)?.commandId.let {
                it == EyevueProtocol.CMD_RECEIVE_PHOTO_DATA_START || it == EyevueProtocol.CMD_RECEIVE_PHOTO_DATA
            }
        if (starting) onStreamStart()
        val result = assembler.append(packet)
        if (starting && assembler.receiving) {
            _transferActive.value = true
            kick.trySend(Unit)
        }
        result?.let(::finish)
    }

    /** Forgets the transfer without reporting it (link lost, capture given up). */
    fun reset() {
        assembler.reset()
        _transferActive.value = false
    }

    private fun finish(result: EyevuePhotoResult) {
        lastResult = result
        _transferActive.value = false
        onFinished(result)
    }
}
