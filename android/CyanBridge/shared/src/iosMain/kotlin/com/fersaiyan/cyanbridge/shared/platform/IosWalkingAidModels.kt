package com.fersaiyan.cyanbridge.shared.platform

import com.fersaiyan.cyanbridge.plugins.walkingaid.ocr.PpOcrPixels
import com.fersaiyan.cyanbridge.shared.litert.IosLiteRtModels
import com.fersaiyan.cyanbridge.shared.litert.LiteRtModelCatalog
import com.fersaiyan.cyanbridge.shared.litert.LiteRtModelFile
import com.fersaiyan.cyanbridge.shared.litert.LiteRtModelKind
import com.fersaiyan.cyanbridge.shared.litert.LiteRtModelSelection
import com.fersaiyan.cyanbridge.shared.litert.LiteRtSession
import com.fersaiyan.cyanbridge.shared.ocr.OcrDictionary
import com.fersaiyan.cyanbridge.shared.plugins.walkingaid.WalkingAidDetectorModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * Walking Aid's files on the iPhone, downloaded by the shared checked installer (size + SHA-256): the YOLOX walking
 * detector it cannot start without, and PP-OCR for bus signs, which it can. Main thread, except the open functions.
 */
internal object IosWalkingAidModels {
    private const val TAG = "IosWalkingAid"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val installer get() = IosLiteRtModels.installer
    private val detector get() = WalkingAidDetectorModel.YOLOX
    private var running: CompletableDeferred<Unit>? = null

    /** False on builds whose Swift host has no LiteRT bridge. */
    val supported: Boolean get() = IosLiteRtModels.runner() != null
    val isDetectorInstalled: Boolean get() = installer.installedPath(detector) != null
    val isDownloading: Boolean get() = running != null

    private val readerFiles: List<LiteRtModelFile> = listOfNotNull(
        LiteRtModelSelection.iosModel(LiteRtModelKind.OCR_DET),
        LiteRtModelSelection.iosModel(LiteRtModelKind.OCR_REC),
        LiteRtModelCatalog.files.firstOrNull { it.kind == LiteRtModelKind.OCR_DICT },
    )
    val isReaderInstalled: Boolean get() = readerFiles.size == 3 && readerFiles.all { installer.installedPath(it) != null }

    /** Downloads the detector (joining a running download), then the sign reader, whose failure only logs. */
    suspend fun install() {
        running?.let { return it.await() }
        val done = CompletableDeferred<Unit>().also { running = it }
        scope.launch {
            val task = IosBackgroundExecution.begin("Walking Aid download")
            try {
                installer.install(detector)
                PlatformLogger.i(TAG, "Detector ${detector.modelId} installed")
                done.complete(Unit)
                installReader()
            } catch (error: Throwable) {
                PlatformLogger.w(TAG, "Detector not installed: ${error.message}")
                done.completeExceptionally(if (error is CancellationException) IllegalStateException("cancelled") else error)
            } finally {
                running = null
                IosBackgroundExecution.end(task, "Walking Aid files done")
            }
        }
        done.await()
    }

    /** The sign reader's files, for an installed detector; needs the internet, so before the glasses' Wi-Fi is joined. */
    suspend fun installReader() {
        try {
            readerFiles.forEach { installer.install(it) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            PlatformLogger.w(TAG, "Bus sign reader not installed: ${error.message}")
        }
    }

    /** Blocking (compiles for the GPU and checks it against the CPU). */
    fun openDetector(gpuAllowed: Boolean): LiteRtSession {
        val runner = IosLiteRtModels.runner() ?: error("the iOS host did not register LiteRtModelBridge")
        val path = installer.installedPath(detector) ?: error("the detector is not installed")
        return WalkingAidDetectorModel.open(runner, path, installer.programCacheDir(), gpuAllowed) { PlatformLogger.i(TAG, "Detector: $it") }
            .also { PlatformLogger.i(TAG, "Detector ${detector.modelId} on ${it.accelerator}") }
    }

    class SignOcr(private val detector: LiteRtSession, private val recognizer: LiteRtSession, chars: List<String>) {
        private val engine = PpOcrPixels({ detector.run(it).single() }, { recognizer.run(it).single() }, chars)
        fun read(crop: com.fersaiyan.cyanbridge.plugins.walkingaid.ocr.PixelImage, plate: Boolean) = engine.read(crop, plate)
        fun close() {
            detector.close()
            recognizer.close()
        }
    }

    /** Blocking. */
    fun openReader(): SignOcr {
        val runner = IosLiteRtModels.runner() ?: error("the iOS host did not register LiteRtModelBridge")
        val (det, rec, dictionary) = readerFiles
        val classes = rec.outputs.single().shape.last()
        val text = IosMediaPlatform.readFile(pathOf(dictionary))?.decodeToString() ?: error("no dictionary")
        val chars = OcrDictionary.classes(text, classes)
        check(chars.size == classes) { "dictionary has ${chars.size} classes, the recognizer $classes" }
        fun open(file: LiteRtModelFile): LiteRtSession {
            val hint = file.ios ?: error("no iOS run hint for ${file.path}")
            return runner.open(pathOf(file), hint.accelerator, hint.gpuPrecision, installer.programCacheDir().takeIf { hint.programCache })
        }
        val detection = open(det)
        val recognition = runCatching { open(rec) }.getOrElse { detection.close(); throw it }
        return SignOcr(detection, recognition, chars)
    }

    private fun pathOf(file: LiteRtModelFile) = installer.installedPath(file) ?: error("${file.localName} is not installed")
}
