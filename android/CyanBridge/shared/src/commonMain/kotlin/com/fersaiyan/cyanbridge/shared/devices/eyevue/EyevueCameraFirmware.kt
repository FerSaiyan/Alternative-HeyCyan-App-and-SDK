package com.fersaiyan.cyanbridge.shared.devices.eyevue

import com.fersaiyan.cyanbridge.shared.devices.firmware.FirmwareFileException

/**
 * The EyeVue camera chip's firmware update, as the vendor app (`com.eyevue.glassapp`) runs it for the
 * Wi-Fi Direct models:
 * 1. [CMD_ENTER_CAMERA_UPDATE] with [PARAM_P2P] over the vendor GATT link: the glasses power the camera chip,
 *    which starts its Wi-Fi Direct group and reports its name with [EyevueProtocol.CMD_RECEIVE_WIFI_INFO];
 * 2. the phone joins that group (passphrase `12345678`, as for media sync) and POSTs the image as the raw
 *    request body to [UPLOAD_PATH] on the camera chip's web server ([DEFAULT_HOST]);
 * 3. the camera chip checks the image, writes it and reports the result over Bluetooth
 *    ([CMD_CAMERA_UPDATE_RESULT]: 1 = written, 0 = failed); the glasses then switch the camera chip off, and
 *    it starts the new firmware the next time the camera is used. The glasses send the same notification
 *    with 1 when they enter the update mode (step 1), so only one that follows the upload is a result;
 * 4. after a success the vendor app stores the new camera version with [CMD_SET_CAMERA_VERSION]; after a
 *    failure it ends the Wi-Fi mode with [EyevueProtocol.CMD_FILE_DOWNLOAD_FINISH].
 *
 * The glasses check the image's container and checksums but not which camera sensor it was built for, so a
 * firmware for another model installs and leaves the camera unusable. [EyevueCameraInstallCheck] guards that.
 */
object EyevueCameraUpdateProtocol {
    const val CMD_ENTER_CAMERA_UPDATE = 99
    const val CMD_SET_CAMERA_VERSION = 101
    const val CMD_CAMERA_UPDATE_RESULT = 150
    const val PARAM_P2P = 0x31
    const val PARAM_AP = 0x30
    const val RESULT_SUCCESS = 1

    const val DEFAULT_HOST = "192.168.49.207"
    const val UPLOAD_PATH = "/?custom=1&cmd=5001&par=1"

    /** The vendor app labels the raw body this way; the camera chip reads the body as is. */
    const val UPLOAD_CONTENT_TYPE = "multipart/form-data"
    const val WIFI_PASSPHRASE = "12345678"

    fun uploadUrl(host: String = DEFAULT_HOST) = "http://$host$UPLOAD_PATH"

    fun buildEnterCameraUpdatePacket(): ByteArray = EyevueProtocol.valuePacket(CMD_ENTER_CAMERA_UPDATE, PARAM_P2P)

    /**
     * The update mode over the glasses' own hotspot, for phones without Wi-Fi Direct (iPhone). By analogy with the other
     * Wi-Fi commands, which take the same two values; no glasses were seen taking it.
     */
    fun buildEnterCameraUpdateHotspotPacket(): ByteArray = EyevueProtocol.valuePacket(CMD_ENTER_CAMERA_UPDATE, PARAM_AP)

    /** Ends the camera chip's Wi-Fi mode after a failed or cancelled update (the vendor app's failure path). */
    fun buildEndWifiModePacket(): ByteArray = EyevueProtocol.buildFinishTransferPacket()

    /** `1.3.6` -> `[1, 3, 6]`; null when [version] is not dotted numbers 0..255. */
    fun buildCameraVersionPacket(version: String): ByteArray? {
        val parts = version.trim().split('.').map { it.toIntOrNull() ?: return null }
        if (parts.isEmpty() || parts.size > 4 || parts.any { it !in 0..255 }) return null
        return EyevueProtocol.buildDatagram(CMD_SET_CAMERA_VERSION, ByteArray(parts.size) { parts[it].toByte() })
    }

