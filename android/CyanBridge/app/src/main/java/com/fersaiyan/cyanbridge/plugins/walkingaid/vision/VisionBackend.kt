package com.fersaiyan.cyanbridge.plugins.walkingaid.vision

import android.graphics.Bitmap

enum class AcceleratorType {
    NPU_COMPILED,
    NPU_ON_DEVICE,
    GPU_DELEGATE,
    XNNPACK_CPU,
}

data class AcceleratorInfo(
    val type: AcceleratorType,
    val delegatedOperators: Int,
    val totalOperators: Int,
    val details: String,
)

data class VisionFrame(
    val bitmap: Bitmap,
    /** Conservative frame timestamp used for freshness checks. */
    val timestampMs: Long = System.currentTimeMillis(),
    val captureCommandAtMs: Long = timestampMs,
    val estimatedExposureAtMs: Long = timestampMs,
    val receivedAtMs: Long = timestampMs,
    val captureIndex: Int = 0,
    val sourcePath: String? = null,
)

interface VisionBackend {
    suspend fun detect(frame: VisionFrame): DetectionResult
    /** Relative depth and the ground check; [objects] (this frame's detections) are left out of the check. */
    suspend fun estimateDepth(frame: VisionFrame, objects: List<DetectedObject> = emptyList()): DepthResult?
    fun acceleratorInfo(): AcceleratorInfo
    /** Where the depth model runs (may open it: call off the frame path); null without a local depth model. */
    fun depthAccelerator(): DepthAccelerator? = null
    fun close()
}
