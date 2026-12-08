package com.fersaiyan.cyanbridge.hil.audio

import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.fersaiyan.cyanbridge.ai.live.GeminiLiveClient
import com.fersaiyan.cyanbridge.ai.live.GeminiLiveDebugEndpoint
import com.fersaiyan.cyanbridge.ai.live.GeminiLiveSpeakerFilter
import com.fersaiyan.cyanbridge.ai.live.GeminiLiveState
import com.fersaiyan.cyanbridge.ai.live.VoiceProfileLiveSpeakerFilter
import com.fersaiyan.cyanbridge.ai.speaker.VoiceProfile
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * "Answer only my voice" on Gemini Live, end to end on a device: the real client, the real speaker model and
 * voice profile, a real WebSocket to a fake Live server (set with GeminiLiveDebugReceiver `--es url`), and
 * public LibriSpeech clips offered as real-time 40 ms packets ([GeminiLiveClient.offerGlassesPcm]).
 *
 * Setup (host): enroll speaker A (or stage A's three phrases and the speaker model), push the clips to
 * `files/vf_clips/` in the app's private files dir (run-as), run the fake server, which logs what arrives. Skipped
 * unless all of that is there. Logcat tag `LiveSpeakerGateHil` gives each clip's start time (numbers only).
 */
@RunWith(AndroidJUnit4::class)
class LiveSpeakerGateHilTest {
    private val ctx = InstrumentationRegistry.getInstrumentation().targetContext

    @Test
    fun wearerIsBurstOtherVoiceIsSilenced() {
        val clips = File(ctx.filesDir, "vf_clips")
        val wearer = File(clips, "A_q1.wav")
        val other = File(clips, "B_q2.wav")
        val wearer2 = File(clips, "A_q2.wav")
        assumeTrue("clips missing", wearer.isFile && other.isFile && wearer2.isFile)
        assumeTrue("voice filter off", VoiceProfile.filterActive(ctx))
        val tokens = GeminiLiveDebugEndpoint.tokenProvider(ctx)
        assumeTrue("no debug Live endpoint", tokens != null)

        val answers = CopyOnWriteArrayList<Boolean>()
        val real = VoiceProfileLiveSpeakerFilter(ctx)
        val filter = object : GeminiLiveSpeakerFilter {
            override fun active() = real.active()
            override suspend fun prewarm() = real.prewarm()
            override suspend fun check(pcm: ShortArray) = real.check(pcm).also { answers += it }
        }
        val listening = java.util.concurrent.atomic.AtomicBoolean(false)
        val client = GeminiLiveClient(ctx, object : GeminiLiveClient.Listener {
            override fun onStateChanged(state: GeminiLiveState, detail: String) {
                if (state == GeminiLiveState.LISTENING) listening.set(true)
            }
            override fun onInterrupted() = Unit
            override fun onNetworkChanged(available: Boolean) = Unit
        }, tokenProvider = tokens, externalPcmInput = true, speakerFilter = filter)
        try {
            client.start(language = "en-US", imagePrompt = "Describe what you can see.")
            val until = System.currentTimeMillis() + 30_000
            while (!listening.get() && System.currentTimeMillis() < until) Thread.sleep(50)
            check(listening.get()) { "Live did not reach LISTENING" }
            Thread.sleep(6_000) // the template and model load (prewarm)
            val feeder = Feeder(client)
            feeder.silence(1_000)
            listOf("A_q1" to wearer, "B_q2" to other, "A_q2" to wearer2).forEach { (name, file) ->
                Log.i(TAG, "clip=$name startMs=${System.currentTimeMillis()}")
                feeder.play(readWav(file))
                Log.i(TAG, "clip=$name endMs=${System.currentTimeMillis()}")
                feeder.silence(2_000)
            }
            Log.i(TAG, "answers=$answers")
            assertEquals(listOf(true, false, true), answers.toList())
        } finally {
            client.close()
        }
    }

    /** Real-time 40 ms packets, as the Live microphone sends them. */
    private class Feeder(private val client: GeminiLiveClient) {
        private var next = System.nanoTime()

        fun silence(ms: Int) = play(ShortArray(16 * ms))

        fun play(pcm: ShortArray) {
            var offset = 0
            while (offset < pcm.size) {
                val end = minOf(offset + PACKET, pcm.size)
                client.offerGlassesPcm(pcm.copyOfRange(offset, end), 16_000)
                offset = end
                next += 40_000_000L
                val wait = next - System.nanoTime()
                if (wait > 0) Thread.sleep(wait / 1_000_000, (wait % 1_000_000).toInt())
            }
        }
    }

    private fun readWav(file: File): ShortArray {
        val bytes = file.readBytes()
        val buffer = java.nio.ByteBuffer.wrap(bytes, 44, bytes.size - 44).order(java.nio.ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        return ShortArray(buffer.remaining()).also { buffer.get(it) }
    }

    private companion object {
        const val TAG = "LiveSpeakerGateHil"
        const val PACKET = 640
    }
}
