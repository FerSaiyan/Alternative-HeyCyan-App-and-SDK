package com.fersaiyan.cyanbridge.plugins.walkingaid.ocr

import com.fersaiyan.cyanbridge.plugins.walkingaid.vision.DetectedObject
import com.fersaiyan.cyanbridge.plugins.walkingaid.vision.NormalizedBox

/**
 * When the reader looks at a vehicle and when it speaks, without the images or the OCR models (Android WalkingAidReader,
 * iOS IosWalkingAidReader). Reads are voted per tracked vehicle, and a sign is spoken once while it stays in view. A bus
 * already announced is still read now and then: when the next bus pulls in where it stood, the tracker takes it for the
 * same one. [photos]: periodic photos, seconds apart, where a bus may be in a single picture. Not thread-safe.
 */
class WalkingAidReaderRules(var photos: Boolean = false) {
    private class Track(
        var frames: Int = 0,
        val signs: ArrayDeque<OcrText.SignRead> = ArrayDeque(),
        var plateHits: Int = 0,
        /** The sign said last for this vehicle ([OcrText.SignRead.key]). */
        var saidSign: String? = null,
        var nextReadAtMs: Long = 0L,
    )

    private val tracks = HashMap<Long, Track>()

    /** Signs said lately: a bus the tracker lost and found again is not said twice. */
    private val said = ArrayDeque<Pair<String, Long>>()

    /** The reader looks for something else now (another ride, or bus signs again). */
    fun clearTracks() = tracks.clear()

    fun isTracked(vehicle: DetectedObject): Boolean = vehicle.trackId in tracks

    /** The vehicles of this frame worth reading now; call it for every analysed frame. [ride]: cars, else buses. */
    fun readable(objects: List<DetectedObject>, ride: Boolean, nowMs: Long): List<DetectedObject> {
        // SUVs and pickups are often detected as trucks.
        val wanted = if (ride) RIDE_LABELS else BUS_LABELS
        val minArea = if (ride) MIN_CAR_AREA else MIN_BUS_AREA
        val candidates = objects.filter { it.label in wanted && it.trackId != null }
        tracks.keys.retainAll(objects.mapNotNull { it.trackId }.toSet())
        candidates.forEach { c -> tracks.getOrPut(c.trackId!!) { Track() }.frames++ }
        return candidates.filter { c ->
            val track = tracks.getValue(c.trackId!!)
            track.frames >= (if (photos) 1 else STABLE_FRAMES) && area(c) >= minArea && nowMs >= track.nextReadAtMs
        }
    }

    /**
     * [vehicle]'s plate was read; [confidence]: the recognizer's when it is the ride's plate, else null. True: say that
     * the ride is here. An exact match of the whole plate: a confident one is enough, otherwise two.
     */
    fun onPlate(vehicle: DetectedObject, confidence: Float?, nowMs: Long): Boolean {
        val track = tracks[vehicle.trackId] ?: return false
        if (confidence != null) track.plateHits++
        if (confidence == null || track.plateHits < 2 && confidence < SINGLE_PLATE_CONFIDENCE) return false
        track.plateHits = 0
        track.nextReadAtMs = nowMs + RIDE_REANNOUNCE_MS
        return true
    }

    /** [vehicle]'s destination sign was read as [sign]; returns the sign to say now, or null. */
    fun onSign(vehicle: DetectedObject, sign: OcrText.SignRead, nowMs: Long): OcrText.SignRead? {
        val track = tracks[vehicle.trackId] ?: return null
        val last = track.saidSign
        if (last != null && OcrText.sameSign(last, sign.key)) {
            // Still the bus that was announced: look again later, and keep its sign from being said again.
            remember(last, nowMs)
            track.signs.clear()
            track.nextReadAtMs = nowMs + SIGN_RECHECK_MS
            return null
        }
        track.signs.addLast(sign)
        while (track.signs.size > VOTE_WINDOW) track.signs.removeFirst()
        val winner = OcrText.voteSign(
            track.signs.toList(),
            // Another sign where one was just announced: a new bus, or the same one misread.
            minVotes = if (last == null) 2 else CHANGED_SIGN_VOTES,
            singleReadConfidence = if (photos) SINGLE_SIGN_CONFIDENCE else Float.MAX_VALUE,
        ) ?: return null
        track.signs.clear()
        track.saidSign = winner.key
        track.nextReadAtMs = nowMs + SIGN_RECHECK_MS
        val saidLately = said.any { nowMs - it.second < SIGN_REANNOUNCE_MS && OcrText.sameSign(it.first, winner.key) }
        remember(winner.key, nowMs)
        return winner.takeUnless { saidLately }
    }

    /** Notes that the sign [key] was said or is still in view at [now]. */
    private fun remember(key: String, now: Long) {
        said.removeAll { now - it.second >= SIGN_REANNOUNCE_MS || OcrText.sameSign(it.first, key) }
        said.addLast(key to now)
    }

    companion object {
        /**
         * At least this long between reads: frames moments apart repeat the same misreading, which then outvotes itself
         * (stream bench 2026-12-22: 480p at 15 fps on a fast phone, about half the wrong signs).
         */
        const val READ_GAP_MS = 500L

        /** Crops are compared for sharpness at this width ([OcrText.laplacianVariance]). */
        const val SHARPNESS_WIDTH = 256

        private const val STABLE_FRAMES = 3
        private const val MIN_CAR_AREA = 0.03f
        private const val MIN_BUS_AREA = 0.06f
        private const val VOTE_WINDOW = 5
        private const val RIDE_REANNOUNCE_MS = 30_000L
        /** A sign last in view this long ago is news again. */
        private const val SIGN_REANNOUNCE_MS = 60_000L
        private const val SIGN_RECHECK_MS = 3_000L
        private const val CHANGED_SIGN_VOTES = 3

        // One read decides from these confidences (reader bench 2026-12-22): 0.1 % false matches for a plate one
        // character off, as with two reads; photo-mode signs 91 % right.
        private const val SINGLE_PLATE_CONFIDENCE = 0.95f
        private const val SINGLE_SIGN_CONFIDENCE = 0.9f
        private val RIDE_LABELS = setOf("car", "truck")
        private val BUS_LABELS = setOf("bus")

        fun area(vehicle: DetectedObject): Float = vehicle.boundingBox.width() * vehicle.boundingBox.height()

        /** The part of the frame to read: the lower middle of a car for its plate, the top strip of a bus for its sign. */
        fun cropOf(vehicle: DetectedObject, ride: Boolean): NormalizedBox {
            val b = vehicle.boundingBox
            return if (ride) {
                // Plates sit in the lower middle of a car seen from the front or back.
                NormalizedBox(b.left + 0.1f * b.width(), b.top + 0.4f * b.height(), b.right - 0.1f * b.width(), b.bottom)
            } else {
                // The route sign is the top strip of the bus front (the plate and fleet number are lower down).
                NormalizedBox(b.left, b.top, b.right, b.top + 0.4f * b.height())
            }
        }
    }
}
