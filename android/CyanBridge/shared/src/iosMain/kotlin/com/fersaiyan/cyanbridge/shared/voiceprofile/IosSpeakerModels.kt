package com.fersaiyan.cyanbridge.shared.voiceprofile

import com.fersaiyan.cyanbridge.ai.speaker.SpeakerModelHost
import com.fersaiyan.cyanbridge.ai.speaker.SpeakerModelSpec
import com.fersaiyan.cyanbridge.ai.speaker.SpeakerModelSpecs
import com.fersaiyan.cyanbridge.ai.speaker.SpeakerWindowModel
import com.fersaiyan.cyanbridge.shared.litert.IosLiteRtModels
import com.fersaiyan.cyanbridge.shared.litert.LiteRtAccelerator
import com.fersaiyan.cyanbridge.shared.litert.LiteRtGpuPrecision
import com.fersaiyan.cyanbridge.shared.litert.LiteRtModelFile
import com.fersaiyan.cyanbridge.shared.litert.LiteRtModelInstaller
import com.fersaiyan.cyanbridge.shared.litert.LiteRtModelKind
import com.fersaiyan.cyanbridge.shared.litert.LiteRtModelRunner
import com.fersaiyan.cyanbridge.shared.litert.LiteRtSelfTest
import com.fersaiyan.cyanbridge.shared.litert.LiteRtSession
import com.fersaiyan.cyanbridge.shared.platform.PlatformLogger
import com.fersaiyan.cyanbridge.shared.prefs.AssistantPrefs.QuestionRouting
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import platform.Foundation.NSBundle

/**
 * The speaker models on iOS: the same Hugging Face files, SHA-256 and thresholds as Android ([SpeakerModelSpecs]),
 * downloaded by the LiteRT installer (Application Support/litert-models, out of backups) and run through the Swift
 * LiteRT bridge. Like an Android phone without an NPU build, iOS prefers the GPU model (filterbank front end on the
 * CPU, body on Metal FP16) and falls back to the int8 CPU model when the GPU model cannot load (remembered per app
 * build). Switching between the two re-embeds the stored phrases; nobody enrolls again.
 */
internal class IosSpeakerModels(
    private val installer: () -> LiteRtModelInstaller = { IosLiteRtModels.installer },
    private val runner: () -> LiteRtModelRunner? = { IosLiteRtModels.runner() },
    /** Null: follow [preferred]; a spec pins the model (self-test). */
    private val pinned: SpeakerModelSpec? = null,
) : SpeakerModelHost {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var download: Job? = null

    /** A download is running (Settings shows "Downloading"). */
    val isDownloading: Boolean get() = download?.isActive == true

    /** The GPU model unless it failed to load in this app build; the int8 CPU model otherwise. */
    fun preferred(): SpeakerModelSpec =
        pinned ?: SpeakerModelSpecs.GPU.takeUnless { gpuBroken() || runner()?.gpuAvailable == false } ?: SpeakerModelSpecs.DEFAULT

    /** The preferred model once installed; until then the int8 model while the preferred one downloads (Android's rule). */
    override fun activeSpec(): SpeakerModelSpec {
        val preferred = preferred()
        if (preferred.id == SpeakerModelSpecs.DEFAULT.id || isInstalled(preferred)) return preferred
        startDownload(preferred)
        return SpeakerModelSpecs.DEFAULT
    }

    override fun isInstalled(spec: SpeakerModelSpec): Boolean =
        filesOf(spec)?.all { installer().installedPath(it) != null } == true

    override fun open(spec: SpeakerModelSpec): SpeakerWindowModel? {
        val files = filesOf(spec) ?: return null
        val paths = files.map { installer().installedPath(it) ?: return null }
        val runtime = runner() ?: return null
        return if (spec.gpu) {
            GpuSpeakerModel(spec, runtime, frontEndPath = paths[1], bodyPath = paths[0], cacheDir = installer().programCacheDir())
        } else {
            CpuSpeakerModel(spec, runtime.open(paths[0], LiteRtAccelerator.CPU, null, null))
        }
    }

    override fun onAcceleratedModelFailed(spec: SpeakerModelSpec, error: Throwable) {
        PlatformLogger.w(TAG, "GPU speaker model failed to load; using ${SpeakerModelSpecs.DEFAULT.id}: ${error.message}")
        if (pinned != null) return // the self-test reports it; the user's settings stay as they are
        QuestionRouting.speakerGpuBrokenBuild.set(buildMarker())
        startDownload(SpeakerModelSpecs.DEFAULT)
    }

    /** Fetches [spec] (and its front end) unless installed or already downloading; [onDone] runs on the main thread. */
    fun startDownload(spec: SpeakerModelSpec = preferred(), onDone: (Boolean) -> Unit = {}) {
        val files = filesOf(spec) ?: return onDone(false)
        if (isDownloading) return
        download = scope.launch {
            val ok = runCatching { files.forEach { installer().install(it) } }
                .onFailure { PlatformLogger.w(TAG, "Speaker model download failed: ${it.message}") }
                .isSuccess
            PlatformLogger.i(TAG, "Speaker model ${spec.id} download ${if (ok) "done" else "failed"}")
            withContext(Dispatchers.Main) { onDone(ok) }
        }
    }

    private fun gpuBroken(): Boolean = QuestionRouting.speakerGpuBrokenBuild.get() == buildMarker()

    companion object {
        private const val TAG = "VoiceProfile"

        /** Model files of [spec] in download order (body, then front end); null when it is not hosted. */
        fun filesOf(spec: SpeakerModelSpec): List<LiteRtModelFile>? {
            val main = spec.asCatalogFile() ?: return null
            val front = spec.frontEnd?.let { it.asCatalogFile() ?: return null }
            return listOfNotNull(main, front)
        }

        private fun SpeakerModelSpec.asCatalogFile(): LiteRtModelFile? = sourceUrl?.let { url ->
            LiteRtModelFile(
                kind = LiteRtModelKind.WESPEAKER,
                modelId = id,
                path = "speaker/$fileName",
                url = url,
                sha256 = sha256,
                bytes = sizeBytes,
                inputs = emptyList(),
                outputs = emptyList(),
                embeddingVariant = id,
                ios = null,
                iosSupportFile = false,
            )
        }

        /** This app build (version + build number), for "failed to load in this build". */
        fun buildMarker(): Int {
            val info = NSBundle.mainBundle
            val version = info.objectForInfoDictionaryKey("CFBundleShortVersionString") as? String ?: ""
            val build = info.objectForInfoDictionaryKey("CFBundleVersion") as? String ?: ""
            return "$version+$build".hashCode()
        }
    }
}

