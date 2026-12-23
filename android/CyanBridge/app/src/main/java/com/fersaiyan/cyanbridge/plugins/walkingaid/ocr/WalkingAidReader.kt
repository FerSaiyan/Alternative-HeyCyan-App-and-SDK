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
 * Bus signs and the wearer's ride in Walking Aid, with nothing to ask or set up in a session (owner, 2026-12-22):
 * - a ride app's notification with a plate ([RideNotificationPlate]) makes the reader look for that car: the one whose
 *   body colour fits is read first, and a match names it ("silver Renault Duster");
 * - otherwise the destination sign of every bus in view is read ([OcrText.busSign]: never its plate, fleet number,
 *   stickers or door labels).
 *
 * A vehicle that stays big and in view for a few frames gets PP-OCR on a crop of the full-resolution frame (lower middle
 * of a car for the plate, top strip of a bus for its sign). OCR runs off the YOLO thread, one read at a time; of the
 * crops that arrive meanwhile the sharpest is kept and read next. When to read and when to speak: [WalkingAidReaderRules].
 */
class WalkingAidReader(
    private val context: Context,
    private val scope: CoroutineScope,
    @Volatile var photos: Boolean = false,
    private val speak: (String) -> Unit,
) : AutoCloseable {
    /** What is read now: the notification's ride car, or bus signs ([ride] null). */
    private data class Target(val ride: RideDetails?)

    /** A crop waiting to be read (it owns [crop]). */
    private class Waiting(val vehicle: DetectedObject, val crop: Bitmap, val sharpness: Float)

    /** Also the lock for [target]. */
    private val rules = WalkingAidReaderRules()
    private var target = Target(null)
    /** The sharpest crop since the last read started; only touched by [onFrame]'s thread and [close]. */
    private var waiting: Waiting? = null
    private val busy = AtomicBoolean(false)
    private var lastReadAtMs = 0L
    @Volatile private var engine: PpOcrEngine? = null
    /** The installed models did not open: reading is off for this session. */
    @Volatile private var engineFailed = false
    /** Set by [close]; a read still running then closes the engine when it finishes (never under a running read). */
    @Volatile private var closed = false

    /** Call for every analysed frame with its tracked detections (normalized boxes); never blocks. */
    fun onFrame(frame: Bitmap, objects: List<DetectedObject>) {
        val now = SystemClock.elapsedRealtime()
        val target = Target(RideNotificationPlate.current())
        val readable = synchronized(rules) {
            if (target.ride?.plate != this.target.ride?.plate) {
                rules.clearTracks()
                dropWaiting()
            }
            this.target = target
            rules.photos = photos
            rules.readable(objects, ride = target.ride != null, now).also {
                waiting?.let { if (!rules.isTracked(it.vehicle)) dropWaiting() }
            }
        }
        val vehicle = pickVehicle(frame, readable, target) ?: return
        if (closed || engineFailed) return
        val crop = cropRegion(frame, vehicle, target) ?: return
        val newest = Waiting(vehicle, crop, if (photos) 0f else sharpness(crop))
        val previous = waiting
        if (previous != null && previous.vehicle.trackId == vehicle.trackId && previous.sharpness > newest.sharpness) {
            crop.recycle()
        } else {
            dropWaiting()
            waiting = newest
        }
        // Reader models not there yet (still downloading on an older install): try again with a later frame.
        if (engine == null && !OcrModelStore.isInstalled(context)) return
        if (now - lastReadAtMs < WalkingAidReaderRules.READ_GAP_MS || !busy.compareAndSet(false, true)) return
        lastReadAtMs = now
        val next = waiting!!
        waiting = null
        scope.launch(Dispatchers.Default) {
            try {
                if (closed) return@launch
                val engine = engine ?: OcrModelStore.open(context)?.also { engine = it } ?: run {
                    engineFailed = true
                    Log.w(TAG, "The reader models did not open; signs and plates are not read in this session")
                    return@launch
                }
                handleRead(next.vehicle, target, engine, next.crop)
            } catch (error: Exception) {
                Log.w(TAG, "Read failed: ${error.message}")
            } finally {
                next.crop.recycle()
                finishRead()
            }
        }
    }

    private fun dropWaiting() {
        waiting?.crop?.recycle()
        waiting = null
    }

    /** Which vehicle to read: the biggest; for a ride with a known colour, the biggest car of a fitting colour first. */
    private fun pickVehicle(frame: Bitmap, readable: List<DetectedObject>, target: Target): DetectedObject? {
        if (readable.size <= 1) return readable.firstOrNull()
        val byArea = readable.sortedByDescending(::area)
        val color = target.ride?.color ?: return byArea.first()
        return byArea.firstOrNull { c -> CarColors.estimate(frame, c.boundingBox)?.let { CarColors.compatible(it, color) } == true }
            ?: byArea.first()
    }

    private fun handleRead(vehicle: DetectedObject, target: Target, engine: PpOcrEngine, crop: Bitmap) {
        val ride = target.ride
        val message = if (ride != null) {
            val confidence = matchConfidence(engine.read(crop, plate = true), ride.plate)
            onTarget(target) {
                if (!rules.onPlate(vehicle, confidence, SystemClock.elapsedRealtime())) return@onTarget null
                val plate = spell(OcrText.plateFormatFix(ride.plate))
                ride.description?.let { str(R.string.walking_aid_ride_match_described, it, plate, position(vehicle.position)) }
                    ?: str(R.string.walking_aid_ride_match, plate, position(vehicle.position))
            }
        } else {
            val lines = engine.read(crop)
            val sign = OcrText.busSign(lines.map { line ->
                val box = line.box
                OcrText.TextLine(line.text, box?.top ?: 0, box?.bottom ?: 0, box?.left ?: 0, box?.right ?: 0, line.confidence)
            })
            WalkingAidTestHooks.emit(
                "reader_read",
                "kind=bus conf=${"%.2f".format(Locale.ROOT, sign?.confidence ?: 0f)} lines=${lines.joinToString("|") { it.text }} sign=${sign?.text}",
            )
            if (sign == null || sign.confidence < OcrText.MIN_SIGN_CONFIDENCE) return
            onTarget(target) {
                rules.photos = photos
                rules.onSign(vehicle, sign, SystemClock.elapsedRealtime())
                    ?.let { str(R.string.walking_aid_bus_read, it.text, position(vehicle.position)) }
            }
        }
        message?.let(speak)
    }

    /** Runs [decide] on the [rules], unless the target changed meanwhile. */
    private inline fun onTarget(target: Target, decide: () -> String?): String? = synchronized(rules) {
        if (this.target.ride?.plate == target.ride?.plate) decide() else null
    }

    /** The recognizer's confidence when [lines] show [plate], else null. */
    private fun matchConfidence(lines: List<PpOcrEngine.Line>, plate: String): Float? {
        val reads = lines.map { it.text to it.confidence }
        val match = RidePlateMatch.find(reads, plate)
        WalkingAidTestHooks.emit("reader_read", "kind=ride lines=${lines.joinToString("|") { it.text }} plate=${(match ?: RidePlateMatch.brazilian(reads))?.first}")
        return match?.second
    }

    private fun cropRegion(frame: Bitmap, vehicle: DetectedObject, target: Target): Bitmap? {
        if (frame.isRecycled) return null
        val (x0, y0, x1, y1) = WalkingAidReaderRules.cropOf(vehicle, ride = target.ride != null)
        val left = (x0 * frame.width).toInt().coerceIn(0, frame.width - 1)
        val top = (y0 * frame.height).toInt().coerceIn(0, frame.height - 1)
        val right = (x1 * frame.width).toInt().coerceIn(left + 1, frame.width)
        val bottom = (y1 * frame.height).toInt().coerceIn(top + 1, frame.height)
        if (right - left < 32 || bottom - top < 16) return null
        return runCatching { Bitmap.createBitmap(frame, left, top, right - left, bottom - top) }.getOrNull()
            ?.let { if (it === frame) it.copy(it.config ?: Bitmap.Config.ARGB_8888, false) else it }
    }

    /** How sharp [crop] is, comparable between crops of one vehicle: the Laplacian's variance at a fixed small width. */
    private fun sharpness(crop: Bitmap): Float {
        val w = WalkingAidReaderRules.SHARPNESS_WIDTH
        val h = (w * crop.height / crop.width).coerceIn(8, w)
        val small = Bitmap.createScaledBitmap(crop, w, h, true)
        val pixels = IntArray(w * h)
        small.getPixels(pixels, 0, w, 0, 0, w, h)
        if (small !== crop) small.recycle()
        return OcrText.laplacianVariance(pixels, w, h)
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

    /** Call after the last [onFrame]. A read still running closes the engine when it ends (not under it). */
    override fun close() {
        dropWaiting()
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

        /** "ABC1D23" -> "A B C 1 D 2 3", so speech reads characters, not a word. */
        fun spell(plate: String) = RidePlateMatch.spell(plate)
    }
}
