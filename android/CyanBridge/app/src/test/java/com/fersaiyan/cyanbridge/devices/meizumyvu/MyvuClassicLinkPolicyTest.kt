package com.fersaiyan.cyanbridge.devices.meizumyvu

import com.myvu.client.service.ClassicLinkPolicy
import com.myvu.client.service.ClassicLinkPolicy.Step
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Field logs: Galaxy Z Fold3 / Android 15, MYVU on CyanBridge 2.5.0 and 2.5.1 (2026-11-24). */
class MyvuClassicLinkPolicyTest {
    @Test
    fun `classic side is prepared in order bond, audio, relay`() {
        val none = ClassicLinkPolicy.BOND_NONE
        val bonding = ClassicLinkPolicy.BOND_BONDING
        val bonded = ClassicLinkPolicy.BOND_BONDED

        assertEquals(Step.CREATE_BOND, ClassicLinkPolicy.nextStep(none, false, false))
        // One explicit attempt per user-started connection, then the old relay path.
        assertEquals(Step.OPEN_RELAY, ClassicLinkPolicy.nextStep(none, true, false))
        assertEquals(Step.WAIT_FOR_BOND, ClassicLinkPolicy.nextStep(bonding, false, false))
        assertEquals(Step.CONNECT_AUDIO, ClassicLinkPolicy.nextStep(bonded, true, false))
        assertEquals(Step.OPEN_RELAY, ClassicLinkPolicy.nextStep(bonded, false, true))
        // Bond state unreadable (-1) counts as not bonded.
        assertEquals(Step.CREATE_BOND, ClassicLinkPolicy.nextStep(-1, false, false))
    }

    @Test
    fun `a local-host drop right after a classic change reconnects quietly`() {
        val policy = ClassicLinkPolicy()
        // RFCOMM socket opened at 18:55:02.452, BLE ended (22) at 18:55:02.761.
        policy.onClassicEvent(1_000)
        assertTrue(policy.takeQuietRecovery(ClassicLinkPolicy.STATUS_LOCAL_HOST, 1_309))
        // A drop well after the change is a real failure.
        assertFalse(policy.takeQuietRecovery(ClassicLinkPolicy.STATUS_LOCAL_HOST, 1_000 + ClassicLinkPolicy.EXPECTED_DROP_WINDOW_MS + 1))
        // Other statuses (out of range, glasses closed the link) are never quiet.
        policy.onClassicEvent(20_000)
        assertFalse(policy.takeQuietRecovery(8, 20_100))
        assertFalse(policy.takeQuietRecovery(19, 20_100))
    }

    @Test
    fun `any drop while pairing is in progress is expected`() {
        val policy = ClassicLinkPolicy()
        policy.onBondStarted(0)
        assertTrue(policy.bondAttempted())
        assertTrue(policy.takeQuietRecovery(ClassicLinkPolicy.STATUS_LOCAL_HOST, 40_000))
        policy.onBondFinished(41_000)
        assertFalse(policy.isBonding())
    }

    @Test
    fun `quiet reconnects are capped until the relay comes up`() {
        val policy = ClassicLinkPolicy()
        repeat(ClassicLinkPolicy.MAX_QUIET_RECOVERIES) { i ->
            policy.onClassicEvent(i * 10_000L)
            assertTrue(policy.takeQuietRecovery(ClassicLinkPolicy.STATUS_LOCAL_HOST, i * 10_000L + 300))
        }
        policy.onClassicEvent(100_000)
        assertFalse(policy.takeQuietRecovery(ClassicLinkPolicy.STATUS_LOCAL_HOST, 100_300))

        policy.onRelayReady()
        assertTrue(policy.takeQuietRecovery(ClassicLinkPolicy.STATUS_LOCAL_HOST, 100_400))

        policy.onBondStarted(200_000)
        policy.reset()
        assertFalse(policy.bondAttempted())
        assertEquals(0, policy.quietRecoveries())
    }
}
