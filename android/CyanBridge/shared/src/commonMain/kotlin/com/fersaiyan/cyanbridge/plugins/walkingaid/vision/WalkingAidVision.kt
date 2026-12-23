package com.fersaiyan.cyanbridge.plugins.walkingaid.vision

/** A box in fractions of the frame (0..1): the shared counterpart of Android's RectF. */
data class NormalizedBox(val left: Float, val top: Float, val right: Float, val bottom: Float) {
    fun width(): Float = right - left
    fun height(): Float = bottom - top
    fun centerX(): Float = (left + right) * 0.5f
    fun centerY(): Float = (top + bottom) * 0.5f
}

enum class HazardMotionState {
    NEW,
    PERSISTENT,
    APPROACHING,
    RECEDING,
    CLEARED,
}

data class DetectedObject(
    val label: String,
    val confidence: Float,
    val boundingBox: NormalizedBox,
    val position: String,   // "left", "center", "right"
    val relativeDepth: Float? = null,
    val approaching: Boolean = false,
    val trackId: Long? = null,
    val motionState: HazardMotionState = HazardMotionState.NEW,
    val timeToCollisionSeconds: Float? = null,
    /** Horizontal image velocity with the head's own turning removed (frame widths per second); 0 when untracked. */
    val velocityXPerSecond: Float = 0f,
)

data class DetectionResult(
    val objects: List<DetectedObject>,
    val clearedTrackIds: List<Long> = emptyList(),
    val acquisitionTimeMs: Long = 0L,
    val preprocessTimeMs: Long = 0L,
    val inferenceTimeMs: Long = 0L,
    val postprocessTimeMs: Long = 0L,
    val isError: Boolean = false,
    val errorMessage: String? = null,
) {
    val totalTimeMs: Long
        get() = acquisitionTimeMs + preprocessTimeMs + inferenceTimeMs + postprocessTimeMs
}

/** Where the depth model runs. */
enum class DepthAccelerator { NPU, GPU, CPU }

data class DepthResult(
    val relativeDepthSummary: String,
    /** A ground hazard to warn about: set by the service once the ground check confirmed it (or by the cloud reply). */
    val groundDiscontinuityDetected: Boolean,
    val closestRegion: String, // "left", "center", "right"
    val inferenceTimeMs: Long = 0L,
    /** Model invoke only (input build, crop and ground check excluded). */
    val modelTimeMs: Long = 0L,
    val accelerator: DepthAccelerator? = null,
    /** Per column band (left, centre, right) ground-check result of this frame; empty for cloud depth. */
    val groundBands: List<WalkingAidGroundCheck.BandResult?> = emptyList(),
    /** This frame's strongest unconfirmed step/drop, if any. */
    val groundHazard: WalkingAidGroundCheck.BandResult? = null,
)
