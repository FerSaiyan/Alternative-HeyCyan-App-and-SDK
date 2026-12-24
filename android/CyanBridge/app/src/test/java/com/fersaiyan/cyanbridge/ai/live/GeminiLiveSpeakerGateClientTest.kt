package com.fersaiyan.cyanbridge.ai.live

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.fersaiyan.cyanbridge.ai.speaker.LiveSpeakerGate
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import okhttp3.Request
import okhttp3.WebSocket
import okio.ByteString
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.util.Collections
import kotlin.math.PI
import kotlin.math.sin

/**
 * "Answer only my voice" on Gemini Live through the real [GeminiLiveClient]: glasses PCM in, WebSocket audio
 * messages out, with a scripted speaker check. The gate itself is covered by LiveSpeakerGateTest (shared).
 */
@RunWith(RobolectricTestRunner::class)
class GeminiLiveSpeakerGateClientTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val socket = RecordingWebSocket()
    private val filter = ScriptedFilter()
    private lateinit var client: GeminiLiveClient

    @Before
    fun setUp() {
        client = GeminiLiveClient(context, object : GeminiLiveClient.Listener {
            override fun onStateChanged(state: GeminiLiveState, detail: String) = Unit
            override fun onInterrupted() = Unit
            override fun onNetworkChanged(available: Boolean) = Unit
        }, externalPcmInput = true, speakerFilter = filter)
        field("socket").set(client, socket)
        val session = field("session").get(client) as GeminiLiveSessionState
        session.tokenConfig = LiveTokenConfig(
            token = "", model = "models/test-live", websocketUrl = "wss://example.invalid/live",
            expiresAtMs = Long.MAX_VALUE, reservationId = "direct",
        )
        session.active.set(true)
        session.setupComplete.set(true)
        (field("audio").get(client) as GeminiLiveAudioIo).captureEnabled.set(true)
        // What start() does once the filter reads as on.
        field("speakerGate").set(client, LiveSpeakerGate())
    }

    @After
    fun tearDown() {
        client.close()
    }

    @Test
    fun `wearer speech is held until the check, then sent in one burst and live after it`() {
        repeat(3) { client.offerGlassesPcm(silence(), 16_000) }
        assertEquals(3, audioMessages().size)
        repeat(20) { client.offerGlassesPcm(speech(), 16_000) }
        val pcm = runBlocking { filter.requested.await() }
        assertTrue("scored the held utterance", pcm.size >= 12_800)
        assertEquals("nothing sent while held", 3, audioMessages().size)

        filter.answer.complete(true)
        awaitMessages(23)
        assertTrue(audioMessages().drop(3).all { it.any { b -> b != 0.toByte() } })
        client.offerGlassesPcm(speech(), 16_000)
        assertEquals("live after the burst", 24, audioMessages().size)
    }

    @Test
    fun `another voice reaches Live only as silence`() {
        repeat(20) { client.offerGlassesPcm(speech(), 16_000) }
        runBlocking { filter.requested.await() }
        filter.answer.complete(false)
        awaitMessages(20)
        repeat(5) { client.offerGlassesPcm(speech(), 16_000) }
        val audio = audioMessages()
        assertEquals(25, audio.size)
        assertTrue("every packet is silence", audio.all { packet -> packet.all { it == 0.toByte() } })
    }

    @Test
    fun `a check that never answers fails open after the timeout`() {
        repeat(20) { client.offerGlassesPcm(speech(), 16_000) }
        runBlocking { filter.requested.await() }
        // No answer: the client's timer releases the held audio after the gate's 1.5 s.
        awaitMessages(20, timeoutMs = 4_000)
        assertTrue(audioMessages().all { it.any { b -> b != 0.toByte() } })
    }

    @Test
    fun `pausing the stream releases held audio before audioStreamEnd`() {
        repeat(10) { client.offerGlassesPcm(speech(), 16_000) }
        assertTrue(audioMessages().isEmpty())
        client.pauseForBackground()
        assertEquals(10, audioMessages().size)
        assertEquals("""{"realtimeInput":{"audioStreamEnd":true}}""", socket.sent.last())
    }

    @Test
    fun `the app's own cue reaches Live only as silence`() {
        field("speakerGate").set(client, null)
        client.ownSpeech(true)
        repeat(5) { client.offerGlassesPcm(speech(), 16_000) }
        client.ownSpeech(false)
        client.offerGlassesPcm(speech(), 16_000)
        assertTrue("cue and its echo", audioMessages().size == 6 && audioMessages().all { packet -> packet.all { it == 0.toByte() } })
        Thread.sleep(600)
        client.offerGlassesPcm(speech(), 16_000)
        assertTrue("the user again", audioMessages().last().any { it != 0.toByte() })
    }

    private fun audioMessages(): List<ByteArray> = synchronized(socket.sent) {
        socket.sent.mapNotNull { text ->
            JSONObject(text).optJSONObject("realtimeInput")?.optJSONObject("audio")?.getString("data")
                ?.let { java.util.Base64.getDecoder().decode(it) }
        }
    }

    private fun awaitMessages(count: Int, timeoutMs: Long = 2_000) {
        val until = System.currentTimeMillis() + timeoutMs
        while (audioMessages().size < count && System.currentTimeMillis() < until) Thread.sleep(10)
        assertEquals(count, audioMessages().size)
    }

    private fun speech() = pcm { (4_000 * sin(2 * PI * 220 * it / 16_000.0)).toInt().toShort() }
    private fun silence() = pcm { 0 }
    private fun pcm(sample: (Int) -> Short) = ShortArray(640, sample)

    private fun field(name: String) = GeminiLiveClient::class.java.getDeclaredField(name).apply { isAccessible = true }

    private class ScriptedFilter : GeminiLiveSpeakerFilter {
        val requested = CompletableDeferred<ShortArray>()
        val answer = CompletableDeferred<Boolean>()
        override fun active() = true
        override suspend fun prewarm() = Unit
        override suspend fun check(pcm: ShortArray): Boolean {
            requested.complete(pcm)
            return answer.await()
        }
    }

    private class RecordingWebSocket : WebSocket {
        val sent: MutableList<String> = Collections.synchronizedList(mutableListOf())
        override fun request(): Request = Request.Builder().url("https://example.invalid/").build()
        override fun queueSize(): Long = 0
        override fun send(text: String): Boolean = sent.add(text)
        override fun send(bytes: ByteString): Boolean = error("binary frames are not used")
        override fun close(code: Int, reason: String?): Boolean = true
        override fun cancel() = Unit
    }
}
