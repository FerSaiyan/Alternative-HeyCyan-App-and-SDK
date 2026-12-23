package com.fersaiyan.cyanbridge.glasses.offlineauth.server

import com.fersaiyan.cyanbridge.shared.platform.platformCurrentTimeMillis

/**
 * Session credentials the HeyCyan server issues via `encryption/getGlassesKey`: the key id named in
 * `X-Key-Id`, the 43-character `apiSecret` that keys the `X-Signature` HMAC, and the token used on
 * signed requests.
 *
 * The signing key is short-lived and fetched at runtime; it is never hard-coded or committed. For a
 * guest session, [requestToken] is the server-issued guest JWT; for an account session it falls back
 * to [accountToken].
 */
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

    /** Refreshes one minute early so a credential cannot expire mid-request. */
    fun isExpired(nowMs: Long = platformCurrentTimeMillis()): Boolean =
        expiresAtMs in 1 until (nowMs + 60_000L)
}
