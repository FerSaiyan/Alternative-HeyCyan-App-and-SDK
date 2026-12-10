package com.fersaiyan.cyanbridge.shared.platform

import com.fersaiyan.cyanbridge.shared.devices.memomind.webplugin.RawInflater
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.UByteVar
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.usePinned
import platform.zlib.MAX_WBITS
import platform.zlib.Z_FINISH
import platform.zlib.Z_OK
import platform.zlib.Z_STREAM_END
import platform.zlib.inflate
import platform.zlib.inflateEnd
import platform.zlib.inflateInit2
import platform.zlib.z_stream

/**
 * Raw DEFLATE (ZIP method 8) through the system zlib, for backups written by Android's ZipOutputStream.
 * Fails rather than produce more or fewer than [expectedSize] bytes (the output buffer is exactly that size).
 */
@OptIn(ExperimentalForeignApi::class)
object IosZlibInflater : RawInflater {
    override fun inflate(compressed: ByteArray, expectedSize: Int): ByteArray {
        require(expectedSize >= 0) { "Invalid entry size" }
        if (compressed.isEmpty()) {
            if (expectedSize == 0) return ByteArray(0)
            error("Corrupt compressed entry")
        }
        val output = ByteArray(expectedSize)
        // zlib needs a writable byte even for an empty entry (the stream still has its end marker to consume).
        val buffer = if (expectedSize == 0) ByteArray(1) else output
        memScoped {
            val stream = alloc<z_stream>()
            stream.zalloc = null
            stream.zfree = null
            stream.opaque = null
            stream.avail_in = 0u
            stream.next_in = null
            // Negative window bits: a raw stream without the zlib header, as ZIP stores it.
            check(inflateInit2(stream.ptr, -MAX_WBITS) == Z_OK) { "zlib could not start" }
            try {
                val result = compressed.usePinned { input ->
                    buffer.usePinned { out ->
                        stream.next_in = input.addressOf(0).reinterpret<UByteVar>()
                        stream.avail_in = compressed.size.toUInt()
                        stream.next_out = out.addressOf(0).reinterpret<UByteVar>()
                        stream.avail_out = buffer.size.toUInt()
                        inflate(stream.ptr, Z_FINISH)
                    }
                }
                check(result == Z_STREAM_END) { "Corrupt compressed entry (zlib $result)" }
                check(stream.total_out.toLong() == expectedSize.toLong()) { "Compressed entry has the wrong size" }
            } finally {
                inflateEnd(stream.ptr)
            }
        }
        return output
    }
}
