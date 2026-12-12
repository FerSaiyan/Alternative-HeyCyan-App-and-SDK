package com.fersaiyan.cyanbridge.shared.localmodels

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The glasses dashboard's model strip: phases, smoothed rate, a time left that waits until stable, Ready and Failed. */
class ModelSetupTrackerTest {
    private val mb = 1_000_000L
    private val total = 2_000L * mb

    private fun downloading(bytes: Long?, id: String = "m") =
        ModelSetupSample(ModelSetupPhase.DOWNLOADING, id, "Model", downloadedBytes = bytes, totalBytes = total)

    private fun idle(outcome: ModelSetupOutcome?, id: String = "m", retryable: Boolean = true) =
        ModelSetupSample(null, id, outcome = outcome, retryable = retryable)

    @Test
    fun steadyDownloadShowsPercentRateAndATimeLeftOnlyOnceStable() {
        val t = ModelSetupTracker()
        var state: ModelSetupStripUiState? = null
        // 10 MB/s, a reading every 500 ms.
        for (i in 0..8) state = t.update(downloading(i * 5 * mb), i * 500L)
        assertNull(state!!.etaSeconds, "no time left in the first seconds")
        for (i in 9..20) state = t.update(downloading(i * 5 * mb), i * 500L)
        val s = state!!
        assertEquals(ModelSetupPhase.DOWNLOADING, s.phase)
        assertEquals(5, s.percent)
        assertEquals(10.0 * mb, s.bytesPerSecond!!, 0.01 * mb)
        // (2000 - 100) MB at 10 MB/s.
        assertEquals(190L, s.etaSeconds!!.toDouble().let { kotlin.math.round(it).toLong() }, "time left ${s.etaSeconds}")
    }

    @Test
    fun aJumpyRateWaitsForTheEstimateToSettle() {
        val t = ModelSetupTracker()
        var bytes = 0L
        var state: ModelSetupStripUiState? = null
        // Bursts: 40 MB/s then nothing, alternating every 2 s, for 10 s: the smoothed estimate keeps moving.
        for (i in 0..20) {
            if ((i / 4) % 2 == 0) bytes += 20 * mb
            state = t.update(downloading(bytes), i * 500L)
        }
        assertNotNull(state)
        // Then a steady 10 MB/s for long enough: shown.
        for (i in 21..80) {
            bytes += 5 * mb
            state = t.update(downloading(bytes), i * 500L)
        }
        assertNotNull(state!!.etaSeconds)
    }

    @Test
    fun aNewModelOrARestartResetsTheRate() {
        val t = ModelSetupTracker()
        for (i in 0..20) t.update(downloading(i * 5 * mb), i * 500L)
        val other = t.update(downloading(0, id = "n"), 10_500L)!!
        assertNull(other.bytesPerSecond)
        assertNull(other.etaSeconds)
        assertEquals("n", other.modelId)
    }

    @Test
    fun unknownSizeHasNoPercentNorTimeLeft() {
        val t = ModelSetupTracker()
        var s: ModelSetupStripUiState? = null
        for (i in 0..20) s = t.update(ModelSetupSample(ModelSetupPhase.DOWNLOADING, "m", "Model", downloadedBytes = i * 5 * mb), i * 500L)
        assertNull(s!!.percent)
        assertNull(s.etaSeconds)
        assertNotNull(s.bytesPerSecond)
    }

    @Test
    fun downloadThenOptimizingThenReady() {
        val t = ModelSetupTracker()
        t.update(downloading(10 * mb), 0)
        assertEquals(ModelSetupPhase.VERIFYING, t.update(ModelSetupSample(ModelSetupPhase.VERIFYING, "m", "Model"), 1_000)!!.phase)
        val preparing = t.update(ModelSetupSample(ModelSetupPhase.PREPARING, "m", "Model", prepareEstimateSeconds = 43.0), 2_000)!!
        assertEquals(ModelSetupPhase.PREPARING, preparing.phase)
        assertEquals(1, preparing.prepareMinutes)
        assertTrue(preparing.firstPreparation)
        val ready = t.update(idle(ModelSetupOutcome.SUCCESS), 50_000)!!
        assertEquals(ModelSetupPhase.READY, ready.phase)
        assertEquals("Model", ready.modelName)
        // Stays until dismissed (the screen closes it after a few seconds), then nothing.
        assertEquals(ModelSetupPhase.READY, t.update(idle(ModelSetupOutcome.SUCCESS), 51_000)!!.phase)
        t.dismiss()
        assertNull(t.update(idle(ModelSetupOutcome.SUCCESS), 52_000))
    }

    @Test
    fun preparationEstimatesRoundUpToWholeMinutes() {
        assertEquals(1, ModelSetupTracker.prepareMinutes(26.6))
        assertEquals(2, ModelSetupTracker.prepareMinutes(92.0))
        assertEquals(1, ModelSetupTracker.prepareMinutes(null))
    }

    @Test
    fun failedDownloadOffersRetryUntilDismissedCancelShowsNothing() {
        val t = ModelSetupTracker()
        t.update(downloading(10 * mb), 0)
        val failed = t.update(idle(ModelSetupOutcome.FAILED), 1_000)!!
        assertEquals(ModelSetupPhase.FAILED, failed.phase)
        assertTrue(failed.canRetry)
        t.dismiss()
        assertNull(t.update(idle(ModelSetupOutcome.FAILED), 2_000))

        t.update(downloading(10 * mb), 3_000)
        assertEquals(false, t.update(idle(ModelSetupOutcome.FAILED, retryable = false), 4_000)!!.canRetry)

        t.update(downloading(10 * mb), 5_000)
        assertNull(t.update(idle(ModelSetupOutcome.CANCELLED), 6_000))
    }

    @Test
    fun anOldResultAtStartUpShowsNothing() {
        // The app opens with the service idle and an earlier result: nothing was shown, so no Ready or Failed.
        assertNull(ModelSetupTracker().update(idle(ModelSetupOutcome.FAILED), 0))
        assertNull(ModelSetupTracker().update(idle(ModelSetupOutcome.SUCCESS), 0))
    }

    @Test
    fun aSkippedPreparationEndsAsReady() {
        val t = ModelSetupTracker()
        t.update(ModelSetupSample(ModelSetupPhase.PREPARING, "m", "Model", firstPreparation = false), 0)
        assertEquals(ModelSetupPhase.READY, t.update(idle(ModelSetupOutcome.CANCELLED), 1_000)!!.phase)
    }

    @Test
    fun sizesAndRates() {
        assertEquals("2.6" to true, ModelSetupFormat.size(2_580_000_000L))
        assertEquals("950" to false, ModelSetupFormat.size(950_000_000L))
        assertEquals("4.3", ModelSetupFormat.rateMbPerS(4_300_000.0))
        assertEquals("12", ModelSetupFormat.rateMbPerS(12_400_000.0))
        assertEquals(5, ModelSetupFormat.minutes(258.0))
    }
}
