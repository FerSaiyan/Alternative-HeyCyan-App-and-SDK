package com.fersaiyan.cyanbridge.shared.glasses

/**
 * Whether a VPN carries this app's plain sockets ([coversApp]: the app's default network is a VPN). Android's public
 * API does not say whether the VPN allows bypassing.
 */
data class SyncVpnState(val coversApp: Boolean)

 





object GlassesSyncVpnHint {
    /**
     * A message when a VPN covers the app (else null). [glassesReached] (the Wi-Fi Direct link to the glasses came up
     * and then the sync failed) makes it the *most likely* cause — a strong, specific hint. When the glasses were not
     * reached, a full-tunnel VPN can still break P2P discovery/connection outright (field AM01W logs 2026-11-24, VPN
     * on, glasses never seen), so give a softer "a VPN is active and may be the cause" hint instead of nothing.
     */
    fun message(vpn: SyncVpnState, glassesReached: Boolean): String? {
        if (!vpn.coversApp) return null
        return if (glassesReached) {
            "Your VPN is most likely blocking the connection to the glasses. Pause the VPN while syncing, or " +
                "exclude CyanBridge (or allow local network access) in the VPN app, then sync again."
        } else {
            "A VPN is active and may be blocking the connection to the glasses. If the sync keeps failing, pause the " +
                "VPN while syncing (or allow local network access / exclude CyanBridge in the VPN app), then sync again."
        }
    }
}
