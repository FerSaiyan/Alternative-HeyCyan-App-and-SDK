package com.fersaiyan.cyanbridge.plugins.walkingaid

import android.content.Context
import android.util.Log
import com.fersaiyan.cyanbridge.localmodels.engine.NpuArtifactDownloader
import com.fersaiyan.cyanbridge.localmodels.engine.NpuArtifacts
import com.fersaiyan.cyanbridge.plugins.walkingaid.ocr.OcrModelStore
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

data class WalkingAidModelDownloadProgress(
    val downloadedBytes: Long,
    val totalBytes: Long,
) {
    val percent: Int
        get() = if (totalBytes <= 0L) 0 else ((downloadedBytes * 100L) / totalBytes).toInt().coerceIn(0, 100)
}

object WalkingAidModelInstaller {
    private val client = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(5, TimeUnit.MINUTES)
        .build()

    fun installedFile(context: Context, entry: WalkingAidModelCatalogEntry): File =
        File(context.filesDir, entry.expectedFilename)

    fun isInstalled(context: Context, entry: WalkingAidModelCatalogEntry): Boolean =
        installedFile(context, entry).let { it.exists() && it.length() >= 1024L }

    suspend fun install(
        context: Context,
        entry: WalkingAidModelCatalogEntry,
        onProgress: (WalkingAidModelDownloadProgress) -> Unit,
    ) {
        // Models listed in the HF manifest: pick the newest files for this phone now, all pinned to one commit.
        val plan = builtInRelease(entry.id)?.let { WalkingAidRemoteModels.plan(context, entry.id, it) }
        val sourceUrl = plan?.release?.fallbackUrl ?: entry.sourceUrl
        val expectedBytes = plan?.release?.fallback?.bytes ?: entry.sizeBytes
        val expectedSha256 = plan?.release?.fallback?.sha256 ?: entry.sha256
        val target = installedFile(context, entry)
        val partial = File(target.parentFile, "${target.name}.part")
        val requiredBytes = expectedBytes + 250L * 1024L * 1024L
        check(context.filesDir.usableSpace >= requiredBytes) { "Not enough free storage for ${entry.displayName}" }
        partial.delete()

        client.newCall(Request.Builder().url(sourceUrl).build()).execute().use { response ->
            check(response.isSuccessful) { "Download failed: HTTP ${response.code}" }
            val body = requireNotNull(response.body) { "Download failed: empty response" }
            val totalBytes = body.contentLength().takeIf { it > 0L } ?: expectedBytes
            body.byteStream().use { input ->
                FileOutputStream(partial).use { output ->
                    val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                    var downloadedBytes = 0L
                    while (true) {
                        val count = input.read(buffer)
                        if (count <= 0) break
                        output.write(buffer, 0, count)
                        downloadedBytes += count
                        onProgress(WalkingAidModelDownloadProgress(downloadedBytes, totalBytes))
                    }
                    output.flush()
                    check(downloadedBytes >= 1024L) { "Downloaded model is incomplete" }
                    if (body.contentLength() > 0L) {
                        check(downloadedBytes == body.contentLength()) { "Downloaded model is incomplete" }
                    }
                }
            }
        }

        try {
            verify(partial, expectedSha256, expectedBytes, entry.displayName)
        } catch (error: IllegalStateException) {
            partial.delete()
            throw error
        }
        // Recorded before the file appears: the detector never runs a build that does not belong to its weights.
        plan?.let {
            WalkingAidInstallRecords.write(context, WalkingAidInstallRecords.Record(
                modelId = entry.id, revision = it.release.revision, source = it.release.source, fallback = it.release.fallback,
                localName = entry.expectedFilename, npu = it.npu, installedAtMs = System.currentTimeMillis(),
            ))
        }

        if (target.exists()) target.delete()
        check(partial.renameTo(target)) { "Could not install ${entry.displayName}" }
        installNpuCompanion(context, entry) { percent -> onProgress(WalkingAidModelDownloadProgress(percent.toLong(), 100L)) }
        installGpuCompanion(context, entry)
        if (WalkingAidModelCatalog.detectors.any { it.id == entry.id }) {
            installReader(context) { percent -> onProgress(WalkingAidModelDownloadProgress(percent.toLong(), 100L)) }
        }
    }

    /**
     * The NPU build of [entry] for this phone (`<detector stem>_<Vendor>_<SoC>.tflite`, which LiteRtVisionBackend
     * picks with the NPU backend), plus the NPU runtime. Not fatal: Walking Aid falls back to the GPU/CPU model.
     */
    fun installNpuCompanion(
        context: Context,
        entry: WalkingAidModelCatalogEntry,
        onProgress: (Int) -> Unit = {},
    ): Boolean {
        val artifact = npuArtifact(context, entry) ?: return false
        return runCatching {
            NpuArtifactDownloader.install(context, artifact, File(context.filesDir, artifact.localName), onProgress = onProgress)
        }.onFailure { Log.w(TAG, "NPU build of ${entry.displayName} not installed: ${it.message}") }.isSuccess
    }

    /**
     * The GPU build of [entry] ([WalkingAidModelCatalog.gpuCompanions]: float graph, fp16 weights), which LiteRtVisionBackend
     * uses on the GPU. Not fatal: without it Walking Aid stays on the NPU/CPU.
     */
    suspend fun installGpuCompanion(context: Context, entry: WalkingAidModelCatalogEntry): Boolean {
        val companion = WalkingAidModelCatalog.gpuCompanions[entry.id] ?: return false
        if (isInstalled(context, companion)) return true
        return runCatching { install(context, companion) {} }
            .onFailure { Log.w(TAG, "GPU build of ${entry.displayName} not installed: ${it.message}") }.isSuccess
    }