    /**
     * The camera chip's firmware version from the device-info reply ([EyevueProtocol.CMD_GET_DEVICE_INFO]:
     * `[bt major, minor, patch, camera major, minor, patch, device version]`); null for other frames and while
     * the glasses report none (all zero).
     */
    fun parseCameraFirmwareVersion(frame: EyevueFrame): String? {
        if (frame.commandId != EyevueProtocol.CMD_GET_DEVICE_INFO || frame.payload.size < 7) return null
        val b = frame.payload.map { it.toInt() and 0xFF }
        if (b[3] == 0 && b[4] == 0 && b[5] == 0) return null
        return "${b[3]}.${b[4]}.${b[5]}"
    }

    /** True/false for a camera-update result frame, null for any other frame. */
    fun parseCameraUpdateResult(frame: EyevueFrame): Boolean? {
        if (frame.commandId != CMD_CAMERA_UPDATE_RESULT || frame.payload.isEmpty()) return null
        return (frame.payload[0].toInt() and 0xFF) == RESULT_SUCCESS
    }

    /**
     * Only the Wi-Fi Direct models take this path; the vendor app updates the camera of the access-point
     * models (project codes with `SK` or `T`) over other links, which CyanBridge does not drive.
     */
    fun supportsProject(project: String?): Boolean {
        val p = project?.trim()?.uppercase().orEmpty()
        return p.isNotEmpty() && "SK" !in p && "T" !in p
    }
}

/** The camera sensor a camera-chip firmware is built for (one sensor driver per image). */
enum class EyevueCameraClass(val wire: String) {
    OV13855("OV13855"),
    IMX386("IMX386"),
    ;

    companion object {
        fun fromWire(value: String?): EyevueCameraClass? =
            entries.firstOrNull { it.wire.equals(value?.trim(), ignoreCase = true) }
    }
}

/** What [EyevueCameraImage.inspect] read from a valid camera-chip image. */
data class EyevueCameraImageInfo(
    val size: Int,
    val partitionCount: Int,
    /** Null when the image names no known sensor driver, or more than one. */
    val cameraClass: EyevueCameraClass?,
)

/**
 * The camera chip's firmware container, checked as the camera chip checks it before writing: the 16-byte
 * header identifier, the declared size, the partition table, the whole-image checksum and the main
 * application partition's own checksum (both 16-bit sums of little-endian words plus their index, which must
 * be 0). The camera chip's own limit is [MAX_IMAGE_BYTES] per upload.
 */
object EyevueCameraImage {
    const val MAX_IMAGE_BYTES = 0xC0_0000
    private const val TABLE_OFFSET_FIELD = 0x14
    private const val COUNT_FIELD = 0x18
    private const val SIZE_FIELD = 0x1C
    private const val ENTRY = 12
    private const val MAX_PARTITIONS = 16
    private const val MAIN_APP_PARTITION = 6

    private val HEADER_ID = byteArrayOf(
        0x07, 0x2E, 0x01, 0xD6.toByte(), 0xBC.toByte(), 0x10, 0x91.toByte(), 0x4F,
        0xB2.toByte(), 0x8A.toByte(), 0x35, 0x2F, 0x82.toByte(), 0x26, 0x1A, 0x50,
    )

    private val SENSOR_DRIVERS = mapOf(
        "sen_ov13855" to EyevueCameraClass.OV13855,
        "sen_imx386" to EyevueCameraClass.IMX386,
    )

