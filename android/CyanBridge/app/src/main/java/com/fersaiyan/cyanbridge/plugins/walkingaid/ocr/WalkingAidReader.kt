package com.fersaiyan.cyanbridge.plugins.walkingaid.ocr

import android.content.Context
import android.content.res.Configuration
import android.graphics.Bitmap
import android.os.SystemClock
import android.util.Log
import com.fersaiyan.cyanbridge.R
import com.fersaiyan.cyanbridge.ai.vision.ImageQuestionPreferences
import com.fersaiyan.cyanbridge.plugins.walkingaid.WalkingAidTestHooks
import com.fersaiyan.cyanbridge.plugins.walkingaid.vision.DetectedObject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Ride and bus help in Walking Aid (owner design 2026-10-28 / 2026-11-23 / 2026-12-03): YOLO keeps describing the
 * surroundings; in ride mode a car box, in bus mode a bus box, that stays big and in view for a few frames triggers
 * PP-OCR on a crop of the frame (lower middle of a car for the plate, top strip of a bus for its destination sign).
 * Reads are voted across frames per tracked object and matched against the target (OcrText); the result is spoken
 * once per vehicle. OCR runs off the YOLO thread, one read at a time; frames arriving meanwhile are skipped.
 *
 * - Bus: only the destination sign is spoken ([OcrText.busSignText]): plates, fleet numbers and windshield stickers
 *   are never read out as the bus's destination.
 * - Ride: the ride app's notification ([RideNotificationPlate]) gives the plate, car and colour; with several cars in
 *   view the one whose body colour fits is read first, and a match names the car ("silver Renault Duster").
 */