    /**
     * Which processors [entry] can run on with the files on this phone, fastest first (NPU, GPU, CPU). Walking Aid tries
     * them in that order and falls back down the list.
     */
    fun installedBuilds(context: Context, entry: WalkingAidModelCatalogEntry): List<String> = buildList {
        val npu = npuArtifact(context, entry)
        if (npu != null && File(context.filesDir, npu.localName).let { it.isFile && it.length() == npu.bytes }) add("NPU")
        if (WalkingAidModelCatalog.gpuCompanions[entry.id]?.let { isInstalled(context, it) } == true) add("GPU")
        // The depth and YOLOX files are themselves the GPU builds (float graph, fp16 weights).
        if (entry.id in SELF_GPU && isInstalled(context, entry)) add("GPU")
        if (isInstalled(context, entry)) add("CPU")
    }

    /** Whether this phone has an NPU build of [entry] (Walking Aid settings offer the NPU only then). */
    fun hasNpuBuild(context: Context, entry: WalkingAidModelCatalogEntry): Boolean =
        runCatching { npuArtifact(context, entry) != null }.getOrDefault(false)

    /** The installed GPU build of the detector file [detector], if any (the YOLOX files are their own GPU build). */
    fun gpuCompanionFile(context: Context, detector: File): File? =
        if (WalkingAidYoloxModels.isDetectorFile(detector.name) || detector.name == WalkingAidYoloxModels.ORIGINAL_TEST_FILE) detector.takeIf { it.isFile && it.length() >= 1024L }
        else WalkingAidModelCatalog.entries.firstOrNull { installedFile(context, it).name == detector.name }
            ?.let { WalkingAidModelCatalog.gpuCompanions[it.id] }
            ?.takeIf { isInstalled(context, it) }
            ?.let { installedFile(context, it) }

    /**
     * The detector Walking Aid runs: YOLOX when its file is installed, else YOLO11n (installs from 2.5.1 and older keep
     * it; nothing switches them over silently), else null. LiteRtVisionBackend picks the file the same way.
     */
    fun activeDetector(context: Context): WalkingAidModelCatalogEntry? =
        WalkingAidModelCatalog.detectors.firstOrNull { isInstalled(context, it) }

    /**
     * For detectors installed before their NPU/GPU builds existed (2.5.x and older): fetch them in the background,
     * plus the ride/bus reader models that go with the detector.
     */
    suspend fun ensureNpuCompanions(context: Context) {
        val installed = WalkingAidModelCatalog.entries.filter { isInstalled(context, it) }
        installed.forEach { installNpuCompanion(context, it) }
        installed.forEach { installGpuCompanion(context, it) }
        installReader(context)
    }

    /** The sign and plate reader (PP-OCRv6, CPU + this phone's NPU builds) Walking Aid reads bus signs and ride plates with. */
    private fun installReader(context: Context, onProgress: (Int) -> Unit = {}) {
        if (activeDetector(context) == null) return
        runCatching { OcrModelStore.install(context, onProgress) }
            .onFailure { Log.w(TAG, "Reader models not installed: ${it.message}") }
    }

    private const val TAG = "WalkingAidModelInstaller"

    /** Built-in releases of the entries whose files come from the HF manifest at download time. */
    private fun builtInRelease(entryId: String): WalkingAidRemoteModels.Release? = when (entryId) {
        WalkingAidModelCatalog.YOLOX_ID -> WalkingAidYoloxModels.builtInRelease()
        else -> null
    }

    /** Size first (cheap), then SHA-256: a file that does not match what was asked for is never installed. */
    internal fun verify(file: File, expectedSha256: String, bytes: Long, name: String) {
        check(file.length() == bytes) { "Downloaded $name has unexpected size ${file.length()} (expected $bytes)" }
        check(sha256(file).equals(expectedSha256, ignoreCase = true)) { "Downloaded $name failed SHA-256 verification" }
    }

    /** Walking Aid catalog entry -> its per-SoC NPU builds (generated list). */
    private val NPU_MODELS = mapOf(WalkingAidModelCatalog.YOLO11N_ID to NpuArtifacts.Model.YOLO11N)

    /** Entries whose CPU file is also the GPU build. */
    private val SELF_GPU = setOf(WalkingAidModelCatalog.DEPTH_ID, WalkingAidModelCatalog.YOLOX_ID)

    /**
     * This phone's NPU build of [entry] (YOLO11n from the generated list, depth from [WalkingAidDepthModels], YOLOX from
     * [WalkingAidYoloxModels]).
     */
    private fun npuArtifact(context: Context, entry: WalkingAidModelCatalogEntry): NpuArtifacts.Artifact? = when {
        entry.id == WalkingAidModelCatalog.DEPTH_ID -> WalkingAidDepthModels.npuArtifact(context)
        entry.id == WalkingAidModelCatalog.YOLOX_ID -> WalkingAidYoloxModels.npuArtifact(context)
        else -> NPU_MODELS[entry.id]?.let { NpuArtifacts.forDevice(context, it) }
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().buffered().use { input ->
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            while (true) {
                val count = input.read(buffer)
                if (count <= 0) break
                digest.update(buffer, 0, count)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}
