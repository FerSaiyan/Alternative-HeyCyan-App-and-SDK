package com.fersaiyan.cyanbridge.plugins.walkingaid

import com.fersaiyan.cyanbridge.plugins.walkingaid.vision.DepthResult
import com.fersaiyan.cyanbridge.plugins.walkingaid.vision.DetectedObject
import com.fersaiyan.cyanbridge.plugins.walkingaid.vision.DetectionResult
import com.fersaiyan.cyanbridge.shared.platform.platformCurrentTimeMillis
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized

data class WarningDecision(
    val shouldWarn: Boolean,
    val message: String,
    val sceneLogJson: String,
    val frameTimestampMs: Long,
    val frameAgeMs: Long,
    val isStale: Boolean,
    val trackId: Long? = null,
    /** What to say, for localized speech: "approaching" / "obstacle" (with [label], [position]) or "ground". */
    val kind: String? = null,
    val label: String? = null,
    val position: String? = null,
    /** Horizontal centre of the warned object's box (0..1), for clock directions. */
    val centerX: Float? = null,
)

/**
 * Walking mode's hazard warnings, tuned on recorded street walks (owner, 2026-12-11: the same warnings came over and
 * over; up to 54 in a minute of walking, nearly all "approaching" for things the wearer simply walked up to or past).
 *
 * - "Approaching" needs a real collision course: near, time to contact at most [URGENT_TTC_SECONDS], and still in the
 *   wearer's path when reached (see [isUrgent]). Box growth during a fast head turn is not an approach (the tracker
 *   does not measure it then).
 * - A hazard is said once and remembered (by track, and by kind and direction for [SAME_PLACE_MS], so a re-found box is
 *   the same news). It is said again only if it starts coming at the wearer after it was named, moves into the path,
 *   or (once) comes clearly closer. A warning is not cut off by another within [WARNING_GAP_MS] unless that one is
 *   more urgent.
 * - With the scene description on ([evaluate]'s sceneDescribed), something big ahead that is not coming at the wearer
 *   is left to the description, which says the same words in its own pace; fixed path obstacles and watched kinds
 *   stay warnings.
 */
object WalkingAidWarningEngine {
    /** A hazard the wearer was warned about: what was said and how big it was then. */
    private class Told(
        val label: String,
        var trackId: Long?,
        var position: String,
        /** Box size (square root of its area) when it was said. */
        var size: Float,
        /** Said as approaching (urgent). */
        var approaching: Boolean,
        var saidAtMs: Long,
        var lastSeenAtMs: Long,
        /** Said again because it came closer (at most once). */
        var closerRepeats: Int = 0,
    )

    private val lock = SynchronizedObject()
    private val told = mutableListOf<Told>()
    private var lastWarningAtMs = Long.MIN_VALUE / 2
    private var lastWarningUrgent = false
    private var lastGroundAlertAtMs = Long.MIN_VALUE / 2
    private const val GROUND_COOLDOWN_MS = 6000L
    /** Box size growth (linear, about 30 % closer) that makes a hazard already said news again. */
    private const val CLOSER_SIZE_RATIO = 1.4f
    /** A hazard said again because it came closer waits at least this long after it was said. */
    private const val CLOSER_REPEAT_MIN_MS = 5_000L
    /** The same kind in the same direction within this long after it was said is the same news (re-found boxes). */
    private const val SAME_PLACE_MS = 8_000L
    /** A warning is not cut off by the next one this soon, unless the next is urgent and the first was not. */
    private const val WARNING_GAP_MS = 2_000L
    /** A said hazard out of view this long is forgotten: seen again, it is new. */
    private const val FORGET_MS = 10_000L
    /** Approaching warnings: time to contact at most this, box size (square root of its area) at least this. */
    private const val URGENT_TTC_SECONDS = 3f
    private const val URGENT_MIN_SIZE = 0.15f
    /** The wearer's path in the image (horizontal), where an approaching object is on a collision course. */
    private const val PATH_LEFT = 0.35f
    private const val PATH_RIGHT = 0.65f

    /**
     * Fixed obstacles that block the path (YOLOX walking detector classes). They do not move: when their box grows
     * because the wearer walks towards them, the warning names them ("Pole ahead.", "Stairs ahead.") instead of saying
     * they approach.
     */
    val PATH_OBSTACLE_CLASSES = setOf("pole", "bollard", "traffic cone", "road barrier", "stairs", "manhole")

