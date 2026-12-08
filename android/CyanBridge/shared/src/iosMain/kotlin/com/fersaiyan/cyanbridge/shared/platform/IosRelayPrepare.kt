package com.fersaiyan.cyanbridge.shared.platform

import com.fersaiyan.cyanbridge.shared.json.optString
import com.fersaiyan.cyanbridge.shared.json.parseJsonObject
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * Android 2.6.0 RelayPrepare on iOS. While a Pro question is still being recorded, asks the relay to prepare for it
 * (`POST /api/relay/prepare`): the server runs the login and quota check now, warms itself and returns a one-use
 * ticket that the question request sends as [TICKET_HEADER] to skip that check. The call also opens the pooled
 * connection ([IosHttpTransport]) the question reuses. Older servers answer 404 and the question goes through the
 * normal check.
 *
 * A newer relay also returns a ticket for the next reply request with each reply ([offerTicket]), so a question's
 * second relay call (the answer after the decision) skips the check too. Of two tickets the one that expires later
 * is kept.
 */
internal object IosRelayPrepare {
    const val TICKET_HEADER = "X-Relay-Ticket"
    private const val TAG = "RelayPrepare"
    /** The relay's ticket lifetime. */
    private const val TICKET_TTL_MS = 60_000L
    /** Upload time left for the question request before a ticket counts as expired. */
    private const val EXPIRY_MARGIN_MS = 10_000L
    /** A ticket with this much life left is reused instead of preparing again. */
    private const val REUSE_MIN_LEFT_MS = 25_000L

    private class Ticket(val value: String, val expiresAtElapsedMs: Long, val source: String)

    private val lock = SynchronizedObject()
    private var ticket: Ticket? = null
    private var inFlight = false
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** Starts a prepare for the next Pro question unless a fresh ticket is kept or one is on its way. */
    fun start(baseUrl: String = IosProAccountPlatform.relayBaseUrl, token: () -> String = { IosProAccountPlatform.apiToken() }) {
        val now = platformElapsedRealtimeMillis()
        val apiToken = runCatching(token).getOrDefault("").trim()
        val base = baseUrl.trim().trimEnd('/')
        if (apiToken.isBlank() || !(base.startsWith("https://") || base.startsWith("http://"))) return
        synchronized(lock) {
            val current = ticket
            if (current != null && current.expiresAtElapsedMs - now > REUSE_MIN_LEFT_MS) return
            if (inFlight) return
            inFlight = true
        }
        scope.launch {
            try {
                val response = IosHttpTransport.execute(
                    HttpRequest(
                        method = "POST",
                        url = "$base/api/relay/prepare",
                        headers = mapOf("Authorization" to "Bearer $apiToken", "Content-Type" to "application/json; charset=utf-8"),
                        body = "{}",
                        connectTimeoutMs = 7_000,
                        readTimeoutMs = 15_000,
                    ),
                )
                val value = if (response.isSuccessful) {
                    runCatching { parseJsonObject(response.body).optString("ticket") }.getOrNull()
                } else {
                    null
                }
                if (!value.isNullOrBlank() && value != "null") keep(Ticket(value, now + TICKET_TTL_MS, "prepare"))
                PlatformLogger.d(TAG, "Relay prepared status=${response.statusCode} ticket=${!value.isNullOrBlank()} (${platformElapsedRealtimeMillis() - now} ms)")
            } catch (failure: Throwable) {
                PlatformLogger.d(TAG, "Relay prepare failed: ${failure::class.simpleName}")
            } finally {
                synchronized(lock) { inFlight = false }
            }
        }
    }

    /**
     * A ticket a reply chained for the next reply request, expiring at [expiresAtEpochMs] (server clock). Its local
     * expiry is never later than the relay's ticket lifetime from now.
     */
    fun offerTicket(value: String, expiresAtEpochMs: Long) {
        if (value.isBlank()) return
        val left = (expiresAtEpochMs - platformCurrentTimeMillis()).coerceAtMost(TICKET_TTL_MS)
        if (left <= EXPIRY_MARGIN_MS) return
        keep(Ticket(value, platformElapsedRealtimeMillis() + left, "chained"))
        PlatformLogger.d(TAG, "Relay reply chained a ticket (${left / 1000} s left)")
    }

    /** Keeps [candidate] unless the kept ticket expires later (a fresh prepare is not replaced by an older one). */
    private fun keep(candidate: Ticket) = synchronized(lock) {
        val current = ticket
        if (current == null || candidate.expiresAtElapsedMs > current.expiresAtElapsedMs) ticket = candidate
    }

    /** The prepared ticket if it is still usable; taking it clears it (one request per ticket). */
    fun takeTicket(): String? {
        val taken = synchronized(lock) { ticket.also { ticket = null } } ?: return null
        val left = taken.expiresAtElapsedMs - platformElapsedRealtimeMillis()
        val usable = left - EXPIRY_MARGIN_MS > 0
        PlatformLogger.d(TAG, "Relay ticket ${if (usable) "used" else "expired"} source=${taken.source} (${left / 1000} s left)")
        return taken.value.takeIf { usable }
    }
}
