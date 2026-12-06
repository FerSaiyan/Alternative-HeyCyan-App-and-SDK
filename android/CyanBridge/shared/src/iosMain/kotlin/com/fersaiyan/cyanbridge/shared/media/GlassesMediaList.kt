package com.fersaiyan.cyanbridge.shared.media

import com.fersaiyan.cyanbridge.shared.platform.IosMediaPlatform

/**
 * The glasses' `media.config` (one filename per line) as the iOS sync reads it, and which entry is
 * the photo the glasses saved last.
 */
internal object GlassesMediaList {
    /** Trimmed, non-empty, path-safe and distinct filenames, in the order the glasses list them. */
    fun parse(mediaConfig: String): List<String> =
        mediaConfig
            .lineSequence()
            .map(String::trim)
            .filter { it.isNotEmpty() }
            .mapNotNull(::safeFilename)
            .distinct()
            .toList()

    /**
     * The newest photo in [filenames]: the latest capture time in the name (Android picks the
     * full-resolution question photo the same way, GlassesMediaLibrary.parseTakenTimeMillisFromFilename),
     * then the greater name. Null when the list has no image.
     */
    fun newestImage(filenames: List<String>): String? =
        filenames
            .filter(IosMediaPlatform::isImage)
            .maxWithOrNull(compareBy<String> { captureTimeKey(it) ?: Long.MIN_VALUE }.thenBy { it })

    /**
     * The capture time at the start of a glasses filename (`yyyyMMddHHmmss` plus up to three
     * millisecond digits, e.g. `20260127095159018.jpg`) as a number that sorts like the time;
     * null when the name does not start with at least 14 digits.
     */
    fun captureTimeKey(filename: String): Long? {
        val digits = filename.takeWhile(Char::isDigit)
        if (digits.length < 14) return null
        val seconds = digits.substring(0, 14).toLongOrNull() ?: return null
        val millis = digits.substring(14).take(3).toIntOrNull() ?: 0
        return seconds * 1_000L + millis
    }

    private fun safeFilename(value: String): String? {
        if (value == "." || value == "..") return null
        if (value.contains('/') || value.contains('\\') || value.contains("..")) return null
        return value
    }
}
