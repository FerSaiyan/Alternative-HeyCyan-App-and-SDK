package com.fersaiyan.cyanbridge.shared.devices

import com.fersaiyan.cyanbridge.shared.devices.mentra.MentraSdkModel

/**
 * Platform-neutral port of the Android app's DeviceClassifier heuristics so iOS
 * classifies scan results the same way. UUIDs are compared as lowercase 128-bit
 * strings; 16-bit forms (CoreBluetooth reports "AA12") are expanded first.
 */
object BleDeviceClassifier {
    private const val EYEVUE_SERVICE_UUID = "0000aa12-0000-1000-8000-00805f9b34fb"
    private const val TUNEBUDS_BLE_SERVICE_UUID = "0000fdb3-0000-1000-8000-00805f9b34fb"
    private const val MYVU_ADVERTISED_SERVICE_UUID = "00000bd3-0000-1000-8000-00805f9b34fb"
    private const val MYVU_GATT_SERVICE_UUID = "00000bd1-0000-1000-8000-00805f9b34fb"
    private const val MEMOMIND_GM_SERVICE_UUID = "fb349b5f-8000-0080-0010-002020000000"
    private const val MOYOUNG_SERVICE_UUID = "0000fea8-0000-1000-8000-00805f9b34fb"

    /** MoYoung's second protocol: JSON commands on this service. The MoYoung SDK in the app only speaks the other one. */
    private const val MOYOUNG_JSON_SERVICE_UUID = "0000fa00-0000-1000-8000-00805f9b34fb"

    /**
     * MoYoung's own app (Da Echo) also accepts adverts with data for these. They only suggest the family: which
     * protocol the glasses speak shows in their services after connecting.
     */
    private val MOYOUNG_ADVERT_HINTS = setOf("0000fe01-0000-1000-8000-00805f9b34fb", MOYOUNG_JSON_SERVICE_UUID)
    private const val SERVICE_DATA_16_BIT = 0x16
    private val TUNEBUDS_COMPANY_IDS = setOf(0x475A, 0x455A, 0x535A, 0x4D5A)

    /** Meta glasses advertise company 0x01AB (Meta Platforms, Inc.) and service 0xFD5F (Bluetooth SIG registries). */
    private const val META_COMPANY_ID = 0x01AB
    private const val META_SERVICE_UUID = "0000fd5f-0000-1000-8000-00805f9b34fb"
    /** Meta Neural Band product ids in the 0x01AB data: a wristband, not glasses. */
    private val META_NEURAL_BAND_PRODUCTS = setOf(1537, 1538)

    /**
     * MYVU / Star Air (XGA010C) adverts carry no name and no service list: manufacturer data under company 0x0BD1
     * (Hubei Yuan Times Technology, the Meizu glasses maker) and a scan response under 0x0BD2 holding "MYVU XXXX".
     * 0x0BD2 belongs to an unrelated company, so it only counts with the "MYVU" text.
     */
    private const val MYVU_COMPANY_ID = 0x0BD1
    private const val MYVU_SCAN_RESPONSE_COMPANY_ID = 0x0BD2
    /** The same company's IEEE OUI: the Classic address prefix of MYVU glasses (also after a rename). */
    private const val MYVU_OUI = "2C:6F:4E"

    /**
     * Mentra Live's standard glasses peripheral advert: manufacturer data under company 0xB822 whose
     * first two bytes are the ASCII magic "MP" (0x4D 0x50). This catches a renamed or nameless unit
     * the name rules ([isMentraLiveName]) miss; the magic bytes keep it from matching other 0xB822 data.
     */
    private const val MENTRA_LIVE_COMPANY_ID = 0xB822
    private val MENTRA_LIVE_MAGIC = byteArrayOf(0x4D, 0x50)

    /**
     * Default Meta names: "RB Meta 0176" (Ray-Ban Meta), "Meta RB Display 0053", "Oakley Meta …", "RBM …", and the
     * longer "Ray-Ban Meta …" forms. The Neural Band ("Meta Band …") and Quest headsets are not glasses.
     */
    private val META_NAME = Regex("""^(RB ?Meta\b|RBM\b|Meta RB Display|Ray-?Ban\b|Oakley Meta)""", RegexOption.IGNORE_CASE)
    private val NOT_META_GLASSES_NAME = Regex("""^(Meta Band|(Meta )?Quest)\b""", RegexOption.IGNORE_CASE)
    private val MYVU_NAME = Regex("""^MYVU\b""", RegexOption.IGNORE_CASE)

