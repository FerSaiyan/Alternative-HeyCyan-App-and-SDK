package com.fersaiyan.cyanbridge.shared.transcription

import com.fersaiyan.cyanbridge.shared.generated.resources.Res
import com.fersaiyan.cyanbridge.shared.litert.IosLiteRtModelInstaller
import com.fersaiyan.cyanbridge.shared.litert.LiteRtModelBridge
import com.fersaiyan.cyanbridge.shared.litert.LiteRtModelRegistry
import com.fersaiyan.cyanbridge.shared.litert.toFloatArray
import com.fersaiyan.cyanbridge.shared.litert.toFloatNSData
import com.fersaiyan.cyanbridge.shared.platform.IosStatusPresence
import com.fersaiyan.cyanbridge.shared.platform.ModelDownloadListener
import com.fersaiyan.cyanbridge.shared.platform.ModelDownloadRegistry
import com.fersaiyan.cyanbridge.shared.platform.PlatformLogger
import com.fersaiyan.cyanbridge.shared.platform.createPlatformPreferences
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.usePinned
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import platform.Foundation.NSData
import platform.Foundation.NSFileManager
import platform.Foundation.NSFileSystemFreeSize
import platform.Foundation.NSNumber
import platform.Foundation.NSProcessInfo
import platform.Foundation.create
import platform.Network.nw_path_get_status
import platform.Network.nw_path_is_expensive
import platform.Network.nw_path_monitor_cancel
import platform.Network.nw_path_monitor_create
import platform.Network.nw_path_monitor_set_queue
import platform.Network.nw_path_monitor_set_update_handler
import platform.Network.nw_path_monitor_start
import platform.Network.nw_path_status_satisfied
import platform.darwin.dispatch_get_main_queue
import kotlin.coroutines.resume

/**
 * Parakeet-TDT v3 on the iPhone for Spark Meetings (Android: ParakeetModels + ParakeetEngine): the same Hugging Face
 * CPU files ([ParakeetCatalog]), run on the CPU through the Swift LiteRT bridge ([LiteRtModelBridge.openCpu] /
 * [LiteRtModelBridge.runSignature], LiteRT-Swift 2.4.0, XNNPACK), with the shared [ParakeetPipeline].
 *
 * Downloads (0.6 GB) follow Android's Local rule: started by a meeting transcription on the Local provider, only on an
 * unmetered network with room to spare, through the app's background download session ([ModelDownloadRegistry], the
 * one on-device chat models use; [IosStatusPresence] shows its progress and the "ready" notification). Pro never
 * downloads them; it uses them once they are here. iPhones with less than [MIN_MEMORY_BYTES] of memory are left out
 * (the int8 encoder alone maps 0.6 GB), and an encoder open that killed the app is never retried in this app build.
 */
@OptIn(ExperimentalForeignApi::class)
internal object IosParakeet {
    private const val TAG = "IosParakeet"
    private const val ID_PREFIX = "parakeet:"
    private const val ENCODER_THREADS = 4
    private const val DECODER_THREADS = 2
    /** 6 GB iPhones (iPhone 13 Pro, 14 Plus, 15 and later); 4 GB phones would risk being killed while it loads. */
    private const val MIN_MEMORY_BYTES = 5_500_000_000L
    private const val FREE_SPACE_MARGIN = 500L * 1024 * 1024
    private const val DISPLAY_NAME = "Parakeet"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val prefs by lazy { createPlatformPreferences("cyanbridge_parakeet") }
    private val directory by lazy { IosLiteRtModelInstaller.defaultDirectory() }
    private val files = listOf(ParakeetCatalog.DECODER, ParakeetCatalog.CPU_ENCODER)
    private val waiting = mutableMapOf<String, CompletableDeferred<Boolean>>()
    private var downloading = false

    private fun pathOf(file: ParakeetCatalog.File) = "$directory/${file.localName}"

    private fun installed(file: ParakeetCatalog.File) = IosLiteRtModelInstaller.sizeOf(pathOf(file)) == file.bytes

    fun isInstalled(): Boolean = files.all(::installed)

