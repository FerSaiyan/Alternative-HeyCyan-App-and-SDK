package com.fersaiyan.cyanbridge.shared.ble

import com.fersaiyan.cyanbridge.shared.ble.GlassesReconnectPolicy.Step
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class GlassesReconnectPolicyTest {
    private var now = 0L
    private var held = false
    private fun policy(waitsInSystem: Boolean = true) =
        GlassesReconnectPolicy(waitsInSystem, isHeld = { held }, nowMs = { now }).apply { onBluetooth(true) }

    private fun GlassesReconnectPolicy.linkUp(forMs: Long) {
        onAttempt()
        onConnected()
        now += forMs
    }

    @Test
    fun aDropAfterAWorkingLinkReconnectsAtOnceAndOnlyOnce() {
        val policy = policy()
        policy.select("A")
        policy.linkUp(60_000)
        assertEquals(Step.None, policy.next())
        policy.onLost()
        assertEquals(Step.Connect("A", 0), policy.next())
        policy.onAttempt()
        assertEquals(Step.None, policy.next(), "one pending attempt is enough")
        assertTrue(policy.isWaiting)
    }

    @Test
    fun failuresAndInstantDropsBackOffUntilAStableLink() {
        val policy = policy()
        policy.select("A")
        val delays = List(7) {
            policy.linkUp(200)
            policy.onLost()
            (policy.next() as Step.Connect).delayMs
        }
        assertEquals(listOf(1_000L, 4_000L, 15_000L, 30_000L, 60_000L, 60_000L, 60_000L), delays)
        policy.linkUp(GlassesReconnectPolicy.STABLE_LINK_MS)
        policy.onLost()
        assertEquals(Step.Connect("A", 0), policy.next())
    }

    @Test
    fun aUserDisconnectStopsUntilTheUserConnectsAgain() {
        val policy = policy()
        policy.select("A")
        policy.linkUp(60_000)
        policy.stop()
        policy.onLost()
        assertEquals(Step.None, policy.next())
        assertFalse(policy.allows("A"), "a late link after Disconnect is not kept")
        policy.onBluetooth(false)
        policy.onBluetooth(true)
        assertEquals(Step.None, policy.next())
        policy.select("A")
        assertEquals(Step.Connect("A", 0), policy.next())
    }

    @Test
    fun otherGlassesReplaceTheWaitingOnes() {
        val policy = policy()
        policy.select("A")
        policy.onAttempt()
        policy.select("B")
        assertEquals(Step.Connect("B", 0), policy.next())
        assertFalse(policy.allows("A"))
        assertTrue(policy.allows("B"))
    }

    @Test
    fun bluetoothSwitchedOnConnectsAgain() {
        val policy = GlassesReconnectPolicy(nowMs = { now })
        policy.select("A")
        assertEquals(Step.None, policy.next(), "Bluetooth is not on yet")
        policy.onBluetooth(true)
        assertEquals(Step.Connect("A", 0), policy.next())
        policy.onAttempt()
        policy.onBluetooth(false)
        assertEquals(Step.None, policy.next())
        policy.onBluetooth(true)
        assertEquals(Step.Connect("A", 0), policy.next())
    }

    @Test
    fun aFirmwareUpdateHoldsTheReconnect() {
        val policy = policy()
        policy.select("A")
        policy.linkUp(60_000)
        held = true
        policy.onLost()
        assertEquals(Step.CheckAgain(GlassesReconnectPolicy.HELD_CHECK_MS), policy.next())
        held = false
        assertEquals(Step.Connect("A", 0), policy.next())
    }

    @Test
    fun timedAttemptsEndUntilTheAppIsOpenedAgain() {
        val policy = policy(waitsInSystem = false)
        policy.select("A")
        repeat(GlassesReconnectPolicy.MAX_TIMED_ATTEMPTS) {
            assertTrue(policy.next() is Step.Connect)
            policy.onAttempt()
            policy.onLost()
        }
        policy.onAttempt()
        policy.onLost()
        assertEquals(Step.None, policy.next())
        policy.wake()
        assertEquals(Step.Connect("A", 2_000), policy.next())
    }
}
