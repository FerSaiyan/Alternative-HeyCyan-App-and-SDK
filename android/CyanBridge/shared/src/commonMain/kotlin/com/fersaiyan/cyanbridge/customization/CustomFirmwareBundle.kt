package com.fersaiyan.cyanbridge.customization

import com.fersaiyan.cyanbridge.shared.backup.BackupFormatException
import com.fersaiyan.cyanbridge.shared.backup.BackupZipReader
import com.fersaiyan.cyanbridge.shared.customization.CustomizationFamily
import com.fersaiyan.cyanbridge.shared.devices.eyevue.EyevueBundleOrder
import com.fersaiyan.cyanbridge.shared.devices.eyevue.EyevueBundlePart
import com.fersaiyan.cyanbridge.shared.devices.eyevue.EyevueCameraClass
import com.fersaiyan.cyanbridge.shared.devices.eyevue.EyevueCameraImageSpec
import com.fersaiyan.cyanbridge.shared.devices.memomind.webplugin.RawInflater
import com.fersaiyan.cyanbridge.shared.customization.GlassesFirmwareInfo
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull

class FirmwareFile(val name: String, val bytes: ByteArray)

/**
 * The HeyCyan Wi-Fi `.swu` a bundle does not carry (too large for the e-mail): the customer receives it separately
 * (download link or attachment) and picks it; the app checks it against [sha256] and [size]. Nothing is downloaded.
 */
data class WifiCatalogRef(
    val channel: String,
    val wifiHardwareVersion: String,
    val wifiFirmwareVersion: String,
    val sha256: String,
    val size: Long,
)

/** A customer's emailed custom firmware, checked and split into what each family's OTA takes. */
data class CustomFirmwareBundle(
    val family: CustomizationFamily,
    val baseBleFirmwareVersion: String?,
    val baseWifiFirmwareVersion: String?,
    /** The version the new image reports, when the worker states it (TuneBuds GET_INFO). */
    val firmwareVersion: String?,
    /** The Bluetooth image; null only for an EyeVue bundle that changes the camera chip alone. */
    val ble: FirmwareFile?,
    /** An attached Wi-Fi `.swu` (HeyCyan fallback bundles only). */
    val wifi: FirmwareFile?,
    /**
     * HeyCyan: the build changes nothing on the Wi-Fi chip (`install.wifi_unchanged`, or no Wi-Fi file nor reference):
     * only the BLE .bin is installed and the glasses keep their Wi-Fi firmware.
     */
    val wifiUnchanged: Boolean = false,
    /** The catalog `.swu` to fetch (HeyCyan bundles without an attached `.swu`). */
    val wifiCatalog: WifiCatalogRef? = null,
    /** EyeVue: the camera-chip (Wi-Fi/camera) image (`role: wifi`). */
    val cameraFile: FirmwareFile? = null,
    /** What the bundle says about [cameraFile]; set together with it. */
    val cameraSpec: EyevueCameraImageSpec? = null,
    /** EyeVue: the parts in install order (see [EyevueBundleOrder]); empty for the other families. */
    val eyevueOrder: List<EyevueBundlePart> = emptyList(),
    /** The model code the bundle was built for (EyeVue project + customer), when the manifest states it. */
    val baseModelCode: String? = null,
    /** EyeVue: the camera firmware version the glasses report after the install, when the manifest states it. */
    val cameraVersionAfter: String? = null,
) {
    /** The Bluetooth image of a family whose bundles always carry one. */
    fun requireBle(): FirmwareFile = ble ?: throw IllegalArgumentException("The firmware zip has no Bluetooth image")
}

