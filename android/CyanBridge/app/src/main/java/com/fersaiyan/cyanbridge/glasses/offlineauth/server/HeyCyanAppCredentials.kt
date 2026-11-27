package com.fersaiyan.cyanbridge.glasses.offlineauth.server

 








data class HeyCyanAppCredentials(
    val keyId: String,
    val apiSecret: String,
    val accountToken: String,
    val requestToken: String = accountToken,
    val apiKey: String = "",
    val expiresAtMs: Long = 0L,
) {
    val isUsable: Boolean
        get() = keyId.isNotBlank() && apiSecret.isNotBlank() && requestToken.isNotBlank()

     
    fun isExpired(nowMs: Long = System.currentTimeMillis()): Boolean =
        expiresAtMs in 1 until (nowMs + 60_000L)
}
