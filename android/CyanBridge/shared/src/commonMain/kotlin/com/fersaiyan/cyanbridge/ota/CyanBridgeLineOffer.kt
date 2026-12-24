package com.fersaiyan.cyanbridge.ota

import com.fersaiyan.cyanbridge.glasses.offlineauth.OfflineUnlockResult
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull

/*
 * CyanBridge's own firmware for the two chips of HeyCyan glasses. The server decides which units qualify
 * (`GET /api/firmware/cyanbridge-line`). The reply's checks are shared by Android and the iPhone.
 */

/** The chip an offer is for: its fields in the request and the reply, its image, and how long "later" lasts. */
enum class CyanBridgeLineChip(
    val hardwareParameter: String,
    val firmwareParameter: String,
    internal val hardwareField: String,
    internal val baseField: String,
    internal val targetField: String,
    internal val extension: String,
    val maxImageBytes: Long,
    val snoozeMs: Long,
) {
    BLUETOOTH(
        "bleHardwareVersion", "bleFirmwareVersion",
        "ble_hardware_version", "base_ble_firmware_version", "target_ble_firmware_version",
        ".bin", maxImageBytes = 8L * 1024L * 1024L, snoozeMs = 3L * 24L * 60L * 60L * 1000L,
    ),

    /** The camera (Wi-Fi) chip. The glasses fetch this image from the phone by its name, so the name must fit a URL. */
    CAMERA(
        "wifiHardwareVersion", "wifiFirmwareVersion",
        "wifi_hardware_version", "base_wifi_firmware_version", "target_wifi_firmware_version",
        ".swu", maxImageBytes = 32L * 1024L * 1024L, snoozeMs = 24L * 60L * 60L * 1000L,
    );

    internal fun acceptsFilename(filename: String): Boolean = isSafeFirmwareFilename(filename) &&
        (this != CAMERA || filename.matches(Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,127}")))
}

/** A server artifact is valid only when it was built from the exact reported base. */
fun isExactFirmwareBaseMatch(baseFirmwareVersion: String, currentFirmwareVersion: String): Boolean =
    baseFirmwareVersion.trim().isNotEmpty() &&
        baseFirmwareVersion.trim().equals(currentFirmwareVersion.trim(), ignoreCase = true)

fun isSha256Hex(value: String): Boolean = value.matches(Regex("[a-fA-F0-9]{64}"))

/** A bare file name from the server: no path separators, nothing that resolves elsewhere. */
fun isSafeFirmwareFilename(filename: String): Boolean =
    filename.isNotBlank() && !filename.contains('/') && !filename.contains('\\')

/** What the glasses report for one chip, from one device-info read. */
data class FirmwareIdentity(val hardwareVersion: String, val firmwareVersion: String) {
    fun isComplete(): Boolean = hardwareVersion.isNotBlank() && firmwareVersion.isNotBlank()
}

/** A server offer for one exact installed build. [downloadUrl] is set only on download requests. */
data class CyanBridgeLineOffer(
    val hardwareVersion: String,
    val baseFirmwareVersion: String,
    val targetFirmwareVersion: String,
    val filename: String,
    val sha256: String,
    val sizeBytes: Long,
    val downloadUrl: String? = null,
)

sealed interface CyanBridgeLineLookup {
    data class Available(val offer: CyanBridgeLineOffer) : CyanBridgeLineLookup
    data object NotAvailable : CyanBridgeLineLookup

    /** HTTP 429: stay quiet and ask again on the next connection. */
    data object RateLimited : CyanBridgeLineLookup
    data class Failed(val reason: String) : CyanBridgeLineLookup

    /** For logs: never includes the signed download URL. */
    fun summary(): String = when (this) {
        is Available -> "available ${offer.targetFirmwareVersion} (${offer.sizeBytes} bytes)"
        NotAvailable -> "not available"
        RateLimited -> "rate limited"
        is Failed -> "failed: $reason"
    }
}

/**
 * Parses the server reply for [installed]. An offer is accepted only when it names this exact
 * hardware and installed build, a safe file name of [chip]'s kind, a SHA-256 and a plausible size, and (when
 * [requireDownloadUrl]) a download URL that [isAllowedDownloadUrl] accepts. The target only has to be another build:
 * version numbers are never compared, the server may offer a lower one.
 */
fun parseCyanBridgeLineReply(
    statusCode: Int,
    body: String,
    installed: FirmwareIdentity,
    requireDownloadUrl: Boolean,
    chip: CyanBridgeLineChip = CyanBridgeLineChip.BLUETOOTH,
    isAllowedDownloadUrl: (String) -> Boolean,
): CyanBridgeLineLookup {
    if (statusCode == 429) return CyanBridgeLineLookup.RateLimited
    if (statusCode != 200) return CyanBridgeLineLookup.Failed("HTTP $statusCode")
    val json = runCatching { Json.parseToJsonElement(body) as JsonObject }.getOrNull()
        ?: return CyanBridgeLineLookup.Failed("not JSON")
    fun value(key: String) = (json[key] as? JsonPrimitive)?.takeUnless { it is JsonNull }
    fun text(key: String) = value(key)?.contentOrNull?.trim().orEmpty()
    if (value("available")?.booleanOrNull != true) return CyanBridgeLineLookup.NotAvailable

    val offer = CyanBridgeLineOffer(
        hardwareVersion = text(chip.hardwareField),
        baseFirmwareVersion = text(chip.baseField),
        targetFirmwareVersion = text(chip.targetField),
        filename = text("filename"),
        sha256 = text("sha256").lowercase(),
        sizeBytes = value("size_bytes")?.longOrNull ?: -1L,
        downloadUrl = text("download_url").takeIf { it.isNotEmpty() && it != "null" },
    )
    val problem = when {
        !isExactFirmwareBaseMatch(offer.hardwareVersion, installed.hardwareVersion) -> "different hardware"
        !isExactFirmwareBaseMatch(offer.baseFirmwareVersion, installed.firmwareVersion) -> "different installed build"
        offer.targetFirmwareVersion.isBlank() -> "no target build"
        offer.targetFirmwareVersion.equals(offer.baseFirmwareVersion, ignoreCase = true) -> "already installed"
        !chip.acceptsFilename(offer.filename) -> "unsafe file name"
        !offer.filename.endsWith(chip.extension, ignoreCase = true) -> "not a ${chip.extension} file"
        !isSha256Hex(offer.sha256) -> "bad sha256"
        offer.sizeBytes !in 1L..chip.maxImageBytes -> "bad size"
        requireDownloadUrl && offer.downloadUrl?.let(isAllowedDownloadUrl) != true -> "bad download URL"
        else -> null
    }
    return if (problem == null) CyanBridgeLineLookup.Available(offer) else CyanBridgeLineLookup.Failed(problem)
}

/** When the update may be offered: connection, authorization and the per-unit "Not now" choice. */
object CyanBridgeLinePolicy {
    /**
     * Connect-time HeyCyan authorization outcomes after which an install may run. Anything else
     * (bound to another account, a missed button press, no reply) waits for a later connection.
     */
    private val READY_RESULTS = setOf(
        OfflineUnlockResult.SUCCESS,
        OfflineUnlockResult.ALREADY_UNLOCKED,
        OfflineUnlockResult.NOT_REQUIRED,
    )

    fun authorizationAllowsOffer(result: OfflineUnlockResult): Boolean = result in READY_RESULTS

    /**
     * The Bluetooth offer goes first. The camera's is made on a connection where there is none: [bluetooth] is this
     * connection's answer, or null when the user put that offer off. Without an answer the next connection decides.
     */
    fun allowsCameraOffer(bluetooth: CyanBridgeLineLookup?): Boolean =
        bluetooth == null || bluetooth == CyanBridgeLineLookup.NotAvailable

    /** A snooze further away than the chip's own (clock moved back) counts as expired. */
    fun isSnoozed(snoozedUntilMs: Long, nowMs: Long, chip: CyanBridgeLineChip = CyanBridgeLineChip.BLUETOOTH): Boolean =
        snoozedUntilMs > nowMs && snoozedUntilMs - nowMs <= chip.snoozeMs

    fun snoozeUntil(nowMs: Long, chip: CyanBridgeLineChip = CyanBridgeLineChip.BLUETOOTH): Long = nowMs + chip.snoozeMs

    /** Preference key part for one unit and installed build (either chip's: their version names differ). */
    fun snoozeKey(mac: String, firmwareVersion: String): String =
        (mac.uppercase().replace(':', '_') + "_" + firmwareVersion.trim())
            .replace(Regex("[^A-Za-z0-9._-]"), "_")
}

/** Hands out at most one offer per glasses connection. */
class OncePerConnection {
    private val lock = SynchronizedObject()
    private var generation = 0L
    private var claimedGeneration = -1L

    /** A token for this connection the first time, null afterwards until [reset]. */
    fun claim(): Long? = synchronized(lock) {
        if (claimedGeneration == generation) {
            null
        } else {
            claimedGeneration = generation
            generation
        }
    }

    fun isCurrent(token: Long): Boolean = synchronized(lock) { token == generation }

    /** The glasses disconnected: the next connection may be offered again. */
    fun reset() {
        synchronized(lock) { generation++ }
    }
}