/** The int8 (or any PCM-in) model on the LiteRT CPU. Not thread-safe; the engine serializes access. */
private class CpuSpeakerModel(override val spec: SpeakerModelSpec, private val session: LiteRtSession) : SpeakerWindowModel {
    override fun embed(window: FloatArray): FloatArray {
        require(window.size == spec.windowSamples) { "Window has ${window.size} samples, expected ${spec.windowSamples}" }
        val values = session.run(window).single()
        check(values.size == spec.dims) { "${spec.id} output has ${values.size} values, expected ${spec.dims}" }
        return values
    }

    override fun close() = session.close()
}

/**
 * The GPU model: filterbank front end on the CPU (the GPU's fp16 filterbank drifts), body on Metal FP16 with a program
 * cache. The Metal body is checked once against the same body on the CPU (as Android's LiteRtGpu does); when Metal is
 * missing or disagrees, the body runs on the CPU, which gives the same embeddings (same template and thresholds).
 * Throws when even the CPU cannot open a part.
 */
private class GpuSpeakerModel(
    override val spec: SpeakerModelSpec,
    runner: LiteRtModelRunner,
    frontEndPath: String,
    bodyPath: String,
    cacheDir: String?,
) : SpeakerWindowModel {
    private val frontEnd: LiteRtSession = runner.open(frontEndPath, LiteRtAccelerator.CPU, null, null)
    private val body: LiteRtSession

    init {
        body = try {
            openCheckedBody(runner, bodyPath, cacheDir)
        } catch (error: Throwable) {
            frontEnd.close()
            throw error
        }
    }

    private fun openCheckedBody(runner: LiteRtModelRunner, path: String, cacheDir: String?): LiteRtSession {
        val gpu = runner.open(path, LiteRtAccelerator.GPU, LiteRtGpuPrecision.FP16, cacheDir)
        if (gpu.accelerator != LiteRtAccelerator.GPU) {
            PlatformLogger.w("VoiceProfile", "Speaker body runs on the CPU (no Metal)")
            return gpu
        }
        // A filterbank-like probe (log-mel values roughly in [-4, 11]), as Android's GpuSpeakerEmbedder.
        val probe = FloatArray(FRAMES * MELS) { i -> ((i * 37 + (i / MELS) * 11) % 150) / 10f - 4f }
        val cpu = runner.open(path, LiteRtAccelerator.CPU, null, null)
        return try {
            val cos = LiteRtSelfTest.cosine(gpu.run(probe).single(), cpu.run(probe).single())
            if (cos >= MIN_COS_VS_CPU) {
                cpu.close()
                gpu
            } else {
                PlatformLogger.w("VoiceProfile", "Metal speaker body disagrees with the CPU (cos $cos); using the CPU")
                gpu.close()
                cpu
            }
        } catch (error: Throwable) {
            gpu.close()
            cpu.close()
            throw error
        }
    }

    override fun embed(window: FloatArray): FloatArray {
        require(window.size == spec.windowSamples) { "Window has ${window.size} samples, expected ${spec.windowSamples}" }
        val fbank = frontEnd.run(window).single()
        check(fbank.size == FRAMES * MELS) { "front end output has ${fbank.size} values, expected ${FRAMES * MELS}" }
        val values = body.run(fbank).single()
        check(values.size == spec.dims) { "${spec.id} output has ${values.size} values, expected ${spec.dims}" }
        return values
    }

    override fun close() {
        body.close()
        frontEnd.close()
    }

    private companion object {
        const val FRAMES = SpeakerModelSpecs.GPU_FBANK_FRAMES
        const val MELS = SpeakerModelSpecs.GPU_FBANK_MELS
        /** iPhone Metal FP16 vs CPU on real filterbanks: 0.9998 (Device Run 2026-11-27). */
        const val MIN_COS_VS_CPU = 0.99
    }
}
