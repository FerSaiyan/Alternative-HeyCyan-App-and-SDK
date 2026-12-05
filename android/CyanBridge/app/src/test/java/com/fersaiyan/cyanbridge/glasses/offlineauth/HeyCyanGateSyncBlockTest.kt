package com.fersaiyan.cyanbridge.glasses.offlineauth

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** A media sync stops at once (with the activation explanation) only for results a retry cannot change. */
@RunWith(RobolectricTestRunner::class)
class HeyCyanGateSyncBlockTest {

    @Before
    fun clear() = HeyCyanGateState.clear()

    @Test
    fun unitsNeedingActivationOrBoundElsewhereBlockTheSync() {
        for (r in listOf(OfflineUnlockResult.ACTIVATION_UNAVAILABLE, OfflineUnlockResult.BOUND_TO_OTHER)) {
            HeyCyanGateState.recordRun(0xD0, false, null, r)
            assertEquals(r, HeyCyanGateTrigger.syncBlockedBy())
            assertNotNull("the user gets an explanation", HeyCyanGatePrompt.textFor(r))
        }
    }

    @Test
    fun retryableOrOpenResultsLetTheSyncTry() {
        assertNull("nothing recorded yet", HeyCyanGateTrigger.syncBlockedBy())
        for (r in listOf(
            OfflineUnlockResult.SUCCESS,
            OfflineUnlockResult.NOT_REQUIRED,
            OfflineUnlockResult.AUTH_FAILED, // a sync is the user action that allows a fresh ticket
            OfflineUnlockResult.BIND_REJECTED,
            OfflineUnlockResult.TRANSPORT_ERROR,
        )) {
            HeyCyanGateState.recordRun(0xD0, null, null, r)
            assertNull("$r must not block", HeyCyanGateTrigger.syncBlockedBy())
        }
    }

    @Test
    fun aNewConnectionClearsTheBlock() {
        HeyCyanGateState.recordRun(0xD0, false, null, OfflineUnlockResult.ACTIVATION_UNAVAILABLE)
        HeyCyanGateState.clear()
        assertNull(HeyCyanGateTrigger.syncBlockedBy())
    }
}
