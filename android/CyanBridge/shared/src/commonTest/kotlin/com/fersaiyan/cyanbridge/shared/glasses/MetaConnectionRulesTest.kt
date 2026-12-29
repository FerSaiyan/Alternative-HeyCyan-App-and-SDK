package com.fersaiyan.cyanbridge.shared.glasses

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class MetaConnectionRulesTest {
    @Test
    fun onlyTemporarySessionErrorsAreRetriedAndOnlyTwice() {
        listOf("UNEXPECTED_ERROR", "DEVICE_DISCONNECTED", "SESSION_ENDED_BY_DEVICE", "DWA_UNAVAILABLE").forEach { error ->
            assertEquals(listOf(1_000L, 2_500L, null), (0..2).map { MetaSessionRecovery.retryDelayMs(error, it) }, error)
        }
        listOf(
            "DAT_APP_ON_THE_GLASSES_UPDATE_REQUIRED", "DEVICE_NOT_WORN", "NOT_REGISTERED", "THERMAL_CRITICAL", "BATTERY_CRITICAL",
            "INSUFFICIENT_SDK_VERSION", "NO_ELIGIBLE_DEVICE", "", null,
        ).forEach { error -> assertEquals(null, MetaSessionRecovery.retryDelayMs(error, 0), "$error") }
    }

    @Test
    fun registrationFailures() {
        val cancelled = listOf("W/x: Registration activity was cancelled by user")
        val timedOut = listOf("W/x: Timeout reached - reverting from registering to unavailable")
        data class Row(val error: String, val elapsedMs: Long?, val online: Boolean, val log: List<String>, val expected: MetaRegistrationFailure?)
        listOf(
            Row("UNAUTHORIZED", 300, true, emptyList(), MetaRegistrationFailure.REFUSED),
            Row("FAILED_TO_REGISTER", 4_000, true, cancelled, MetaRegistrationFailure.CANCELLED),
            // A cancel is the user's choice even without internet.
            Row("FAILED_TO_REGISTER", 4_000, false, cancelled, MetaRegistrationFailure.CANCELLED),
            Row("FAILED_TO_REGISTER", 2_000, false, emptyList(), MetaRegistrationFailure.NO_INTERNET),
            Row("FAILED_TO_REGISTER", 12_000, true, timedOut, MetaRegistrationFailure.TIMED_OUT),
            Row("FAILED_TO_REGISTER", 30_200, true, emptyList(), MetaRegistrationFailure.TIMED_OUT),
            Row("FAILED_TO_REGISTER", 6_000, true, emptyList(), MetaRegistrationFailure.UNSPECIFIED),
            Row("FAILED_TO_REGISTER", null, true, emptyList(), MetaRegistrationFailure.UNSPECIFIED),
            // Not failed registrations.
            Row("ALREADY_REGISTERED", 100, true, emptyList(), null),
            Row("META_AI_NOT_INSTALLED", 100, true, emptyList(), null),
            Row("FAILED_TO_UNREGISTER", 100, true, emptyList(), null),
        ).forEach { assertEquals(it.expected, MetaRegistrationFailure.classify(it.error, it.elapsedMs, it.online, it.log), "$it") }
        assertEquals(listOf(MetaRegistrationFailure.REFUSED), MetaRegistrationFailure.entries.filterNot { it.maySettle })
    }

    @Test
    fun connectedAndWornGlassesAreChosen() {
        fun glasses(id: String, connected: Boolean = false, worn: Boolean = false, compatible: Boolean = true) =
            MetaDeviceCandidate(id, connected, worn, compatible)
        assertEquals(null, selectMetaDevice(emptyList(), "a", busy = false))
        // The old pair in the drawer is listed first, the worn one is used.
        assertEquals("b", selectMetaDevice(listOf(glasses("a"), glasses("b", connected = true, worn = true)), "a", busy = false))
        assertEquals("b", selectMetaDevice(listOf(glasses("a", connected = true), glasses("b", connected = true, worn = true)), "a", busy = false))
        // Equal pairs do not alternate, and a running session keeps its glasses.
        assertEquals("b", selectMetaDevice(listOf(glasses("a", connected = true), glasses("b", connected = true)), "b", busy = false))
        assertEquals("a", selectMetaDevice(listOf(glasses("a"), glasses("b", connected = true, worn = true)), "a", busy = true))
        // Glasses Meta AI no longer lists are dropped.
        assertEquals("b", selectMetaDevice(listOf(glasses("b")), "a", busy = true))
        assertEquals("b", selectMetaDevice(listOf(glasses("a", compatible = false), glasses("b")), null, busy = false))
    }

    @Test
    fun aClosedIssueStaysClosedForAWhile() {
        var now = 1_000L
        val gate = MetaIssueDialogGate { now }
        val away = MetaPairingIssueKind.RECONNECT_GLASSES
        assertTrue(gate.allows(away))
        gate.closed(away)
        assertFalse(gate.allows(away))
        assertTrue(gate.allows(MetaPairingIssueKind.GLASSES_APP_UPDATE))
        now += MetaIssueDialogGate.QUIET_MS
        assertTrue(gate.allows(away))
        // The user acted on it: the same issue again is news.
        gate.closed(away)
        gate.actedOn()
        assertTrue(gate.allows(away))
    }
}
