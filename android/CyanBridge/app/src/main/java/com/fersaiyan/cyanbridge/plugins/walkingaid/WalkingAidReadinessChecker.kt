package com.fersaiyan.cyanbridge.plugins.walkingaid

import android.content.Context
import com.fersaiyan.cyanbridge.agent.ProSubscriptionPrefs
import java.io.File

typealias WalkingAidReadinessResult = com.fersaiyan.cyanbridge.shared.plugins.walkingaid.WalkingAidReadinessResult

object WalkingAidReadinessChecker {

    fun isValidModelFile(file: File?): Boolean {
        return file != null && file.exists() && file.length() >= 1024L
    }

    fun checkReadiness(context: Context): WalkingAidReadinessResult {
        val details = mutableListOf<String>()
        val isProActive = ProSubscriptionPrefs.isActiveLocally(context)
        val exploreMode = WalkingAidPreferences.getMode(context) == WalkingAidMode.EXPLORE
        var requiresPro = false

        // 1. Local object detection is always the non-blocking safety path. Cloud vision, when
        // selected, only enriches scene history and therefore does not replace the local model.
        val yoloType = WalkingAidPreferences.getYoloModelType(context)
        val candidates = if (yoloType == WalkingAidPreferences.MODEL_TYPE_YOLO_WORLD) {
            listOf(
                File(context.filesDir, "yolo_world.tflite"),
                File(context.filesDir, "yolo_world_v2_s.tflite"),
                File(context.filesDir, "yoloworld.tflite"),
                File(context.getExternalFilesDir(null), "yolo_world.tflite"),
                File(context.getExternalFilesDir(null), "yolo_world_v2_s.tflite"),
                File(context.getExternalFilesDir(null), "yoloworld.tflite")
            )
        } else {
            // Either detector: the YOLOX walking detector (default) or YOLO11n (installs from 2.5.1 and older).
            listOf(WalkingAidYoloxModels.CPU_GPU.localName, "yolo11n_float16.tflite", "yolov11n.tflite").flatMap { name ->
                listOf(File(context.filesDir, name), File(context.getExternalFilesDir(null), name))
            }
        }
        val localYoloReady = candidates.any(::isValidModelFile)
        if (!localYoloReady) {
            val expected = if (yoloType == WalkingAidPreferences.MODEL_TYPE_YOLO_WORLD) "yolo_world.tflite" else WalkingAidYoloxModels.CPU_GPU.localName
            if (candidates.any { it.exists() }) {
                details.add("❌ Walking Aid YOLO model is corrupted or incomplete ($expected). Download it in this screen.")
            } else {
                details.add("❌ Walking Aid YOLO model is missing ($expected). Download it in this screen.")
            }
        }
        val cloudDescriptionSelected = !exploreMode && WalkingAidPreferences.getImageDescriptionSource(context) == "cloud"
        val cloudDescriptionReady = !cloudDescriptionSelected || isProActive
        if (!cloudDescriptionReady) {
            requiresPro = true
            details.add("🔒 Optional cloud scene descriptions require active Pro Subscription")
        }
        val yoloReady = localYoloReady && cloudDescriptionReady

        // 2. Relative Depth Readiness Check
        val depthEnabled = !exploreMode && WalkingAidPreferences.isDepthEnabled(context)
        val depthSource = WalkingAidPreferences.getDepthSource(context)
        val depthReady = if (!depthEnabled) {
            true
        } else if (depthSource == "cloud") {
            if (!isProActive) {
                requiresPro = true
                details.add("🔒 Cloud Relative Depth requires active Pro Subscription")
                false
            } else {
                true
            }
        } else {
            // The 252x336 DA-V2 file; installs from before 2.5.2 may only have the DA3 (or a DA-V2) file, still usable.
            val names = listOf(
                WalkingAidDepthModels.CPU_GPU.localName,
                com.fersaiyan.cyanbridge.plugins.walkingaid.vision.WalkingAidDepthEstimator.LEGACY_DA3,
                com.fersaiyan.cyanbridge.plugins.walkingaid.vision.WalkingAidDepthEstimator.LEGACY_DA2,
            )
            val candidates = names.flatMap { listOf(File(context.filesDir, it), File(context.getExternalFilesDir(null), it)) }
            val hasDepth = candidates.any { isValidModelFile(it) }
            if (!hasDepth) {
                val expected = WalkingAidDepthModels.CPU_GPU.localName
                if (candidates.any { it.exists() }) {
                    details.add("❌ Walking Aid depth model is corrupted or incomplete ($expected). Download it in this screen.")
                } else {
                    details.add("❌ Walking Aid depth model is missing ($expected). Download it in this screen.")
                }
            }
            hasDepth
        }

        // Automatic warnings no longer depend on an LLM. Keep this compatibility field true so
        // stale state-model preferences cannot block or misrepresent Walking Aid readiness.
        val llmReady = true
        val allReady = yoloReady && depthReady
        return WalkingAidReadinessResult(
            isReady = allReady,
            yoloReady = yoloReady,
            depthReady = depthReady,
            llmReady = llmReady,
            requiresProForCloud = requiresPro,
            missingDetails = details,
        )
    }
}