    /**
     * A bonded device named like Meta glasses (defaults above; users can rename them in Meta AI). Used when Android's
     * cached service list for the bond lacks the Meta glasses service (field log mx5h9t7v: 34 bonds, none counted).
     */
    fun isMetaGlassesName(name: String?): Boolean {
        val trimmed = name?.trim().orEmpty()
        if (trimmed.isEmpty() || NOT_META_GLASSES_NAME.containsMatchIn(trimmed)) return false
        val lower = trimmed.lowercase()
        return META_NAME.containsMatchIn(trimmed) || "ray-ban meta" in lower || "rayban meta" in lower || "meta ray" in lower
    }
    /** The HeyCyan SDK's own GATT service (notify de5bf729, write de5bf72a): every HeyCyan command needs it. */
    const val HEY_CYAN_GATT_SERVICE_UUID = "de5bf728-d711-4e47-af26-65e3012a5dc7"

    /**
     * The family whose GATT service the connected glasses expose (after service discovery), or null when none of the
     * supported families' services is there. HeyCyan first: its service is what the HeyCyan SDK's commands need (the
     * JieLi RCSP service ae00 is shared by HeyCyan and EyeVue chips, so it identifies neither). Pairing uses this to
     * catch a family chosen by name for glasses that speak another protocol (logs mwrbx20e, W60-7A8, W AI 4).
     */
    fun classifyByGattServices(serviceUuids: Collection<String>): DeviceClass? {
        val uuids = serviceUuids.map(::normalizeUuid).toSet()
        return when {
            HEY_CYAN_GATT_SERVICE_UUID in uuids -> DeviceClass.HEY_CYAN
            EYEVUE_SERVICE_UUID in uuids -> DeviceClass.EYEVUE
            TUNEBUDS_BLE_SERVICE_UUID in uuids -> DeviceClass.TUNEBUDS
            MYVU_GATT_SERVICE_UUID in uuids || MYVU_ADVERTISED_SERVICE_UUID in uuids -> DeviceClass.MEIZU_MYVU
            MEMOMIND_GM_SERVICE_UUID in uuids -> DeviceClass.MEMOMIND
            MOYOUNG_SERVICE_UUID in uuids -> DeviceClass.MOYOUNG_W620
            else -> null
        }
    }

    /** The connected glasses only have the service of MoYoung's JSON protocol, which CyanBridge cannot speak. */
    fun hasOnlyMoyoungJsonService(serviceUuids: Collection<String>): Boolean =
        classifyByGattServices(serviceUuids) == null && serviceUuids.any { normalizeUuid(it) == MOYOUNG_JSON_SERVICE_UUID }

    /**
     * Connected glasses that lack HeyCyan's service, or null when it is there or nothing is known: [serviceUuids] is
     * null or empty until the service discovery finished.
     */
    fun missingHeyCyanService(serviceUuids: Collection<String>?): MissingHeyCyanService? {
        if (serviceUuids.isNullOrEmpty()) return null
        val family = classifyByGattServices(serviceUuids)
        return if (family == DeviceClass.HEY_CYAN) null else MissingHeyCyanService(family)
    }

    /**
     * Meta and MYVU families proven by their advert alone (company ids, Meta's service, the MYVU address prefix), for
     * glasses that advertise no name or a renamed one. Null when the advert says nothing about them.
     */
    fun familyByAdvert(
        serviceUuids: Set<String>,
        companyIds: Set<Int>,
        manufacturerData: Map<Int, ByteArray>,
        name: String?,
        address: String?,
    ): DeviceClass? {
        val myvuScanResponse = manufacturerData[MYVU_SCAN_RESPONSE_COMPANY_ID]?.let { "MYVU" in it.decodeToString() } == true
        if (MYVU_COMPANY_ID in companyIds || myvuScanResponse || address?.uppercase()?.startsWith(MYVU_OUI) == true) {
            return DeviceClass.MEIZU_MYVU
        }
        val metaAdvert = META_COMPANY_ID in companyIds || META_SERVICE_UUID in serviceUuids.map(::normalizeUuid)
        if (metaAdvert && !NOT_META_GLASSES_NAME.containsMatchIn(name?.trim().orEmpty()) &&
            metaProduct(manufacturerData[META_COMPANY_ID]) !in META_NEURAL_BAND_PRODUCTS
        ) {
            return DeviceClass.META_RAYBAN
        }
        manufacturerData[MENTRA_LIVE_COMPANY_ID]?.let { data ->
            if (data.size >= MENTRA_LIVE_MAGIC.size && MENTRA_LIVE_MAGIC.indices.all { data[it] == MENTRA_LIVE_MAGIC[it] }) {
                return DeviceClass.MENTRA_LIVE
            }
        }
        return null
    }