    fun inspect(image: ByteArray): EyevueCameraImageInfo {
        if (image.size < 0x100) fail("The file is too small to be EyeVue camera firmware.")
        if (image.size > MAX_IMAGE_BYTES) fail("The camera firmware is larger than the glasses accept (${image.size} bytes).")
        if (!image.copyOfRange(0, HEADER_ID.size).contentEquals(HEADER_ID)) fail("This is not an EyeVue camera firmware file.")
        if (u32(image, SIZE_FIELD) != image.size.toLong()) fail("The camera firmware file is incomplete (size does not match its header).")
        val tableOffset = u32(image, TABLE_OFFSET_FIELD)
        val count = u32(image, COUNT_FIELD)
        if (count !in 1..MAX_PARTITIONS || tableOffset < 0x28 || tableOffset + count * ENTRY > image.size) {
            fail("The camera firmware's partition table is damaged.")
        }
        val tableEnd = tableOffset + count * ENTRY
        val partitions = (0 until count.toInt()).map { k ->
            val at = (tableOffset + k * ENTRY).toInt()
            Triple(u32(image, at), u32(image, at + 4), u32(image, at + 8))
        }
        val ids = mutableSetOf<Long>()
        var mainApp: Pair<Int, Int>? = null
        partitions.sortedBy { it.first }.fold(tableEnd) { previousEnd, (offset, size, id) ->
            if (offset < previousEnd || size <= 0 || offset + size > image.size || !ids.add(id)) {
                fail("The camera firmware's partition table is damaged.")
            }
            if (id == MAIN_APP_PARTITION.toLong()) mainApp = offset.toInt() to size.toInt()
            offset + size
        }
        val app = mainApp ?: fail("The camera firmware has no main application partition.")
        if (positionSum(image, 0, image.size) != 0) fail("The camera firmware file is damaged (checksum).")
        if (positionSum(image, app.first, app.first + app.second) != 0) {
            fail("The camera firmware's application is damaged (checksum).")
        }
        return EyevueCameraImageInfo(image.size, count.toInt(), cameraClass(image))
    }

    /** The single sensor driver the image carries, or null. */
    fun cameraClass(image: ByteArray): EyevueCameraClass? {
        val found = SENSOR_DRIVERS.filterKeys { contains(image, (it + "\u0000").encodeToByteArray()) }.values.toSet()
        return found.singleOrNull()
    }

    /** Sum of the little-endian 16-bit words in [from, to) plus their index, modulo 2^16 (odd tail padded with 0). */
    fun positionSum(data: ByteArray, from: Int, to: Int): Int {
        var sum = 0L
        var index = 0L
        var i = from
        while (i < to) {
            val lo = data[i].toInt() and 0xFF
            val hi = if (i + 1 < to) data[i + 1].toInt() and 0xFF else 0
            sum += (lo or (hi shl 8)) + index
            index++
            i += 2
        }
        return (sum and 0xFFFF).toInt()
    }

    private fun contains(data: ByteArray, needle: ByteArray): Boolean {
        val first = needle[0]
        val last = data.size - needle.size
        var i = 0
        while (i <= last) {
            if (data[i] == first) {
                var j = 1
                while (j < needle.size && data[i + j] == needle[j]) j++
                if (j == needle.size) return true
            }
            i++
        }
        return false
    }

    private fun u32(b: ByteArray, o: Int): Long =
        (b[o].toLong() and 0xFF) or ((b[o + 1].toLong() and 0xFF) shl 8) or
            ((b[o + 2].toLong() and 0xFF) shl 16) or ((b[o + 3].toLong() and 0xFF) shl 24)

    private fun fail(message: String): Nothing = throw FirmwareFileException(message)
}

/** What a customization bundle says about its camera-chip image. */
data class EyevueCameraImageSpec(
    val sha256: String,
    val size: Long,
    /** The sensor the image is built for (`camera_class`). */
    val cameraClass: String?,
    /** The model code the bundle was built for (project + customer, e.g. `S3CY02`). */
    val baseModelCode: String?,
    /** The camera firmware version the glasses ran when the build was requested. */
    val baseCameraVersion: String?,
)

/** The connected glasses, as the camera install checks need them. Unknown fields are null. */
data class EyevueCameraTarget(
    val project: String?,
    val modelCode: String?,
    val cameraVersion: String?,
    /** The sensor class, when something the glasses reported identifies it. */
    val cameraClass: EyevueCameraClass?,
    val batteryPercent: Int?,
    /** Why the glasses cannot take an update now (capture, recording, Live, another transfer); null when free. */
    val busyReason: String?,
)

sealed interface EyevueCameraCheck {
    data class Accepted(val info: EyevueCameraImageInfo) : EyevueCameraCheck
    data class Refused(val reason: String) : EyevueCameraCheck
}

