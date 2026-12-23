package com.fersaiyan.cyanbridge.shared.platform

import com.fersaiyan.cyanbridge.plugins.walkingaid.ocr.CarColors
import com.fersaiyan.cyanbridge.plugins.walkingaid.ocr.OcrText
import com.fersaiyan.cyanbridge.plugins.walkingaid.ocr.PixelImage
import com.fersaiyan.cyanbridge.plugins.walkingaid.ocr.RideDetails
import com.fersaiyan.cyanbridge.plugins.walkingaid.ocr.RidePlateMatch
import com.fersaiyan.cyanbridge.plugins.walkingaid.ocr.WalkingAidReaderRules
import com.fersaiyan.cyanbridge.plugins.walkingaid.vision.DetectedObject
import com.fersaiyan.cyanbridge.shared.generated.resources.Res
import com.fersaiyan.cyanbridge.shared.generated.resources.walk_bus_read
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.jetbrains.compose.resources.getString

/**
 * Bus signs and the wearer's ride in Walking Aid (Android WalkingAidReader), read beside the detector, one read at a time,
 * from the sharpest crop since the last read. With a ride known ([ride]) it looks for that car's plate, the car of a
 * fitting colour first; otherwise it reads the destination of every bus in view. Main thread; images are worked on
 * elsewhere.
 */
internal class IosWalkingAidReader(
    private val scope: CoroutineScope,
    private val ride: () -> RideDetails?,
    private val news: (suspend () -> String) -> Unit,
) {
    private class Waiting(val vehicle: DetectedObject, val crop: PixelImage, val sharpness: Float)

    private val rules = WalkingAidReaderRules()
    private var target: RideDetails? = null
    private var waiting: Waiting? = null
    private var reading = false
    private var closed = false
    private var failed = false
    private var lastReadAtMs = 0L
    private var ocr: IosWalkingAidModels.SignOcr? = null

    var photos: Boolean by rules::photos

    /** Something to read is in view: letters need more detail than the detector does. */
    var wantsDetail = false
        private set

    /** Every analysed frame with its tracked objects. */
    suspend fun onFrame(frame: PixelImage, objects: List<DetectedObject>) {
        val now = platformElapsedRealtimeMillis()
        val current = ride()
        if (current?.plate != target?.plate) {
            rules.clearTracks()
            waiting = null
        }
        target = current
        wantsDetail = objects.any { if (current != null) it.label == "car" || it.label == "truck" else it.label == "bus" }
        val readable = rules.readable(objects, ride = current != null, now)
        waiting?.let { if (!rules.isTracked(it.vehicle)) waiting = null }
        val vehicle = pick(frame, readable, current)
        if (vehicle == null || failed || !IosWalkingAidModels.isReaderInstalled) return
        val single = photos
        val newest = withContext(Dispatchers.Default) {
            frame.crop(WalkingAidReaderRules.cropOf(vehicle, ride = current != null))?.let { Waiting(vehicle, it, if (single) 0f else it.sharpness()) }
        } ?: return
        val previous = waiting
        if (previous == null || previous.vehicle.trackId != vehicle.trackId || previous.sharpness <= newest.sharpness) waiting = newest
        if (reading || closed || now - lastReadAtMs < WalkingAidReaderRules.READ_GAP_MS) return
        reading = true
        lastReadAtMs = now
        val next = waiting ?: newest
        waiting = null
        scope.launch {
            try {
                if (current != null) readPlate(next, current) else readSign(next)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                // Models that do not open, or stop working: no more signs in this session, warnings go on.
                failed = true
                PlatformLogger.w(TAG, "Signs and plates are not read any more: ${error.message}")
            } finally {
                reading = false
                if (closed) release()
            }
        }
    }

    /** The biggest; for a ride with a known colour, the biggest car of a fitting colour first. */
    private suspend fun pick(frame: PixelImage, readable: List<DetectedObject>, ride: RideDetails?): DetectedObject? {
        if (readable.size <= 1) return readable.firstOrNull()
        val byArea = readable.sortedByDescending(WalkingAidReaderRules::area)
        val color = ride?.color ?: return byArea.first()
        return withContext(Dispatchers.Default) {
            byArea.firstOrNull { car -> CarColors.estimate(frame, car.boundingBox)?.let { CarColors.compatible(it, color) } == true }
        } ?: byArea.first()
    }

    private suspend fun lines(next: Waiting, plate: Boolean) =
        // Not cancelled in the middle: the models must not be closed under a running read.
        withContext(NonCancellable + Dispatchers.Default) {
            val engine = ocr ?: IosWalkingAidModels.openReader().also { ocr = it }
            engine.read(next.crop, plate)
        }

    private suspend fun readPlate(next: Waiting, ride: RideDetails) {
        val lines = lines(next, plate = true)
        if (closed || target?.plate != ride.plate) return
        val match = RidePlateMatch.find(lines.map { it.text to it.confidence }, ride.plate)
        // No plate in the log, neither the ride's nor another car's.
        PlatformLogger.i(TAG, "Plate read: ${lines.size} line(s), ${if (match != null) "the ride's" else "not the ride's"}")
        if (!rules.onPlate(next.vehicle, match?.second, platformElapsedRealtimeMillis())) return
        news { IosWalkingAidRide.arrived(ride, IosWalkingAidWords.position(next.vehicle.position)) }
    }

    private suspend fun readSign(next: Waiting) {
        val lines = lines(next, plate = false)
        if (closed || target != null) return
        val sign = OcrText.busSign(lines) ?: return
        PlatformLogger.i(TAG, "Bus sign read: ${lines.size} line(s), confidence ${(sign.confidence * 100).toInt()} %")
        if (sign.confidence < OcrText.MIN_SIGN_CONFIDENCE) return
        val say = rules.onSign(next.vehicle, sign, platformElapsedRealtimeMillis()) ?: return
        news { getString(Res.string.walk_bus_read, say.text, IosWalkingAidWords.position(next.vehicle.position)) }
    }

    fun close() {
        closed = true
        waiting = null
        if (!reading) release()
    }

    private fun release() {
        ocr?.close()
        ocr = null
    }

    private companion object {
        const val TAG = "IosWalkingAid"
    }
}
