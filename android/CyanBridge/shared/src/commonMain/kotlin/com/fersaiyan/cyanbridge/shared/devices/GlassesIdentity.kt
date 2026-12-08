package com.fersaiyan.cyanbridge.shared.devices

/**
 * What connected glasses report about their own model, sent with customization requests and shown in the
 * device info. Every field is a value the glasses reported; null when they reported nothing. Nothing is
 * derived from the Bluetooth name or guessed from another field.
 */
data class GlassesIdentity(
    /**
     * The model code the vendor's update service knows the unit by: EyeVue project + customer (`S3CY02`),
     * TuneBuds project id from the advertisement (`562E`), HeyCyan hardware label (`AM01G1_V9.2`).
     */
    val deviceModelCode: String? = null,
    /** The model string the glasses report about themselves (TuneBuds device info). */
    val modelString: String? = null,
    /** Firmware version of the camera coprocessor (EyeVue Wi-Fi/camera chip, TuneBuds camera chip). */
    val cameraVersion: String? = null,
    /** Camera coprocessor type: [COPROCESSOR_V821], [COPROCESSOR_TXW], [COPROCESSOR_REALTEK] or [COPROCESSOR_NONE]. */
    val coprocessor: String? = null,
) {
    companion object {
        const val COPROCESSOR_NONE = "none"
        const val COPROCESSOR_V821 = "v821"
        const val COPROCESSOR_TXW = "txw"
        const val COPROCESSOR_REALTEK = "realtek"

        private val MODEL_CODE = Regex("^[A-Za-z0-9._-]{1,64}$")
        private val MODEL_STRING = Regex("^[A-Za-z0-9 ._()+-]{1,64}$")
        private val VERSION = Regex("^[A-Za-z0-9._-]{1,128}$")

        /** A model code as sent to the service (upper-case), or null when blank or malformed. */
        fun modelCode(raw: String?): String? = raw?.trim()?.takeIf { MODEL_CODE.matches(it) }?.uppercase()

        /** A self-reported model string, or null when blank or malformed. */
        fun modelString(raw: String?): String? = raw?.trim()?.takeIf { MODEL_STRING.matches(it) }

        /** A reported version, or null when blank or malformed. */
        fun version(raw: String?): String? = raw?.trim()?.takeIf { VERSION.matches(it) }

        /** EyeVue: the update code is project + customer (`S3` + `CY02`); null unless both were reported. */
        fun eyevueModelCode(project: String?, customer: String?): String? {
            val p = project?.trim().orEmpty()
            val c = customer?.trim().orEmpty()
            if (p.isEmpty() || c.isEmpty()) return null
            return modelCode(p + c)
        }

        /** TuneBuds: the camera coprocessor type the glasses report (0xE0), as a wire token; null when unknown. */
        fun tuneBudsCoprocessor(type: Int?): String? = when (type) {
            0 -> COPROCESSOR_NONE
            1 -> COPROCESSOR_V821
            2 -> COPROCESSOR_TXW
            3 -> COPROCESSOR_REALTEK
            else -> null
        }
    }
}
