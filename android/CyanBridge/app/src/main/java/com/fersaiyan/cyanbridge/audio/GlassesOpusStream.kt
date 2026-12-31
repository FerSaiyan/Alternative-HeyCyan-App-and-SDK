package com.fersaiyan.cyanbridge.audio

import kotlinx.coroutines.flow.StateFlow

/**
 * Glasses that send their microphone over Bluetooth LE as raw Opus: each payload is N x 40-byte packets, 16 kHz mono,
 * 20 ms each (EyeVue, MoYoung). [com.fersaiyan.cyanbridge.devices.eyevue.EyevueBleMicrophone] decodes it.
 */
interface GlassesOpusStream {
    /** A photo is on its way over the same link. */
    val photoTransferActive: StateFlow<Boolean>

    /** [background]: a recording during which the wake word still works. False when the glasses could not be asked. */
    suspend fun startMicStream(background: Boolean = false, listener: (ByteArray) -> Unit): Boolean

    /** Asks again for a stream [listener] still owns (the glasses stopped on their own). */
    suspend fun restartMicStream(listener: (ByteArray) -> Unit): Boolean

    /** Ends [listener]'s part (null: everyone's); the stream itself closes with the last one. */
    suspend fun stopMicStream(listener: ((ByteArray) -> Unit)? = null)
}
