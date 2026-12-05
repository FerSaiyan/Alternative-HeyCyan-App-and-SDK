package com.fersaiyan.cyanbridge.plugins.walkingaid

import com.fersaiyan.cyanbridge.localmodels.settings.LocalComputeBackend
import com.fersaiyan.cyanbridge.plugins.walkingaid.vision.DepthAccelerator

/**
 * When Walking Aid runs its depth model (placement study 2026-12-03, research/walking-aid-vision/
 * depth_npu_placement_2026-12-03.md). Depth has its own cadence, separate from YOLO: the YOLO worker hands its frame
 * over right after its own inference, so on a shared NPU depth fills the gap before the next frame and a YOLO frame
 * waits at most one depth run (3.5-9 ms on Snapdragon 8 Gen 2-8 Elite Gen 5). At most [MIN_INTERVAL_MS] apart (3 Hz:
 * ~0.5 m of walking between updates), stretched so depth uses at most 1/[MAX_DUTY_FRACTION_INVERSE] of its processor.
 */
internal object WalkingAidDepthSchedule {
    const val MIN_INTERVAL_MS = 333L
    const val MAX_INTERVAL_MS = 1_000L
    private const val MAX_DUTY_FRACTION_INVERSE = 8L
    /** Live video: a depth result older than this is not spoken (the wearer has moved ~1.4 m). */
    const val MAX_LIVE_FRAME_AGE_MS = 1_000L

    fun intervalMs(lastDepthMs: Long): Long = (lastDepthMs * MAX_DUTY_FRACTION_INVERSE).coerceIn(MIN_INTERVAL_MS, MAX_INTERVAL_MS)

    /**
     * Whether to start depth on the frame YOLO just finished. Never on the CPU in live video (a 252x336 ViT-S takes
     * ~170 ms on an S24 Ultra's CPU, seconds on low-end phones, next to YOLO and the decoder); photo mode may use it.
     * While a local model generates, depth stays off the processor that model runs on (GPU, or NPU: neither preempts).
     */
    fun shouldStart(
        nowMs: Long,
        lastStartMs: Long,
        intervalMs: Long,
        accelerator: DepthAccelerator?,
        liveVideo: Boolean,
        generatingOn: LocalComputeBackend?,
        busy: Boolean,
    ): Boolean {
        if (busy || accelerator == null) return false
        if (nowMs - lastStartMs < intervalMs) return false
        if (accelerator == DepthAccelerator.CPU && liveVideo) return false
        val shared = when (generatingOn) {
            LocalComputeBackend.GPU -> accelerator == DepthAccelerator.GPU
            LocalComputeBackend.NPU_EXPERIMENTAL -> accelerator == DepthAccelerator.NPU
            LocalComputeBackend.CPU -> accelerator == DepthAccelerator.CPU
            null -> false
        }
        return !shared
    }

    fun maxFrameAgeMs(liveVideo: Boolean): Long =
        if (liveVideo) MAX_LIVE_FRAME_AGE_MS else WalkingAidWarningEngine.MAX_WARNING_FRAME_AGE_MS
}