    /** The LiteRT bridge is registered, the iPhone has the memory, and the encoder never killed this app build. */
    fun supportedHere(): Boolean =
        LiteRtModelRegistry.bridge != null &&
            NSProcessInfo.processInfo.physicalMemory.toLong() >= MIN_MEMORY_BYTES &&
            prefs.getString(KEY_BROKEN_BUILD, "") != buildMarker()

    /** Parakeet can transcribe [languageTag] on this iPhone now. */
    fun canRun(languageTag: String): Boolean = ParakeetCatalog.supports(languageTag) && supportedHere() && isInstalled()

    val isDownloading: Boolean get() = downloading

    /**
     * Starts the download of the missing files (Local provider, [languageTag] supported, unmetered network, room on the
     * disk). Returns true when a download is running or was started.
     */
    suspend fun ensureDownloadStarted(languageTag: String): Boolean {
        if (downloading) return true
        if (!ParakeetCatalog.supports(languageTag) || !supportedHere() || isInstalled()) return false
        val missing = files.filterNot(::installed)
        if (!onUnmeteredNetwork()) {
            PlatformLogger.i(TAG, "Parakeet files missing; waiting for an unmetered network")
            return false
        }
        val need = missing.sumOf { it.bytes }
        if (freeBytes() < need + FREE_SPACE_MARGIN) {
            PlatformLogger.w(TAG, "Parakeet files need ${need / 1_000_000} MB; only ${freeBytes() / 1_000_000} MB free")
            return false
        }
        downloading = true
        scope.launch {
            try {
                IosStatusPresence.downloadStarted(DISPLAY_NAME)
                for (file in missing) download(file)
                PlatformLogger.i(TAG, "Parakeet files installed")
                IosStatusPresence.downloadFinished(DISPLAY_NAME, installed = true)
            } catch (t: Throwable) {
                PlatformLogger.w(TAG, "Parakeet download failed: ${t.message}")
                IosStatusPresence.downloadFinished(DISPLAY_NAME, installed = false)
            } finally {
                downloading = false
            }
        }
        return true
    }

    private suspend fun download(file: ParakeetCatalog.File) {
        val bridge = ModelDownloadRegistry.bridge
        if (bridge == null) {
            // No Swift background session: the LiteRT installer's foreground download (verified the same way).
            IosLiteRtModelInstaller(directory).install(
                com.fersaiyan.cyanbridge.shared.litert.LiteRtModelFile(
                    kind = com.fersaiyan.cyanbridge.shared.litert.LiteRtModelKind.WESPEAKER, // unused by the installer
                    modelId = file.localName, path = file.path, url = file.url, sha256 = file.sha256, bytes = file.bytes,
                    inputs = emptyList(), outputs = emptyList(), embeddingVariant = null, ios = null, iosSupportFile = false,
                ),
            ).let { path -> NSFileManager.defaultManager.moveItemAtPath(path, pathOf(file), null) }
            check(installed(file)) { "${file.localName} was not saved" }
            return
        }
        val id = ID_PREFIX + file.localName
        val done = CompletableDeferred<Boolean>()
        withContext(Dispatchers.Main) {
            waiting[id] = done
            NSFileManager.defaultManager.removeItemAtPath(partPath(file), null)
            check(bridge.start(id, file.url, "", partPath(file))) { "the download of ${file.localName} did not start" }
        }
        check(done.await()) { "the download of ${file.localName} failed" }
    }

    private fun partPath(file: ParakeetCatalog.File) = pathOf(file) + ".part"

    /** Background-session downloads with a Parakeet id (forwarded by IosLocalModels' listener). */
    fun handles(modelId: String): Boolean = modelId.startsWith(ID_PREFIX)

