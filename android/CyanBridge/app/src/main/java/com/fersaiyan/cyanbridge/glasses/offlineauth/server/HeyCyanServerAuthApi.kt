package com.fersaiyan.cyanbridge.glasses.offlineauth.server

 






interface HeyCyanServerAuthApi {

     
    suspend fun fetchTicket(mac: String, challenge: ByteArray): ServerSignedTicket

     
    suspend fun fetchOnlineAuth(mac: String, challenge: ByteArray): ServerSignedTicket
}

 
class HeyCyanServerAuthException(
    val reason: Reason,
    message: String,
    cause: Throwable? = null,
) : Exception(message, cause) {
    enum class Reason {
         
        NOT_AUTHORIZED,
         
        TOKEN_REJECTED,
         
        NETWORK,
         
        BAD_RESPONSE,
         
        SERVER_ERROR,
    }
}
