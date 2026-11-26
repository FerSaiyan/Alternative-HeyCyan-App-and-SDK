package com.fersaiyan.cyanbridge.shared.devices

import com.fersaiyan.cyanbridge.shared.devices.tunebuds.TuneBudsProtocol

/**
 * The glasses' classic Bluetooth (BR/EDR) address in the form the customization service expects:
 * six uppercase hex pairs joined by colons, `AA:BB:CC:DD:EE:FF`.
 *
 * A custom firmware build is tied to this address, so it must be the unit's own classic address and the
 * same on Android and iOS. Never use a BLE scan address (it can differ from the classic one) or an iOS
 * peripheral identifier (a per-phone UUID); [normalize] rejects UUIDs and other non-MAC strings.
 */
object UnitMac {
    private val SEPARATED = Regex("^[0-9A-Fa-f]{2}([:-])[0-9A-Fa-f]{2}(\\1[0-9A-Fa-f]{2}){4}$")
    private val PLAIN = Regex("^[0-9A-Fa-f]{12}$")

    /**
     * `AA:BB:CC:DD:EE:FF` from `aa:bb:cc:dd:ee:ff`, `AA-BB-CC-DD-EE-FF` or `AABBCCDDEEFF`; null for anything else,
     * including the all-zero and broadcast addresses.
     */
    fun normalize(raw: String?): String? {
        val text = raw?.trim() ?: return null
        val hex = when {
            SEPARATED.matches(text) -> text.filter { it != ':' && it != '-' }
            PLAIN.matches(text) -> text
            else -> return null
        }.uppercase()
        if (hex == "000000000000" || hex == "FFFFFFFFFFFF") return null
        return hex.chunked(2).joinToString(":")
    }

    /** Six address bytes, most significant first. */
    fun fromBytes(bytes: ByteArray): String? {
        if (bytes.size != 6) return null
        return normalize(bytes.joinToString("") { (it.toInt() and 0xFF).toString(16).padStart(2, '0') })
    }

    /** HeyCyan: the address string the bundled vendor SDK reports for the glasses' classic Bluetooth. */
    fun fromHeyCyanSdk(reported: String?): String? = normalize(reported)

    /**
     * EyeVue: the RCSP target-info EDR address attribute. Its first six bytes are the address, least significant
     * byte first.
     */
    fun fromRcspEdrAttribute(value: ByteArray): String? =
        if (value.size >= 6) fromBytes(value.copyOfRange(0, 6).reversedArray()) else null

    /** TuneBuds: the classic address carried in the BLE advert's manufacturer data. */
    fun fromTuneBudsAdvert(manufacturerData: ByteArray): String? =
        runCatching { TuneBudsProtocol.deriveClassicAddress(manufacturerData) }.getOrNull()?.let(::normalize)
}