    /** The product id in Meta's 0x01AB data: `[product u16 LE][flags]`, or `[version >= 0x80][product u16 LE]…`. */
    private fun metaProduct(data: ByteArray?): Int? {
        if (data == null || data.size < 2) return null
        val at = if ((data[0].toInt() and 0xFF) >= 0x80 && data.size >= 3) 1 else 0
        return (data[at].toInt() and 0xFF) or ((data[at + 1].toInt() and 0xFF) shl 8)
    }

    /** "MYVU XXXX" from the MYVU scan response, for adverts that carry no local name. */
    fun nameFromManufacturerData(manufacturerData: Map<Int, ByteArray>): String? =
        manufacturerData.values.firstNotNullOfOrNull { data ->
            Regex("""MYVU [0-9A-Fa-f]{4}""").find(data.decodeToString())?.value
        }

    /** TuneBuds adverts carry one of these manufacturer ids (with the unit's Classic address). */
    fun isTuneBudsCompanyId(manufacturerCompanyIds: Set<Int>): Boolean = manufacturerCompanyIds.any(TUNEBUDS_COMPANY_IDS::contains)

    fun normalizeUuid(uuid: String): String {
        val value = uuid.trim().lowercase()
        return when (value.length) {
            4 -> "0000$value-0000-1000-8000-00805f9b34fb"
            8 -> "$value-0000-1000-8000-00805f9b34fb"
            else -> value
        }
    }

    /**
     * The service UUIDs an advert carries only as service data and that name a family. MoYoung glasses do not list
     * their service, they only send data for it.
     */
    fun familyServicesFromServiceData(serviceDataUuids: Collection<String>): List<String> =
        serviceDataUuids.filter { uuid -> normalizeUuid(uuid).let { it == MOYOUNG_SERVICE_UUID || it in MOYOUNG_ADVERT_HINTS } }

    /** The 16-bit services the raw [advert] carries data for ("FEA8"). */
    fun serviceDataUuids(advert: ByteArray): List<String> = buildList {
        var at = 0
        while (at + 1 < advert.size) {
            val length = advert[at].toInt() and 0xFF
            if (length == 0 || at + length >= advert.size) break
            if (advert[at + 1].toInt() == SERVICE_DATA_16_BIT && length >= 3) {
                add(listOf(advert[at + 3], advert[at + 2]).joinToString("") { (it.toInt() and 0xFF).toString(16).padStart(2, '0') }.uppercase())
            }
            at += length + 1
        }
    }

    /** Mentra Live's BLE names, as the Mentra Bluetooth SDK's scanner matches them. */
    fun isMentraLiveName(advertisedName: String?): Boolean {
        val name = advertisedName?.trim().orEmpty()
        return name.startsWith("XyBLE_") ||
            name == "Xy_A" ||
            name.startsWith("MENTRA_LIVE_BLE") ||
            name.startsWith("MENTRA_LIVE_BT") ||
            name.lowercase().startsWith("mentra_live")
    }

    /** MemoMind glasses name themselves "MemoMind One <n>" (model H001Y). */
    fun isMemoMindName(lowercaseName: String): Boolean =
        lowercaseName.contains("memomind") || lowercaseName.contains("memo mind") || lowercaseName.contains("memo-mind")

    /**
     * Glasses that talk Classic Bluetooth SPP (TuneBuds, MemoMind). Besides their BLE adverts
     * (TuneBuds: company 0x475A carrying the Classic address), the device picker also lists bonded
     * and Classic-inquiry devices whose name matches, so units that do not advertise over BLE
     * (or are held by another app) can still be chosen.
     */
    fun isClassicGlassesName(name: String?): Boolean =
        guessDeviceClass(name) in setOf(DeviceClass.TUNEBUDS, DeviceClass.MEMOMIND, DeviceClass.MEIZU_MYVU, DeviceClass.META_RAYBAN)

