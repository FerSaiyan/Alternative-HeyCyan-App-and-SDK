package com.fersaiyan.cyanbridge.shared.platform

import com.fersaiyan.cyanbridge.shared.persistence.MediaRecordEntity
import kotlinx.cinterop.ExperimentalForeignApi
import platform.Foundation.NSFileManager

/** The Photo button of glasses whose photo comes straight to the phone (Meta, Mentra Live). */
internal object IosGlassesPhotoSaver {
    /** Puts [jpeg] in the app's gallery and, when allowed, in Photos. False when it could not be stored. */
    @OptIn(ExperimentalForeignApi::class)
    suspend fun save(jpeg: ByteArray, family: String): Boolean {
        val now = platformCurrentTimeMillis()
        val directory = PlatformFilePaths.dataDirectory() + "/CyanBridgeMedia"
        NSFileManager.defaultManager.createDirectoryAtPath(directory, withIntermediateDirectories = true, attributes = null, error = null)
        val name = "${family}_$now.jpg"
        val path = "$directory/$name"
        if (!IosMediaPlatform.writeFile(path, jpeg)) return false
        CyanBridgeServices.mediaRecordRepository.insert(
            MediaRecordEntity(
                id = "${family.lowercase()}|$name",
                filename = name,
                mimeType = "image/jpeg",
                filePath = path,
                downloadedAt = now,
                fileSize = jpeg.size.toLong(),
                source = "glasses-ios",
            ),
        )
        IosMediaPlatform.saveToPhotoLibrary(path, isVideo = false)
        return true
    }
}
