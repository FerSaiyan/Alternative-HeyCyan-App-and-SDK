package com.fersaiyan.cyanbridge.glasses.offlineauth.server

import com.fersaiyan.cyanbridge.glasses.offlineauth.AuthResponse
import com.fersaiyan.cyanbridge.glasses.offlineauth.GlassesAuthTransport
import com.fersaiyan.cyanbridge.glasses.offlineauth.OfflineUnlockResult

 
enum class ServerUnlockResult {
     
    SUCCESS,

     
    NOT_CONNECTED,

     
    NOT_PROVISIONED,

     
    AUTH_REJECTED,

     
    SERVER_UNAVAILABLE,

     
    TRANSPORT_ERROR,
    ;

     
    fun toOfflineResult(): OfflineUnlockResult = when (this) {
        SUCCESS -> OfflineUnlockResult.SUCCESS
        NOT_CONNECTED -> OfflineUnlockResult.NOT_CONNECTED
        AUTH_REJECTED -> OfflineUnlockResult.AUTH_FAILED
        SERVER_UNAVAILABLE -> OfflineUnlockResult.TRANSPORT_ERROR
        TRANSPORT_ERROR -> OfflineUnlockResult.TRANSPORT_ERROR
        NOT_PROVISIONED -> OfflineUnlockResult.DISABLED
    }
}

 













class HeyCyanServerGateUnlocker(
    private val transport: GlassesAuthTransport,
    private val api: HeyCyanServerAuthApi,
    private val cache: HeyCyanTicketCache,
    private val config: HeyCyanServerAuthConfig,
     
    private val preferTicket: Boolean = true,
    private val log: (String) -> Unit = {},
) {
    val steps: List<String> get() = _steps
    private val _steps = mutableListOf<String>()

    suspend fun unlock(mac: String): ServerUnlockResult {
        _steps.clear()
        if (!config.isProvisioned) {
            step("not-provisioned")
            return ServerUnlockResult.NOT_PROVISIONED
        }
        if (!transport.isConnected()) {
            step("not-connected")
            return ServerUnlockResult.NOT_CONNECTED
        }
        return try {
            run(mac)
        } catch (e: HeyCyanServerAuthException) {
            step("server-error:${e.reason}")
            ServerUnlockResult.SERVER_UNAVAILABLE
        } catch (t: Throwable) {
            step("transport-error:${t.message}")
            ServerUnlockResult.TRANSPORT_ERROR
        }
    }

    private suspend fun run(mac: String): ServerUnlockResult {
        val cached = cache.getValid(mac)
        val ticket = if (cached != null) {
            step("cache-hit")
            cached
        } else {
            step("cache-miss")
            val challenge = requestChallenge()
            val fetched = if (preferTicket) api.fetchTicket(mac, challenge) else api.fetchOnlineAuth(mac, challenge)
            cache.put(fetched)
            step("fetched-ticket")
            fetched
        }

        val frame = HeyCyanServerAuthFrames.serverSignatureFrame(
            ticket.issuedEpoch, ticket.expiresEpoch, ticket.signature,
        )
        val resp: AuthResponse = transport.send(frame)
        return if (HeyCyanServerAuthFrames.isAuthAccepted(resp.payload)) {
            step("gate-opened")
            ServerUnlockResult.SUCCESS
        } else {
             
             
             
            step("auth-rejected")
            ServerUnlockResult.AUTH_REJECTED
        }
    }

     



    private suspend fun requestChallenge(): ByteArray {
        val resp = transport.send(HeyCyanServerAuthFrames.challengeRequestFrame())
        val challenge = HeyCyanServerAuthFrames.challengeFromReply(resp.payload) ?: ByteArray(0)
        step("challenge:${challenge.size}B")
        return challenge
    }

    private fun step(s: String) {
        _steps += s
        log(s)
    }
}
