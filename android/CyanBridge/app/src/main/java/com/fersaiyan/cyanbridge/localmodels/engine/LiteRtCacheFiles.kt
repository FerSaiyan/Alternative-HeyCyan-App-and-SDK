package com.fersaiyan.cyanbridge.localmodels.engine

import android.content.Context
import android.util.Log
import java.io.File

/**
 * Where LiteRT-LM writes its caches: the XNNPACK weight caches (CPU, and the CPU parts of a GPU load), the GPU program
 * and weight caches (OpenCL/Mali serialization) and the app's silent audio-priming clip.
 *
 * They used to live in cacheDir, which Android empties under storage pressure (`pm trim-caches`, "Clear cache"); the
 * next load then rebuilt them (10-41 s GPU loads, 1+ GB written). noBackupFilesDir is kept until the app's data is
 * cleared and is never backed up. The files are still only caches: [deleteFor] removes a deleted model's, [deleteAll]
 * runs from "Clear local data", and LiteRT-LM itself deletes a model's stale caches when its file changes.
 *
 * Every file LiteRT-LM writes there starts with the model file's name (`<model>.litertlm_<mtime>_<size><suffix>`,
 * `<model>.litertlm<module>_<id>_<n>.bin` for the GPU serialization), see LiteRT-LM's executor_settings_base.cc.
 */
object LiteRtCacheFiles {
    private const val TAG = "LiteRtCacheFiles"
    const val DIR_NAME = "litertlm_cache"

    /** Written once the old cacheDir copies were deleted (the move runs once per install). */
    internal const val MOVED_MARKER = ".moved_from_cache_dir"

    /** The silent clip the audio encoder is primed with (regenerated when missing). */
    const val AUDIO_PRIME_FILE = "litert_audio_prime.wav"

    /** The silent clip of the preparation speed probe (LiteRtLocalInferenceEngine.speedProbe). */
    const val SPEED_PROBE_AUDIO_FILE = "litert_speed_probe.wav"

    /** Extensions of the model files whose names prefix LiteRT-LM's cache files. */
    private val MODEL_EXTENSIONS = listOf(".litertlm", ".task", ".tflite")

    /** The cache directory, created on first use; the first call also deletes the old copies from cacheDir. */
    fun dir(context: Context): File {
        val dir = File(context.noBackupFilesDir, DIR_NAME)
        if (!dir.isDirectory) dir.mkdirs()
        val marker = File(dir, MOVED_MARKER)
        if (!marker.exists()) {
            val removed = removeOldCopies(context.cacheDir)
            runCatching { marker.createNewFile() }
            if (removed > 0) Log.i(TAG, "Deleted $removed LiteRT cache files from the old location (cache/)")
        }
        return dir
    }

    /** True for a file LiteRT-LM (or this app's LiteRT engine) wrote into its cache directory. */
    fun isCacheFile(name: String): Boolean = name == AUDIO_PRIME_FILE || name == SPEED_PROBE_AUDIO_FILE || modelPrefix(name) != null

    /** True when [name] is one of [modelFileName]'s cache files. */
    fun belongsTo(name: String, modelFileName: String): Boolean =
        modelPrefix(name) == modelFileName

    /**
     * What LiteRT-LM appends to the model file name: an optional module (`.vision_encoder`), then the file identifier
     * `_<mtime>_<size>` and a suffix, or (identifier unavailable) only a known suffix.
     */
    private val CACHE_TAIL = Regex(
        "^(\\.[a-z_]+)?(_\\d+_\\d+.*|\\.xnnpack_cache|_mldrift_program_cache\\.bin|_mldrift_weight_cache\\.bin|" +
            "\\.mldrift_program_cache\\.[a-z_]+\\.bin|\\.program_cache|\\.cache)$",
    )

    /** The model file name a cache file name starts with (`gemma.litertlm` for `gemma.litertlm_1_2.xnnpack_cache`). */
    internal fun modelPrefix(name: String): String? {
        for (ext in MODEL_EXTENSIONS) {
            var from = 0
            while (true) {
                val at = name.indexOf(ext, from)
                if (at <= 0) break
                val end = at + ext.length
                // The model file itself (nothing after the extension) and other files (`x.litertlm.part`) are not.
                if (end < name.length && CACHE_TAIL.matches(name.substring(end))) return name.substring(0, end)
                from = at + 1
            }
        }
        return null
    }

    /** Deletes the caches of the model file [modelFileName] (both locations). Returns how many files went. */
    fun deleteFor(context: Context, modelFileName: String): Int =
        listOf(File(context.noBackupFilesDir, DIR_NAME), context.cacheDir).sumOf { dir ->
            deleteMatching(dir) { belongsTo(it, modelFileName) }
        }

    /** Deletes every LiteRT cache file (both locations), e.g. for "Clear local data". */
    fun deleteAll(context: Context): Int =
        deleteMatching(File(context.noBackupFilesDir, DIR_NAME)) { it != MOVED_MARKER } +
            deleteMatching(context.cacheDir, ::isCacheFile)

    /**
     * Before a preparation: deletes cache files of model files not in [installedModelFileNames] (an old download, a
     * replaced version), and on Adreno without the weight-cache setting the GPU weight caches (~750 MB) a load would no
     * longer read. LiteRT-LM itself replaces a model's caches when the model file changes (DeleteStaleCaches).
     */
    fun removeObsolete(context: Context, installedModelFileNames: List<String>): Int {
        val dropWeights = GpuWeightCache.isAdreno && !GpuWeightCache.adrenoCacheOn(context)
        return deleteMatching(File(context.noBackupFilesDir, DIR_NAME)) { name ->
            val model = modelPrefix(name) ?: return@deleteMatching false
            model !in installedModelFileNames || (dropWeights && name.endsWith("_mldrift_weight_cache.bin"))
        }.also { if (it > 0) Log.i(TAG, "Deleted $it obsolete LiteRT cache files") }
    }

    /** The app's own LiteRT cache files left in [cacheDir] (top-level files only; nothing else is touched). */
    internal fun removeOldCopies(cacheDir: File): Int = deleteMatching(cacheDir, ::isCacheFile)

    private fun deleteMatching(dir: File, match: (String) -> Boolean): Int =
        dir.listFiles().orEmpty().count { it.isFile && match(it.name) && it.delete() }
}
