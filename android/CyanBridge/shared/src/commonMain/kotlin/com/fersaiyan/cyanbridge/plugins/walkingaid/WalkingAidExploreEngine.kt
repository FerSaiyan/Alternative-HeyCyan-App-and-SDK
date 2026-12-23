package com.fersaiyan.cyanbridge.plugins.walkingaid

import com.fersaiyan.cyanbridge.plugins.walkingaid.vision.DetectedObject
import com.fersaiyan.cyanbridge.plugins.walkingaid.vision.DetectionResult
import com.fersaiyan.cyanbridge.plugins.walkingaid.vision.NormalizedBox
import com.fersaiyan.cyanbridge.shared.platform.platformCurrentTimeMillis
import kotlin.concurrent.Volatile
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlin.math.abs
import kotlin.math.sqrt

data class ExploreObjectGroup(val label: String, val position: String, val count: Int)

/**
 * One spoken group; [members] are the remembered objects it describes (all are "heard" once it completes).
 * [centerX] is the members' mean horizontal image centre (0 = left edge, 1 = right edge), for clock directions.
 */
data class ExploreAnnouncement(
    val group: ExploreObjectGroup,
    val sceneRevision: Long,
    val members: Set<Long> = emptySet(),
    val priority: Float = 0f,
    val centerX: Float? = null,
)

/**
 * Scene memory for YOLO-only narration that speaks the delta, not the scene.
 *
 * Every object is remembered by its tracker ID or, when the tracker loses it, by label and *world direction*: its
 * horizontal image position corrected by the head rotation the camera-motion estimate measured since the session
 * started. So when the wearer turns their head, objects already described slide to "on your left" without being
 * described again, and only the objects that came into view are announced. Turning back within [memoryMs] does not
 * repeat them either. A new object of a kind already described updates the group count ("2 people ahead").
 *
 * Objects must be seen in two frames over [confirmationMs] before they are announced. Groups are spoken most
 * important first (traffic, then people, stairs and animals, then wayfinding landmarks and obstacles, then small
 * things, bigger and more central first). Accessories worn by a detected person (tie, handbag, backpack, umbrella) and
 * very small everyday objects are not narrated.
 *
 * Street furniture the YOLOX walking detector sees everywhere (poles, trees, traffic signs, guard rails, electrical
 * boxes) is only said when it is in the way: ahead and big in the frame (close). Street lights are never said (the
 * detector finds them poorly, AP 0.04). Choices: docs/WalkingAid_mvp.md.
 *
 * [walking]: the scene description that runs next to the hazard warnings in Walking mode (owner, 2026-12-11). The
 * wearer is moving, so the view changes all the time and a full inventory would never stop. Only what helps a walker
 * is said: anything ahead, steps and landmarks (crosswalk, door, bench, ...), and other things only when close or
 * approaching. Groups name one direction ("2 cars on your right"), never a running total ("8 cars around you"), and
 * a kind already said at the sides in the last [WALKING_KIND_REPEAT_MS] is not said again at the sides (parked cars,
 * passers-by): what is ahead is always news.
 */
