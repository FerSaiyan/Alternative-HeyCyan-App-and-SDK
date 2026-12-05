package com.fersaiyan.cyanbridge.plugins.walkingaid

import com.fersaiyan.cyanbridge.localmodels.settings.LocalComputeBackend
import com.fersaiyan.cyanbridge.plugins.walkingaid.vision.DepthAccelerator
import com.fersaiyan.cyanbridge.plugins.walkingaid.vision.WalkingAidDepthEstimator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WalkingAidDepthScheduleTest {
    private fun start(
        accelerator: DepthAccelerator? = DepthAccelerator.NPU,
        live: Boolean = true,
        generatingOn: LocalComputeBackend? = null,
        sinceLastMs: Long = 400L,
        busy: Boolean = false,
    ) = WalkingAidDepthSchedule.shouldStart(
        nowMs = 10_000L, lastStartMs = 10_000L - sinceLastMs, intervalMs = 333L, accelerator = accelerator,
        liveVideo = live, generatingOn = generatingOn, busy = busy,
    )

    @Test
    fun ownCadenceNotEveryFrame() {
        assertTrue(start(sinceLastMs = 340L))
        assertFalse(start(sinceLastMs = 100L))
        assertFalse(start(busy = true))
        assertFalse(start(accelerator = null))
    }

    @Test
    fun neverOnTheCpuInLiveVideo() {
        assertFalse(start(accelerator = DepthAccelerator.CPU, live = true))
        assertTrue(start(accelerator = DepthAccelerator.CPU, live = false))
    }

    @Test
    fun staysOffTheProcessorALocalModelIsGeneratingOn() {
        assertFalse(start(accelerator = DepthAccelerator.GPU, generatingOn = LocalComputeBackend.GPU))
        assertTrue(start(accelerator = DepthAccelerator.NPU, generatingOn = LocalComputeBackend.GPU))
        assertFalse(start(accelerator = DepthAccelerator.NPU, generatingOn = LocalComputeBackend.NPU_EXPERIMENTAL))
    }

    @Test
    fun intervalKeepsDepthUnderAnEighthOfItsProcessor() {
        assertEquals(333L, WalkingAidDepthSchedule.intervalMs(6L))
        assertEquals(400L, WalkingAidDepthSchedule.intervalMs(50L))
        assertEquals(1_000L, WalkingAidDepthSchedule.intervalMs(600L))
    }

    @Test
    fun centreCropKeepsTheModelsAspect() {
        // 4:3 glasses frame: whole frame. 16:9: the centre 4:3 part (no squeezing into the model's shape).
        assertEquals(WalkingAidDepthEstimator.Crop(0, 0, 640, 480), WalkingAidDepthEstimator.centerCrop(640, 480, 336, 252))
        assertEquals(WalkingAidDepthEstimator.Crop(160, 0, 960, 720), WalkingAidDepthEstimator.centerCrop(1280, 720, 336, 252))
        assertEquals(WalkingAidDepthEstimator.Crop(0, 120, 480, 360), WalkingAidDepthEstimator.centerCrop(480, 600, 336, 252))
    }

    @Test
    fun closestRegionIsTheLargestDisparity() {
        // Disparity: bigger = closer (the old code took the minimum of a depth map, wrong for disparity outputs).
        val h = 10
        val w = 9
        val d = FloatArray(h * w) { 0.5f }
        d[9 * w + 8] = 2f
        assertEquals("right", WalkingAidDepthEstimator.closestRegion(d, h, w))
    }
}
