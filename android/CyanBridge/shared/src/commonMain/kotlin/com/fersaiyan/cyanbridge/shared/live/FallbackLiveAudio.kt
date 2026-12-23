package com.fersaiyan.cyanbridge.shared.live

import com.fersaiyan.cyanbridge.shared.platform.PlatformLogger
import kotlin.concurrent.Volatile

/** [first] when it starts, else [second]: the glasses' Bluetooth microphone may refuse, the call link then still works. */
class FallbackLiveAudio(private val first: LiveAudioPort, private val second: LiveAudioPort) : LiveAudioPort {
    @Volatile private var active: LiveAudioPort = first

    override suspend fun begin(onPcm16k: (ByteArray) -> Unit, events: LiveAudioEvents): String? {
        active = first
        val problem = first.begin(onPcm16k, events) ?: return null
        PlatformLogger.w("GeminiLiveAudio", "$problem; Live uses its other microphone")
        first.end()
        active = second
        return second.begin(onPcm16k, events)
    }

    override fun play(pcm24k: ByteArray) = active.play(pcm24k)
    override fun interruptPlayback() = active.interruptPlayback()
    override val isPlaying: Boolean get() = active.isPlaying
    override fun end() = active.end()
    override fun describeRoute(): String = active.describeRoute()
    override fun takeInputStats(): LiveInputStats? = active.takeInputStats()
    override fun captureSummary(): String = active.captureSummary()
}
