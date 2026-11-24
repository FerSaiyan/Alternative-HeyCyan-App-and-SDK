package com.fersaiyan.cyanbridge.glasses.offlineauth.server

import com.fersaiyan.cyanbridge.BuildConfig
import com.fersaiyan.cyanbridge.shared.prefs.AppPrefs

 




 
class PrefsTicketStore : HeyCyanTicketCache.Store {
    override fun read(mac: String): String? = AppPrefs.DeviceProfile.serverAuthTicket[mac].get()
    override fun write(mac: String, value: String) = AppPrefs.DeviceProfile.serverAuthTicket[mac].set(value)
    override fun remove(mac: String) = AppPrefs.DeviceProfile.serverAuthTicket[mac].set(null)
}

 
object HeyCyanServerAuthConfigProvider {
    fun fromBuildConfig(): HeyCyanServerAuthConfig = HeyCyanServerAuthConfig(
        baseUrl = BuildConfig.HEYCYAN_AUTH_BASE_URL,
        altBaseUrl = BuildConfig.HEYCYAN_AUTH_ALT_BASE_URL,
        appId = BuildConfig.HEYCYAN_AUTH_APP_ID,
        accountToken = BuildConfig.HEYCYAN_AUTH_TOKEN,
    )

     
    fun isActive(): Boolean =
        AppPrefs.DeviceProfile.serverTicketAuthEnabled.get() && fromBuildConfig().isProvisioned
}
