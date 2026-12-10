package com.fersaiyan.cyanbridge.shared.platform

import com.fersaiyan.cyanbridge.shared.ai.ImageAiService
import com.fersaiyan.cyanbridge.shared.generated.resources.Res
import com.fersaiyan.cyanbridge.shared.generated.resources.walking_aid_explore_single
import com.fersaiyan.cyanbridge.shared.generated.resources.walking_aid_object_bench
import com.fersaiyan.cyanbridge.shared.generated.resources.walking_aid_object_bicycle
import com.fersaiyan.cyanbridge.shared.generated.resources.walking_aid_object_bus
import com.fersaiyan.cyanbridge.shared.generated.resources.walking_aid_object_car
import com.fersaiyan.cyanbridge.shared.generated.resources.walking_aid_object_chair
import com.fersaiyan.cyanbridge.shared.generated.resources.walking_aid_object_dog
import com.fersaiyan.cyanbridge.shared.generated.resources.walking_aid_object_fire_hydrant
import com.fersaiyan.cyanbridge.shared.generated.resources.walking_aid_object_motorcycle
import com.fersaiyan.cyanbridge.shared.generated.resources.walking_aid_object_person
import com.fersaiyan.cyanbridge.shared.generated.resources.walking_aid_object_stop_sign
import com.fersaiyan.cyanbridge.shared.generated.resources.walking_aid_object_traffic_light
import com.fersaiyan.cyanbridge.shared.generated.resources.walking_aid_object_truck
import com.fersaiyan.cyanbridge.shared.generated.resources.walking_aid_object_unknown
import com.fersaiyan.cyanbridge.shared.generated.resources.walking_aid_position_center
import com.fersaiyan.cyanbridge.shared.generated.resources.walking_aid_position_clock
import com.fersaiyan.cyanbridge.shared.generated.resources.walking_aid_position_left
import com.fersaiyan.cyanbridge.shared.generated.resources.walking_aid_position_right
import com.fersaiyan.cyanbridge.shared.generated.resources.walking_aid_safety_notice
import com.fersaiyan.cyanbridge.shared.generated.resources.walking_aid_warning_approaching
import com.fersaiyan.cyanbridge.shared.litert.LiteRtModelKind
import com.fersaiyan.cyanbridge.shared.litert.LiteRtModelSelection
import com.fersaiyan.cyanbridge.shared.litert.LiteRtSession
import com.fersaiyan.cyanbridge.shared.litert.IosLiteRtModels
import com.fersaiyan.cyanbridge.shared.plugins.walkingaid.WalkingAidWarning
import com.fersaiyan.cyanbridge.shared.plugins.walkingaid.WalkingAidWarnings
import com.fersaiyan.cyanbridge.shared.prefs.PluginPrefs
import com.fersaiyan.cyanbridge.shared.vision.Yolo11Decoder
import com.fersaiyan.cyanbridge.shared.vision.YoloLetterbox
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.usePinned
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.getString
import platform.AudioToolbox.AudioServicesPlaySystemSound
import platform.AudioToolbox.kSystemSoundID_Vibrate
import platform.CoreGraphics.CGBitmapContextCreate
import platform.CoreGraphics.CGColorSpaceCreateDeviceRGB
import platform.CoreGraphics.CGColorSpaceRelease
import platform.CoreGraphics.CGContextDrawImage
import platform.CoreGraphics.CGContextRelease
import platform.CoreGraphics.CGImageAlphaInfo
import platform.CoreGraphics.CGImageGetHeight
import platform.CoreGraphics.CGImageGetWidth
import platform.CoreGraphics.CGRectMake
import platform.UIKit.UIImage

/**
 * Walking Aid's Walking mode on iOS (Android WalkingAidService with the YOLO detector): each glasses photo goes through
 * YOLO11n on this iPhone (LiteRT, the shared model catalog and decoder) and [WalkingAidWarnings]; a warning is spoken
 * in the app language (Android WalkingAidSceneFormatter texts), urgent ones also vibrate the phone. Without the LiteRT
 * bridge or the model (not downloaded yet, no network) the photo is described by the AI provider instead, so the plugin
 * still warns. Not on iOS: Explore mode, depth (step and curb) warnings, OCR reading, live video sources.
 */
