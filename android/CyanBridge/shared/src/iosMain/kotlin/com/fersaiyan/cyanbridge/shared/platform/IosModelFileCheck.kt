package com.fersaiyan.cyanbridge.shared.platform

import com.fersaiyan.cyanbridge.localmodels.catalog.LocalModelCatalogEntry
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.UByteVar
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.usePinned
import platform.CoreCrypto.CC_SHA256_CTX
import platform.CoreCrypto.CC_SHA256_DIGEST_LENGTH
import platform.CoreCrypto.CC_SHA256_Final
import platform.CoreCrypto.CC_SHA256_Init
import platform.CoreCrypto.CC_SHA256_Update
import platform.Foundation.NSFileHandle
import platform.Foundation.NSFileManager
import platform.Foundation.NSFileSize
import platform.Foundation.NSNumber
import platform.Foundation.closeFile
import platform.Foundation.fileHandleForReadingAtPath
import platform.Foundation.readDataOfLength
import platform.posix.memcpy
import com.fersaiyan.cyanbridge.shared.generated.resources.*
import org.jetbrains.compose.resources.getString

/**
 * The checks Android's LocalModelDownloadManager runs on a finished download (2.6.0): the exact size for a
 * checksum-pinned file (cheap, first), the format's magic bytes, then the SHA-256 when the catalog pins one.
 */
@OptIn(ExperimentalForeignApi::class)
internal object IosModelFileCheck {
    /** Null when the file is fine, else the reason in the app language (the caller deletes it). */
    suspend fun problem(path: String, entry: LocalModelCatalogEntry): String? {
        val size = fileSize(path) ?: return getString(Res.string.i18n_ios_models_file_missing)
        if (!hasExpectedLength(size, entry)) {
            return getString(Res.string.i18n_ios_models_file_incomplete, entry.sizeBytes, size)
        }
        if (!formatMatches(path, size, entry.format)) {
            return getString(Res.string.i18n_ios_models_file_wrong_format, entry.format.toString())
        }
        val pinned = entry.sha256?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: return null
        val actual = sha256Hex(path) ?: return getString(Res.string.i18n_ios_models_file_unreadable)
        return if (actual == pinned) null else getString(Res.string.i18n_ios_models_file_checksum)
    }

    /** Catalog sizes are exact for checksum-pinned files (the others are approximate). */
    fun hasExpectedLength(size: Long, entry: LocalModelCatalogEntry): Boolean =
        entry.sha256.isNullOrBlank() || entry.sizeBytes <= 0L || size == entry.sizeBytes

    fun fileSize(path: String): Long? =
        (NSFileManager.defaultManager.attributesOfItemAtPath(path, null)?.get(NSFileSize) as? NSNumber)?.longLongValue

    private fun formatMatches(path: String, size: Long, format: String?): Boolean {
        val head = readHead(path, 64) ?: return false
        return when (format?.lowercase()) {
            "gguf" -> head.size >= 4 && head[0] == 'G'.code.toByte() && head[1] == 'G'.code.toByte() &&
                head[2] == 'U'.code.toByte() && head[3] == 'F'.code.toByte()
            // Android: larger than 1 MB and not a text/HTML error page.
            "litertlm", "task", "litert" -> size > 1_048_576L && !looksLikeText(head)
            else -> true
        }
    }

    private fun looksLikeText(head: ByteArray): Boolean {
        val text = head.decodeToString().trimStart().lowercase()
        return text.startsWith("<!doctype") || text.startsWith("<html") || text.startsWith("{") || text.startsWith("<?xml")
    }

    private fun readHead(path: String, count: Int): ByteArray? {
        val handle = NSFileHandle.fileHandleForReadingAtPath(path) ?: return null
        return try {
            handle.readDataOfLength(count.convert()).toKotlinBytes()
        } finally {
            handle.closeFile()
        }
    }

    /** Streams the file through CC_SHA256 in 4 MB chunks (multi-GB models must not be mapped or read whole). */
    fun sha256Hex(path: String): String? {
        val handle = NSFileHandle.fileHandleForReadingAtPath(path) ?: return null
        try {
            return memScoped {
                val ctx = alloc<CC_SHA256_CTX>()
                CC_SHA256_Init(ctx.ptr)
                while (true) {
                    val chunk = handle.readDataOfLength(CHUNK.convert())
                    val length = chunk.length.toInt()
                    if (length == 0) break
                    CC_SHA256_Update(ctx.ptr, chunk.bytes, length.convert())
                }
                val digest = UByteArray(CC_SHA256_DIGEST_LENGTH)
                digest.usePinned { out -> CC_SHA256_Final(out.addressOf(0), ctx.ptr) }
                digest.joinToString("") { it.toString(16).padStart(2, '0') }
            }
        } finally {
            handle.closeFile()
        }
    }

    private const val CHUNK = 4 * 1024 * 1024
}
