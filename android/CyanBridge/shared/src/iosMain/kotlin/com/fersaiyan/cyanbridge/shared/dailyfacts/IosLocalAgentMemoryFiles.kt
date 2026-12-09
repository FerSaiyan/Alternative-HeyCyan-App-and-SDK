package com.fersaiyan.cyanbridge.shared.dailyfacts

import com.fersaiyan.cyanbridge.shared.platform.PlatformFilePaths
import com.fersaiyan.cyanbridge.shared.platform.toKotlinBytes
import com.fersaiyan.cyanbridge.shared.platform.toNSData
import kotlinx.cinterop.ExperimentalForeignApi
import platform.Foundation.NSData
import platform.Foundation.NSDataWritingAtomic
import platform.Foundation.NSDataWritingFileProtectionCompleteUntilFirstUserAuthentication
import platform.Foundation.NSFileManager
import platform.Foundation.NSFileProtectionCompleteUntilFirstUserAuthentication
import platform.Foundation.NSFileProtectionKey
import platform.Foundation.dataWithContentsOfFile
import platform.Foundation.writeToFile

/**
 * The local agent memory folder on iOS: Documents/local_agent_memory, laid out like Android's
 * filesDir/local_agent_memory ([LocalAgentMemoryLayout]). It stays in the device backup and is exported in the app's
 * data backup; files are readable after the first unlock, so glasses questions can use them while the phone is locked.
 */
@OptIn(ExperimentalForeignApi::class)
internal class IosLocalAgentMemoryFiles(
    private val root: String = defaultRoot(),
) : LocalAgentMemoryFiles {
    private val manager get() = NSFileManager.defaultManager

    private fun full(path: String): String {
        val relative = path.trim().trimStart('/')
        require(relative.split('/').none { it == ".." }) { "Path leaves the memory folder: $path" }
        return if (relative.isEmpty()) root else "$root/$relative"
    }

    private fun ensureDirectory(directory: String) {
        manager.createDirectoryAtPath(
            directory,
            withIntermediateDirectories = true,
            attributes = mapOf<Any?, Any?>(NSFileProtectionKey to NSFileProtectionCompleteUntilFirstUserAuthentication),
            error = null,
        )
    }

    override fun read(path: String): String =
        NSData.dataWithContentsOfFile(full(path))?.toKotlinBytes()?.decodeToString() ?: ""

    override fun write(path: String, text: String) {
        val target = full(path)
        ensureDirectory(target.substringBeforeLast('/'))
        val ok = text.encodeToByteArray().toNSData().writeToFile(
            target,
            options = NSDataWritingAtomic or NSDataWritingFileProtectionCompleteUntilFirstUserAuthentication,
            error = null,
        )
        check(ok) { "Could not write ${path.substringAfterLast('/')}" }
    }

    override fun exists(path: String): Boolean = manager.fileExistsAtPath(full(path))

    override fun delete(path: String) {
        manager.removeItemAtPath(full(path), error = null)
    }

    override fun list(directory: String): List<String> =
        manager.contentsOfDirectoryAtPath(full(directory), error = null)?.mapNotNull { it as? String }.orEmpty()

    companion object {
        fun defaultRoot(): String = PlatformFilePaths.dataDirectory() + "/" + LocalAgentMemoryLayout.ROOT_DIRECTORY
    }
}
