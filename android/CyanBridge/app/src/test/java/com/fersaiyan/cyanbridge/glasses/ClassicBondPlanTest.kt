package com.fersaiyan.cyanbridge.glasses

import com.fersaiyan.cyanbridge.glasses.ClassicBondPlan.Step
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ClassicBondPlanTest {
    private val plan = ClassicBondPlan()

    /** log_mx356wm8: two failures, then the third request bonded. */
    @Test
    fun aFailedPairingIsRetriedThenTheUserIsAsked() {
        assertEquals(Step.OPEN_AND_SCAN, plan.onBondFailed(reason = 1))
        assertEquals(Step.OPEN_AND_SCAN, plan.onBondFailed(reason = -1))
        assertEquals(Step.ASK_USER, plan.onBondFailed(reason = 4))
        assertFalse("a reconnect must not start prompting again", plan.mayStartAutomatically())
    }

    @Test
    fun cancelingThePairingStopsTheAutomaticTriesUntilTheUserAsks() {
        assertEquals(Step.ASK_USER, plan.onBondFailed(ClassicBondPlan.UNBOND_REASON_AUTH_CANCELED))
        assertFalse(plan.mayStartAutomatically())
        plan.reset()
        assertTrue(plan.mayStartAutomatically())
    }

    /** log_mxdg5r6y, log_mxhya6d2: the scan never saw the glasses. */
    @Test
    fun glassesTheScanNeverFindsArePagedByAddress() {
        assertEquals(Step.OPEN_AND_SCAN, plan.onScanEmpty())
        assertEquals(Step.BOND_BY_ADDRESS, plan.onScanEmpty())
        assertEquals(Step.ASK_USER, plan.onBondFailed(reason = 4))
    }

    @Test
    fun aNewConnectionScansAgain() {
        plan.onScanEmpty()
        plan.onScanEmpty()
        assertTrue(plan.mayStartAutomatically())
        assertEquals(Step.OPEN_AND_SCAN, plan.onScanEmpty())
    }
}