    val downloadListener = object : ModelDownloadListener {
        override fun onProgress(modelId: String, received: Long, expected: Long) {
            val percent = if (expected > 0) (received * 100 / expected).toInt().coerceIn(0, 100) else null
            IosStatusPresence.downloadProgress(DISPLAY_NAME, percent)
        }

        override fun onFinished(modelId: String, httpStatus: Int, errorMessage: String, saved: Boolean, interrupted: Boolean) {
            val file = files.firstOrNull { ID_PREFIX + it.localName == modelId }
            val waiter = waiting.remove(modelId)
            if (file == null || !saved || httpStatus !in 200..299 || errorMessage.isNotEmpty()) {
                PlatformLogger.w(TAG, "Parakeet download $modelId ended: HTTP $httpStatus saved=$saved interrupted=$interrupted $errorMessage")
                waiter?.complete(false)
                return
            }
            // A finished download is installed even when the app was relaunched for it (no waiter): check, then move.
            IosStatusPresence.downloadVerifying(DISPLAY_NAME)
            scope.launch {
                val ok = runCatching {
                    val part = partPath(file)
                    check(IosLiteRtModelInstaller.sizeOf(part) == file.bytes) { "${file.localName}: wrong size" }
                    check(IosLiteRtModelInstaller.sha256Hex(part) == file.sha256) { "${file.localName}: SHA-256 does not match" }
                    NSFileManager.defaultManager.removeItemAtPath(pathOf(file), null)
                    check(NSFileManager.defaultManager.moveItemAtPath(part, pathOf(file), null)) { "could not save ${file.localName}" }
                }.onFailure {
                    PlatformLogger.w(TAG, "Parakeet file not installed: ${it.message}")
                    NSFileManager.defaultManager.removeItemAtPath(partPath(file), null)
                }.isSuccess
                waiter?.complete(ok)
                if (waiter == null && ok && isInstalled()) IosStatusPresence.downloadFinished(DISPLAY_NAME, installed = true)
            }
        }
    }

    /**
     * Opens the installed files. Throws when they cannot run here; an open that kills the app (memory) is remembered and
     * Parakeet is not used again in this app build.
     */
    suspend fun open(): ParakeetPipelineHandle {
        val bridge = LiteRtModelRegistry.bridge ?: error("the iOS host did not register LiteRtModelBridge")
        check(isInstalled()) { "Parakeet files are not installed" }
        val vocab = ParakeetCatalog.parseVocab(Res.readBytes(ParakeetCatalog.VOCAB_RESOURCE).decodeToString())
        prefs.putString(KEY_OPENING_BUILD, buildMarker())
        try {
            val encoderHandle = bridge.openCpu(pathOf(ParakeetCatalog.CPU_ENCODER), ENCODER_THREADS)
            check(encoderHandle > 0) { bridge.lastError() ?: "LiteRT could not open the Parakeet encoder" }
            val decoderHandle = bridge.openCpu(pathOf(ParakeetCatalog.DECODER), DECODER_THREADS)
            if (decoderHandle <= 0) {
                bridge.close(encoderHandle)
                error(bridge.lastError() ?: "LiteRT could not open the Parakeet decoder")
            }
            val handle = ParakeetPipelineHandle(bridge, encoderHandle, decoderHandle, vocab)
            try {
                ParakeetPipeline.probe(handle.encoder)
            } catch (t: Throwable) {
                handle.close()
                throw t
            }
            return handle
        } finally {
            prefs.remove(KEY_OPENING_BUILD)
        }
    }

    /** Called once at launch: an open that never finished last time killed the app. */
    fun checkLastOpen() {
        val opening = prefs.getString(KEY_OPENING_BUILD, "")
        if (opening.isNotEmpty()) {
            PlatformLogger.w(TAG, "The Parakeet encoder did not finish opening last time; not using it in this build")
            prefs.putString(KEY_BROKEN_BUILD, opening)
            prefs.remove(KEY_OPENING_BUILD)
        }
    }

    private fun buildMarker(): String {
        val info = platform.Foundation.NSBundle.mainBundle.infoDictionary
        return "${info?.get("CFBundleShortVersionString")}-${info?.get("CFBundleVersion")}"
    }

    private fun freeBytes(): Long =
        (NSFileManager.defaultManager.attributesOfFileSystemForPath(directory, null)?.get(NSFileSystemFreeSize) as? NSNumber)
            ?.longLongValue ?: 0L

