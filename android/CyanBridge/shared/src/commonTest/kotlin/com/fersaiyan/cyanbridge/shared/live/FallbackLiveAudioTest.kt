package com.fersaiyan.cyanbridge.shared.live

import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class FallbackLiveAudioTest {
    private class Audio(private val problem: String?) : LiveAudioPort {
        val calls = mutableListOf<String>()
        override suspend fun begin(onPcm16k: (ByteArray) -> Unit, events: LiveAudioEvents): String? = problem.also { calls += "begin" }
        override fun play(pcm24k: ByteArray) { calls += "play" }
        override fun interruptPlayback() = Unit
        override val isPlaying = false
        override fun end() { calls += "end" }
    }

    private val events = object : LiveAudioEvents {
        override fun onInterruption(began: Boolean) = Unit
        override fun onRouteChanged(description: String) = Unit
        override fun onCaptureError(detail: String) = Unit
    }

    @Test
    fun theSecondMicrophoneTakesOverOnlyWhenTheFirstDoesNotStart() = runTest {
        for (problem in listOf(null, "refused")) {
            val first = Audio(problem)
            val second = Audio(null)
            val audio = FallbackLiveAudio(first, second)
            assertNull(audio.begin({}, events))
            audio.play(ByteArray(2))
            audio.end()
            assertEquals(listOf("begin") + if (problem == null) listOf("play", "end") else listOf("end"), first.calls)
            assertEquals(if (problem == null) emptyList() else listOf("begin", "play", "end"), second.calls)
        }
    }
}
