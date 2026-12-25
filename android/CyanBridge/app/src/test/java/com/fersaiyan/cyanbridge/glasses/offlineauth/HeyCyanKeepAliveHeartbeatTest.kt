package com.fersaiyan.cyanbridge.glasses.offlineauth

import com.fersaiyan.cyanbridge.glasses.GlassesSession
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class HeyCyanKeepAliveHeartbeatTest {

    @After
    fun tearDown() {
        HeyCyanKeepAliveHeartbeat.onHeyCyanDisconnected()
    }

    @Test
    fun startsKeepAliveOnlyForUnlockedGateResults() {
        assertTrue(HeyCyanKeepAliveHeartbeat.shouldStartKeepAlive(OfflineUnlockResult.SUCCESS))
        assertTrue(HeyCyanKeepAliveHeartbeat.shouldStartKeepAlive(OfflineUnlockResult.ALREADY_UNLOCKED))

        val nonUnlocked = listOf(
            OfflineUnlockResult.NOT_REQUIRED,
            OfflineUnlockResult.ACTIVATION_UNAVAILABLE,
            OfflineUnlockResult.DISABLED,
            OfflineUnlockResult.AUTH_FAILED,
            OfflineUnlockResult.BIND_REJECTED,
            OfflineUnlockResult.BOUND_TO_OTHER,
            OfflineUnlockResult.NOT_CONNECTED,
            OfflineUnlockResult.TRANSPORT_ERROR,
            OfflineUnlockResult.IN_PROGRESS,
        )
        for (result in nonUnlocked) {
            assertFalse("Keep-alive should not start for $result", HeyCyanKeepAliveHeartbeat.shouldStartKeepAlive(result))
        }
    }

    @Test
    fun sendsHeartbeatOnlyWhenConnectedUnblockedAndIdle() {
        assertTrue(
            HeyCyanKeepAliveHeartbeat.shouldSendHeartbeat(connected = true, activeSession = null, gateBlocked = false),
        )
        assertFalse(
            HeyCyanKeepAliveHeartbeat.shouldSendHeartbeat(connected = false, activeSession = null, gateBlocked = false),
        )
        assertFalse(
            HeyCyanKeepAliveHeartbeat.shouldSendHeartbeat(connected = true, activeSession = null, gateBlocked = true),
        )
        assertFalse(
            HeyCyanKeepAliveHeartbeat.shouldSendHeartbeat(
                connected = true,
                activeSession = GlassesSession.MEDIA_SYNC,
                gateBlocked = false,
            ),
        )
        assertFalse(
            HeyCyanKeepAliveHeartbeat.shouldSendHeartbeat(
                connected = true,
                activeSession = GlassesSession.OTA,
                gateBlocked = false,
            ),
        )
        assertFalse(
            HeyCyanKeepAliveHeartbeat.shouldSendHeartbeat(
                connected = true,
                activeSession = GlassesSession.LIVE_PREVIEW,
                gateBlocked = false,
            ),
        )
    }

    @Test
    fun heartbeatLoopFiresPeriodicallyPausesDuringExclusiveOrBlockedStateAndCancelsCleanly() = runTest {
        var connected = true
        var session: GlassesSession? = null
        var gateBlocked = false
        var sends = 0

        HeyCyanKeepAliveHeartbeat.start(
            scope = this,
            intervalMs = HeyCyanKeepAliveHeartbeat.INTERVAL_MS,
            isConnected = { connected },
            activeSession = { session },
            isGateBlocked = { gateBlocked },
            sendHeartbeat = { sends++ },
            onError = {},
        )

        advanceTimeBy(HeyCyanKeepAliveHeartbeat.INTERVAL_MS * 2 + 1)
        runCurrent()
        assertEquals(2, sends)

        // Exclusive sessions and blocked gates suppress heartbeats without cancelling the loop.
        session = GlassesSession.MEDIA_SYNC
        advanceTimeBy(HeyCyanKeepAliveHeartbeat.INTERVAL_MS)
        runCurrent()
        assertEquals(2, sends)

        session = null
        gateBlocked = true
        advanceTimeBy(HeyCyanKeepAliveHeartbeat.INTERVAL_MS)
        runCurrent()
        assertEquals(2, sends)

        // Resumes once idle and unblocked.
        gateBlocked = false
        advanceTimeBy(HeyCyanKeepAliveHeartbeat.INTERVAL_MS)
        runCurrent()
        assertEquals(3, sends)

        // Starting again replaces the prior job rather than multiplying heartbeats.
        HeyCyanKeepAliveHeartbeat.start(
            scope = this,
            intervalMs = HeyCyanKeepAliveHeartbeat.INTERVAL_MS,
            isConnected = { connected },
            activeSession = { session },
            isGateBlocked = { gateBlocked },
            sendHeartbeat = { sends++ },
            onError = {},
        )
        advanceTimeBy(HeyCyanKeepAliveHeartbeat.INTERVAL_MS)
        runCurrent()
        assertEquals(4, sends)

        // Disconnect stops any further heartbeats immediately.
        HeyCyanKeepAliveHeartbeat.onHeyCyanDisconnected()
        advanceTimeBy(HeyCyanKeepAliveHeartbeat.INTERVAL_MS * 3)
        runCurrent()
        assertEquals(4, sends)
    }

    @Test
    fun sendErrorIsReportedAndDoesNotKillLoop() = runTest {
        var attempts = 0
        var errors = 0

        HeyCyanKeepAliveHeartbeat.start(
            scope = this,
            intervalMs = HeyCyanKeepAliveHeartbeat.INTERVAL_MS,
            isConnected = { true },
            activeSession = { null },
            isGateBlocked = { false },
            sendHeartbeat = {
                attempts++
                if (attempts == 1) error("transient write failure")
            },
            onError = { errors++ },
        )

        advanceTimeBy(HeyCyanKeepAliveHeartbeat.INTERVAL_MS * 2 + 1)
        runCurrent()
        assertEquals(2, attempts)
        assertEquals(1, errors)

        HeyCyanKeepAliveHeartbeat.onHeyCyanDisconnected()
    }
}
