package com.fersaiyan.cyanbridge.glasses.offlineauth.server

/**
 * The HeyCyan device-auth signing API: fetches a server-signed ticket for a given device.
 *
 * The two device-auth endpoints. The offline *ticket* (longer window) is preferred because
 * it can be cached and replayed within its validity; the online *auth* (short window) is the fallback.
 * Implementations build the request envelope the vendor server expects (see [HeyCyanServerAuthClient]).
 */
interface HeyCyanServerAuthApi {

    /** Longer-window offline ticket (cacheable). [challenge] is the glasses-issued challenge, if any. */
    suspend fun fetchTicket(mac: String, challenge: ByteArray): ServerSignedTicket

    /** Short-window online token; fallback when a ticket is unavailable. */
    suspend fun fetchOnlineAuth(mac: String, challenge: ByteArray): ServerSignedTicket
}

/** Raised when the signing server rejects or cannot fulfil the request; carries a reason for logs. */
class HeyCyanServerAuthException(
    val reason: Reason,
    message: String,
    cause: Throwable? = null,
) : Exception(message, cause) {
    enum class Reason {
        /** App id / credentials not recognized by the server (allowlisting pending). */
        NOT_AUTHORIZED,
        /** Account token rejected. */
        TOKEN_REJECTED,
        /** Network/transport failure reaching the server. */
        NETWORK,
        /** Server replied but the body was malformed or the signature did not decode to 256 bytes. */
        BAD_RESPONSE,
        /** Any other server-side error (non-zero return code). */
        SERVER_ERROR,
    }
}
