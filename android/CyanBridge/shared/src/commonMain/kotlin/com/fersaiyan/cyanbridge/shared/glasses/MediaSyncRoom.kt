package com.fersaiyan.cyanbridge.shared.glasses

/**
 * The free space a phone needs before it asks HeyCyan-protocol glasses for one more file. The glasses take a file off
 * their list once they sent it: one the phone then cannot store would not be offered again. Each file is stored twice
 * for a moment (the download and the gallery's copy).
 */
object MediaSyncRoom {
    private const val MB = 1024L * 1024L

    fun minimumFreeBytes(isVideo: Boolean): Long = if (isVideo) 300 * MB else 50 * MB

    /** [freeBytes]: null when the phone does not say; the sync then goes on. */
    fun isEnough(freeBytes: Long?, isVideo: Boolean): Boolean = freeBytes == null || freeBytes >= minimumFreeBytes(isVideo)
}
