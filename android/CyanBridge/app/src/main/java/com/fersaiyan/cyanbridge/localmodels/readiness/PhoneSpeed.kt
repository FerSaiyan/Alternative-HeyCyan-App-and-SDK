package com.fersaiyan.cyanbridge.localmodels.readiness

import android.content.Context
import android.util.Log
import com.fersaiyan.cyanbridge.localmodels.catalog.LocalModelCatalogRepository
import com.fersaiyan.cyanbridge.localmodels.session.LocalChatSessionManager
import com.fersaiyan.cyanbridge.localmodels.settings.LocalComputeBackend
import com.fersaiyan.cyanbridge.localmodels.storage.InstalledLocalModel
import com.fersaiyan.cyanbridge.localmodels.storage.LocalModelStorageRepository
import com.fersaiyan.cyanbridge.shared.prefs.AgentPrefs.LocalModelRegistry
import com.fersaiyan.cyanbridge.shared.prefs.get
import com.fersaiyan.cyanbridge.shared.prefs.set
import java.io.File

/**
 * Speed check of the preparation step ("Optimizing <model> for this phone", ModelDownloadForegroundService and its
 * background re-prepare): right after the model's first load there, a bounded probe times the text prefill and decode,
 * the audio encoder (audio models) and one small bundled public photo (vision models; with the text model on the CPU
 * only when the text speed says it takes under [PhoneSpeedModel.MAX_CPU_PHOTO_STEP_MS], else predicted). A GPU vision
 * encoder is loaded once in the probe either way (its cold GPU compile belongs to the preparation). The timings are stored
 * per model with the preparation fingerprint; [verdict] predicts a voice and a photo question and classifies the phone
 * ([PhoneSpeedClass]). No UI reads it yet (owner 2026-12-07: the weak-phone setup message comes later).
 */
object PhoneSpeed {
    private const val TAG = "PhoneSpeed"
    private const val PROBE_PHOTO_ASSET = "speed_probe/probe_photo.jpg"

    /** Tests: run the photo step on a CPU vision encoder whatever the text speed predicts (calibration). */
    @Volatile var forcePhotoStepForTest: Boolean = false

    /**
     * Runs the probe on the loaded [model] (call right after the preparation's load) and stores it with [fingerprint].
     * Returns the stored result, or null when nothing was measured (no LiteRT model loaded, a question started first).
     */
    suspend fun probeAndStore(context: Context, model: InstalledLocalModel, fingerprint: String): SpeedProbeResult? {
        if (LocalChatSessionManager.questionUnderWay()) {
            Log.i(TAG, "Speed probe skipped: a glasses question is under way")
            return null
        }
        val family = family(model)
        val timings = LocalChatSessionManager.speedProbe(photoFile(context)) { visionOnGpu, backend, imageTokens, prefillTokPerS ->
            // Text on the GPU/NPU: the photo turn takes 1-2 s (Fold6, S24, S24 Exynos). Text on the CPU (hybrid or CPU
            // vision): only when predicted short (A35 hybrid 8 s, moto g05 CPU 38 s); otherwise predicted.
            if (backend != LocalComputeBackend.CPU || forcePhotoStepForTest) return@speedProbe true
            val predicted = PhoneSpeedModel.predictedPhotoStepMs(family, visionOnGpu, imageTokens, prefillTokPerS) ?: return@speedProbe false
            predicted <= PhoneSpeedModel.MAX_CPU_PHOTO_STEP_MS
        } ?: return null.also { Log.w(TAG, "Speed probe measured nothing for ${model.id} (no LiteRT model loaded, a question, or a failed text step)") }
        val result = SpeedProbeResult(
            modelId = model.id, family = family, textBackend = timings.backend?.name ?: "CPU", visionBackend = timings.visionBackend,
            hearsAudio = timings.hearsAudio, recurrent = timings.recurrent,
            promptTokens = timings.promptTokens, prefillMs = timings.prefillMs, decodeTokens = timings.decodeTokens, decodeMs = timings.decodeMs,
            audioClipMs = timings.audioClipMs, audioMs = timings.audioMs,
            imageTokens = timings.imageTokens ?: if (timings.visionBackend != null) timingsImageTokens(context) else null,
            photoMs = timings.photoMs, visionLoadMs = timings.visionLoadMs,
            probeMs = timings.probeMs, stopped = timings.stopped, fingerprint = fingerprint, atMs = System.currentTimeMillis(),
            baseTokens = timings.baseTokens, basePrefillMs = timings.basePrefillMs,
        )
        LocalModelRegistry.speedProbe[model.id][context] = result.encode()
        log(result)
        return result
    }

    /** The stored probe of [modelId] (null: never probed). */
    fun result(context: Context, modelId: String): SpeedProbeResult? = SpeedProbeResult.decode(LocalModelRegistry.speedProbe[modelId][context])

    /** Predicted question times and class of [modelId] on this phone; null when it was never probed. */
    fun verdict(context: Context, modelId: String): PhoneSpeedVerdict? = result(context, modelId)?.let(PhoneSpeedModel::verdict)

    /** The class of the selected local model on this phone; null when it was never probed. */
    fun selectedModelClass(context: Context): PhoneSpeedClass? =
        LocalModelStorageRepository.resolveSelectedModel(context)?.let { verdict(context, it.id)?.speedClass }

    /** The probe was run with the current preparation inputs (else the next preparation probes again). */
    fun isCurrent(context: Context, model: InstalledLocalModel): Boolean =
        result(context, model.id)?.fingerprint == LocalModelReadinessMonitor.fingerprint(context, model).encode()

    private fun log(r: SpeedProbeResult) {
        val v = PhoneSpeedModel.verdict(r)
        Log.i(
            TAG,
            "class=${v.speedClass.key} model=${r.modelId} voice=${v.voiceMs} ms photo=${v.photoMs ?: "-"} ms" +
                "${if (v.photoMeasured) "" else " (predicted)"} prefill=${"%.0f".format(r.prefillTokPerS)} tok/s " +
                "decode=${"%.1f".format(r.decodeTokPerS)} tok/s audio=${r.audioMs ?: "-"} ms photoStep=${r.photoMs ?: "-"} ms " +
                "visionLoad=${r.visionLoadMs ?: "-"} ms backend=${r.textBackend}/${r.visionBackend ?: "-"} probe=${r.probeMs} ms" +
                (r.stopped?.let { " stopped=$it" } ?: ""),
        )
    }

    /** The catalog family ("gemma", "qwen", ...), else guessed from the file name. */
    internal fun family(model: InstalledLocalModel): String =
        model.catalogId?.let { LocalModelCatalogRepository.findById(it)?.family }?.lowercase()
            ?: when {
                model.fileName.contains("gemma", ignoreCase = true) -> "gemma"
                model.fileName.contains("qwen", ignoreCase = true) -> "qwen"
                else -> "other"
            }

    private fun timingsImageTokens(context: Context): Int =
        com.fersaiyan.cyanbridge.localmodels.engine.LocalVision.visualTokenBudget(context) ?: 280

    /** The bundled probe photo (a 240x320 copy of the public socks test photo), copied out of the APK once. */
    private fun photoFile(context: Context): File? = runCatching {
        val file = File(context.noBackupFilesDir, "speed_probe_photo.jpg")
        if (!file.isFile || file.length() == 0L) {
            context.assets.open(PROBE_PHOTO_ASSET).use { input -> file.outputStream().use { input.copyTo(it) } }
        }
        file
    }.getOrNull()
}