class WalkingAidExploreEngine(
    private val confirmationMs: Long = 600L,
    private val maxFrameAgeMs: Long = WalkingAidWarningEngine.MAX_WARNING_FRAME_AGE_MS,
    private val memoryMs: Long = 30_000L,
) {
    private class Known(
        val key: Long,
        val label: String,
        var worldX: Float,
        /** Where it was in the last frame it was seen (image space: matches a still head despite motion drift). */
        var imageX: Float,
        var trackId: Long?,
        val firstSeenAtMs: Long,
        var lastSeenAtMs: Long,
        var frames: Int = 1,
        var announced: Boolean = false,
        var visible: Boolean = true,
        var position: String,
        var area: Float,
        var approaching: Boolean,
    )

    private val lock = SynchronizedObject()
    private val known = mutableListOf<Known>()
    private var nextKey = 1L
    private var revision = 0L

    /** Accumulated image displacement of static objects caused by head rotation (frame widths). */
    private var worldOffset = 0f
    private var latestFrameAtMs: Long? = null
    private var lastTurnAtMs = Long.MIN_VALUE
    /** Phrases said recently (group -> when): the same words again add nothing for the listener. */
    private val recentlySaid = mutableMapOf<ExploreObjectGroup, Long>()
    /** The last total said per kind (count, when): crowds are news only when they grow by about a third. */
    private val lastTotal = mutableMapOf<String, Pair<Int, Long>>()

    /** When the previous frame was taken in (update clock), to recognize objects that were just in view. */
    private var lastUpdateAtMs = Long.MIN_VALUE
    /** Walking profile: when each kind was last said (update clock). */
    private val lastSaidKind = mutableMapOf<String, Long>()

    /** Walking mode's scene description rules (see the class comment); Explore when false. Set before a session. */
    @Volatile var walking: Boolean = false

    fun update(
        detection: DetectionResult,
        frameTimestampMs: Long,
        nowMs: Long = platformCurrentTimeMillis(),
        cameraMotion: CameraMotionEstimate = CameraMotionEstimate.NONE,
    ) {
        synchronized(lock) {
            if (detection.isError || nowMs - frameTimestampMs > maxFrameAgeMs) {
                // Keep the memory, but do not narrate old detections during an error or a stale feed.
                latestFrameAtMs = null
                known.forEach { it.visible = false }
                return
            }
            if (latestFrameAtMs?.let { frameTimestampMs <= it } == true) return
            latestFrameAtMs = frameTimestampMs
            if (cameraMotion.confidence > 0f) worldOffset += cameraMotion.deltaXNormalized
            if (cameraMotion.confidence > 0f && abs(cameraMotion.deltaXNormalized) >= TURN_DELTA) lastTurnAtMs = nowMs

            known.forEach { it.visible = false }
            val previousFrameAtMs = lastUpdateAtMs
            lastUpdateAtMs = nowMs
            val people = detection.objects.filter { it.label == "person" }.map { it.boundingBox }
            val objects = detection.objects
                .filter { it.confidence.isFinite() && it.confidence >= MIN_CONFIDENCE && it.label.isNotBlank() }
                .filterNot { it.label in SILENT }
                .filter { it.label !in IN_THE_WAY_ONLY || inTheWay(it) }
                .filterNot { it.label in WORN && people.any { person -> overlaps(person, it.boundingBox) } }
                .filter { it.label in RELEVANT || area(it) >= MIN_SMALL_OBJECT_AREA }
                .sortedByDescending { area(it) }
            // Two passes: track ids and positions for every object first, so a newcomer cannot take the identity of an
            // object that is still in view; then, for what is left, a same-kind object from the previous frame (a fast head
            // turn the motion estimate missed, with slow detection).
            val leftovers = mutableListOf<DetectedObject>()
            for (obj in objects) {
                val imageX = obj.boundingBox.centerX()
                val worldX = imageX - worldOffset
                val match = known.firstOrNull { !it.visible && it.label == obj.label && obj.trackId != null && it.trackId == obj.trackId }
                    ?: known.filter { !it.visible && it.label == obj.label && distance(it, worldX, imageX) <= tolerance(it, nowMs) }
                        .minByOrNull { distance(it, worldX, imageX) }
                if (match == null) leftovers += obj else seen(match, obj, worldX, imageX, nowMs)
            }
            for (obj in leftovers) {
                val imageX = obj.boundingBox.centerX()
                val worldX = imageX - worldOffset
                val match = known.filter { !it.visible && it.label == obj.label && it.lastSeenAtMs >= previousFrameAtMs }
                    .minByOrNull { abs(it.worldX - worldX) }
                if (match != null) {
                    seen(match, obj, worldX, imageX, nowMs)
                } else {
                    known += Known(
                        key = nextKey++, label = obj.label, worldX = worldX, imageX = imageX, trackId = obj.trackId,
                        firstSeenAtMs = nowMs, lastSeenAtMs = nowMs, position = obj.position, area = area(obj),
                        approaching = obj.approaching,
                    )
                    revision++
                }
            }
            // Forget heard objects after [memoryMs]; unheard ones once they are gone for longer than a confirmation.
            known.removeAll { k ->
                !k.visible && (nowMs - k.lastSeenAtMs > memoryMs || !k.announced && nowMs - k.lastSeenAtMs > confirmationMs)
            }
            while (known.size > MAX_REMEMBERED) known.remove(known.minBy { it.lastSeenAtMs })
        }
    }

    fun nextAnnouncement(nowMs: Long = platformCurrentTimeMillis()): ExploreAnnouncement? = nextAnnouncements(nowMs, 1).firstOrNull()

    /**
     * Up to [max] groups for one utterance: the most important group, then (when [max] >= 2) the most important group
     * in another direction that describes other objects ("Person ahead. Car on your right."). Ahead is said first.
     * Each group follows the same rules as a single announcement; the caller completes (or marks said) every one.
     */
    fun nextAnnouncements(nowMs: Long = platformCurrentTimeMillis(), max: Int = 1): List<ExploreAnnouncement> {
        return synchronized(lock) {
            val ranked = rankedCandidates(nowMs)
            val first = ranked.firstOrNull() ?: return emptyList()
            if (max < 2) return listOf(first)
            val second = ranked.drop(1).firstOrNull { it.group.position != first.group.position && it.members.none(first.members::contains) }
                ?: return listOf(first)
            listOf(first, second).sortedBy { positionOrder(it.group.position) }
        }
    }

    /** Announceable groups, most important first (marks look-alikes and recently said words as heard on the way). */
    private fun rankedCandidates(nowMs: Long): List<ExploreAnnouncement> {
        val frameAtMs = latestFrameAtMs ?: return emptyList()
        if (nowMs - frameAtMs > maxFrameAgeMs) return emptyList()
        val turning = isTurning(nowMs)
        val fresh = known.filter { it.visible && !it.announced && it.frames >= 2 && nowMs - it.firstSeenAtMs >= confirmationMs }
            .filterNot { k ->
                // Not news: no more of this kind in view than were described and seen recently (5 s while the head
                // is still: a flickering or re-found box; the whole memory after a head turn, when positions are
                // unreliable). The look-alike counts as described from now on.
                val window = if (turning) memoryMs else RECENT_MS
                val described = known.count { it.label == k.label && it.announced && nowMs - it.lastSeenAtMs <= window }
                (known.count { it.visible && it.label == k.label } <= described).also { quiet -> if (quiet) k.announced = true }
            }
        // Walking: far things at the sides stay unsaid (not heard), so they can be said once they come close.
        val pool = if (walking) fresh.filter(::usefulWhileWalking) else fresh
        if (pool.isEmpty()) return emptyList()
        recentlySaid.entries.removeAll { nowMs - it.value > REPEAT_MS }
        val candidates = pool.groupBy { it.label to it.position }.mapNotNull { (key, unheard) ->
            val (label, position) = key
            val inPlace = known.filter { it.visible && it.label == label && it.position == position }
            if (walking) return@mapNotNull walkingCandidate(label, position, unheard, inPlace, nowMs)
            // More of a kind already described: say the new total ("2 people ahead", "5 cars around you"), not a
            // second "person ahead" that sounds like the same one.
            val sameKind = known.filter { it.visible && it.label == label }
            val total = sameKind.any { it.announced }
            val count = if (total) sameKind.size else inPlace.size
            val where = if (total && sameKind.map { it.position }.distinct().size > 1) AROUND else position
            val previous = lastTotal[label]?.takeIf { nowMs - it.second <= REPEAT_MS }?.first
            if (total && previous != null && previous >= CROWD && count < previous + maxOf(1, previous / 3)) {
                // A crowd that grew by one or two: not news.
                unheard.forEach { it.announced = true }
                return@mapNotNull null
            }
            val described = if (total) sameKind else inPlace
            ExploreAnnouncement(
                group = ExploreObjectGroup(label, where, count),
                sceneRevision = revision,
                members = described.map { it.key }.toSet(),
                priority = unheard.maxOf(::priority),
                centerX = described.map { it.imageX }.average().toFloat(),
            )
        }
        // The exact words were said moments ago: nothing new for the listener (a flickering box), so stay quiet.
        candidates.filter { it.group in recentlySaid }.forEach { quiet ->
            known.filter { it.key in quiet.members }.forEach { it.announced = true }
        }
        return candidates.filterNot { it.group in recentlySaid }
            .sortedWith(compareByDescending<ExploreAnnouncement> { it.priority }.thenBy { positionOrder(it.group.position) })
    }

    /**
     * Walking: one direction's group of the useful objects there. A kind said at the sides moments ago is not news at
     * the sides (its newcomers count as heard); steps and anything ahead always are.
     */
    private fun walkingCandidate(
        label: String,
        position: String,
        unheard: List<Known>,
        inPlace: List<Known>,
        nowMs: Long,
    ): ExploreAnnouncement? {
        val saidAt = lastSaidKind[label]
        if (position != "center" && label !in STEPS && saidAt != null && nowMs - saidAt < WALKING_KIND_REPEAT_MS) {
            unheard.forEach { it.announced = true }
            return null
        }
        val described = inPlace.filter(::usefulWhileWalking)
        return ExploreAnnouncement(
            group = ExploreObjectGroup(label, position, described.size),
            sceneRevision = revision,
            members = described.map { it.key }.toSet(),
            priority = unheard.maxOf(::priority),
            centerX = described.map { it.imageX }.average().toFloat(),
        )
    }

    /** Walking: what helps someone on the move: anything ahead, steps and landmarks, else close or approaching things. */
    private fun usefulWhileWalking(k: Known): Boolean =
        k.position == "center" || k.label in STEPS || k.label in WAYFINDING || k.approaching || k.area >= NEAR_AREA

    /**
     * A hazard warning just named [label] (at [position], when known): the visible objects it described count as
     * heard, so the scene description does not say them again right after the warning. A warning about something
     * ahead does not quiet that kind at the sides (a crowd around the wearer is still described).
     */
    fun heardInWarning(label: String, position: String?) {
        synchronized(lock) {
            known.filter { it.visible && it.label == label && (position == null || it.position == position) }
                .forEach { it.announced = true }
            if (position != "center") lastSaidKind[label] = lastUpdateAtMs
        }
    }

    /** The announcement still describes what is in view: some member is visible (or just flickered) and unheard. */
    fun isCurrent(announcement: ExploreAnnouncement, nowMs: Long = platformCurrentTimeMillis()): Boolean {
        return synchronized(lock) {
            val frameAtMs = latestFrameAtMs ?: return false
            if (nowMs - frameAtMs > maxFrameAgeMs) return false
            val members = known.filter { it.key in announcement.members }
            members.any { !it.announced } &&
                members.any { it.visible || nowMs - it.lastSeenAtMs < confirmationMs }
        }
    }

    /** Marks the spoken objects as heard; interrupted or failed speech must not call this. */
    fun complete(announcement: ExploreAnnouncement) {
        synchronized(lock) {
            known.filter { it.key in announcement.members }.forEach { it.announced = true }
            markSaid(announcement)
        }
    }

    /**
     * The announcement's words started playing: even if they are cut off (the object left the view), the listener
     * heard them, so the same words are not said again for [REPEAT_MS].
     */
    fun markSaid(announcement: ExploreAnnouncement) {
        synchronized(lock) {
            recentlySaid[announcement.group] = lastUpdateAtMs
            lastTotal[announcement.group.label] = announcement.group.count to lastUpdateAtMs
            lastSaidKind[announcement.group.label] = lastUpdateAtMs
        }
    }

    fun reset() {
        synchronized(lock) {
            known.clear()
            recentlySaid.clear()
            lastTotal.clear()
            lastSaidKind.clear()
            lastTurnAtMs = Long.MIN_VALUE
            latestFrameAtMs = null
            lastUpdateAtMs = Long.MIN_VALUE
            worldOffset = 0f
            revision++
        }
    }

    /**
     * Closest of world direction (head rotation corrected) and image position: the first follows objects through a
     * head turn, the second keeps a still scene matched when small motion estimates drift the world offset.
     */
    private fun distance(k: Known, worldX: Float, imageX: Float): Float = minOf(abs(k.worldX - worldX), abs(k.imageX - imageX))

    private fun seen(k: Known, obj: DetectedObject, worldX: Float, imageX: Float, nowMs: Long) {
        k.worldX = worldX
        k.imageX = imageX
        k.trackId = obj.trackId ?: k.trackId
        k.lastSeenAtMs = nowMs
        k.frames++
        k.visible = true
        k.position = obj.position
        k.area = area(obj)
        k.approaching = obj.approaching
    }

    private fun isTurning(nowMs: Long): Boolean = lastTurnAtMs != Long.MIN_VALUE && nowMs - lastTurnAtMs < TURN_SETTLE_MS

    private fun tolerance(k: Known, nowMs: Long): Float =
        (BASE_TOLERANCE + DRIFT_PER_SECOND * (nowMs - k.lastSeenAtMs) / 1000f).coerceAtMost(MAX_TOLERANCE)

    private fun priority(k: Known): Float {
        val weight = when (k.label) {
            in TRAFFIC -> 3.0f
            "person" -> 2.5f
            in STEPS -> 2.2f
            in ANIMALS -> 2.0f
            in WAYFINDING -> 1.8f
            in OBSTACLES, in IN_THE_WAY_ONLY -> 1.5f
            else -> 1.0f
        }
        // Walking: what is in the wearer's path matters most.
        val centre = if (k.position == "center") (if (walking) 1.6f else 1.2f) else 1.0f
        val approaching = if (k.approaching) 1.5f else 1.0f
        return weight * (0.6f + sqrt(k.area)) * centre * approaching
    }

    private fun positionOrder(position: String): Int = when (position) {
        "center" -> 0
        "left" -> 1
        else -> 2
    }

    private fun area(obj: DetectedObject): Float = (obj.boundingBox.width() * obj.boundingBox.height()).coerceIn(0f, 1f)

    /** Ahead and close: in the centre third and at least [IN_THE_WAY_SIZE] of the frame tall or wide. */
    private fun inTheWay(obj: DetectedObject): Boolean =
        obj.position == "center" && maxOf(obj.boundingBox.width(), obj.boundingBox.height()) >= IN_THE_WAY_SIZE

    private fun overlaps(person: NormalizedBox, item: NormalizedBox): Boolean {
        val w = minOf(person.right, item.right) - maxOf(person.left, item.left)
        val h = minOf(person.bottom, item.bottom) - maxOf(person.top, item.top)
        val itemArea = item.width() * item.height()
        return w > 0 && h > 0 && itemArea > 0 && w * h / itemArea >= 0.5f
    }

    private companion object {
        const val MIN_CONFIDENCE = 0.35f
        const val MIN_SMALL_OBJECT_AREA = 0.02f
        const val BASE_TOLERANCE = 0.12f
        const val DRIFT_PER_SECOND = 0.01f
        const val MAX_TOLERANCE = 0.30f
        const val MAX_REMEMBERED = 64
        /** A camera-motion step this large (frame widths per frame) is a head turn. */
        const val TURN_DELTA = 0.08f
        const val TURN_SETTLE_MS = 3_000L
        const val RECENT_MS = 5_000L
        const val REPEAT_MS = 20_000L
        const val CROWD = 4
        /** Position of a total spread over several directions. */
        const val AROUND = "around"

        const val IN_THE_WAY_SIZE = 0.4f
        /** Walking: a box this big (fraction of the frame) is close; about a person 5 m away. */
        const val NEAR_AREA = 0.04f
        const val WALKING_KIND_REPEAT_MS = 20_000L

        val TRAFFIC = setOf("car", "bus", "truck", "motorcycle", "bicycle", "train")
        /** Level changes (YOLOX walking detector): just below people. */
        val STEPS = setOf("stairs", "escalator")
        val ANIMALS = setOf("dog", "cat", "horse", "cow", "sheep", "bird", "elephant", "bear", "zebra", "giraffe")
        val WAYFINDING = setOf(
            "traffic light", "stop sign", "fire hydrant", "parking meter", "bench",
            "crosswalk", "bus stop", "tactile paving", "door", "elevator", "handrail",
        )
        val OBSTACLES = setOf(
            "chair", "couch", "potted plant", "dining table", "bed", "toilet", "suitcase", "skateboard",
            "refrigerator", "tv", "sink", "oven",
            "bollard", "traffic cone", "road barrier", "manhole", "trash can", "table", "bicycle rack",
        )
        /** Everywhere on a street: said only when [inTheWay] (then as an obstacle). */
        val IN_THE_WAY_ONLY = setOf("pole", "tree", "traffic sign", "guard rail", "electrical box")
        /** Never said: the detector finds street lights poorly (AP 0.04 on the test set). */
        val SILENT = setOf("street light")
        val WORN = setOf("tie", "handbag", "backpack", "umbrella")
        val RELEVANT = TRAFFIC + STEPS + ANIMALS + WAYFINDING + OBSTACLES + IN_THE_WAY_ONLY + "person"
    }
}
