package com.fersaiyan.cyanbridge.shared.platform

import kotlinx.cinterop.ExperimentalForeignApi
import platform.Foundation.NSApplicationSupportDirectory
import platform.Foundation.NSFileManager
import platform.Foundation.NSSearchPathForDirectoriesInDomains
import platform.Foundation.NSURL
import platform.Foundation.NSURLIsExcludedFromBackupKey
import platform.Foundation.NSUserDomainMask

/**
 * Where LiteRT-LM keeps what it builds from a model on the first load: compiled programs and weight caches, about 1 GB
 * for Gemma 4 E2B (Android: LiteRtCacheFiles).
 *
 * It used to be Library/Caches, which iOS empties when storage runs low; the next load then built everything again.
 * Application Support is only emptied with the app. The folder is kept out of backups, and a deleted model takes its
 * files along ([deleteFor]).
 */
@OptIn(ExperimentalForeignApi::class)
internal class IosLiteRtLmCache(
    private val supportDirectory: String,
    private val oldDirectory: String,
) {
    private val files = NSFileManager.defaultManager
    private val directory = "$supportDirectory/litertlm-cache"

    /** The cache folder, created on first use; what an older version built is moved in, not built again. */
    fun directory(): String {
        if (files.fileExistsAtPath(oldDirectory)) {
            files.createDirectoryAtPath(supportDirectory, true, null, null)
            val moved = !files.fileExistsAtPath(directory) && files.moveItemAtPath(oldDirectory, directory, null)
            if (!moved) files.removeItemAtPath(oldDirectory, null)
            PlatformLogger.i(TAG, if (moved) "Model cache moved out of Library/Caches" else "Old model cache removed")
        }
        files.createDirectoryAtPath(directory, true, null, null)
        NSURL.fileURLWithPath(directory).setResourceValue(true, NSURLIsExcludedFromBackupKey, null)
        return directory
    }

    /**
     * Deletes what was built from [modelFileName] (LiteRT-LM starts every cache file with the model file's name), and
     * the whole folder when no LiteRT-LM model is left ([installedModels]).
     */
    fun deleteFor(modelFileName: String, installedModels: List<String>) {
        val folder = directory()
        if (installedModels.none { it != modelFileName && it.endsWith(".litertlm", ignoreCase = true) }) {
            files.removeItemAtPath(folder, null)
            return
        }
        files.contentsOfDirectoryAtPath(folder, null)
            ?.mapNotNull { it as? String }
            ?.filter { it.startsWith(modelFileName) }
            ?.forEach { files.removeItemAtPath("$folder/$it", null) }
    }

    companion object {
        private const val TAG = "IosLiteRtLmCache"

        val shared: IosLiteRtLmCache by lazy {
            val support = NSSearchPathForDirectoriesInDomains(NSApplicationSupportDirectory, NSUserDomainMask, true).first() as String
            IosLiteRtLmCache(support, PlatformFilePaths.cacheDirectory() + "/litertlm")
        }
    }
}