    /** Things that do not move on their own: when the wearer walks up to one it is named, not "approaching". */
    private val STATIC_CLASSES = PATH_OBSTACLE_CLASSES + setOf("bench", "chair", "fire hydrant", "stop sign", "traffic light")

    private val CRITICAL_NAVIGATION_CLASSES = setOf(
        "bicycle", "motorcycle", "car", "bus", "truck", "dog", "bench",
        "person", "traffic light", "fire hydrant", "stop sign", "chair"
    ) + PATH_OBSTACLE_CLASSES

    private val temporalSceneBuffer = ArrayDeque<JsonObject>(15)

    fun evaluate(
        detection: DetectionResult,
        depth: DepthResult?,
        focusDescription: String,
        frameTimestampMs: Long = platformCurrentTimeMillis(),
        nowMs: Long = platformCurrentTimeMillis(),
        sceneDescribed: Boolean = false,
    ): WarningDecision {
        return synchronized(lock) {
            val frameAgeMs = (nowMs - frameTimestampMs).coerceAtLeast(0L)
            val isStale = frameAgeMs > MAX_WARNING_FRAME_AGE_MS
            val customWatchLabels = WalkingAidFocusMapper.matchDetectedLabels(
                text = focusDescription,
                detectedLabels = detection.objects.map { it.label },
            ).map { it.lowercase() }.toSet()

            if (!isStale) followTold(detection.objects, nowMs)
            var candidateAlert: String? = null
            var warningTrackId: Long? = null
            var alertKind: String? = null
            var alertObject: DetectedObject? = null

            // 1. Check approaching center hazards (Priority 1: Immediate collision risk)
            for (obj in detection.objects.takeUnless { isStale }.orEmpty()) {
                val isCustomWatch = obj.label.lowercase() in customWatchLabels
                val isCritical = CRITICAL_NAVIGATION_CLASSES.contains(obj.label) || isCustomWatch

                if (isCritical && obj.position == "center" && isUrgent(obj)) {
                    if (isNews(obj, nowMs) && !tooSoon(urgent = true, nowMs)) {
                        val fixed = obj.label in STATIC_CLASSES
                        candidateAlert = if (fixed) {
                            "${obj.label.replaceFirstChar { it.titlecase() }} directly ahead."
                        } else {
                            "Warning: approaching ${obj.label} straight ahead!"
                        }
                        alertKind = if (fixed) "obstacle" else "approaching"
                        alertObject = obj
                        warningTrackId = obj.trackId
                        remember(obj, nowMs)
                        break
                    }
                }
            }

            // 2. Check prominent immediate obstacles in direct path (Priority 2)
            if (candidateAlert == null) {
                for (obj in detection.objects.takeUnless { isStale }.orEmpty()) {
                    val isCustomWatch = obj.label.lowercase() in customWatchLabels
                    val isCritical = CRITICAL_NAVIGATION_CLASSES.contains(obj.label) || isCustomWatch

                    val boxHeight = obj.boundingBox.bottom - obj.boundingBox.top
                    val boxWidth = obj.boundingBox.right - obj.boundingBox.left
                    val isLargeInPath = obj.position == "center" && (boxHeight > 0.35f || boxWidth > 0.35f)

                    // With the scene description on, something big ahead that is not coming at the wearer is part of the
                    // description ("Bus ahead."): only fixed path obstacles and watched kinds stay warnings.
                    val describedInstead = sceneDescribed && !isCustomWatch && obj.label !in PATH_OBSTACLE_CLASSES
                    if (isCritical && (isLargeInPath || isCustomWatch) && !describedInstead) {
                        if (isNews(obj, nowMs) && !tooSoon(urgent = false, nowMs)) {
                            val posText = when (obj.position) {
                                "left" -> "to your left"
                                "right" -> "to your right"
                                else -> "directly ahead"
                            }
                            candidateAlert = "${obj.label.replaceFirstChar { it.titlecase() }} $posText."
                            alertKind = "obstacle"
                            alertObject = obj
                            warningTrackId = obj.trackId
                            remember(obj, nowMs)
                            break
                        }
                    }
                }
            }

            // 3. Check Ground Discontinuities / Relative Depth (Priority 3)
            if (!isStale && candidateAlert == null && depth != null && depth.groundDiscontinuityDetected) {
                if (nowMs - lastGroundAlertAtMs >= GROUND_COOLDOWN_MS) {
                    candidateAlert = "Caution: ground level change or curb ahead."
                    alertKind = "ground"
                    lastGroundAlertAtMs = nowMs
                }
            }

            if (candidateAlert != null) {
                lastWarningAtMs = nowMs
                lastWarningUrgent = alertKind == "approaching" || alertKind == "ground" || alertObject?.let(::isUrgent) == true
            }

            // Build Structured Temporal Scene JSON Log for LLM context
            val logObj = buildSceneLogJson(
                detection = detection,
                depth = depth,
                warningIssued = candidateAlert,
                frameTimestampMs = frameTimestampMs,
                frameAgeMs = frameAgeMs,
                isStale = isStale,
            )
            if (temporalSceneBuffer.size >= 15) {
                temporalSceneBuffer.removeFirst()
            }
            temporalSceneBuffer.addLast(logObj)

            WarningDecision(
                shouldWarn = candidateAlert != null,
                message = candidateAlert ?: "",
                sceneLogJson = pretty.encodeToString(JsonObject.serializer(), logObj),
                frameTimestampMs = frameTimestampMs,
                frameAgeMs = frameAgeMs,
                isStale = isStale,
                trackId = warningTrackId,
                kind = alertKind?.takeIf { candidateAlert != null },
                label = alertObject?.label,
                position = alertObject?.position,
                centerX = alertObject?.boundingBox?.centerX(),
            )
        }
    }

