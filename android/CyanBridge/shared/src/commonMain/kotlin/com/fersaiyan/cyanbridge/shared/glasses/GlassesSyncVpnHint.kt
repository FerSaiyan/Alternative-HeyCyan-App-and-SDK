package com.fersaiyan.cyanbridge.shared.glasses

/**
 * Whether a VPN carries this app's plain sockets ([coversApp]: the app's default network is a VPN). Android's public
 * API does not say whether the VPN allows bypassing.
 */
data class SyncVpnState(val coversApp: Boolean)

 





object GlassesSyncVpnHint {
    /** Null unless a VPN covers the app and the Wi-Fi Direct link to the glasses had come up ([glassesReached]). */
    fun message(vpn: SyncVpnState, glassesReached: Boolean): String? {
        if (!vpn.coversApp || !glassesReached) return null
        return "Your VPN is most likely blocking the connection to the glasses. Pause the VPN while syncing, or " +
            "exclude CyanBridge (or allow local network access) in the VPN app, then sync again."
    }
}
