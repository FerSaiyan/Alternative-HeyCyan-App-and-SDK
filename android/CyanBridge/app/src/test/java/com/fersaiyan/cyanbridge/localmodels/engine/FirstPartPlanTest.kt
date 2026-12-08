package com.fersaiyan.cyanbridge.localmodels.engine

import com.fersaiyan.cyanbridge.localmodels.settings.LocalComputeBackend
import org.junit.Assert.assertEquals
import org.junit.Test

/** A photo question's first part starts from the prepared system turn where the engine keeps one (2026-12-07). */
class FirstPartPlanTest {
    private fun choose(
        backend: LocalComputeBackend? = LocalComputeBackend.CPU,
        cacheSystemTurn: Boolean = true,
        promptCache: Boolean = true,
        recurrentState: Boolean = false,
        cloneAvailable: Boolean = true,
        longSystemTurn: Boolean = true,
    ) = FirstPartPlan.choose(backend, cacheSystemTurn, promptCache, recurrentState, cloneAvailable, longSystemTurn)

    @Test fun glassesQuestionStartsFromThePreparedSystemTurnOnEveryBackend() {
        assertEquals(FirstPartPlan.Source.CLONE, choose(backend = LocalComputeBackend.CPU))
        assertEquals(FirstPartPlan.Source.SPARE, choose(backend = LocalComputeBackend.GPU))
        assertEquals(FirstPartPlan.Source.SPARE, choose(backend = LocalComputeBackend.NPU_EXPERIMENTAL))
    }

    @Test fun otherRequestsAndUnusableCachesPrefillFresh() {
        // A chat or classic photo question has another system turn: nothing prepared to start from.
        assertEquals(FirstPartPlan.Source.FRESH, choose(cacheSystemTurn = false))
        assertEquals(FirstPartPlan.Source.FRESH, choose(backend = LocalComputeBackend.GPU, cacheSystemTurn = false))
        // Prompt cache off (tests, or the old behaviour), recurrent-state models, short system turns, no engine.
        assertEquals(FirstPartPlan.Source.FRESH, choose(promptCache = false))
        assertEquals(FirstPartPlan.Source.FRESH, choose(backend = LocalComputeBackend.GPU, recurrentState = true))
        assertEquals(FirstPartPlan.Source.FRESH, choose(longSystemTurn = false))
        assertEquals(FirstPartPlan.Source.FRESH, choose(backend = null))
        // CPU without a working clone (old runtime, or cloning failed on this load); GPU/NPU do not clone.
        assertEquals(FirstPartPlan.Source.FRESH, choose(cloneAvailable = false))
        assertEquals(FirstPartPlan.Source.SPARE, choose(backend = LocalComputeBackend.GPU, cloneAvailable = false))
    }
}