@OptIn(ExperimentalForeignApi::class)
internal class IosWalkingAid(
    private val scope: CoroutineScope,
    private val imageAiService: ImageAiService,
    private val speak: suspend (String) -> Unit,
) {
    // Glasses photos come over Bluetooth about every 5 s here (Android's frames are much closer): an object counts as
    // approaching against a frame up to [FRAME_GAP_MS] old.
    private val warnings = WalkingAidWarnings(maxFrameGapMs = FRAME_GAP_MS)
    private var detector: LiteRtSession? = null
    private var opening: Job? = null
    private var processing = false
    private var noticePending = false

    fun start() {
        warnings.reset()
        noticePending = PluginPrefs.WalkingAid.safetyDisclaimerEnabled.get()
        if (detector == null && opening?.isActive != true) {
            opening = scope.launch(Dispatchers.Default) { detector = openDetector() }
        }
    }

    fun stop() {
        opening?.cancel()
        opening = null
        detector?.close()
        detector = null
    }

    /** Downloads (once, ~5 MB) and opens the iOS YOLO11n build on its preferred accelerator. */
    private suspend fun openDetector(): LiteRtSession? = runCatching {
        val runner = IosLiteRtModels.runner() ?: error("the iOS host did not register LiteRtModelBridge")
        val file = LiteRtModelSelection.iosModel(LiteRtModelKind.YOLO11N) ?: error("no iOS YOLO11n model in the catalog")
        val path = IosLiteRtModels.installer.install(file)
        val hint = file.ios ?: error("no iOS run hint")
        val cache = IosLiteRtModels.installer.programCacheDir().takeIf { hint.programCache }
        runner.open(path, hint.accelerator, hint.gpuPrecision, cache).also {
            PlatformLogger.i(TAG, "Walking Aid detector ${file.modelId} on ${it.accelerator}")
        }
    }.onFailure { PlatformLogger.w(TAG, "Walking Aid detector unavailable (${it.message}); describing photos with the AI provider") }.getOrNull()

    /** A glasses photo; one at a time, a photo arriving meanwhile is skipped. */
    fun onFrame(jpeg: ByteArray) {
        if (processing) return
        processing = true
        scope.launch {
            try {
                val session = detector
                if (session != null) detect(session, jpeg) else describe(jpeg)
            } catch (failure: Throwable) {
                if (failure is kotlinx.coroutines.CancellationException) throw failure
                PlatformLogger.w(TAG, "Walking Aid frame failed: ${failure.message}")
            } finally {
                processing = false
            }
        }
    }

    private suspend fun detect(session: LiteRtSession, jpeg: ByteArray) {
        val started = platformElapsedRealtimeMillis()
        val warning = withContext(Dispatchers.Default) {
            val frame = decodeArgb(jpeg) ?: run {
                PlatformLogger.w(TAG, "Walking Aid frame: the photo (${jpeg.size} bytes) did not decode")
                return@withContext null
            }
            val box = YoloLetterbox.of(frame.width, frame.height)
            val detections = Yolo11Decoder.decodeOutputs(session.run(box.input(frame.pixels))).map(box::toSource)
            val now = platformElapsedRealtimeMillis()
            val objects = warnings.objects(detections, frame.width, frame.height, now)
            warnings.evaluate(objects, now).also { warning ->
                // One line per photo, so a quiet walk shows whether the detector saw nothing or nothing was close.
                val seen = objects.take(MAX_LOGGED_OBJECTS).joinToString { o ->
                    "${o.label} ${o.position} ${(o.width * 100).toInt()}x${(o.height * 100).toInt()}%" + if (o.approaching) " approaching" else ""
                }
                PlatformLogger.i(
                    TAG,
                    "Walking Aid frame ${frame.width}x${frame.height}: ${objects.size} object(s) [$seen] -> " +
                        "${warning?.let { "${it.kind} ${it.label}" } ?: "no warning"} in ${platformElapsedRealtimeMillis() - started} ms",
                )
            }
        } ?: return
        if (warning.kind == "approaching" && PluginPrefs.WalkingAid.phoneVibration.get()) AudioServicesPlaySystemSound(kSystemSoundID_Vibrate)
        say(sentence(warning))
    }

    /** Without the detector: the earlier iOS path, a one-sentence hazard check by the AI provider. */
    private suspend fun describe(jpeg: ByteArray) {
        val reply = runCatching {
            imageAiService.analyzeImage(
                jpeg,
                "You help a pedestrian wearing camera glasses. In one short sentence in the language with tag " +
                    "${platformLanguageTag()}, warn about obstacles, steps, vehicles or hazards ahead. Reply with only OK if the path is clear.",
            )
        }.getOrNull()?.trim() ?: return
        PlatformLogger.i(TAG, "Walking Aid frame described by the AI provider: ${reply.take(80)}")
        if (reply.isBlank() || reply.startsWith("OK", ignoreCase = true)) return
        say(reply)
    }

    private suspend fun say(text: String) {
        if (!PluginPrefs.WalkingAid.ttsEnabled.get()) return
        if (noticePending) {
            noticePending = false
            speak(getString(Res.string.walking_aid_safety_notice))
        }
        speak(text)
    }

    /** Android WalkingAidSceneFormatter.warning. */
    private suspend fun sentence(warning: WalkingAidWarning): String {
        val label = getString(labelResource(warning.label))
        val position = if (PluginPrefs.WalkingAid.clockDirections.get()) {
            getString(Res.string.walking_aid_position_clock, WalkingAidWarnings.clockHour(warning.centerX))
        } else {
            getString(
                when (warning.position) {
                    "left" -> Res.string.walking_aid_position_left
                    "right" -> Res.string.walking_aid_position_right
                    else -> Res.string.walking_aid_position_center
                },
            )
        }
        return if (warning.kind == "approaching") {
            getString(Res.string.walking_aid_warning_approaching, label, position)
        } else {
            getString(Res.string.walking_aid_explore_single, label, position).replaceFirstChar { it.uppercase() }
        }
    }

    private fun labelResource(label: String): StringResource = when (label) {
        "person" -> Res.string.walking_aid_object_person
        "bicycle" -> Res.string.walking_aid_object_bicycle
        "car" -> Res.string.walking_aid_object_car
        "motorcycle" -> Res.string.walking_aid_object_motorcycle
        "bus" -> Res.string.walking_aid_object_bus
        "truck" -> Res.string.walking_aid_object_truck
        "dog" -> Res.string.walking_aid_object_dog
        "bench" -> Res.string.walking_aid_object_bench
        "traffic light" -> Res.string.walking_aid_object_traffic_light
        "fire hydrant" -> Res.string.walking_aid_object_fire_hydrant
        "stop sign" -> Res.string.walking_aid_object_stop_sign
        "chair" -> Res.string.walking_aid_object_chair
        else -> Res.string.walking_aid_object_unknown
    }

    private class Frame(val pixels: IntArray, val width: Int, val height: Int)

    /** A JPEG as ARGB pixels (UIImage → CGImage drawn into an RGBA bitmap). */
    private fun decodeArgb(jpeg: ByteArray): Frame? {
        val image = UIImage(data = jpeg.toNSData()).CGImage ?: return null
        val width = CGImageGetWidth(image).toInt()
        val height = CGImageGetHeight(image).toInt()
        if (width <= 0 || height <= 0) return null
        val rgba = ByteArray(width * height * 4)
        val space = CGColorSpaceCreateDeviceRGB()
        try {
            rgba.usePinned { pinned ->
                val context = CGBitmapContextCreate(
                    pinned.addressOf(0),
                    width.toULong(),
                    height.toULong(),
                    8u,
                    (width * 4).toULong(),
                    space,
                    CGImageAlphaInfo.kCGImageAlphaNoneSkipLast.value,
                ) ?: return null
                CGContextDrawImage(context, CGRectMake(0.0, 0.0, width.toDouble(), height.toDouble()), image)
                CGContextRelease(context)
            }
        } finally {
            CGColorSpaceRelease(space)
        }
        val pixels = IntArray(width * height) { i ->
            val o = i * 4
            (0xFF shl 24) or ((rgba[o].toInt() and 0xFF) shl 16) or ((rgba[o + 1].toInt() and 0xFF) shl 8) or (rgba[o + 2].toInt() and 0xFF)
        }
        return Frame(pixels, width, height)
    }

    private companion object {
        const val TAG = "IosWalkingAid"
        const val FRAME_GAP_MS = 12_000L
        const val MAX_LOGGED_OBJECTS = 6
    }
}
