package com.fersaiyan.cyanbridge.shared.live

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

/** A capture engine whose start results are scripted and whose buffers flow while [delivers] and running. */
private class FakeCaptureDriver(private val clock: () -> Long) : LiveCaptureDriver {
    val script = ArrayDeque<LiveCaptureStart>()
    var running = false

    /** Buffers flow while running; turning it off freezes the last-buffer time (a stall). */
    var delivers = true
        set(value) {
            if (!value) freeze()
            field = value
        }
    var otherInput = false
    var phoneMicrophone = true
    var starts = 0
    val calls = mutableListOf<String>()
    private var frozenLastBuffer = 0L

    override fun start(voiceProcessing: Boolean): LiveCaptureStart {
        starts++
        val result = script.removeFirstOrNull() ?: LiveCaptureStart.Started
        running = result == LiveCaptureStart.Started
        calls += "start#$starts vp=$voiceProcessing -> ${result::class.simpleName}"
        return result
    }

    override fun stop() {
        freeze()
        running = false
        calls += "stop"
    }

    /** The engine stops by itself (configuration change). */
    fun stopBySystem() {
        freeze()
        running = false
    }

    private fun freeze() {
        if (running && delivers) frozenLastBuffer = clock()
    }

    override val isRunning: Boolean get() = running

    override val lastBufferAtMs: Long get() = if (running && delivers) clock() else frozenLastBuffer

    override fun useOtherGlassesInput(): Boolean {
        calls += "otherInput"
        return otherInput
    }

    override fun usePhoneMicrophone(): Boolean {
        calls += "phoneMicrophone"
        return phoneMicrophone
    }

    override fun describe(): String = "fake session"
}

private class RecordingCaptureListener : LiveCaptureSupervisor.Listener {
    val steps = mutableListOf<String>()
    val healthy = mutableListOf<String>()
    val notices = mutableListOf<String>()
    val gaveUp = mutableListOf<String>()

    override fun onStep(message: String) {
        steps += message
    }

    override fun onHealthy(message: String) {
        healthy += message
    }

    override fun onNotice(detail: String) {
        notices += detail
    }

