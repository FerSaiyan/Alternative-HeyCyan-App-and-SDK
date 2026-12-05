package com.fersaiyan.cyanbridge.devices.eyevue

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EyevueLinkStatusTest {
    @Test
    fun offOrAwayGlassesReadAsDisconnectedNotError() {
        val waiting = EyevueLinkPhase.WAITING
        assertEquals("WAITING", waiting.protocolState)
        assertTrue(waiting.label.startsWith("Eyevue disconnected"))
        assertTrue(waiting.reconnecting)
        // Spoken by TalkBack: no phase says "error".
        EyevueLinkPhase.entries.forEach { assertFalse(it.name, it.label.contains("error", ignoreCase = true)) }
    }

    @Test
    fun realFailuresAreTheOnlyErrorStates() {
        val errors = EyevueLinkPhase.entries.filter { it.protocolState == "ERROR" }.toSet()
        assertEquals(setOf(EyevueLinkPhase.BLUETOOTH_OFF, EyevueLinkPhase.PERMISSION_MISSING, EyevueLinkPhase.FAILING), errors)
        assertFalse(EyevueLinkPhase.IDLE.reconnecting)
    }

    @Test
    fun backoffGrowsAndFlagsFailingAfterThreeAttemptsThenResets() {
        val backoff = EyevueReconnectBackoff()
        assertEquals(listOf(3_000L, 10_000L, 30_000L, 60_000L, 60_000L), List(5) { backoff.onFailure() })
        assertTrue(backoff.failing)

        backoff.reset()
        assertFalse(backoff.failing)
        backoff.onFailure()
        backoff.onFailure()
        assertFalse(backoff.failing)
        backoff.onFailure()
        assertTrue(backoff.failing)
    }

    @Test
    fun probeScheduleDoublesToItsCap() {
        val probes = EyevueProbeSchedule(firstMs = 60_000L, maxMs = 300_000L)
        assertEquals(listOf(60_000L, 120_000L, 240_000L, 300_000L), List(4) { probes.nextDelayMs() })
        probes.reset()
        assertEquals(60_000L, probes.nextDelayMs())
    }
}
