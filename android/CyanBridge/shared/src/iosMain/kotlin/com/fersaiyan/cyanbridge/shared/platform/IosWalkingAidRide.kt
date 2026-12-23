package com.fersaiyan.cyanbridge.shared.platform

import com.fersaiyan.cyanbridge.plugins.walkingaid.ocr.OcrText
import com.fersaiyan.cyanbridge.plugins.walkingaid.ocr.RideDetails
import com.fersaiyan.cyanbridge.plugins.walkingaid.ocr.RideNotificationParser
import com.fersaiyan.cyanbridge.plugins.walkingaid.ocr.RidePlateMatch
import com.fersaiyan.cyanbridge.plugins.walkingaid.ocr.RideStore
import com.fersaiyan.cyanbridge.shared.generated.resources.Res
import com.fersaiyan.cyanbridge.shared.generated.resources.ios_more_ride_found
import com.fersaiyan.cyanbridge.shared.generated.resources.ios_more_ride_found_described
import com.fersaiyan.cyanbridge.shared.generated.resources.ios_more_ride_match
import com.fersaiyan.cyanbridge.shared.generated.resources.ios_more_ride_match_described
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.jetbrains.compose.resources.getString
import platform.Foundation.NSData
import platform.UIKit.UIPasteboard
import platform.Vision.VNImageRequestHandler
import platform.Vision.VNRecognizeTextRequest
import platform.Vision.VNRecognizedText
import platform.Vision.VNRecognizedTextObservation

/**
 * The car the wearer waits for, on iPhone. iOS gives no app the ride app's notification (Android RideNotificationPlate),
 * so it comes from the user (typed, dictated, pasted) or from their own automation in Shortcuts, which can hand over a
 * notification's text or a screenshot. In memory only; its plate and car never reach the log.
 */
@OptIn(ExperimentalForeignApi::class)
internal object IosWalkingAidRide : RideInput {
    private const val TAG = "IosWalkingAid"
    val store = RideStore()

    override fun enter(text: String): Boolean = take("user", RideNotificationParser.parseTyped(text))

    override fun paste(): Boolean = UIPasteboard.generalPasteboard.string?.let(::enter) ?: false

    override fun forget() = store.clear()

    override suspend fun current(): String? = store.current()?.let { found(it) }

    /** A notification's title, subtitle and message from Shortcuts; a text without a ride changes nothing. */
    fun fromShortcut(texts: List<String>): Boolean =
        take("shortcut", RideNotificationParser.parseShared(texts))

    /** A picture of the ride app's screen; its text is read on the iPhone. */
    suspend fun fromScreenshot(picture: NSData): Boolean {
        val lines = withContext(Dispatchers.Default) { textIn(picture) }
        return take("screenshot", RideNotificationParser.parseScreen(lines))
    }

    private fun take(source: String, ride: RideDetails?): Boolean {
        PlatformLogger.i(TAG, "Ride from the $source: ${if (ride == null) "no plate in it" else "taken"}")
        if (ride != null) store.offer(ride)
        return ride != null
    }

    private fun textIn(picture: NSData): List<String> {
        val request = VNRecognizeTextRequest()
        request.usesLanguageCorrection = false
        VNImageRequestHandler(data = picture, options = emptyMap<Any?, Any?>()).performRequests(listOf(request), null)
        return request.results.orEmpty().mapNotNull { line ->
            ((line as? VNRecognizedTextObservation)?.topCandidates(1u)?.firstOrNull() as? VNRecognizedText)?.string
        }
    }

    private fun plate(ride: RideDetails) = RidePlateMatch.spell(OcrText.plateFormatFix(ride.plate))

    suspend fun found(ride: RideDetails): String =
        ride.description?.let { getString(Res.string.ios_more_ride_found_described, it, plate(ride)) }
            ?: getString(Res.string.ios_more_ride_found, plate(ride))

    suspend fun arrived(ride: RideDetails, position: String): String =
        ride.description?.let { getString(Res.string.ios_more_ride_match_described, it, plate(ride), position) }
            ?: getString(Res.string.ios_more_ride_match, plate(ride), position)
}
