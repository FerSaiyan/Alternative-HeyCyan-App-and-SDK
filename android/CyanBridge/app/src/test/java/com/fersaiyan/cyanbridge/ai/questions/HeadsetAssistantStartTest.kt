package com.fersaiyan.cyanbridge.ai.questions

import com.fersaiyan.cyanbridge.ai.questions.HeadsetAssistantStart.Headset
import com.fersaiyan.cyanbridge.ai.questions.HeadsetAssistantStart.Result
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class HeadsetAssistantStartTest {
    private val glasses = Headset("AA:01", "CY 01")
    private val earbuds = Headset("BB:02", "Buds")

    private inner class Fake(var list: List<Headset> = listOf(earbuds, glasses)) : HeadsetAssistantStart.Headsets {
        val steps = mutableListOf<String>()
        override var glassesAddress: String? = "aa:01"
        override var glassesNames = setOf("CY 01")
        override var inCall = false
        override var assistantBusy = false
        var starts = true
        var linked = true
        override suspend fun connected() = list
        override fun isConnected(headset: Headset) = linked
        override fun startVoice(headset: Headset) = starts.also { steps += "start ${headset.name}" }
        override fun stopVoice(headset: Headset) { steps += "stop ${headset.name}" }
        override fun holdButton() { steps += "button" }
        override fun close() { steps += "close" }
    }

    private fun TestScope.starter(fake: Fake) = HeadsetAssistantStart(backgroundScope, fake) { testScheduler.currentTime }

    @Test
    fun `the assistant opens and the glasses' microphone is released once it is quiet`() = runTest {
        val fake = Fake().apply { assistantBusy = true }
        assertEquals(Result.OPENED, starter(fake).start { true })
        assertEquals(listOf("start CY 01", "button"), fake.steps)
        advanceTimeBy(20_000)
        assertFalse("close" in fake.steps)
        fake.assistantBusy = false
        advanceTimeBy(HeadsetAssistantStart.QUIET_MS + 1_000)
        assertEquals(listOf("start CY 01", "button", "stop CY 01", "close"), fake.steps)
    }

    @Test
    fun `it never stays open longer than the limit or after the glasses are gone`() = runTest {
        val busy = Fake().apply { assistantBusy = true }
        starter(busy).start { true }
        advanceTimeBy(HeadsetAssistantStart.MAX_MS + 1_000)
        assertEquals("close", busy.steps.last())

        val gone = Fake().apply { assistantBusy = true }
        starter(gone).start { true }
        gone.linked = false
        advanceTimeBy(1_000)
        assertEquals("close", gone.steps.last())
    }

    @Test
    fun `every failure releases the microphone`() = runTest {
        val notOpened = Fake()
        assertEquals(Result.NOT_OPENED, starter(notOpened).start { false })
        assertEquals(listOf("start CY 01", "button", "stop CY 01", "close"), notOpened.steps)

        val refused = Fake().apply { starts = false }
        assertEquals(Result.NOT_OPENED, starter(refused).start { true })
        assertFalse("button" in refused.steps)
        assertEquals("close", refused.steps.last())
    }

    @Test
    fun `a cancelled scope releases it too`() = runTest {
        val fake = Fake().apply { assistantBusy = true }
        val scope = TestScope(testScheduler)
        launch { HeadsetAssistantStart(scope, fake) { testScheduler.currentTime }.start { true } }
        advanceTimeBy(2_000)
        scope.cancel(CancellationException("service ended"))
        runCurrent()
        assertEquals(listOf("stop CY 01", "close"), fake.steps.takeLast(2))
    }

    @Test
    fun `another headset is never used`() = runTest {
        val onlyEarbuds = Fake(listOf(earbuds))
        assertEquals(Result.NO_HEADSET, starter(onlyEarbuds).start { true })
        assertEquals(listOf("close"), onlyEarbuds.steps)
        // By name when the address differs, but not when two have that name.
        val byName = Fake().apply { glassesAddress = "CC:03" }
        assertEquals(Result.OPENED, starter(byName).start { true })
        val twins = Fake(listOf(glasses, glasses.copy(address = "DD:04"))).apply { glassesAddress = "CC:03" }
        assertEquals(Result.NO_HEADSET, starter(twins).start { true })
    }

    @Test
    fun `nothing starts during a call`() = runTest {
        val fake = Fake().apply { inCall = true }
        assertEquals(Result.BUSY, starter(fake).start { true })
        assertTrue(fake.steps.isEmpty())
    }

    @Test
    fun `a double press is one start and a later one starts over`() = runTest {
        val fake = Fake().apply { assistantBusy = true }
        val starter = starter(fake)
        starter.start { true }
        assertEquals(Result.ALREADY_RUNNING, starter.start { true })
        delay(HeadsetAssistantStart.REPEAT_MS)
        assertEquals(Result.OPENED, starter.start { true })
        assertEquals(
            listOf("start CY 01", "button", "stop CY 01", "close", "start CY 01", "button"), fake.steps,
        )
    }
}
