package com.fersaiyan.cyanbridge.shared.devices.eyevue

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

@OptIn(ExperimentalCoroutinesApi::class)
class EyevueHotspotTest {
    private class FakePort(
        override val batteryPercent: Int? = 80,
        override val isRecording: Boolean = false,
        val starts: MutableList<EyevueWifiStart> = mutableListOf(EyevueWifiStart.Name("DH-wI-00")),
        val joinError: String? = null,
        val answers: Map<String, String> = emptyMap(),
        val joinHangs: Boolean = false,
    ) : EyevueHotspotPort {
        val calls = mutableListOf<String>()

        override suspend fun startHotspot(live: Boolean) = starts.removeAt(0).also { calls += "start live=$live" }

        override suspend fun endHotspot(packet: ByteArray): Boolean = calls.add("end " + packet.drop(5).take(2).joinToString(" "))

        override suspend fun join(ssid: String, password: String): String? {
            calls += "join $ssid $password"
            if (joinHangs) awaitCancellation()
            return joinError
        }

        override suspend fun askUserToJoin(ssid: String, password: String) {
            calls += "ask"
        }

        override fun gatewayGuess(): String? = "10.0.0.1"

        override suspend fun get(url: String): String? = answers[url]

        override suspend fun leave() {
            calls += "leave"
        }
    }

    private val s3 = EyevueMediaProfile.fromProject("S3")
    private val list = "<LIST></LIST>"

    private fun TestScope.hotspot(port: FakePort, live: Boolean = false) = EyevueHotspot(port, live) { currentTime }

    @Test
    fun joinsFindsAndAlwaysLeaves() = runTest {
        val port = FakePort(answers = mapOf("http://192.168.1.254/?custom=1&cmd=3015" to list))
        val hotspot = hotspot(port)
        assertEquals("192.168.1.254", hotspot.open(s3).profile.baseIp)
        hotspot.close()
        hotspot.close()
        assertEquals(listOf("start live=false", "join DH-wI-00 12345678", "end 48 1", "leave"), port.calls)
    }

    @Test
    fun liveStartsTheStreamAtTheAddressThatAnswers() = runTest {
        val port = FakePort(
            answers = mapOf(
                "http://192.168.1.254/?custom=1&cmd=3001&par=1" to "<html>home router</html>",
                "http://192.168.49.207/?custom=1&cmd=3001&par=1" to "<Function><Cmd>3001</Cmd><Status>0</Status></Function>",
            ),
        )
        assertEquals("rtsp://192.168.49.207/xxx.mov", hotspot(port, live = true).open(s3).profile.liveStreamUrl)
        assertEquals("start live=true", port.calls.first())
    }

    @Test
    fun refusalsSayWhyAndOnlyABusyCameraIsAskedAgain() = runTest {
        val empty = FakePort(batteryPercent = 19, starts = mutableListOf(EyevueWifiStart.Refused))
        assertEquals(EyevueWifiProblem.LOW_BATTERY, assertFailsWith<EyevueWifiException> { hotspot(empty).open(s3) }.problem)
        assertEquals(1, empty.calls.size)

        val busy = FakePort(starts = mutableListOf(EyevueWifiStart.Refused, EyevueWifiStart.Refused))
        assertEquals(EyevueWifiProblem.REFUSED, assertFailsWith<EyevueWifiException> { hotspot(busy).open(s3) }.problem)
        assertEquals(listOf("start live=false", "end 48 1", "start live=false"), busy.calls)

        val recording = FakePort(isRecording = true)
        val hotspot = hotspot(recording)
        assertEquals(EyevueWifiProblem.RECORDING, assertFailsWith<EyevueWifiException> { hotspot.open(s3) }.problem)
        hotspot.close()
        assertEquals(emptyList(), recording.calls)
    }

    @Test
    fun givesUpWhenTheGlassesAreNotFoundAndStillLeaves() = runTest {
        val port = FakePort(joinError = "denied")
        val hotspot = hotspot(port)
        val failure = assertFailsWith<EyevueWifiException> { hotspot.open(s3) }
        assertEquals(EyevueWifiProblem.UNREACHABLE, failure.problem)
        assertEquals("DH-wI-00", failure.ssid)
        assertTrue(currentTime in EyevueHotspot.MANUAL_JOIN_TIMEOUT_MS..EyevueHotspot.MANUAL_JOIN_TIMEOUT_MS + 5_000)
        hotspot.close()
        assertEquals(listOf("ask", "end 48 1", "leave"), port.calls.takeLast(3))
    }

    @Test
    fun aCancelledJoinIsCleanedUp() = runTest {
        val port = FakePort(joinHangs = true)
        val hotspot = hotspot(port)
        val job = launch {
            try {
                hotspot.open(s3)
            } finally {
                hotspot.close()
            }
        }
        runCurrent()
        job.cancel()
        job.join()
        assertEquals(listOf("end 48 1", "leave"), port.calls.takeLast(2))
    }
}
