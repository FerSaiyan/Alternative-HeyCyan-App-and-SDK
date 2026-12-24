package com.fersaiyan.cyanbridge.shared.glasses

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest

@OptIn(ExperimentalCoroutinesApi::class)
class HeyCyanLiveModeTest {
    /** Glasses that acknowledge a start after [ackMs] (null: never) and lose a stop that comes before that. */
    private class Glasses(private val scope: TestScope, private val ackMs: List<Long?> = listOf(3_550L)) {
        val sent = mutableListOf<String>()
        var connected = true
        var cameraOn = false
        var lowBattery = false
        private var starts = 0
        private var starting: Job? = null
        val mode = HeyCyanLiveMode(
            clockMs = { scope.currentTime },
            isConnected = { connected },
            sendStart = {
                sent += "start@${scope.currentTime}"
                val ack = ackMs.getOrElse(starts++) { ackMs.last() }
                starting = scope.backgroundScope.launch {
                    if (lowBattery) return@launch reply("bc 41 05 00 d9 c9 89 01 8a 00 00", 40)
                    delay(ack ?: return@launch)
                    cameraOn = true
                    reply("bc 41 25 00 bd 93 02 01 14 01 14 00 09 00 41", 0)
                }
            },
            sendStop = {
                sent += "stop@${scope.currentTime}"
                if (starting?.isActive != true) cameraOn = false
                scope.backgroundScope.launch { reply("bc 41 05 00 00 00 02 01 15 ff 14", 50) }
            },
        )

        private suspend fun reply(hex: String, afterMs: Long) {
            delay(afterMs)
            if (connected) mode.onFrame(hex.split(' ').map { it.toInt(16).toByte() }.toByteArray())
        }
    }

    @Test
    fun aStopRightAfterAGoodStartIsAnsweredAtOnce() = runTest {
        val glasses = Glasses(this)
        assertEquals(HeyCyanLiveStart.STARTED, glasses.mode.start())
        assertEquals(3_550, currentTime)
        glasses.mode.stop()
        assertEquals(3_600, currentTime)
        glasses.mode.stop()
        assertEquals(listOf("start@0", "stop@3550"), glasses.sent, "the second stop has nothing to end")
        assertEquals(false, glasses.cameraOn)
    }

    @Test
    fun aStopBeforeTheAcknowledgementWaitsForIt() = runTest {
        val glasses = Glasses(this)
        val start = launch { glasses.mode.start() }
        delay(500)
        start.cancelAndJoin()
        glasses.mode.stop()
        assertTrue(glasses.sent.last() in setOf("stop@3550", "stop@3600"), glasses.sent.toString())
        assertEquals(2, glasses.sent.size)
        assertEquals(false, glasses.cameraOn)
    }

    @Test
    fun aStartDuringTheStopWaitsForItsEnd() = runTest {
        val glasses = Glasses(this)
        glasses.mode.start()
        val stop = launch { glasses.mode.stop() }
        delay(10)
        glasses.mode.start()
        stop.join()
        assertEquals(listOf("start@0", "stop@3550", "start@3600"), glasses.sent)
    }

    @Test
    fun twoStopsAtOnceSendOne() = runTest {
        val glasses = Glasses(this)
        val start = launch { glasses.mode.start() }
        delay(500)
        start.cancelAndJoin()
        val stops = List(2) { launch { glasses.mode.stop() } }
        stops.forEach { it.join() }
        assertEquals(1, glasses.sent.count { it.startsWith("stop") })
    }

    @Test
    fun noAcknowledgementIsTriedOnceMore() = runTest {
        val glasses = Glasses(this, listOf(null, 3_550L))
        var ended = 0
        assertEquals(HeyCyanLiveStart.STARTED, glasses.mode.start(beforeStop = { ended++ }))
        assertEquals(listOf("start@0", "stop@8000", "start@10050"), glasses.sent)
        assertEquals(1, ended)
    }

    @Test
    fun noAcknowledgementTwiceEndsTheStart() = runTest {
        val glasses = Glasses(this, listOf(null))
        assertEquals(HeyCyanLiveStart.NO_ANSWER, glasses.mode.start())
        assertEquals(18_050, currentTime)
        glasses.mode.stop()
        assertEquals(listOf("start@0", "stop@8000", "start@10050", "stop@18050"), glasses.sent)
    }

    /** The slowest good start took 4.2 s, so this one is far outside of what was seen. */
    @Test
    fun aLateAcknowledgementGetsTheStopAgain() = runTest {
        val glasses = Glasses(this, listOf(12_000L))
        val start = launch { glasses.mode.start() }
        delay(1_000)
        start.cancelAndJoin()
        glasses.mode.stop()
        assertTrue(glasses.sent.last() in setOf("stop@8000", "stop@8050"), glasses.sent.toString())
        delay(10_000)
        assertEquals("stop@12000", glasses.sent.last())
        assertEquals(3, glasses.sent.size)
    }

    @Test
    fun aLateAcknowledgementBeforeTheSecondTryIsStoppedFirst() = runTest {
        val glasses = Glasses(this, listOf(9_000L, 3_550L))
        assertEquals(HeyCyanLiveStart.STARTED, glasses.mode.start())
        assertEquals(listOf("start@0", "stop@8000", "stop@9000", "start@11000"), glasses.sent)
    }

    @Test
    fun lowBatteryNeedsNoStop() = runTest {
        val glasses = Glasses(this).apply { lowBattery = true }
        assertEquals(HeyCyanLiveStart.LOW_BATTERY, glasses.mode.start())
        assertEquals(40, currentTime)
        glasses.mode.stop()
        assertEquals(listOf("start@0"), glasses.sent)
    }

    @Test
    fun aBluetoothLossEndsTheWaitAndTheStopFollows() = runTest {
        val glasses = Glasses(this)
        val start = launch { glasses.mode.start() }
        delay(500)
        start.cancelAndJoin()
        val stop = async { glasses.mode.stop(); currentTime }
        delay(500)
        glasses.connected = false
        assertTrue(stop.await() <= 1_100)
        assertEquals(1, glasses.sent.size)
        delay(5_000)
        glasses.connected = true
        glasses.mode.onReconnected()
        glasses.mode.onReconnected()
        assertEquals(listOf("start@0", "stop@6000"), glasses.sent.map { it.replace(Regex("@6\\d+"), "@6000") })
    }

    @Test
    fun picturesProveTheStart() = runTest {
        val glasses = Glasses(this, listOf(null))
        val start = async { glasses.mode.start() }
        delay(6_000)
        glasses.mode.onPictures()
        assertEquals(HeyCyanLiveStart.STARTED, start.await())
        assertEquals(1, glasses.sent.size)
    }

    @Test
    fun aStartThatCannotBeSentLeavesNothingToStop() = runTest {
        var stops = 0
        val mode = HeyCyanLiveMode({ currentTime }, { true }, { error("no link") }, { stops++ })
        assertFailsWith<IllegalStateException> { mode.start() }
        mode.stop()
        assertEquals(0, stops)
    }
}
