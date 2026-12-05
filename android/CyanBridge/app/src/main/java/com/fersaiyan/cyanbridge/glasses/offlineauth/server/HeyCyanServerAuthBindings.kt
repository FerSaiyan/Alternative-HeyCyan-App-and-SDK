package com.fersaiyan.cyanbridge.glasses.offlineauth.server

import com.fersaiyan.cyanbridge.BuildConfig
import com.fersaiyan.cyanbridge.shared.prefs.AppPrefs

/**
 * Android bindings for the server-ticket auth path: the prefs-backed ticket store and the build-time
 * configuration. Kept out of the pure classes so those stay JVM-unit-testable.
 */

/** [HeyCyanTicketCache.Store] backed by the app preferences (ticket = server signature, not a secret). */
class PrefsTicketStore : HeyCyanTicketCache.Store {
    override fun read(mac: String): String? = AppPrefs.DeviceProfile.serverAuthTicket[mac].get()
    override fun write(mac: String, value: String) = AppPrefs.DeviceProfile.serverAuthTicket[mac].set(value)
    override fun remove(mac: String) = AppPrefs.DeviceProfile.serverAuthTicket[mac].set(null)
}

/** Reads the build-time HeyCyan auth configuration (empty/inert unless provisioned at build time). */
object HeyCyanServerAuthConfigProvider {
    fun fromBuildConfig(): HeyCyanServerAuthConfig {
        val base = BuildConfig.HEYCYAN_AUTH_BASE_URL
        val appId = BuildConfig.HEYCYAN_AUTH_APP_ID
        // Only resolve (and, if needed, mint) the device token for a provisioned build, so a default
        // build stays inert and never writes a pref.
        val token = if (base.isNotBlank() && appId.isNotBlank()) deviceToken() else ""
        return HeyCyanServerAuthConfig(
            baseUrl = base,
            altBaseUrl = BuildConfig.HEYCYAN_AUTH_ALT_BASE_URL,
            appId = appId,
            accountToken = token,
        )
    }

    /** True when both the manual pref is on and HeyCyan has provisioned our app id. */
    fun isActive(): Boolean =
        AppPrefs.DeviceProfile.serverTicketAuthEnabled.get() && fromBuildConfig().isProvisioned

    /**
     * The token sent to getGlassesKey. A real account token baked in at build time wins; otherwise a
     * per-install 32-hex token is minted once and persisted, so each install is its own identity to the
     * vendor (no shared guest constant in the app). Minting is atomic and idempotent.
     */
    @Synchronized
    fun deviceToken(): String {
        BuildConfig.HEYCYAN_AUTH_TOKEN.takeIf { it.isNotBlank() }?.let { return it }
        val pref = AppPrefs.DeviceProfile.serverAuthDeviceToken
        pref.get().takeIf { it.isNotBlank() }?.let { return it }
        val minted = mintDeviceToken()
        pref.set(minted)
        return minted
    }

    private fun mintDeviceToken(): String {
        val rnd = java.security.SecureRandom()
        val hex = "0123456789abcdef"
        return buildString(32) { repeat(32) { append(hex[rnd.nextInt(16)]) } }
    }
}