    fun guessDeviceClass(
        advertisedName: String?,
        serviceUuids: List<String> = emptyList(),
        manufacturerCompanyIds: Set<Int> = emptySet(),
        address: String? = null,
        heyCyanServiceUuids: List<String> = emptyList(),
        manufacturerData: Map<Int, ByteArray> = emptyMap(),
    ): DeviceClass {
        val name = advertisedName?.trim()?.takeIf { it.isNotEmpty() } ?: nameFromManufacturerData(manufacturerData).orEmpty()
        val lower = name.lowercase()
        val uuids = serviceUuids.map(::normalizeUuid).toSet()
        val heyCyanUuids = heyCyanServiceUuids.map(::normalizeUuid)
        val companyIds = manufacturerCompanyIds + manufacturerData.keys

        familyByAdvert(uuids, companyIds, manufacturerData, name, address)?.let { return it }

        if (EYEVUE_SERVICE_UUID in uuids) return DeviceClass.EYEVUE
        if (TUNEBUDS_BLE_SERVICE_UUID in uuids) return DeviceClass.TUNEBUDS
        if (MYVU_ADVERTISED_SERVICE_UUID in uuids || MYVU_GATT_SERVICE_UUID in uuids) return DeviceClass.MEIZU_MYVU
        if (MEMOMIND_GM_SERVICE_UUID in uuids) return DeviceClass.MEMOMIND
        if (MOYOUNG_SERVICE_UUID in uuids) return DeviceClass.MOYOUNG_W620
        if (heyCyanUuids.any { it in uuids }) return DeviceClass.HEY_CYAN
        if (manufacturerCompanyIds.any(TUNEBUDS_COMPANY_IDS::contains)) return DeviceClass.TUNEBUDS

        if (lower.contains("w620") || lower.contains("moyoung") || lower.contains("da echo")) {
            return DeviceClass.MOYOUNG_W620
        }
        if (address?.uppercase()?.startsWith("DB:3E:33") == true) return DeviceClass.MOYOUNG_W620

        val byName = if (name.isEmpty()) DeviceClass.UNKNOWN else guessByOtherNames(name)
        return if (byName == DeviceClass.UNKNOWN && uuids.any(MOYOUNG_ADVERT_HINTS::contains)) DeviceClass.MOYOUNG_W620 else byName
    }

    /** The family a name stands for, when no service, id or MoYoung name said it already. */
    private fun guessByOtherNames(name: String): DeviceClass {
        val lower = name.lowercase()
        if (isMentraLiveName(name)) return DeviceClass.MENTRA_LIVE
        MentraSdkModel.forAdvertisedName(name)?.let { return it.deviceClass }
        if (lower.contains("eyevue")) return DeviceClass.EYEVUE
        if (lower.contains("xk one") || lower.contains("tunebuds") || lower.contains("ab mate")) {
            return DeviceClass.TUNEBUDS
        }
        if (lower.contains("heycyan") || lower.contains("cyan") || name.startsWith("O_") || name.startsWith("Q_") ||
            isHeyCyanModelName(name)
        ) {
            return DeviceClass.HEY_CYAN
        }
        if (NOT_META_GLASSES_NAME.containsMatchIn(name)) return DeviceClass.UNKNOWN
        if (META_NAME.containsMatchIn(name) || lower.contains("rayban") || lower.contains("ray-ban") || lower.contains("meta ray")) {
            return DeviceClass.META_RAYBAN
        }
        if (MYVU_NAME.containsMatchIn(name) || lower.contains("myvu") || lower.contains("star air") || lower.contains("starair")) {
            return DeviceClass.MEIZU_MYVU
        }
        if (isMemoMindName(lower)) return DeviceClass.MEMOMIND
        if (
            lower.contains("airpods") ||
            lower.contains("headset") ||
            lower.contains("headphones") ||
            lower.contains("earbuds") ||
            lower.contains("buds")
        ) {
            return DeviceClass.GENERIC_AUDIO
        }
        return DeviceClass.UNKNOWN
    }

    private val HEY_CYAN_MODEL_NAME = Regex("""^(?:M02S?|A02S)_|^CY \d{2}_""")

    /**
     * HeyCyan models that advertise their model name instead of "HeyCyan": M02S/A02S ("M02S_CA12", seen 2026-11-21
     * set to MYVU by hand, log_mwqmez5k), M02 without the S ("M02_3300", iPhone 13 test 2026-11-25) and the
     * AM01CY family ("CY 01_84CA", log_mwqq8cyw).
     */
    fun isHeyCyanModelName(name: String): Boolean = HEY_CYAN_MODEL_NAME.containsMatchIn(name)
}

/** Glasses set up as HeyCyan without HeyCyan's Bluetooth service; [family]: whose service they have, if known. */
data class MissingHeyCyanService(val family: DeviceClass?) {
    val reason: String
        get() = "They are set up as HeyCyan, but they don't have the Bluetooth service HeyCyan glasses use, so they " +
            "ignore the commands CyanBridge sends."
}
