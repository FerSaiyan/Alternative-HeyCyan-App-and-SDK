package com.fersaiyan.cyanbridge.glasses.offlineauth

import com.fersaiyan.cyanbridge.shared.devices.UnitMac

/**
 * Picks the glasses' own address for the activation ticket from the sources a platform can read before the
 * glasses are activated, in a fixed order of trust, and cross-checks it against the advertised name.
 *
 * A ticket is signed for one address. iPhones are not given the glasses' Bluetooth LE address, so the iPhone
 * uses the address the glasses report over Bluetooth, which matches on units whose two addresses are the same.
 * The advertised name ends in the last four hex digits of the LE address, so it confirms (or contradicts) the
 * last four digits of a reported address without being a full address itself. Android knows the LE address and
 * does not need this.
 */
object HeyCyanActivationAddress {

    /** A candidate address and a short, address-free name for where it came from (e.g. `bt_report`). */
    data class Candidate(val source: String, val raw: String?)

    data class Resolved(
        val mac: String,
        val source: String,
        /** Whether the name's `_XXXX` suffix matches the address; null when the name has no such suffix. */
        val nameConfirmed: Boolean?,
    )

    /**
     * The first [candidates] entry that is a valid unit address ([UnitMac.normalize]: six bytes, not all-zero,
     * not broadcast, not a per-phone UUID), paired with its source and the [bleName] cross-check. Null when no
     * candidate is usable.
     */
    fun resolve(candidates: List<Candidate>, bleName: String?): Resolved? {
        for (candidate in candidates) {
            val mac = UnitMac.normalize(candidate.raw) ?: continue
            return Resolved(mac, candidate.source, nameConfirms(bleName, mac))
        }
        return null
    }

    /**
     * True or false when [bleName] ends in `_XXXX`, comparing those four hex digits to [mac]'s last four; null
     * when the name carries no such suffix (nothing to confirm).
     */
    fun nameConfirms(bleName: String?, mac: String): Boolean? {
        val suffix = NAME_SUFFIX.find(bleName?.trim().orEmpty())?.groupValues?.get(1) ?: return null
        return suffix.equals(mac.filter { it != ':' }.takeLast(4), ignoreCase = true)
    }

    /** The address with its three middle bytes hidden, for a support report: `A4:C1:**:**:**:7F`. */
    fun masked(mac: String): String {
        val parts = mac.split(":")
        if (parts.size != 6) return "**"
        return listOf(parts[0], parts[1], "**", "**", "**", parts[5]).joinToString(":")
    }

    private val NAME_SUFFIX = Regex("_([0-9A-Fa-f]{4})$")
}
