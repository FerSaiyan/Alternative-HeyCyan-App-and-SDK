package com.fersaiyan.cyanbridge.shared.glasses

/** What HeyCyan glasses report they are busy with when they refuse a transfer (`errorCode 0` + `workTypeIng`). */
enum class GlassesBusyWork(val text: String) {
    CAMERA("The glasses are using the camera."),
    VIDEO_RECORDING("The glasses are recording a video."),
    OTA("The glasses are updating their firmware."),
    AI_CONVERSATION("The glasses are in an AI conversation."),
    AUDIO_RECORDING("The glasses are recording audio."),
}

/** How HeyCyan glasses answered the transfer command (`02 01 04 …`). */
enum class TransferReply { ACCEPTED, REFUSED, NO_REPLY, OTHER }

/** What to do once the glasses were asked for their hotspot. */
enum class HotspotStep { JOIN, STOP_REFUSED, STOP_NOT_RESPONDING }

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

    const val NOT_RESPONDING = "Your glasses aren't responding. Restart them and try again."

    const val TRANSFER_REFUSED = "Your glasses refused the transfer because they are not activated yet. Reconnect " +
        "them, press the front button once when asked, then sync again."

    /**
     * The transfer command's reply; null fields when none came. [refused]: the glasses sent the one-byte refusal of a
     * gated command (`bc 41 01 00 ff 41 03`, glasses that are not activated). That must come from the raw frame: the
     * vendor SDK turns it into dataType 0, error 1, and does the same with the empty frame (`bc 41 00 …`) that glasses
     * can send in the middle of a transfer that works.
     */
    fun transferReply(dataType: Int?, errorCode: Int?, refused: Boolean): TransferReply = when {
        dataType == 1 && errorCode == 1 -> TransferReply.ACCEPTED
        refused -> TransferReply.REFUSED
        dataType == null || errorCode == null -> TransferReply.NO_REPLY
        else -> TransferReply.OTHER
    }

    /**
     * Whether to join the glasses' hotspot. An announced name proves the hotspot is up, whatever the reply. Without
     * one the name is built from the vendor rule, which only makes sense when the glasses accepted: in the field, joins
     * to a built name after no reply never worked (34 of 34, 2026-12-22), they only sent the user to Android's Wi-Fi
     * dialog to look for a network that was not there. The official app (1.0.182) also joins only after a reply.
     */
    fun hotspotStep(reply: TransferReply, announced: Boolean): HotspotStep = when {
        announced -> HotspotStep.JOIN
        reply == TransferReply.REFUSED -> HotspotStep.STOP_REFUSED
        reply == TransferReply.NO_REPLY -> HotspotStep.STOP_NOT_RESPONDING
        else -> HotspotStep.JOIN
    }

    /** The media count reply (`02 04`, dataType 4) says there is nothing to download. */
    fun nothingToSync(images: Int, videos: Int, recordings: Int): Boolean = images + videos + recordings <= 0

    /** A media-list failure that is the glasses' missing/locked media index (closed without response, or HTTP 500). */
    fun isMediaIndexFailure(message: String?): Boolean {
        val lower = message?.lowercase() ?: return false
        val aboutTheList = "media.config" in lower || "media list" in lower
        val closedOrServerError = "end of stream" in lower || "http 500" in lower || "media.config http 500" in lower
        return aboutTheList && closedOrServerError
    }

    /**
     * [isMediaIndexFailure] for iOS, where a closed connection only comes with a text in the phone's language. The
     * listing error ends with what `media.config` answered after the server had answered the other list: HTTP 500, or
     * an error that is neither another HTTP status nor "no answer in N s" (a time-out).
     */
    fun isMediaIndexListError(message: String?): Boolean {
        val answer = message?.substringAfter("media.config ", "")?.trim()?.takeIf { it.isNotEmpty() } ?: return false
        return answer.startsWith("HTTP 500") || !(answer.startsWith("HTTP") || answer.startsWith("no answer"))
    }
}
