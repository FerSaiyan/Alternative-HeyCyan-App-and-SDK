package com.fersaiyan.cyanbridge.devices.moyoung

import android.util.Log
import com.fersaiyan.cyanbridge.audio.VendorPcmMicrophone
import com.fersaiyan.cyanbridge.devices.memomind.MemoMindOpusDecoder
import com.fersaiyan.cyanbridge.shared.customization.GlassesMicFraming
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch

/**
 * The glasses' own microphone, open only after their wake word: they then stream blocks of four 40-byte Opus packets
 * (16 kHz mono, 20 ms each) until the phone ends the dialogue or 30 s pass. One instance per recording.
 */
internal class MoyoungMicrophone(private val manager: MoyoungW620Manager) : VendorPcmMicrophone {
    override val sampleRateHz: Int = MemoMindOpusDecoder.SAMPLE_RATE

    /** The glasses have no echo cancellation: the spoken cue must not be recorded. */
    override val opensAfterCue: Boolean = true

    private val blocks = Channel<ByteArray>(capacity = 64, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    override suspend fun open(owner: String, onPcm: (ByteArray) -> Unit) {
        val decoder = MemoMindOpusDecoder().apply { start() }
        CoroutineScope(Dispatchers.IO).launch {
            var count = 0
            try {
                for (block in blocks) {
                    count++
                    GlassesMicFraming.fixedPackets(block, PACKET_BYTES)
                        .forEach { packet -> decoder.decode(packet).takeIf { it.isNotEmpty() }?.let(onPcm) }
                }
            } finally {
                decoder.release()
                Log.i("MoyoungW620", "Glasses microphone closed after $count blocks")
            }
        }
        manager.listenToVoice { blocks.trySend(it) }
    }

    override fun close(owner: String) {
        manager.endVoice()
        blocks.close()
    }

    private companion object {
        const val PACKET_BYTES = 40
    }
}
