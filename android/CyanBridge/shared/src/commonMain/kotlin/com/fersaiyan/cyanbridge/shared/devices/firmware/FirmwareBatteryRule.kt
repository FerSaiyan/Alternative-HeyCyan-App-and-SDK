package com.fersaiyan.cyanbridge.shared.devices.firmware

/**
 * The glasses battery every firmware update needs before it starts (owner rule 2026-12-07, every family: HeyCyan,
 * EyeVue Bluetooth and camera parts, TuneBuds): at least [MIN_PERCENT], charging or not. A flash that dies half-way
 * can leave the glasses unusable, and HeyCyan firmware does not check its own battery.
 *
 * No lower threshold while charging: EyeVue refuses its camera update below 50% even on the charger, and restarts
 * on the charger with Bluetooth off (the post-update reconnect would fail); TuneBuds' behaviour is unverified.
 */
object FirmwareBatteryRule {
    const val MIN_PERCENT = 50

    fun allows(percent: Int): Boolean = percent >= MIN_PERCENT

    /** The refusal shown when [allows] is false ([percent] null: the level could not be read). */
    fun refusal(percent: Int?): String =
        if (percent == null) "The glasses did not report their battery level. An update needs at least $MIN_PERCENT%. Reconnect them and try again."
        else "Charge the glasses to at least $MIN_PERCENT% before updating (now $percent%)."

    /** Why an update may not be sent now; null when it may. An unknown level refuses too. */
    fun check(percent: Int?): String? = if (percent != null && allows(percent)) null else refusal(percent)
}