/**
 * Reads the emailed attachment (Android: CustomFirmwareBundleReader; iPhone: IosCustomFirmware). The format (recorded in the E2E contract, section 5):
 * - `.zip` with `manifest.json`:
 *   `{"format": "cyanbridge-custom-firmware", "format_version": 1, "device_family": "heycyan",
 *     "base_ble_firmware_version": "...", "base_wifi_firmware_version": "...", "firmware_version": "...",
 *     "files": [{"role": "ble", "name": "x.bin", "sha256": "..."}],
 *     "wifi": {"channel": "led|pure", "wifi_hardware_version": "...", "wifi_firmware_version": "...", "sha256": "...", "size": 1}}`
 *   HeyCyan: `ble` (.bin) plus the `wifi` catalog reference (or, as a fallback, a `wifi` role file with the
 *   full .swu); TuneBuds `ble` (.fot/.fota/.bin).
 *   EyeVue: `ble` (.ufw) and/or `wifi` (the camera-chip `.bin`, with `size` and `camera_class`), plus
 *   `base_model_code` (required with a `wifi` file), `base_camera_firmware_version` (or `base_wifi_firmware_version`),
 *   optional `camera_firmware_version` (after the install) and `install.order` (`["wifi", "ble"]`).
 * - a bare `.ufw` (EyeVue) or `.fot`/`.fota` (TuneBuds), without base-version checks.
 */
object CustomFirmwareBundleFormat {
    const val FORMAT = "cyanbridge-custom-firmware"
    const val MANIFEST = "manifest.json"
    const val MAX_TOTAL_BYTES = 96L * 1024 * 1024
    private val json = Json { ignoreUnknownKeys = true }

    /**
     * [unzip]: the archive's files by name, already checked by [checkEntryName] and [MAX_TOTAL_BYTES]. Throws
     * [IllegalArgumentException] with a readable message for a file that cannot be used.
     */
    fun read(
        fileName: String,
        bytes: ByteArray,
        unzip: (ByteArray) -> Map<String, ByteArray>,
        sha256Hex: (ByteArray) -> String,
    ): CustomFirmwareBundle {
        val lower = fileName.lowercase()
        return when {
            lower.endsWith(".zip") || isZip(bytes) -> readZip(unzip(bytes), sha256Hex)
            lower.endsWith(".ufw") -> CustomFirmwareBundle(
                CustomizationFamily.EYEVUE, null, null, null, FirmwareFile(fileName, bytes), null,
                eyevueOrder = listOf(EyevueBundlePart.BLUETOOTH),
            )
            lower.endsWith(".fot") || lower.endsWith(".fota") ->
                CustomFirmwareBundle(CustomizationFamily.TUNEBUDS, null, null, null, FirmwareFile(fileName, bytes), null)
            else -> throw IllegalArgumentException("Pick the .zip (or .ufw / .fot) file from the firmware email.")
        }
    }

    /** Null when [bundle] was built for these glasses, otherwise why not. */
    fun mismatch(bundle: CustomFirmwareBundle, glasses: GlassesFirmwareInfo): String? = when {
        bundle.family != glasses.family ->
            "This firmware is for ${bundle.family.label} glasses, but ${glasses.family.label} glasses are connected."
        bundle.baseBleFirmwareVersion != null && !bundle.baseBleFirmwareVersion.equals(glasses.bleFirmwareVersion, ignoreCase = true) ->
            "This firmware was built for Bluetooth firmware ${bundle.baseBleFirmwareVersion}, but the glasses run ${glasses.bleFirmwareVersion}."
        bundle.wifiCatalog != null && (
            !bundle.wifiCatalog.wifiFirmwareVersion.equals(glasses.wifiFirmwareVersion.orEmpty(), ignoreCase = true) ||
                !bundle.wifiCatalog.wifiHardwareVersion.equals(glasses.wifiHardwareVersion.orEmpty(), ignoreCase = true)
            ) ->
            "This firmware's Wi-Fi part is for ${bundle.wifiCatalog.wifiHardwareVersion} ${bundle.wifiCatalog.wifiFirmwareVersion}, but the glasses run ${glasses.wifiHardwareVersion ?: "?"} ${glasses.wifiFirmwareVersion ?: "?"}."
        bundle.family == CustomizationFamily.HEYCYAN && bundle.baseWifiFirmwareVersion != null &&
            !bundle.baseWifiFirmwareVersion.equals(glasses.wifiFirmwareVersion.orEmpty(), ignoreCase = true) ->
            "This firmware was built for Wi-Fi firmware ${bundle.baseWifiFirmwareVersion}, but the glasses run ${glasses.wifiFirmwareVersion ?: "an unknown version"}."
        else -> null
    }

