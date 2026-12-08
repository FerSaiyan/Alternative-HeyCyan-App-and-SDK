package com.fersaiyan.cyanbridge.shared.glasses

/** What HeyCyan glasses report they are busy with when they refuse a transfer (`errorCode 0` + `workTypeIng`). */
enum class GlassesBusyWork(val text: String) {
    CAMERA("The glasses are using the camera."),
    VIDEO_RECORDING("The glasses are recording a video."),
    OTA("The glasses are updating their firmware."),
    AI_CONVERSATION("The glasses are in an AI conversation."),
    AUDIO_RECORDING("The glasses are recording audio."),
}

/**
 * Checks around a HeyCyan media sync, matching the official HeyCyan app (1.0.182, read 2026-12-08):
 * - it asks the pending media count (`02 04`) first and offers no import when photos + videos + recordings is 0;
 * - a transfer-mode reply `dataType 1, errorCode 0` means "busy" (byte 10 = current work): it says so and stops;
 * - the glasses' Wi-Fi server waits up to 5 s for its media index (`/mnt/UDISK/media.config`) and, when the file is
 *   missing or not writable, closes the connection without a response (newer Wi-Fi images answer HTTP 500). That is
 *   the glasses' state, on Wi-Fi Direct and hotspot alike, so the hotspot fallback cannot help; taking one photo
 *   recreates the file.
 */
object HeyCyanSyncChecks {
    const val NOTHING_NEW = "Nothing new on your glasses: every photo, video and recording is already synced."

    const val MEDIA_INDEX_HINT = "The glasses' media list isn't available. Take one photo with the glasses, or restart " +
        "them, then sync again."

    /**
     * The work that makes the glasses refuse a transfer, or null. `workTypeIng 4` ("already in transfer mode", e.g. a
     * session left open by a failed attempt) is not busy: the sync goes on as before. Unknown codes go on too.
     */
    fun busyWork(dataType: Int, errorCode: Int, workTypeIng: Int): GlassesBusyWork? {
        if (dataType != 1 || errorCode != 0) return null
        return when (workTypeIng) {
            1, 6 -> GlassesBusyWork.CAMERA
            2 -> GlassesBusyWork.VIDEO_RECORDING
            5 -> GlassesBusyWork.OTA
            7 -> GlassesBusyWork.AI_CONVERSATION
            8 -> GlassesBusyWork.AUDIO_RECORDING
            else -> null
        }
    }

    fun busyMessage(work: GlassesBusyWork): String = "${work.text} Wait until it finishes, then sync again."

    /** The media count reply (`02 04`, dataType 4) says there is nothing to download. */
    fun nothingToSync(images: Int, videos: Int, recordings: Int): Boolean = images + videos + recordings <= 0

    /** A media-list failure that is the glasses' missing/locked media index (closed without response, or HTTP 500). */
    fun isMediaIndexFailure(message: String?): Boolean {
        val lower = message?.lowercase() ?: return false
        val aboutTheList = "media.config" in lower || "media list" in lower
        val closedOrServerError = "end of stream" in lower || "http 500" in lower || "media.config http 500" in lower
        return aboutTheList && closedOrServerError
    }
}
