package com.fersaiyan.cyanbridge.shared.devices.firmware

/**
 * Pure helpers for the anonymous firmware-update census (see docs/GLASSES_CENSUS.md on the website).
 *
 * The app counts two phases of an offered HeyCyan firmware update, Bluetooth or camera chip, keyed only by
 * non-identifying version strings (which also tell the chip: camera versions start with `WIFI`):
 *  - [PHASE_UPDATE]: did the OTA finish ([OUTCOME_SUCCESS]), and if not, where it stopped ([OUTCOME_FAILURE_DOWNLOAD],
 *    [OUTCOME_FAILURE_TRANSFER], or [OUTCOME_UNCONFIRMED] when the transfer finished but the glasses did not come back
 *    in time; app 2.6.0 sent a stage-less [OUTCOME_FAILURE]).
 *  - [PHASE_RECONNECT]: after a completed update, did the glasses come back and re-authorize on the
 *    new build.
 *
 * Nothing here holds a MAC, name, or any per-unit identifier EXCEPT [AwaitingReconnect], which is a
 * device-local bookkeeping record (it carries the MAC only to match the same unit on reconnect) and
 * is never sent to the census.
 */
object FirmwareCensus {
    const val FAMILY_HEYCYAN = "heycyan"

    const val PHASE_UPDATE = "update"
    const val PHASE_RECONNECT = "reconnect"

    const val OUTCOME_SUCCESS = "success"
    const val OUTCOME_FAILURE = "failure"
    const val OUTCOME_FAILURE_DOWNLOAD = "failure_download"
    const val OUTCOME_FAILURE_TRANSFER = "failure_transfer"

    /** The image was transferred but the glasses did not reconnect in time; the reconnect phase settles it. */
    const val OUTCOME_UNCONFIRMED = "unconfirmed"

    /** After a completed update, a reconnect this long or sooner is still attributed to it. */
    const val RECONNECT_WINDOW_MS = 24L * 60L * 60L * 1000L

    private const val KEY_SEP = "|"
    private const val RECORD_SEP = "\u0001"
    private const val UNKNOWN = "unknown"
    private const val CAMERA_RECORD = "camera"

    private fun keyField(value: String): String =
        value.trim().replace(KEY_SEP, "/").ifEmpty { UNKNOWN }

    /** Batched pending-counts key: `family|base|target|phase|outcome`. */
    fun countKey(family: String, base: String, target: String, phase: String, outcome: String): String =
        listOf(keyField(family), keyField(base), keyField(target), keyField(phase), keyField(outcome))
            .joinToString(KEY_SEP)

    data class CountFields(
        val family: String,
        val base: String,
        val target: String,
        val phase: String,
        val outcome: String,
    )

    /** Splits a [countKey] back into its five fields, or null when it is malformed. */
    fun parseCountKey(key: String): CountFields? {
        val parts = key.split(KEY_SEP)
        if (parts.size != 5 || parts.any { it.isEmpty() }) return null
        return CountFields(parts[0], parts[1], parts[2], parts[3], parts[4])
    }

    /**
     * Reconnect outcome after a completed update: [OUTCOME_SUCCESS] only when the connect-time
     * authorization is a READY result AND the firmware now reads as the expected target build;
     * otherwise [OUTCOME_FAILURE] (it reconnected but the version did not change, or auth failed).
     */
    fun resolveReconnectOutcome(
        authorizationReady: Boolean,
        installedFirmware: String,
        expectedTarget: String,
    ): String {
        val target = expectedTarget.trim()
        val installed = installedFirmware.trim()
        return if (authorizationReady && target.isNotEmpty() && installed.equals(target, ignoreCase = true)) {
            OUTCOME_SUCCESS
        } else {
            OUTCOME_FAILURE
        }
    }

    /**
     * Device-local record of a just-completed update we expect to reconnect. Never sent to the census. [unconfirmed]:
     * the transfer finished but the glasses were not back in time, so the user has not been told the result yet.
     */
    data class AwaitingReconnect(
        val mac: String,
        val base: String,
        val target: String,
        val startedAtMs: Long,
        val unconfirmed: Boolean = false,
        /** The camera chip was updated; else the Bluetooth chip. */
        val camera: Boolean = false,
    )

    private fun recordField(value: String): String = value.replace(RECORD_SEP, "")

    fun encodeAwaiting(record: AwaitingReconnect): String =
        listOfNotNull(
            recordField(record.mac),
            recordField(record.base),
            recordField(record.target),
            record.startedAtMs.toString(),
            if (record.unconfirmed) "1" else "0",
            CAMERA_RECORD.takeIf { record.camera },
        ).joinToString(RECORD_SEP)

    fun decodeAwaiting(raw: String): AwaitingReconnect? {
        if (raw.isBlank()) return null
        val parts = raw.split(RECORD_SEP)
        // 4 fields: written by 2.6.0 (no unconfirmed flag).
        if (parts.size !in 4..6) return null
        val startedAtMs = parts[3].toLongOrNull() ?: return null
        if (parts[0].isBlank() || parts[2].isBlank()) return null
        return AwaitingReconnect(
            mac = parts[0], base = parts[1], target = parts[2], startedAtMs = startedAtMs,
            unconfirmed = parts.getOrNull(4) == "1",
            camera = parts.getOrNull(5) == CAMERA_RECORD,
        )
    }

    /** True while a completed update's reconnect should still be attributed to it (clock-rewind safe). */
    fun isWithinWindow(startedAtMs: Long, nowMs: Long): Boolean =
        nowMs in startedAtMs..(startedAtMs + RECONNECT_WINDOW_MS)
}