    fun getRecentSceneTelemetryJson(): String {
        return synchronized(lock) {
            pretty.encodeToString(JsonArray.serializer(), JsonArray(temporalSceneBuffer.toList()))
        }
    }

    fun reset() {
        synchronized(lock) {
            told.clear()
            lastGroundAlertAtMs = Long.MIN_VALUE / 2
            lastWarningAtMs = Long.MIN_VALUE / 2
            lastWarningUrgent = false
            temporalSceneBuffer.clear()
        }
    }

    /** Said hazards still in view stay remembered (by track); ones out of view for [FORGET_MS] are forgotten. */
    private fun followTold(objects: List<DetectedObject>, nowMs: Long) {
        objects.forEach { obj ->
            told.firstOrNull { it.trackId != null && it.trackId == obj.trackId && it.label == obj.label }?.lastSeenAtMs = nowMs
        }
        told.removeAll { nowMs - it.lastSeenAtMs > FORGET_MS }
    }

    /** What the wearer was told about this object: its own track, else the same kind in the same direction just now. */
    private fun toldAbout(obj: DetectedObject, nowMs: Long): Told? =
        told.firstOrNull { obj.trackId != null && it.trackId == obj.trackId && it.label == obj.label }
            ?: told.filter { it.label == obj.label && it.position == obj.position && nowMs - it.saidAtMs <= SAME_PLACE_MS }
                .maxByOrNull { it.saidAtMs }

    /**
     * Worth saying: not said yet, or coming at the wearer now after it was named as an obstacle (a static thing would be
     * named in the same words again, so not that), or now in the path after it was named at a side, or (once, after
     * [CLOSER_REPEAT_MIN_MS], same track) clearly closer than when it was said. A re-found object that is not news takes
     * the new track.
     */
    private fun isNews(obj: DetectedObject, nowMs: Long): Boolean {
        val previous = toldAbout(obj, nowMs) ?: return true
        // Closer is measured on the same track only: a bigger look-alike in the same place moments later (a crowd)
        // is not news.
        val closer = previous.trackId == obj.trackId && obj.trackId != null &&
            size(obj) >= previous.size * CLOSER_SIZE_RATIO && previous.closerRepeats == 0 &&
            nowMs - previous.saidAtMs >= CLOSER_REPEAT_MIN_MS
        val news = closer ||
            isUrgent(obj) && !previous.approaching && obj.label !in STATIC_CLASSES ||
            obj.position == "center" && previous.position != "center"
        if (!news && obj.trackId != null && previous.trackId != obj.trackId) {
            // Re-found (or a look-alike): it is followed from here, and "closer" is measured from its size now.
            previous.trackId = obj.trackId
            previous.size = maxOf(previous.size, size(obj))
            previous.lastSeenAtMs = nowMs
        }
        return news
    }

