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
        "Charge the glasses to at least $MIN_PERCENT% before updating" + (percent?.let { " (now $it%)" } ?: "") + "."
}
