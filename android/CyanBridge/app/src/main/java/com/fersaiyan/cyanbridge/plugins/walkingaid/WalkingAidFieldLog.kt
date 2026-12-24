package com.fersaiyan.cyanbridge.plugins.walkingaid

import android.graphics.Bitmap
import android.os.SystemClock
import android.util.Log
import com.fersaiyan.cyanbridge.BuildConfig
import com.fersaiyan.cyanbridge.plugins.walkingaid.vision.DetectionResult
import com.fersaiyan.cyanbridge.plugins.walkingaid.vision.VisionFrame
import java.util.Locale

/**
 * Debug builds: what a session on real glasses saw and said, in logcat under "WalkingAidLog", so a test can be judged
 * afterwards. One line a second with the objects and the pace, one per event ([WalkingAidTestHooks.emit]). Never in
 * release builds: sign texts and descriptions of the wearer's surroundings are private.
 */
internal object WalkingAidFieldLog {
    private const val TAG = "WalkingAidLog"
    private var startedAtMs = 0L
    private var windowAtMs = 0L
    private var received = 0
    private var repeated = 0
    private var analysed = 0
    private var detectorMs = 0L
    private var seenFirst = false
    private var lastPicture = 0

    @Synchronized
    fun start(detail: String) {
        if (!BuildConfig.DEBUG) return
        startedAtMs = SystemClock.elapsedRealtime()
        windowAtMs = startedAtMs
        received = 0; repeated = 0; analysed = 0; detectorMs = 0L; seenFirst = false; lastPicture = 0
        line("start $detail")
    }

    fun event(event: String, detail: String) {
        if (BuildConfig.DEBUG) line("$event $detail")
    }

    /** A picture came from the video; the player shows some twice. */
    @Synchronized
    fun received(frame: VisionFrame) {
        if (!BuildConfig.DEBUG) return
        if (!seenFirst) line("first_picture ${frame.bitmap.width}x${frame.bitmap.height}")
        seenFirst = true
        received++
        val picture = fingerprint(frame.bitmap)
        if (picture == lastPicture) repeated++
        lastPicture = picture
    }

    /** The detector's own finds and, after tracking, what the descriptions work with. */
    @Synchronized
    fun analysed(frame: VisionFrame, raw: DetectionResult, tracked: DetectionResult) {
        if (!BuildConfig.DEBUG) return
        analysed++
        detectorMs += raw.preprocessTimeMs + raw.inferenceTimeMs + raw.postprocessTimeMs
        val now = SystemClock.elapsedRealtime()
        val span = now - windowAtMs
        if (span < 1_000L) return
        val objects = tracked.objects.joinToString(", ") { o ->
            val box = o.boundingBox
            "%s %.2f %s %.0f%%%s".format(Locale.ROOT, o.label, o.confidence, o.position, box.width() * box.height() * 100f,
                if (o.approaching) " approaching" else "")
        }
        line("seen pictures/s=%.1f repeated=%d analysed/s=%.1f detector=%d ms age=%d ms: %s".format(Locale.ROOT,
            received * 1000f / span, repeated, analysed * 1000f / span, detectorMs / analysed,
            System.currentTimeMillis() - frame.timestampMs, objects.ifEmpty { "nothing" }))
        windowAtMs = now
        received = 0; repeated = 0; analysed = 0; detectorMs = 0L
    }

    /** Equal for the same decoded picture; 64 pixels are enough, as sensor noise changes every new one. */
    private fun fingerprint(bitmap: Bitmap): Int {
        var hash = 17
        for (y in 0 until 8) for (x in 0 until 8) {
            hash = hash * 31 + bitmap.getPixel((2 * x + 1) * bitmap.width / 16, (2 * y + 1) * bitmap.height / 16)
        }
        return hash
    }

    private fun line(text: String) {
        Log.i(TAG, "+%.1fs %s".format(Locale.ROOT, (SystemClock.elapsedRealtime() - startedAtMs) / 1000f, text))
    }
}