    private fun remember(obj: DetectedObject, nowMs: Long) {
        val entry = toldAbout(obj, nowMs)?.also { previous ->
            if (size(obj) >= previous.size * CLOSER_SIZE_RATIO) previous.closerRepeats++
        } ?: Told(obj.label, obj.trackId, obj.position, 0f, false, nowMs, nowMs).also { told += it }
        entry.trackId = obj.trackId ?: entry.trackId
        entry.position = obj.position
        entry.size = size(obj)
        entry.approaching = entry.approaching || isUrgent(obj)
        entry.saidAtMs = nowMs
        entry.lastSeenAtMs = nowMs
    }

    /**
     * About to be reached: approaching, near, closing fast and on a collision course. Walking forward makes everything
     * ahead grow, so the tracker's "approaching" alone (time to contact under 10 s) is true for most things ahead of a
     * walker. Of those, the ones the wearer walks past drift sideways as they grow (parked cars, passers-by): only an
     * object still in the path when it is reached ([PATH_LEFT]..[PATH_RIGHT] of the image, by its sideways speed) is
     * coming at the wearer.
     */
    private fun isUrgent(obj: DetectedObject): Boolean {
        val ttc = obj.timeToCollisionSeconds ?: return false
        if (!obj.approaching || ttc > URGENT_TTC_SECONDS || size(obj) < URGENT_MIN_SIZE) return false
        val reachedAtX = obj.boundingBox.centerX() + obj.velocityXPerSecond * ttc
        return reachedAtX in PATH_LEFT..PATH_RIGHT
    }

    /** A warning was said moments ago: the next waits (it is still news on a later frame) unless it is more urgent. */
    private fun tooSoon(urgent: Boolean, nowMs: Long): Boolean =
        nowMs - lastWarningAtMs < WARNING_GAP_MS && (lastWarningUrgent || !urgent)

    private fun size(obj: DetectedObject): Float =
        kotlin.math.sqrt((obj.boundingBox.width() * obj.boundingBox.height()).coerceAtLeast(0f))

    private fun buildSceneLogJson(
        detection: DetectionResult,
        depth: DepthResult?,
        warningIssued: String?,
        frameTimestampMs: Long,
        frameAgeMs: Long,
        isStale: Boolean,
    ): JsonObject = buildJsonObject {
        put("timestampMs", platformCurrentTimeMillis())
        put("frameTimestampMs", frameTimestampMs)
        put("frameAgeMs", frameAgeMs)
        put("stale", isStale)
        put("objects", buildJsonArray {
            for (d in detection.objects) {
                add(buildJsonObject {
                    put("label", d.label)
                    put("confidence", (d.confidence * 100).toInt() / 100.0)
                    put("position", d.position)
                    put("approaching", d.approaching)
                    put("motionState", d.motionState.name.lowercase())
                    if (d.trackId != null) put("trackId", d.trackId)
                    if (d.timeToCollisionSeconds != null) {
                        put("timeToCollisionSeconds", (d.timeToCollisionSeconds * 10).toInt() / 10.0)
                    }
                    if (d.relativeDepth != null) put("relativeDepth", d.relativeDepth)
                })
            }
        })
        if (detection.clearedTrackIds.isNotEmpty()) {
            put("clearedTrackIds", JsonArray(detection.clearedTrackIds.map(::JsonPrimitive)))
        }

        val hasCenterObstacle = detection.objects.any { it.position == "center" && (it.boundingBox.bottom - it.boundingBox.top > 0.25f) }
        val freePath = when {
            !hasCenterObstacle -> "center"
            !detection.objects.any { it.position == "right" } -> "right"
            !detection.objects.any { it.position == "left" } -> "left"
            else -> "congested"
        }
        put("freePath", freePath)

        if (depth != null) {
            put("depthStatus", depth.relativeDepthSummary)
            put("groundDiscontinuity", depth.groundDiscontinuityDetected)
        }
        if (warningIssued != null) {
            put("warningIssued", warningIssued)
        }
    }

    @OptIn(ExperimentalSerializationApi::class)
    private val pretty = Json {
        prettyPrint = true
        prettyPrintIndent = "  "
    }

    const val MAX_WARNING_FRAME_AGE_MS = 6_000L
}
