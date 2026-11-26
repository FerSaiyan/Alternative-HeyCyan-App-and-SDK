package com.fersaiyan.cyanbridge.glasses.offlineauth.server

 












data class HeyCyanServerAuthConfig(
     
    val baseUrl: String,
     
    val appId: String,
     
    val accountToken: String,
     
    val altBaseUrl: String = "",
     



    val bootstrapKeyId: String = "",
    val bootstrapSecret: String = "",
) {
     
    val isProvisioned: Boolean
        get() = baseUrl.isNotBlank() && appId.isNotBlank() && bootstrapKeyId.isNotBlank() && bootstrapSecret.isNotBlank()

     
    fun baseUrlFor(global: Boolean): String =
        if (global && altBaseUrl.isNotBlank()) altBaseUrl else baseUrl

    companion object {
         
        val DISABLED = HeyCyanServerAuthConfig(baseUrl = "", appId = "", accountToken = "")
    }
}
