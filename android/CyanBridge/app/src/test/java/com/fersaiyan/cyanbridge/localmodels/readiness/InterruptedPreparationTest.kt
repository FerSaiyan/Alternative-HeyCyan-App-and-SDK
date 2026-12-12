package com.fersaiyan.cyanbridge.localmodels.readiness

import com.fersaiyan.cyanbridge.localmodels.readiness.InterruptedPreparation.Marker
import com.fersaiyan.cyanbridge.localmodels.readiness.InterruptedPreparation.Outcome
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 2.6.0 ANRs: the GPU compile of "Optimizing for this phone" starved slow phones until Android killed the app. */
class InterruptedPreparationTest {
    private val gpu = Marker(pid = 4321, backend = "GPU", fingerprint = "v43|0.20.0|GPU")
    private val cpu = gpu.copy(backend = "CPU", fingerprint = "v43|0.20.0|CPU")

    @Test fun onlyAbnormalDeathsCountFromAndroid11() {
        // ANR, crash, native crash, low memory, excessive resource use.
        listOf(6, 4, 5, 3, 9).forEach { assertTrue("reason $it", InterruptedPreparation.abnormal(sdkInt = 34, reason = it)) }
        // User requested (force stop / swipe), user stopped, other, signaled, no record.
        listOf(10, 11, 13, 2, null).forEach { assertFalse("reason $it", InterruptedPreparation.abnormal(sdkInt = 34, reason = it)) }
        assertTrue(InterruptedPreparation.abnormal(sdkInt = 29, reason = null))
    }

    @Test fun secondAbnormalDeathMovesAGpuModelToTheCpuAndFailsOtherwise() {
        val first = InterruptedPreparation.afterDeath(gpu, abnormal = true, storedDeaths = null)
        assertEquals(Outcome.COUNTED, first.outcome)
        assertEquals(Outcome.IGNORED, InterruptedPreparation.afterDeath(gpu, abnormal = false, first.deaths).outcome)
        assertEquals(Outcome.CPU_FALLBACK, InterruptedPreparation.afterDeath(gpu, abnormal = true, first.deaths).outcome)

        val cpuFirst = InterruptedPreparation.afterDeath(cpu, abnormal = true, storedDeaths = null)
        assertEquals(Outcome.FAILED, InterruptedPreparation.afterDeath(cpu, abnormal = true, cpuFirst.deaths).outcome)
        assertEquals(Outcome.FAILED, InterruptedPreparation.afterDeath(cpu.copy(backend = "NPU_EXPERIMENTAL"), true, cpuFirst.deaths).outcome)
    }

    @Test fun aDeathWithAnotherFingerprintStartsTheCountOver() {
        val first = InterruptedPreparation.afterDeath(gpu, abnormal = true, storedDeaths = null)
        val updated = gpu.copy(fingerprint = "v44|0.20.0|GPU")
        assertEquals(Outcome.COUNTED, InterruptedPreparation.afterDeath(updated, abnormal = true, first.deaths).outcome)
        assertEquals(gpu, Marker.decode(gpu.encode()))
    }
}
