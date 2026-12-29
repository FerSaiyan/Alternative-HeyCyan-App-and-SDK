package com.jieli.jl_audio_decode.opus

import com.jieli.jl_audio_decode.callback.OnDecodeStreamCallback
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The stand-in the MoYoung SDK calls for the glasses' microphone audio. */
class OpusManagerTest {
    private var time = 0L
    private val heard = mutableListOf<ByteArray>()
    private val manager = OpusManager { time }
    private val callback = object : OnDecodeStreamCallback {
        override fun onDecodeStream(data: ByteArray) { heard += data }
        override fun onStart() = Unit
        override fun onComplete(result: String) = Unit
        override fun onError(code: Int, message: String) = Unit
    }

    @Test
    fun passesBlocksThroughAndSeesANewDialogueAfterStopOrSilence() {
        assertFalse(manager.isDecodeStream())
        manager.startDecodeStream(callback)
        manager.writeAudioStream(byteArrayOf(1))
        assertEquals(1, heard.size)
        assertTrue(manager.isDecodeStream())

        manager.stopDecodeStream()
        assertFalse(manager.isDecodeStream())

        // A long dialogue stays one dialogue while blocks arrive.
        manager.startDecodeStream(callback)
        repeat(2) {
            time += 4_000
            manager.writeAudioStream(byteArrayOf(2))
        }
        assertTrue(manager.isDecodeStream())

        // A dropped link never stops the stream: silence does.
        manager.startDecodeStream(callback)
        time += 10_000
        assertFalse(manager.isDecodeStream())
    }
}