/** Every check that must pass before a camera-chip image is sent; nothing is sent when one fails. */
object EyevueCameraInstallCheck {
    /** The firmware itself also refuses its camera update below 50%, even while charging. */
    const val MIN_BATTERY_PERCENT = com.fersaiyan.cyanbridge.shared.devices.firmware.FirmwareBatteryRule.MIN_PERCENT

    fun check(image: ByteArray, imageSha256: String, spec: EyevueCameraImageSpec, target: EyevueCameraTarget): EyevueCameraCheck {
        fun refuse(reason: String) = EyevueCameraCheck.Refused(reason)
        if (image.size.toLong() != spec.size) return refuse("The camera firmware file is incomplete (${image.size} of ${spec.size} bytes).")
        if (!imageSha256.equals(spec.sha256, ignoreCase = true)) return refuse("The camera firmware file is damaged (sha256 mismatch).")
        val info = try {
            EyevueCameraImage.inspect(image)
        } catch (error: FirmwareFileException) {
            return refuse(error.message ?: "The camera firmware file is not valid.")
        }
        val imageClass = info.cameraClass
            ?: return refuse("CyanBridge cannot tell which camera this firmware is for, so it will not install it.")
        val declared = spec.cameraClass?.let { EyevueCameraClass.fromWire(it) ?: return refuse("The firmware names an unknown camera ($it).") }
            ?: return refuse("The firmware does not say which camera it is for, so it will not be installed.")
        if (declared != imageClass) return refuse("The camera firmware does not match its description (${imageClass.wire}, not ${declared.wire}).")
        target.cameraClass?.let { if (it != imageClass) return refuse("This camera firmware is for a ${imageClass.wire} camera, but these glasses have a ${it.wire} camera.") }
        val baseModel = spec.baseModelCode?.let(::normalizeModel)
            ?: return refuse("The firmware does not say which EyeVue model it is for, so the camera part will not be installed.")
        val glassesModel = target.modelCode?.let(::normalizeModel)
            ?: return refuse("The glasses did not report their model. Reconnect them and try again.")
        if (baseModel != glassesModel) return refuse("This camera firmware is for EyeVue model $baseModel, but these glasses are $glassesModel.")
        if (!EyevueCameraUpdateProtocol.supportsProject(target.project)) {
            return refuse("CyanBridge cannot update the camera of this EyeVue model yet.")
        }
        val base = spec.baseCameraVersion
        val current = target.cameraVersion
        if (base != null && current != null && !sameVersion(base, current)) {
            return refuse("This camera firmware was built for camera firmware $base, but the glasses run $current.")
        }
        target.busyReason?.let { return refuse(it) }
        val battery = target.batteryPercent ?: return refuse("The glasses did not report their battery level. Reconnect them and try again.")
        if (battery < MIN_BATTERY_PERCENT) return refuse("Charge the glasses to at least $MIN_BATTERY_PERCENT% first (now $battery%).")
        return EyevueCameraCheck.Accepted(info)
    }

    fun normalizeModel(value: String): String = value.filter { it.isLetterOrDigit() }.uppercase()

    /** Why a bundle built for [baseModelCode] must not go to glasses reporting [glassesModelCode]; null when it may. */
    fun modelMismatch(baseModelCode: String?, glassesModelCode: String?): String? {
        val base = baseModelCode?.let(::normalizeModel)?.takeIf { it.isNotEmpty() } ?: return null
        val glasses = glassesModelCode?.let(::normalizeModel)?.takeIf { it.isNotEmpty() } ?: return null
        return if (base == glasses) null else "This firmware is for EyeVue model $base, but these glasses are $glasses."
    }

    private fun sameVersion(a: String, b: String): Boolean {
        val left = a.trim().split('.').map { it.trim().toIntOrNull() ?: return a.trim().equals(b.trim(), ignoreCase = true) }
        val right = b.trim().split('.').map { it.trim().toIntOrNull() ?: return a.trim().equals(b.trim(), ignoreCase = true) }
        return (0 until maxOf(left.size, right.size)).all { left.getOrElse(it) { 0 } == right.getOrElse(it) { 0 } }
    }
}