    override fun onGaveUp(detail: String) {
        gaveUp += detail
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class LiveCaptureSupervisorTest {
    private val listener = RecordingCaptureListener()

    private fun TestScope.supervisor(driver: FakeCaptureDriver) =
        LiveCaptureSupervisor(backgroundScope, driver, { currentTime }, LiveCaptureSettings(), listener)

    /**
     * Device run 2 (iPhone 13 + M02): the engine started, a category change stopped it, the first
     * rebuild met a 0 Hz input. The old ladder stalled there; now the 0 Hz input is retried and audio flows.
     */
    @Test
    fun stoppedByAConfigurationChangeThenZeroHertzThenAudioFlows() = runTest {
        val driver = FakeCaptureDriver { currentTime }
        driver.delivers = false
        driver.script.addAll(listOf(LiveCaptureStart.Started, LiveCaptureStart.NoInputFormat("0.0 Hz, 1 ch")))
        val capture = supervisor(driver)
        capture.begin()
        runCurrent()
        assertEquals(1, driver.starts)
        assertTrue(driver.running)

        advanceTimeBy(100L)
        driver.stopBySystem()
        capture.poke("engine configuration change")
        runCurrent()
        driver.delivers = true
        advanceTimeBy(250L) // 200 ms backoff, then the rebuild sees 0 Hz
        runCurrent()
        assertEquals(2, driver.starts)
        assertTrue(listener.steps.any { "0 Hz" in it && "retry 1/3" in it }, listener.steps.joinToString("\n"))
        advanceTimeBy(450L) // 400 ms later the input is there
        runCurrent()
        assertEquals(3, driver.starts)
        advanceTimeBy(300L)
        runCurrent()
        assertTrue(capture.healthy)
        assertEquals(1, listener.healthy.size)
        assertTrue(listener.healthy.single().startsWith("Microphone OK (start #3)"), listener.healthy.single())
        assertEquals(LiveCaptureInput.GLASSES, capture.input)
        assertFalse("phoneMicrophone" in driver.calls)
        assertTrue(listener.gaveUp.isEmpty())

        // Healthy stays quiet: no more starts while buffers flow.
        advanceTimeBy(10_000L)
        runCurrent()
        assertEquals(3, driver.starts)
    }

    @Test
    fun withoutAudioItTriesTheOtherInputThenThePhoneWithinEightSecondsThenGivesUp() = runTest {
        val driver = FakeCaptureDriver { currentTime }
        driver.delivers = false
        driver.otherInput = true
        val capture = supervisor(driver)
        capture.begin()
        runCurrent()

        advanceTimeBy(5_500L)
        runCurrent()
        assertEquals(LiveCaptureInput.OTHER_GLASSES_INPUT, capture.input)
        assertTrue(driver.starts >= 3, "the loop keeps restarting: ${driver.calls}")

        advanceTimeBy(2_500L) // 8 s in
        runCurrent()
        assertEquals(LiveCaptureInput.PHONE_MICROPHONE, capture.input, listener.steps.joinToString("\n"))
        assertEquals(listOf("Using the iPhone microphone: the glasses microphone sent no audio"), listener.notices)
        val phoneAt = listener.steps.first { "switching to the iPhone microphone" in it }
        assertTrue(phoneAt.contains("No glasses microphone audio for"), phoneAt)

        val startsOnPhone = driver.starts
        advanceTimeBy(12_000L)
        runCurrent()
        assertTrue(driver.starts > startsOnPhone, "the phone microphone is retried too")
        assertEquals(1, listener.gaveUp.size)
        assertFalse(capture.isRunning)
        assertEquals("stop", driver.calls.last())
        val startsAtGiveUp = driver.starts
        advanceTimeBy(10_000L)
        assertEquals(startsAtGiveUp, driver.starts, "nothing runs after giving up")
    }

    @Test
    fun theSwitchToThePhoneComesAtMostAboutEightSecondsAfterTheLastAudio() = runTest {
        val driver = FakeCaptureDriver { currentTime }
        driver.delivers = false
        val capture = supervisor(driver)
        capture.begin()
        runCurrent()
        var switchedAt = -1L
        repeat(120) {
            advanceTimeBy(100L)
            runCurrent()
            if (switchedAt < 0 && capture.input == LiveCaptureInput.PHONE_MICROPHONE) switchedAt = currentTime
        }
        assertTrue(switchedAt in 1..8_200L, "switched at $switchedAt ms")
        assertTrue(listener.steps.any { "no other HFP input" in it })
    }

    @Test
    fun aFailedStartAlwaysLeadsToTheNextAttempt() = runTest {
        val driver = FakeCaptureDriver { currentTime }
        driver.script.addAll(listOf(LiveCaptureStart.Failed("engine start error"), LiveCaptureStart.Failed("engine start error")))
        val capture = supervisor(driver)
        capture.begin()
        runCurrent()
        advanceTimeBy(2_000L)
        runCurrent()
        assertEquals(3, driver.starts)
        assertTrue(capture.healthy)
        assertEquals(2, listener.steps.count { it.startsWith("Capture start failed") })
    }

    @Test
    fun aPersistentZeroHertzInputCountsAsAFailedAttemptAndIsRetried() = runTest {
        val driver = FakeCaptureDriver { currentTime }
        repeat(4) { driver.script.addLast(LiveCaptureStart.NoInputFormat("0.0 Hz")) }
        val capture = supervisor(driver)
        capture.begin()
        runCurrent()
        advanceTimeBy(1_300L) // three 400 ms waits
        runCurrent()
        assertEquals(4, driver.starts)
        assertTrue(listener.steps.any { it.startsWith("Capture start failed (input format 0 Hz") })
        advanceTimeBy(600L)
        runCurrent()
        assertEquals(5, driver.starts)
        assertTrue(capture.healthy)
    }

    @Test
    fun aStallAfterAudioRestartsTheSameInput() = runTest {
        val driver = FakeCaptureDriver { currentTime }
        val capture = supervisor(driver)
        capture.begin()
        runCurrent()
        advanceTimeBy(300L)
        runCurrent()
        assertTrue(capture.healthy)
        advanceTimeBy(5_000L)
        driver.delivers = false
        advanceTimeBy(1_800L)
        runCurrent()
        assertTrue(listener.steps.any { it.startsWith("Microphone stalled") })
        driver.delivers = true
        advanceTimeBy(600L)
        runCurrent()
        assertTrue(capture.healthy)
        assertEquals(2, driver.starts)
        assertEquals(2, listener.healthy.size)
        assertEquals(LiveCaptureInput.GLASSES, capture.input)
    }

    @Test
    fun nothingRestartsDuringAnInterruption() = runTest {
        val driver = FakeCaptureDriver { currentTime }
        val capture = supervisor(driver)
        capture.begin()
        runCurrent()
        advanceTimeBy(300L)
        runCurrent()
        capture.pause("phone call")
        driver.stopBySystem()
        advanceTimeBy(30_000L)
        runCurrent()
        assertEquals(1, driver.starts)
        assertTrue(listener.gaveUp.isEmpty())
        capture.resume("call ended")
        runCurrent()
        advanceTimeBy(300L)
        runCurrent()
        assertEquals(2, driver.starts)
        assertTrue(capture.healthy)
    }

    @Test
    fun voiceProcessingIsOnlyUsedOnThePhoneMicrophoneWhenAsked() = runTest {
        val driver = FakeCaptureDriver { currentTime }
        val capture = LiveCaptureSupervisor(
            backgroundScope, driver, { currentTime }, LiveCaptureSettings(voiceProcessingOnPhoneMic = true), listener,
        )
        capture.begin()
        runCurrent()
        assertEquals("start#1 vp=false -> Started", driver.calls.single())
        capture.end()
        capture.begin(onPhoneMicrophone = true)
        runCurrent()
        assertEquals("start#2 vp=true -> Started", driver.calls.last())
    }
}
