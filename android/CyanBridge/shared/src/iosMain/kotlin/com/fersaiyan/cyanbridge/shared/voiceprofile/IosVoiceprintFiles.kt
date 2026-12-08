package com.fersaiyan.cyanbridge.shared.voiceprofile

import com.fersaiyan.cyanbridge.ai.speaker.VoiceprintFiles
import com.fersaiyan.cyanbridge.shared.platform.toKotlinBytes
import com.fersaiyan.cyanbridge.shared.platform.toNSData
import kotlinx.cinterop.ExperimentalForeignApi
import platform.Foundation.NSApplicationSupportDirectory
import platform.Foundation.NSData
import platform.Foundation.NSDataWritingAtomic
import platform.Foundation.NSDataWritingFileProtectionCompleteUntilFirstUserAuthentication
import platform.Foundation.NSFileManager
import platform.Foundation.NSFileProtectionCompleteUntilFirstUserAuthentication
import platform.Foundation.NSFileProtectionKey
import platform.Foundation.NSSearchPathForDirectoriesInDomains
import platform.Foundation.NSURL
import platform.Foundation.NSURLIsExcludedFromBackupKey
import platform.Foundation.NSUserDomainMask
import platform.Foundation.dataWithContentsOfFile
import platform.Foundation.writeToFile

/**
 * The voiceprint directory on iOS: Application Support/voiceprint, excluded from iCloud and Finder/iTunes backups
 * (NSURLIsExcludedFromBackupKey on the directory covers everything in it) and encrypted with the device passcode until
 * the first unlock after a restart (glasses questions can arrive while the phone is locked). Nothing in it is synced.
 */
@OptIn(ExperimentalForeignApi::class)
internal class IosVoiceprintFiles(private val root: String = defaultRoot()) : VoiceprintFiles {
    private val manager get() = NSFileManager.defaultManager

    private fun full(path: String) = if (path.isEmpty()) root else "$root/$path"

    private fun ensureDir(dir: String) {
        manager.createDirectoryAtPath(
            dir, withIntermediateDirectories = true,
            attributes = mapOf<Any?, Any?>(NSFileProtectionKey to NSFileProtectionCompleteUntilFirstUserAuthentication),
            error = null,
        )
        if (dir == root) excludeFromBackup(root)
    }

    override fun read(path: String): ByteArray? = NSData.dataWithContentsOfFile(full(path))?.toKotlinBytes()

    override fun writeAtomically(path: String, bytes: ByteArray) {
        val target = full(path)
        ensureDir(root)
        ensureDir(target.substringBeforeLast('/'))
        val ok = bytes.toNSData().writeToFile(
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

    override fun rename(from: String, to: String): Boolean {
        val target = full(to)
        ensureDir(target.substringBeforeLast('/'))
        manager.removeItemAtPath(target, error = null)
        return manager.moveItemAtPath(full(from), toPath = target, error = null)
    }

    override fun list(dir: String): List<String> =
        manager.contentsOfDirectoryAtPath(full(dir), error = null)?.mapNotNull { it as? String }.orEmpty()

    override fun deleteTree(dir: String) {
        manager.removeItemAtPath(full(dir), error = null)
    }

    companion object {
        fun defaultRoot(): String {
            val base = NSSearchPathForDirectoriesInDomains(NSApplicationSupportDirectory, NSUserDomainMask, true).first() as String
            return "$base/voiceprint"
        }

        fun excludeFromBackup(path: String) {
            NSURL.fileURLWithPath(path).setResourceValue(true, forKey = NSURLIsExcludedFromBackupKey, error = null)
        }
    }
}
