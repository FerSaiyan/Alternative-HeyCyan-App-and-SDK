package com.fersaiyan.cyanbridge.plugins.walkingaid.ocr

import android.content.Context
import android.util.Log
import com.fersaiyan.cyanbridge.localmodels.engine.NpuArtifactDownloader
import com.fersaiyan.cyanbridge.localmodels.engine.NpuArtifacts
import com.fersaiyan.cyanbridge.localmodels.engine.NpuArtifactList
import com.fersaiyan.cyanbridge.localmodels.engine.NpuDType
import java.io.File

/**
 * Files of the Walking Aid reader in `filesDir/ocr/`: the CPU/GPU PP-OCRv6 small detector and recognizer (every phone),
 * both recognizer dictionaries, and this phone's NPU builds when cyanbridge-npu-models has them (Tensor phones get
 * the tiny pair, whose dictionary differs). Hosted in Fertroll10/cyanbridge-npu-models (cpu_gpu/ANY), pinned and
 * checked by size + SHA-256 like the NPU files.
 */
internal object OcrModelStore {
    private const val TAG = "OcrModelStore"
    private const val DIR = "ocr"

    /** Tests: open the reader without this phone's NPU builds (GPU, then CPU). */
    @androidx.annotation.VisibleForTesting @Volatile var skipNpu = false

    /** CPU/GPU detector, recognizer and dictionaries ([NpuArtifacts.Artifact] reused for its download fields). */
    internal val cpuFiles: List<NpuArtifacts.Artifact> get() = NpuArtifactList.cpuOcr

    fun dir(context: Context) = File(context.filesDir, DIR)

    private fun file(context: Context, artifact: NpuArtifacts.Artifact) = File(dir(context), artifact.localName)

    /** Everything the reader needs on this phone is installed. */
    fun isInstalled(context: Context): Boolean =
        cpuFiles.isNotEmpty() && cpuFiles.all { NpuArtifactDownloader.isInstalled(file(context, it), it) }

    /** Downloads the CPU files, then this phone's NPU builds (not fatal). Blocking; [onProgress] gets 0..100. */
    fun install(context: Context, onProgress: (Int) -> Unit = {}) {
        val npu = listOfNotNull(
            NpuArtifacts.forDevice(context, NpuArtifacts.Model.OCR_DET),
            NpuArtifacts.forDevice(context, NpuArtifacts.Model.OCR_REC),
        )
        val all = cpuFiles + npu
        val total = all.sumOf { it.bytes }.coerceAtLeast(1)
        var done = 0L
        for (artifact in all) {
            val required = artifact in cpuFiles
            runCatching {
                NpuArtifactDownloader.install(context, artifact, file(context, artifact)) { percent ->
                    onProgress(((done + artifact.bytes * percent / 100) * 100 / total).toInt())
                }
            }.onFailure {
                if (required) throw it
                Log.w(TAG, "NPU build ${artifact.localName} not installed; the CPU model reads instead: ${it.message}")
            }
            done += artifact.bytes
        }
    }

    /**
     * The reader for this phone, or null until [install] has run. Each net is the first of NPU (where installed),
     * GPU, CPU that opens, with the later ones as runtime fallbacks ([FallbackOcrNet]).
     */
    fun open(context: Context): PpOcrEngine? {
        if (!isInstalled(context)) return null
        val cpuDet = cpuFiles.first { it.model == NpuArtifacts.Model.OCR_DET }
        val cpuRec = cpuFiles.first { it.model == NpuArtifacts.Model.OCR_REC }
        val npuDet = NpuArtifacts.forDevice(context, NpuArtifacts.Model.OCR_DET)
            ?.takeIf { !skipNpu && NpuArtifactDownloader.isInstalled(file(context, it), it) }
        val npuRec = NpuArtifacts.forDevice(context, NpuArtifacts.Model.OCR_REC)
            ?.takeIf { !skipNpu && NpuArtifactDownloader.isInstalled(file(context, it), it) }
        val detMap = cpuDet.outputs.single().elements
        val cpuClasses = cpuRec.outputs.single().shape.last()
        fun cpuOrGpu(artifact: NpuArtifacts.Artifact, classes: Int) = listOf<Pair<Int, () -> OcrNet?>>(
            classes to { PpOcrEngine.gpuNet(context, file(context, artifact), artifact.inputs.single().elements) },
            classes to { CpuOcrNet(file(context, artifact), artifact.outputs.single().elements) },
        )
        val det = FallbackOcrNet.open(
            listOfNotNull<Pair<Int, () -> OcrNet?>>(npuDet?.let { a -> detMap to { PpOcrEngine.npuNet(context, a, file(context, a)) } }) +
                cpuOrGpu(cpuDet, detMap),
        )?.first ?: return null
        val (rec, classes) = FallbackOcrNet.open(
            listOfNotNull<Pair<Int, () -> OcrNet?>>(
                npuRec?.let { a -> a.outputs.single().shape.last() to { PpOcrEngine.npuNet(context, a, file(context, a)) } },
            ) + cpuOrGpu(cpuRec, cpuClasses),
        ) ?: run {
            det.close()
            return null
        }
        val dictionary = cpuFiles.firstOrNull { it.model == NpuArtifacts.Model.OCR_DICT && it.outputs.single().shape.last() == classes }
            ?: run {
                Log.w(TAG, "No dictionary for a $classes-class recognizer")
                det.close(); rec.close()
                return null
            }
        return PpOcrEngine(det, rec, PpOcrEngine.loadChars(file(context, dictionary), classes)).also {
            Log.i(TAG, "OCR ready: ${it.description}")
        }
    }

    /** A dictionary entry's "output" spec records the recognizer class count it belongs to. */
    internal fun dictionarySpec(classes: Int) = NpuArtifacts.TensorSpec("classes", intArrayOf(classes), NpuDType.FLOAT32)
}