class WalkingAidReader(
    private val context: Context,
    private val scope: CoroutineScope,
    private val speak: (String) -> Unit,
) : AutoCloseable {
    @Volatile var goal: WalkingAidGoal = WalkingAidGoal.Describe
        set(value) {
            field = value
            synchronized(tracks) { tracks.clear() }
        }

    /** One vote: what is spoken ([spoken]) and the whole read used for target matching ([all]). */
    private data class Read(val spoken: String, val all: String)

    private class Track(var frames: Int = 0, val reads: ArrayDeque<Read> = ArrayDeque(), var announcedAtMs: Long = 0L)

    private val tracks = HashMap<Long, Track>()
    private val busy = AtomicBoolean(false)
    @Volatile private var engine: PpOcrEngine? = null
    @Volatile private var engineFailed = false
    /** Set by [close]; a read still running then closes the engine when it finishes (never under a running read). */
    @Volatile private var closed = false

    /** Call for every analysed frame with its tracked detections (normalized boxes); never blocks. */
    fun onFrame(frame: Bitmap, objects: List<DetectedObject>) {
        val goal = goal
        val wanted = when (goal) {
            WalkingAidGoal.Describe -> return
            // SUVs and pickups are often detected as trucks.
            is WalkingAidGoal.Ride -> RIDE_LABELS
            is WalkingAidGoal.Bus -> BUS_LABELS
        }
        val minArea = if (goal is WalkingAidGoal.Bus) MIN_BUS_AREA else MIN_CAR_AREA
        val candidates = objects.filter { it.label in wanted && it.trackId != null }
        val seen = objects.mapNotNull { it.trackId }.toSet()
        synchronized(tracks) {
            tracks.keys.retainAll(seen)
            candidates.forEach { c -> tracks.getOrPut(c.trackId!!) { Track() }.frames++ }
        }
        val now = SystemClock.elapsedRealtime()
        val readable = candidates.filter { c ->
            val track = synchronized(tracks) { tracks[c.trackId] } ?: return@filter false
            track.frames >= STABLE_FRAMES && area(c) >= minArea && now - track.announcedAtMs >= REANNOUNCE_MS
        }
        val candidate = pickCandidate(frame, readable, goal) ?: return
        val track = synchronized(tracks) { tracks[candidate.trackId] } ?: return
        if (closed || engineFailed || !busy.compareAndSet(false, true)) return
        val crop = cropRegion(frame, candidate, goal) ?: run { finishRead(); return }
        scope.launch(Dispatchers.Default) {
            try {
                if (closed) return@launch
                val engine = engine ?: OcrModelStore.open(context)?.also { engine = it } ?: run {
                    engineFailed = true
                    Log.w(TAG, "Reader models not installed; ride/bus reading is off for this session")
                    return@launch
                }
                handleRead(track, candidate, goal, readCrop(engine, crop, goal))
            } catch (error: Exception) {
                Log.w(TAG, "Read failed: ${error.message}")
            } finally {
                crop.recycle()
                finishRead()
            }
        }
    }

    /**
     * Which vehicle to read: the biggest; for a ride with a known colour, the biggest car of a fitting colour first.
     */
    private fun pickCandidate(frame: Bitmap, readable: List<DetectedObject>, goal: WalkingAidGoal): DetectedObject? {
        if (readable.size <= 1) return readable.firstOrNull()
        val color = (goal as? WalkingAidGoal.Ride)?.let { RideNotificationPlate.current()?.color }
        val byArea = readable.sortedByDescending(::area)
        if (color == null) return byArea.first()
        return byArea.firstOrNull { c -> CarColors.estimate(frame, c.boundingBox)?.let { CarColors.compatible(it, color) } == true }
            ?: byArea.first()
    }

    private fun readCrop(engine: PpOcrEngine, crop: Bitmap, goal: WalkingAidGoal): Read? = when (goal) {
        is WalkingAidGoal.Ride -> {
            val lines = engine.read(crop, plate = true).map { it.text }
            val target = goal.plate ?: RideNotificationPlate.current()?.plate
            // A plate may be one line, two rows (motorcycles, old city band) or split by the detector.
            val plate = (lines + lines.joinToString("")).map(OcrText::plateFormatFix)
                .firstOrNull { it.length == 7 && WalkingAidGoalParser.plateIn(it) != null }
                // Plates outside the Brazilian formats: the whole read, matched exactly against the ride's plate.
                // Whole lines or the whole read only: a substring would accept BAB1234 for BAB123.
                ?: target?.takeIf { WalkingAidGoalParser.plateIn(it) == null }?.let(OcrText::normalize)
                    ?.takeIf { t -> (lines + lines.joinToString("")).any { OcrText.normalize(it) == t } }
            WalkingAidTestHooks.emit("reader_read", "goal=ride lines=${lines.joinToString("|")} plate=$plate")
            plate?.let { Read(it, it) }
        }
        is WalkingAidGoal.Bus -> {
            val lines = engine.read(crop)
            val sign = OcrText.busSignText(lines.map { line ->
                val box = line.box
                OcrText.TextLine(line.text, box?.top ?: 0, box?.bottom ?: 0, box?.left ?: 0, box?.right ?: 0)
            })
            val all = OcrText.withoutPlates(lines.joinToString(" ") { it.text })
            WalkingAidTestHooks.emit("reader_read", "goal=bus lines=${lines.joinToString("|") { it.text }} sign=$sign")
            sign?.let { Read(it, all) }
        }
        WalkingAidGoal.Describe -> null
    }

    private fun handleRead(track: Track, obj: DetectedObject, goal: WalkingAidGoal, read: Read?) {
        val message = synchronized(tracks) {
            if (read != null) {
                track.reads.addLast(read)
                while (track.reads.size > VOTE_WINDOW) track.reads.removeFirst()
            }
            val position = position(obj.position)
            when (goal) {
                is WalkingAidGoal.Ride -> {
                    val ride = RideNotificationPlate.current()
                    val target = goal.plate ?: ride?.plate
                    if (target != null) {
                        val hits = track.reads.count { OcrText.plateMatches(it.spoken, target) || it.spoken == OcrText.normalize(target) }
                        val plate = spell(OcrText.plateFormatFix(target))
                        val described = ride?.description?.takeIf { ride.plate == target }
                        when {
                            hits < 2 -> null
                            described != null -> str(R.string.walking_aid_ride_match_described, described, plate, position)
                            else -> str(R.string.walking_aid_ride_match, plate, position)
                        }
                    } else {
                        OcrText.vote(track.reads.map { it.spoken })?.let { str(R.string.walking_aid_plate_read, spell(it), position) }
                    }
                }
                is WalkingAidGoal.Bus -> {
                    val target = goal.route
                    val winner = OcrText.vote(track.reads.map { OcrText.normalize(it.spoken) })
                        ?.let { w -> track.reads.lastOrNull { OcrText.normalize(it.spoken) == w }?.spoken }
                    if (target != null) {
                        val hits = track.reads.count { OcrText.busSignMatches(it.all, target) }
                        val read = track.reads.lastOrNull { OcrText.busSignMatches(it.all, target) }
                        if (hits >= 2) str(R.string.walking_aid_bus_match, OcrText.matchedBusName(read?.all.orEmpty(), target), position) else null
                    } else {
                        winner?.let { str(R.string.walking_aid_bus_read, it, position) }
                    }
                }
                WalkingAidGoal.Describe -> null
            }?.also { track.announcedAtMs = SystemClock.elapsedRealtime() }
        }
        message?.let(speak)
    }

    private fun cropRegion(frame: Bitmap, obj: DetectedObject, goal: WalkingAidGoal): Bitmap? {
        if (frame.isRecycled) return null
        val b = obj.boundingBox
        val (x0, y0, x1, y1) = when (goal) {
            // Plates sit in the lower middle of a car seen from the front or back.
            is WalkingAidGoal.Ride -> listOf(b.left + 0.1f * b.width(), b.top + 0.4f * b.height(), b.right - 0.1f * b.width(), b.bottom)
            // The route sign is the top strip of the bus front (the plate and fleet number are lower down).
            is WalkingAidGoal.Bus -> listOf(b.left, b.top, b.right, b.top + 0.4f * b.height())
            WalkingAidGoal.Describe -> return null
        }
        val left = (x0 * frame.width).toInt().coerceIn(0, frame.width - 1)
        val top = (y0 * frame.height).toInt().coerceIn(0, frame.height - 1)
        val right = (x1 * frame.width).toInt().coerceIn(left + 1, frame.width)
        val bottom = (y1 * frame.height).toInt().coerceIn(top + 1, frame.height)
        if (right - left < 32 || bottom - top < 16) return null
        return runCatching { Bitmap.createBitmap(frame, left, top, right - left, bottom - top) }.getOrNull()
            ?.let { if (it === frame) it.copy(it.config ?: Bitmap.Config.ARGB_8888, false) else it }
    }

    private fun localized(): Context {
        val tag = ImageQuestionPreferences.get(context).appLanguageTag
        return context.createConfigurationContext(Configuration(context.resources.configuration).apply {
            setLocale(Locale.forLanguageTag(tag))
        })
    }

    private fun str(id: Int, vararg args: Any): String = localized().getString(id, *args)

    private fun position(position: String): String = localized().getString(
        when (position) {
            "left" -> R.string.walking_aid_position_left
            "right" -> R.string.walking_aid_position_right
            else -> R.string.walking_aid_position_center
        },
    )

    private fun area(obj: DetectedObject) = obj.boundingBox.width() * obj.boundingBox.height()

    /** Closing while a read runs (the session stops mid-read) would free the interpreter under it: defer to its end. */
    override fun close() {
        synchronized(busy) {
            closed = true
            if (!busy.get()) closeEngine()
        }
    }

    private fun finishRead() = synchronized(busy) {
        busy.set(false)
        if (closed) closeEngine()
    }

    private fun closeEngine() {
        engine?.close()
        engine = null
    }

    companion object {
        private const val TAG = "WalkingAidReader"
        private const val STABLE_FRAMES = 3
        private const val MIN_CAR_AREA = 0.03f
        private const val MIN_BUS_AREA = 0.06f
        private const val VOTE_WINDOW = 5
        private const val REANNOUNCE_MS = 30_000L
        private val RIDE_LABELS = setOf("car", "truck")
        private val BUS_LABELS = setOf("bus")

        /** "ABC1D23" -> "A B C 1 D 2 3", so speech reads characters, not a word. */
        fun spell(plate: String) = plate.toCharArray().joinToString(" ")
    }
}
