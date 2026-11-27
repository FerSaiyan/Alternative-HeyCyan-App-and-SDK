package com.fersaiyan.cyanbridge.glasses.offlineauth.server

import com.fersaiyan.cyanbridge.BuildConfig
import com.fersaiyan.cyanbridge.shared.prefs.AppPrefs

 




 
class PrefsTicketStore : HeyCyanTicketCache.Store {
    override fun read(mac: String): String? = AppPrefs.DeviceProfile.serverAuthTicket[mac].get()
    override fun write(mac: String, value: String) = AppPrefs.DeviceProfile.serverAuthTicket[mac].set(value)
    override fun remove(mac: String) = AppPrefs.DeviceProfile.serverAuthTicket[mac].set(null)
}

 
object HeyCyanServerAuthConfigProvider {
    fun fromBuildConfig(): HeyCyanServerAuthConfig {
        val base = BuildConfig.HEYCYAN_AUTH_BASE_URL
        val appId = BuildConfig.HEYCYAN_AUTH_APP_ID
         
         
        val token = if (base.isNotBlank() && appId.isNotBlank()) deviceToken() else ""
        return HeyCyanServerAuthConfig(
            baseUrl = base,
            altBaseUrl = BuildConfig.HEYCYAN_AUTH_ALT_BASE_URL,
            appId = appId,
            accountToken = token,
        )
    }

     
    fun isActive(): Boolean =
        AppPrefs.DeviceProfile.serverTicketAuthEnabled.get() && fromBuildConfig().isProvisioned

     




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
