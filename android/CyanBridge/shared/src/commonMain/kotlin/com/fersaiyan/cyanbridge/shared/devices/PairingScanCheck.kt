package com.fersaiyan.cyanbridge.shared.devices

/** How sure the scan row is about the glasses' family. */
enum class ScanEvidenceStrength {
    NONE,

    /** A name hint only (vendor name lists, family names): may warn, never skips a check. */
    NAME_HINT,

    /** A model name pattern specific to one family (e.g. HeyCyan "M02S_XXXX", "CY 01_XXXX"). */
    MODEL_NAME,

    /** The advert carries the family's own service or manufacturer id. */
    ADVERT,
}

data class ScanEvidence(val family: DeviceClass?, val strength: ScanEvidenceStrength)

enum class ScanCheckAction {
    /** Connect as chosen; no pre-connect check needed. */
    CONNECT,

    /** Connect after the short GATT check ([GlassesProtocolDetector]). */
    PROBE,

    /** Warn that the glasses look like [ScanCheck.suggested] before connecting. */
    WARN,
}

data class ScanCheck(val action: ScanCheckAction, val suggested: DeviceClass? = null)

/**
 * The instant, connection-free part of the pairing check: what the scan row already says about the glasses, and
 * whether the user's choice needs the slower GATT check or a warning. Names are only hints (vendors keep launching
 * models under new names); only advert services, manufacturer ids and family-specific model names count as proof.
 */
object PairingScanCheck {
    private val CAMERA_FAMILIES = setOf(
        DeviceClass.HEY_CYAN,
        DeviceClass.EYEVUE,
        DeviceClass.TUNEBUDS,
        DeviceClass.MOYOUNG_W620,
        DeviceClass.MEIZU_MYVU,
        DeviceClass.MEMOMIND,
    )

    /** Families checked with the GATT probe when the scan cannot confirm them. */
    private val PROBED_FAMILIES = setOf(
        DeviceClass.HEY_CYAN,
        DeviceClass.EYEVUE,
        DeviceClass.TUNEBUDS,
        DeviceClass.MOYOUNG_W620,
    )

    fun evidence(
        name: String?,
        serviceUuids: Collection<String> = emptyList(),
        manufacturerCompanyIds: Set<Int> = emptySet(),
        manufacturerData: Map<Int, ByteArray> = emptyMap(),
        address: String? = null,
    ): ScanEvidence {
        BleDeviceClassifier.classifyByGattServices(serviceUuids)?.let { return ScanEvidence(it, ScanEvidenceStrength.ADVERT) }
        val companyIds = manufacturerCompanyIds + manufacturerData.keys
        if (BleDeviceClassifier.isTuneBudsCompanyId(companyIds)) {
            return ScanEvidence(DeviceClass.TUNEBUDS, ScanEvidenceStrength.ADVERT)
        }
        val trimmed = name?.trim()?.takeIf { it.isNotEmpty() } ?: BleDeviceClassifier.nameFromManufacturerData(manufacturerData).orEmpty()
        BleDeviceClassifier.familyByAdvert(serviceUuids.toSet(), companyIds, manufacturerData, trimmed, address)
            ?.let { return ScanEvidence(it, ScanEvidenceStrength.ADVERT) }
        if (BleDeviceClassifier.isHeyCyanModelName(trimmed)) return ScanEvidence(DeviceClass.HEY_CYAN, ScanEvidenceStrength.MODEL_NAME)
        val byName = BleDeviceClassifier.guessDeviceClass(trimmed)
        if (byName != DeviceClass.UNKNOWN && byName != DeviceClass.GENERIC_AUDIO) {
            return ScanEvidence(byName, ScanEvidenceStrength.NAME_HINT)
        }
        GlassesNameHints.hintedFamily(trimmed)?.let { return ScanEvidence(it, ScanEvidenceStrength.NAME_HINT) }
        return ScanEvidence(null, ScanEvidenceStrength.NONE)
    }

    fun decide(chosen: DeviceClass, evidence: ScanEvidence): ScanCheck {
        val family = evidence.family
        val proof = evidence.strength == ScanEvidenceStrength.ADVERT || evidence.strength == ScanEvidenceStrength.MODEL_NAME
        return when {
            family == chosen && proof -> ScanCheck(ScanCheckAction.CONNECT)
            // Meta's own services are not ours to know, but another family's are: other brands chosen as Meta (13 support
            // reports) fail later in Meta AI without a hint. Only a Meta name skips the check.
            chosen == DeviceClass.META_RAYBAN -> when (family) {
                DeviceClass.META_RAYBAN -> ScanCheck(ScanCheckAction.CONNECT)
                in CAMERA_FAMILIES -> ScanCheck(ScanCheckAction.WARN, family)
                else -> ScanCheck(ScanCheckAction.PROBE)
            }
            // MYVU and MemoMind have no GATT check of ours: a scan row that looks like other camera glasses warns.
            chosen == DeviceClass.MEIZU_MYVU || chosen == DeviceClass.MEMOMIND ->
                if (family != null && family != chosen && family in CAMERA_FAMILIES) {
                    ScanCheck(ScanCheckAction.WARN, family)
                } else {
                    ScanCheck(ScanCheckAction.CONNECT)
                }
            chosen in PROBED_FAMILIES ->
                if (family != null && family != chosen && evidence.strength == ScanEvidenceStrength.ADVERT) {
                    ScanCheck(ScanCheckAction.WARN, family)
                } else {
                    ScanCheck(ScanCheckAction.PROBE)
                }
            else -> ScanCheck(ScanCheckAction.CONNECT)
        }
    }

    /**
     * The "Pair Meta glasses" button skips the scan list, so the scan-row check above never sees it. When other
     * glasses are already set up, return their family so the button can warn first (log_mx2atz9q: a working HeyCyan
     * BV200 switched to Meta and lost its connection). Null: nothing to protect.
     */
    fun savedGlassesBeforeMetaSetup(saved: DeviceProfile?, metaProfileId: String): DeviceClass? {
        val family = saved?.selectedClass ?: return null
        return family.takeIf {
            saved.macAddress != metaProfileId && family != DeviceClass.META_RAYBAN && family != DeviceClass.UNKNOWN
        }
    }
}