    /** Wi-Fi or Ethernet, not a cellular / personal-hotspot ("expensive") path; false when offline. */
    private suspend fun onUnmeteredNetwork(): Boolean = suspendCancellableCoroutine { continuation ->
        val monitor = nw_path_monitor_create()
        nw_path_monitor_set_queue(monitor, dispatch_get_main_queue())
        nw_path_monitor_set_update_handler(monitor) { path ->
            if (continuation.isActive) {
                continuation.resume(nw_path_get_status(path) == nw_path_status_satisfied && !nw_path_is_expensive(path))
            }
            nw_path_monitor_cancel(monitor)
        }
        nw_path_monitor_start(monitor)
        continuation.invokeOnCancellation { nw_path_monitor_cancel(monitor) }
    }

    private const val KEY_OPENING_BUILD = "opening_build"
    private const val KEY_BROKEN_BUILD = "broken_build"
}

/** An opened Parakeet: the encoder and split decoder handles of the Swift bridge, with the shared [ParakeetPipeline]. */
@OptIn(ExperimentalForeignApi::class)
internal class ParakeetPipelineHandle(
    private val bridge: LiteRtModelBridge,
    private val encoderHandle: Long,
    private val decoderHandle: Long,
    vocab: List<String>,
) : AutoCloseable {
    val encoder = ParakeetEncoder { mel ->
        val out = bridge.run(encoderHandle, mel.toFloatNSData()) ?: error(bridge.lastError() ?: "Parakeet encoder failed")
        out.first().toFloatArray()
    }

    private val decoder = BridgeDecoder(bridge, decoderHandle)
    val pipeline = ParakeetPipeline(encoder, decoder, vocab)

    override fun close() {
        bridge.close(encoderHandle)
        bridge.close(decoderHandle)
    }

    /** The decoder file's enc_proj / pred / joint signatures, inputs and outputs matched by name (as Android). */
    private class BridgeDecoder(private val bridge: LiteRtModelBridge, private val handle: Long) : ParakeetDecoding.TdtDecoder {
        private inner class Signature(key: String) {
            val index = bridge.signatureIndex(handle, key).also { check(it >= 0) { "Parakeet decoder has no '$key' signature" } }
            val inputs: List<String> = bridge.signatureInputNames(handle, index) ?: error(bridge.lastError() ?: "no inputs of $key")
            val outputs: List<String> = bridge.signatureOutputNames(handle, index) ?: error(bridge.lastError() ?: "no outputs of $key")

            fun run(values: Map<String, NSData>): Map<String, NSData> {
                val args = inputs.map { name -> values[name] ?: error("Parakeet decoder input '$name' is not known") }
                val out = bridge.runSignature(handle, index, args) ?: error(bridge.lastError() ?: "Parakeet decoder failed")
                return outputs.zip(out).toMap()
            }
        }

        private val encProj = Signature("enc_proj")
        private val pred = Signature("pred")
        private val joint = Signature("joint")
        private var enc = FloatArray(0)
        private val frame = FloatArray(ParakeetDecoding.PRED)

        override fun start(encoder: FloatArray) {
            enc = encProj.run(mapOf("encoder" to encoder.toFloatNSData())).getValue("enc").toFloatArray()
        }

        override fun predict(token: Int, h: FloatArray, c: FloatArray): ParakeetDecoding.Prediction {
            val out = pred.run(mapOf("token" to intData(token), "h" to h.toFloatNSData(), "c" to c.toFloatNSData()))
            return ParakeetDecoding.Prediction(
                out.getValue("pred").toFloatArray(), out.getValue("h_out").toFloatArray(), out.getValue("c_out").toFloatArray(),
            )
        }

        override fun joint(frame: Int, pred: FloatArray): FloatArray {
            enc.copyInto(this.frame, 0, frame * ParakeetDecoding.PRED, (frame + 1) * ParakeetDecoding.PRED)
            return joint.run(mapOf("enc_t" to this.frame.toFloatNSData(), "pred" to pred.toFloatNSData())).getValue("logits").toFloatArray()
        }

        @OptIn(kotlinx.cinterop.BetaInteropApi::class)
        private fun intData(value: Int): NSData {
            val bytes = intArrayOf(value)
            return bytes.usePinned { pinned -> NSData.create(bytes = pinned.addressOf(0), length = 4u) }
        }
    }
}
