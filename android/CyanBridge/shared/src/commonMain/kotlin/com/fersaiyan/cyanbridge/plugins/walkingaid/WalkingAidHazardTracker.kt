package com.fersaiyan.cyanbridge.plugins.walkingaid

import com.fersaiyan.cyanbridge.plugins.walkingaid.vision.DetectedObject
import com.fersaiyan.cyanbridge.plugins.walkingaid.vision.HazardMotionState
import com.fersaiyan.cyanbridge.plugins.walkingaid.vision.NormalizedBox
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

data class CameraMotionEstimate(
    /** Expected prior-to-current object displacement caused by camera rotation. */
    val deltaXNormalized: Float = 0f,
    val deltaYNormalized: Float = 0f,
    val confidence: Float = 0f,
) {
    companion object {
        val NONE = CameraMotionEstimate()
    }
}

data class HazardTrackingResult(
    val objects: List<DetectedObject>,
    val clearedTrackIds: List<Long>,
)

/**
 * Lightweight alpha-beta tracker for sparse glasses snapshots.
 *
 * Association uses predicted boxes, class identity, overlap, and center distance. Motion state
 * and TTC use timestamp-normalized angular expansion rather than a per-frame size threshold.
 */
class WalkingAidHazardTracker(
    private val maxMissedFrames: Int = 2,
    private val maxTrackAgeMs: Long = 15_000L,
    private val approachingGrowthRatePerSecond: Float = 0.10f,
    private val recedingGrowthRatePerSecond: Float = -0.10f,
) {
    private data class Track(
        val id: Long,
        val label: String,
        var box: NormalizedBox,
        var lastSeenAtMs: Long,
        var velocityXPerSecond: Float = 0f,
        var velocityYPerSecond: Float = 0f,
        var logScaleRatePerSecond: Float = 0f,
        var observationCount: Int = 1,
        var missedFrames: Int = 0,
        var state: HazardMotionState = HazardMotionState.NEW,
        /** Recent (capture time, log box scale) samples: growth is measured over >= MIN_RATE_BASELINE_MS. */
        val scaleHistory: ArrayDeque<Pair<Long, Float>> = ArrayDeque(),
    )

    private val lock = SynchronizedObject()
    private val tracks = linkedMapOf<Long, Track>()
    private var nextTrackId = 1L

    fun update(
        detections: List<DetectedObject>,
        capturedAtMs: Long,
        cameraMotion: CameraMotionEstimate = CameraMotionEstimate.NONE,
    ): HazardTrackingResult {
        return synchronized(lock) {
            val associations = mutableListOf<Triple<Float, Long, Int>>()
            tracks.values.forEach { track ->
                val predicted = predict(track, capturedAtMs, cameraMotion)
                detections.forEachIndexed { index, detection ->
                    if (!track.label.equals(detection.label, ignoreCase = true)) return@forEachIndexed
                    val iou = intersectionOverUnion(predicted, detection.boundingBox)
                    val distance = centerDistance(predicted, detection.boundingBox)
                    if (iou >= MIN_ASSOCIATION_IOU || distance <= MAX_CENTER_DISTANCE) {
                        associations += Triple(iou * 2f - distance, track.id, index)
                    }
                }
            }

            val assignedTracks = mutableSetOf<Long>()
            val assignedDetections = mutableSetOf<Int>()
            val detectionTrackIds = mutableMapOf<Int, Long>()
            associations.sortedByDescending { it.first }.forEach { (_, trackId, detectionIndex) ->
                if (trackId !in assignedTracks && detectionIndex !in assignedDetections) {
                    assignedTracks += trackId
                    assignedDetections += detectionIndex
                    detectionTrackIds[detectionIndex] = trackId
                }
            }

            val trackedObjects = detections.mapIndexed { index, detection ->
                val trackId = detectionTrackIds[index]
                if (trackId == null) {
                    createTrack(detection, capturedAtMs)
                } else {
                    updateTrack(requireNotNull(tracks[trackId]), detection, capturedAtMs, cameraMotion)
                }
            }

            val cleared = mutableListOf<Long>()
            tracks.values.toList().forEach { track ->
                if (track.id in assignedTracks || trackedObjects.any { it.trackId == track.id && it.motionState == HazardMotionState.NEW }) {
                    return@forEach
                }
                track.missedFrames++
                if (track.missedFrames > maxMissedFrames || capturedAtMs - track.lastSeenAtMs > maxTrackAgeMs) {
                    track.state = HazardMotionState.CLEARED
                    cleared += track.id
                    tracks.remove(track.id)
                }
            }

            HazardTrackingResult(trackedObjects, cleared)
        }
    }

    fun reset() {
        synchronized(lock) {
            tracks.clear()
            nextTrackId = 1L
        }
    }

    private fun createTrack(detection: DetectedObject, capturedAtMs: Long): DetectedObject {
        val id = nextTrackId++
        tracks[id] = Track(
            id = id,
            label = detection.label,
            box = detection.boundingBox,
            lastSeenAtMs = capturedAtMs,
        ).also { it.scaleHistory.addLast(capturedAtMs to logScale(detection.boundingBox)) }
        return detection.copy(
            trackId = id,
            approaching = false,
            motionState = HazardMotionState.NEW,
            timeToCollisionSeconds = null,
        )
    }

    private fun updateTrack(
        track: Track,
        detection: DetectedObject,
        capturedAtMs: Long,
        cameraMotion: CameraMotionEstimate,
    ): DetectedObject {
        val elapsedSeconds = ((capturedAtMs - track.lastSeenAtMs).coerceAtLeast(1L) / 1000f)
            .coerceAtMost(MAX_MOTION_INTERVAL_SECONDS)
        val previousBox = track.box
        val cameraAdjustedPrevious = offset(previousBox, shiftX(cameraMotion), shiftY(cameraMotion))
        val measuredVelocityX = (centerX(detection.boundingBox) - centerX(cameraAdjustedPrevious)) / elapsedSeconds
        val measuredVelocityY = (centerY(detection.boundingBox) - centerY(cameraAdjustedPrevious)) / elapsedSeconds
        val velocityAlpha = perSecondAlpha(elapsedSeconds, VELOCITY_TAU_SECONDS)
        track.velocityXPerSecond = blend(track.velocityXPerSecond, measuredVelocityX, velocityAlpha)
        track.velocityYPerSecond = blend(track.velocityYPerSecond, measuredVelocityY, velocityAlpha)

        // Growth over a baseline of at least MIN_RATE_BASELINE_MS (the newest sample that old, else the oldest kept):
        // at 2 frames/s that is the previous frame, as before; at 20 frames/s box jitter is no longer divided by 50 ms.
        val currentLogScale = logScale(detection.boundingBox)
        if (abs(shiftX(cameraMotion)) >= HEAD_TURN_SHIFT) {
            // During a fast head turn boxes change size without anything coming closer (parked cars sliding into view
            // grew "approaching" one after another): growth is not measured, and starts again from this frame.
            track.scaleHistory.clear()
            track.logScaleRatePerSecond = 0f
        } else {
            val reference = track.scaleHistory.lastOrNull { capturedAtMs - it.first >= MIN_RATE_BASELINE_MS }
                ?: track.scaleHistory.first()
            val baselineSeconds = ((capturedAtMs - reference.first).coerceAtLeast(1L) / 1000f)
            val measuredGrowthRate = (currentLogScale - reference.second) / baselineSeconds
            track.logScaleRatePerSecond = if (track.observationCount <= 1) {
                measuredGrowthRate
            } else {
                blend(track.logScaleRatePerSecond, measuredGrowthRate, perSecondAlpha(elapsedSeconds, SCALE_RATE_TAU_SECONDS))
            }
        }
        track.scaleHistory.addLast(capturedAtMs to currentLogScale)
        while (track.scaleHistory.size > 1 && capturedAtMs - track.scaleHistory.first().first > SCALE_HISTORY_MS) {
            track.scaleHistory.removeFirst()
        }

        track.state = when {
            detection.position == "center" && track.logScaleRatePerSecond >= approachingGrowthRatePerSecond ->
                HazardMotionState.APPROACHING
            track.logScaleRatePerSecond <= recedingGrowthRatePerSecond -> HazardMotionState.RECEDING
            else -> HazardMotionState.PERSISTENT
        }
        val ttcSeconds = if (track.state == HazardMotionState.APPROACHING) {
            (1f / track.logScaleRatePerSecond).coerceIn(MIN_TTC_SECONDS, MAX_TTC_SECONDS)
        } else {
            null
        }

        track.box = detection.boundingBox
        track.lastSeenAtMs = capturedAtMs
        track.observationCount++
        track.missedFrames = 0

        return detection.copy(
            trackId = track.id,
            approaching = track.state == HazardMotionState.APPROACHING,
            motionState = track.state,
            timeToCollisionSeconds = ttcSeconds,
            velocityXPerSecond = track.velocityXPerSecond,
        )
    }

    private fun predict(track: Track, capturedAtMs: Long, cameraMotion: CameraMotionEstimate): NormalizedBox {
        val elapsedSeconds = ((capturedAtMs - track.lastSeenAtMs).coerceAtLeast(0L) / 1000f)
            .coerceAtMost(MAX_MOTION_INTERVAL_SECONDS)
        val scale = exp(track.logScaleRatePerSecond * elapsedSeconds)
            .coerceIn(MIN_PREDICTED_SCALE, MAX_PREDICTED_SCALE)
        val width = track.box.width() * scale
        val height = track.box.height() * scale
        val cx = centerX(track.box) + track.velocityXPerSecond * elapsedSeconds + shiftX(cameraMotion)
        val cy = centerY(track.box) + track.velocityYPerSecond * elapsedSeconds + shiftY(cameraMotion)
        return NormalizedBox(cx - width / 2f, cy - height / 2f, cx + width / 2f, cy + height / 2f)
    }

    /**
     * The whole measured camera shift. Confidence only gates it (the estimator already returns NONE below its
     * threshold): scaling by confidence (typically 0.3-0.5) compensated about half of a correctly measured shift.
     */
    private fun shiftX(motion: CameraMotionEstimate): Float = if (motion.confidence > 0f) motion.deltaXNormalized else 0f
    private fun shiftY(motion: CameraMotionEstimate): Float = if (motion.confidence > 0f) motion.deltaYNormalized else 0f

    private fun logScale(box: NormalizedBox): Float = ln(sqrt(area(box).coerceAtLeast(MIN_BOX_AREA)))

    private fun offset(box: NormalizedBox, dx: Float, dy: Float): NormalizedBox =
        NormalizedBox(box.left + dx, box.top + dy, box.right + dx, box.bottom + dy)

    private fun intersectionOverUnion(a: NormalizedBox, b: NormalizedBox): Float {
        val left = max(a.left, b.left)
        val top = max(a.top, b.top)
        val right = min(a.right, b.right)
        val bottom = min(a.bottom, b.bottom)
        if (right <= left || bottom <= top) return 0f
        val intersection = (right - left) * (bottom - top)
        return intersection / (area(a) + area(b) - intersection).coerceAtLeast(MIN_BOX_AREA)
    }

    private fun centerDistance(a: NormalizedBox, b: NormalizedBox): Float =
        hypot(centerX(a) - centerX(b), centerY(a) - centerY(b))

    private fun centerX(box: NormalizedBox): Float = (box.left + box.right) / 2f
    private fun centerY(box: NormalizedBox): Float = (box.top + box.bottom) / 2f
    private fun area(box: NormalizedBox): Float = box.width().coerceAtLeast(0f) * box.height().coerceAtLeast(0f)
    private fun blend(previous: Float, measured: Float, alpha: Float): Float = previous * (1f - alpha) + measured * alpha
    private fun perSecondAlpha(elapsedSeconds: Float, tauSeconds: Float): Float = 1f - exp(-elapsedSeconds / tauSeconds)


    companion object {
        private const val MIN_ASSOCIATION_IOU = 0.08f
        private const val MAX_CENTER_DISTANCE = 0.30f
        private const val MAX_MOTION_INTERVAL_SECONDS = 10f
        // Smoothing per second, not per update: alpha = 1 - exp(-dt / tau). The time constants give the old per-update
        // alphas (velocity 0.55, growth 0.65) at 2 frames/s, the rate the approach heuristic was validated at.
        private const val VELOCITY_TAU_SECONDS = 0.626f
        private const val SCALE_RATE_TAU_SECONDS = 0.476f
        private const val MIN_RATE_BASELINE_MS = 450L
        /** A camera shift this large between frames (frame widths) is a fast head turn (as in the scene description). */
        private const val HEAD_TURN_SHIFT = 0.08f
        private const val SCALE_HISTORY_MS = 2_000L
        private const val MIN_PREDICTED_SCALE = 0.5f
        private const val MAX_PREDICTED_SCALE = 2f
        private const val MIN_BOX_AREA = 0.0001f
        private const val MIN_TTC_SECONDS = 0.25f
        private const val MAX_TTC_SECONDS = 30f
    }
}