    fun isZip(bytes: ByteArray) = bytes.size > 4 && bytes[0] == 'P'.code.toByte() && bytes[1] == 'K'.code.toByte()

    /** Refuses names that point outside the archive. */
    fun checkEntryName(name: String) =
        require(!name.contains("..") && !name.startsWith("/") && !name.contains('\\')) { "Unsafe file name in the firmware zip: $name" }

    /** The archive's files for hosts without `java.util.zip`; every file is checked against its CRC-32. */
    fun unzip(bytes: ByteArray, inflater: RawInflater): Map<String, ByteArray> = try {
        val entries = BackupZipReader.entries(bytes)
        entries.forEach { checkEntryName(it.name) }
        require(entries.sumOf { it.size } <= MAX_TOTAL_BYTES) { "The firmware zip is too large" }
        entries.associate { it.name to BackupZipReader.read(bytes, it, inflater) }
    } catch (error: BackupFormatException) {
        throw IllegalArgumentException("The firmware zip is damaged", error)
    }

    private fun readZip(entries: Map<String, ByteArray>, sha256Hex: (ByteArray) -> String): CustomFirmwareBundle {
        val manifestBytes = entries[MANIFEST] ?: throw IllegalArgumentException("The firmware zip has no $MANIFEST")
        val manifest = runCatching { json.parseToJsonElement(manifestBytes.decodeToString()) as JsonObject }.getOrNull()
            ?: throw IllegalArgumentException("The firmware manifest is not valid JSON")
        fun str(key: String) = (manifest[key] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
        require(str("format") == FORMAT) { "This zip is not a CyanBridge custom firmware" }
        val formatVersion = (manifest["format_version"] as? JsonPrimitive)?.intOrNull ?: 1
        require(formatVersion == 1) { "Update CyanBridge to install this firmware (format $formatVersion)" }
        val family = CustomizationFamily.fromWire(str("device_family"))
            ?: throw IllegalArgumentException("The firmware manifest names no known device family")
        val fileMeta = mutableMapOf<String, JsonObject>()
        val files = (manifest["files"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }.associate { file ->
            fun fileStr(key: String) = (file[key] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
            val role = fileStr("role").lowercase()
            val name = fileStr("name")
            val data = entries[name] ?: throw IllegalArgumentException("The firmware zip is missing $name")
            val expected = fileStr("sha256").lowercase()
            require(expected.matches(Regex("[0-9a-f]{64}"))) { "The manifest has no valid sha256 for $name" }
            require(sha256Hex(data) == expected) { "$name is damaged (sha256 mismatch)" }
            (file["size"] as? JsonPrimitive)?.longOrNull?.let { size ->
                require(size == data.size.toLong()) { "$name is incomplete ($size bytes expected, ${data.size} found)" }
            }
            require(fileMeta.put(role, file) == null) { "The firmware manifest names two $role files" }
            role to FirmwareFile(name.substringAfterLast('/'), data)
        }
        val ble = files["ble"]
        if (family != CustomizationFamily.EYEVUE && ble == null) throw IllegalArgumentException("The firmware zip has no Bluetooth image")
        val wifi = files["wifi"].takeIf { family != CustomizationFamily.EYEVUE }
        val wifiCatalog = (manifest["wifi"] as? JsonObject)?.let { ref ->
            fun refStr(key: String) = (ref[key] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
            val channel = refStr("channel").lowercase()
            require(channel == "led" || channel == "pure") { "The manifest's Wi-Fi channel must be led or pure" }
            val sha = refStr("sha256").lowercase()
            require(sha.matches(Regex("[0-9a-f]{64}"))) { "The manifest has no valid Wi-Fi sha256" }
            val size = (ref["size"] as? JsonPrimitive)?.longOrNull?.takeIf { it > 0 }
                ?: throw IllegalArgumentException("The manifest has no Wi-Fi size")
            WifiCatalogRef(
                channel = channel,
                wifiHardwareVersion = refStr("wifi_hardware_version").ifEmpty { throw IllegalArgumentException("The manifest has no Wi-Fi hardware version") },
                wifiFirmwareVersion = refStr("wifi_firmware_version").ifEmpty { throw IllegalArgumentException("The manifest has no Wi-Fi firmware version") },
                sha256 = sha,
                size = size,
            )
        }
        val install = manifest["install"] as? JsonObject
        val installWifiUnchanged = (install?.get("wifi_unchanged") as? JsonPrimitive)?.booleanOrNull == true
        val wifiUnchanged = installWifiUnchanged || (wifi == null && wifiCatalog == null)
        when (family) {
            CustomizationFamily.HEYCYAN -> {
                require(ble!!.name.endsWith(".bin", ignoreCase = true)) { "The HeyCyan Bluetooth image must be a .bin" }
                require(wifi == null || wifi.name.endsWith(".swu", ignoreCase = true)) { "The HeyCyan Wi-Fi image must be a .swu" }
                require(!(installWifiUnchanged && (wifi != null || wifiCatalog != null))) {
                    "The firmware manifest says the Wi-Fi firmware is unchanged but also names a Wi-Fi file"
                }
            }
            CustomizationFamily.EYEVUE -> require(ble == null || ble.name.endsWith(".ufw", ignoreCase = true)) { "The EyeVue image must be a .ufw" }
            CustomizationFamily.TUNEBUDS -> require(
                listOf(".fot", ".fota", ".bin").any { ble!!.name.endsWith(it, ignoreCase = true) },
            ) { "The TuneBuds image must be a .fot" }
            CustomizationFamily.MOYOUNG -> throw IllegalArgumentException("There is no custom firmware for MoYoung glasses")
        }
        val baseModelCode = str("base_model_code") ?: str("device_model_code")
        val cameraFile = files["wifi"].takeIf { family == CustomizationFamily.EYEVUE }
        val cameraSpec = cameraFile?.let { file ->
            val meta = fileMeta.getValue("wifi")
            fun metaStr(key: String) = (meta[key] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
            require(file.name.endsWith(".bin", ignoreCase = true)) { "The EyeVue camera image must be a .bin" }
            val size = (meta["size"] as? JsonPrimitive)?.longOrNull
                ?: throw IllegalArgumentException("The manifest has no size for the camera image")
            val cameraClass = metaStr("camera_class")
                ?: throw IllegalArgumentException("The manifest does not say which camera the camera image is for")
            require(EyevueCameraClass.fromWire(cameraClass) != null) { "The manifest names an unknown camera ($cameraClass)" }
            require(baseModelCode != null) { "The manifest does not say which EyeVue model the camera image is for" }
            EyevueCameraImageSpec(
                sha256 = metaStr("sha256")!!.lowercase(),
                size = size,
                cameraClass = cameraClass,
                baseModelCode = baseModelCode,
                baseCameraVersion = str("base_camera_firmware_version") ?: str("base_wifi_firmware_version"),
            )
        }
        if (family == CustomizationFamily.EYEVUE) {
            require(ble != null || cameraFile != null) { "The firmware zip has no EyeVue image" }
        }
        val order = if (family == CustomizationFamily.EYEVUE) {
            val named = (install?.get("order") as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
            EyevueBundleOrder.resolve(named, hasBluetooth = ble != null, hasCamera = cameraFile != null)
        } else emptyList()
        return CustomFirmwareBundle(
            family = family,
            baseBleFirmwareVersion = str("base_ble_firmware_version"),
            baseWifiFirmwareVersion = str("base_wifi_firmware_version"),
            firmwareVersion = str("firmware_version"),
            ble = ble,
            wifi = wifi,
            wifiCatalog = wifiCatalog,
            wifiUnchanged = if (family == CustomizationFamily.EYEVUE) cameraFile == null else wifiUnchanged,
            cameraFile = cameraFile,
            cameraSpec = cameraSpec,
            eyevueOrder = order,
            baseModelCode = baseModelCode,
            cameraVersionAfter = str("camera_firmware_version") ?: cameraSpec?.baseCameraVersion,
        )
    }
}
