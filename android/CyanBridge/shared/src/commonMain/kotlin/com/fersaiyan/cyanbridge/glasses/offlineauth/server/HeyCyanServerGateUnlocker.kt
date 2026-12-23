package com.fersaiyan.cyanbridge.glasses.offlineauth.server

import com.fersaiyan.cyanbridge.glasses.offlineauth.AuthResponse
import com.fersaiyan.cyanbridge.glasses.offlineauth.GlassesAuthTransport
import com.fersaiyan.cyanbridge.glasses.offlineauth.HeyCyanAuthProtocol
import com.fersaiyan.cyanbridge.glasses.offlineauth.OfflineUnlockResult
import com.fersaiyan.cyanbridge.shared.platform.platformCurrentTimeMillis

/** Terminal outcome of a server-ticket gate unlock attempt. */
enum class ServerUnlockResult {
    /** Gate flag set: the glasses accepted the server signature. */
    SUCCESS,

    /** Not connected over BLE. */
    NOT_CONNECTED,

    /** HeyCyan has not provisioned CyanBridge's app id yet; the path is inert (fall back). */
    NOT_PROVISIONED,

    /** The glasses refused the signature (bad or expired ticket, wrong MAC, or clock out of window). */
    AUTH_REJECTED,

    /** The signing server declined or was unreachable (see log for the reason). */
    SERVER_UNAVAILABLE,

    /** A BLE transport failure/timeout occurred mid-flow. */
    TRANSPORT_ERROR,
    ;

    /** Maps to the shared [OfflineUnlockResult] for use as the state machine's device-auth step. */
    fun toOfflineResult(): OfflineUnlockResult = when (this) {
        SUCCESS -> OfflineUnlockResult.SUCCESS
        NOT_CONNECTED -> OfflineUnlockResult.NOT_CONNECTED
        AUTH_REJECTED -> OfflineUnlockResult.AUTH_FAILED
        SERVER_UNAVAILABLE -> OfflineUnlockResult.TRANSPORT_ERROR
        TRANSPORT_ERROR -> OfflineUnlockResult.TRANSPORT_ERROR
        NOT_PROVISIONED -> OfflineUnlockResult.DISABLED
    }
}

/**
 * Drives the server-ticket gate unlock on current A02S/M02S HeyCyan builds, where the command gate is
 * opened only by a server-signed RSA token (cmd 0x72). It is the counterpart to the legacy symmetric
 * [com.fersaiyan.cyanbridge.glasses.offlineauth.HeyCyanOfflineAuthStateMachine], which does not open
 * the gate on these builds.
 *
 * Flow: set the glasses' clock to UTC+8 (cmd 0x40), then use a cached, still-valid ticket when
 * present (no network); otherwise, or when the glasses refuse the cached one, ask the glasses for a
 * challenge (cmd 0x72 mode 1), fetch a server-signed ticket, cache it, and present it (cmd 0x72
 * mode 2). A refused ticket is dropped from the cache. The clock is put back to the phone's time at
 * the end. On these builds the gate flag is volatile and does not survive a power cycle, so this runs
 * once per connection; the cached ticket means a reconnect usually costs no network call.
 *
 * Pure (suspend + the existing transport seam), so it runs against both the real SDK transport and an
 * in-JVM simulated unit in tests. No key is held or forged on the phone.
 */
class HeyCyanServerGateUnlocker(
    private val transport: GlassesAuthTransport,
    private val api: HeyCyanServerAuthApi,
    private val cache: HeyCyanTicketCache,
    private val config: HeyCyanServerAuthConfig,
    /** Whether to prefer the offline ticket endpoint (true) or the short online-auth endpoint. */
    private val preferTicket: Boolean = true,
    private val log: (String) -> Unit = {},
    /**
     * The vendor time record in the phone's own zone (see [HeyCyanAuthProtocol.CMD_CLOCK]), or null to
     * skip the clock steps. The glasses refuse the challenge and every ticket until their clock is set,
     * and they compare the ticket window against their clock as UTC+8 wall time (the zone byte is not
     * applied). So the clock is set to UTC+8 for the ticket and put back to the phone's time afterwards,
     * which keeps the glasses' own timestamps (photo/video names) in local time.
     */
    private val clockPayload: (() -> ByteArray)? = null,
    private val nowMillis: () -> Long = ::platformCurrentTimeMillis,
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
        val local = clockPayload ?: return runTicket(mac)
        setClock(
            { HeyCyanAuthProtocol.clockRecordInZone(local(), nowMillis(), HeyCyanAuthProtocol.TICKET_CLOCK_OFFSET_MINUTES) },
            "clock-set",
        )
        try {
            return runTicket(mac)
        } finally {
            setClock(local, "clock-restored")
        }
    }

    private suspend fun runTicket(mac: String): ServerUnlockResult {
        val cached = cache.getValid(mac)
        if (cached != null) {
            step("cache-hit")
            if (present(cached)) return ServerUnlockResult.SUCCESS
            // The clock was just set, so a refused cached ticket is not usable any more: drop it and
            // fetch a fresh one once.
            step("cached-ticket-rejected")
            cache.clear(mac)
        } else {
            step("cache-miss")
        }

        val challenge = requestChallenge()
        val fetched = if (preferTicket) api.fetchTicket(mac, challenge) else api.fetchOnlineAuth(mac, challenge)
        cache.put(fetched)
        step("fetched-ticket")
        if (present(fetched)) return ServerUnlockResult.SUCCESS
        // Never keep a ticket the glasses refused: re-presenting it would only be refused again.
        step("fresh-ticket-rejected")
        cache.clear(mac)
        return ServerUnlockResult.AUTH_REJECTED
    }

    /** Presents [ticket] (cmd 0x72 mode 2); true when the glasses accept it and open the gate. */
    private suspend fun present(ticket: ServerSignedTicket): Boolean {
        val frame = HeyCyanServerAuthFrames.serverSignatureFrame(
            ticket.issuedEpoch, ticket.expiresEpoch, ticket.signature,
        )
        val resp: AuthResponse = transport.send(frame)
        val accepted = HeyCyanServerAuthFrames.isAuthAccepted(resp.payload)
        step(if (accepted) "gate-opened" else "auth-rejected")
        return accepted
    }

    /** Best effort: a missing clock reply must not block the unlock (the ticket reply tells the outcome). */
    private suspend fun setClock(record: () -> ByteArray, label: String) {
        try {
            transport.send(HeyCyanAuthProtocol.clockFrame(record()))
            step(label)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (t: Throwable) {
            step("$label-failed:${t.message}")
        }
    }

    /**
     * cmd 0x72 mode 1: ask the glasses for their auth challenge. Returns the challenge bytes, or an
     * empty array if the device gives none (the server then relies on MAC + the time window alone).
     */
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
