package com.fersaiyan.cyanbridge.ai.router

import android.content.Context
import android.os.SystemClock
import android.util.Log
import com.fersaiyan.cyanbridge.agent.ProSubscriptionServerPrefs
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONObject

/**
 * While a Pro question is still being recorded, asks the relay to prepare for it
 * (`POST /api/relay/prepare`): the server runs the login and quota check now, warms itself and
 * returns a one-use ticket that the question request sends as [TICKET_HEADER] to skip that check.
 * The call also opens the pooled connection the question reuses. Older servers answer 404 and the
 * question goes through the normal check.
 *
 * A newer relay also returns a ticket for the next reply request with each reply
 * ([offerTicket]), so a question's second relay call (the answer after the decision) skips the
 * check too. Of two tickets the one that expires later is kept.
 */
object RelayPrepare {
    const val TICKET_HEADER = "X-Relay-Ticket"
    private const val TAG = "RelayPrepare"
    /** The relay's ticket lifetime. */
    private const val TICKET_TTL_MS = 60_000L
    /** Upload time left for the question request before a ticket counts as expired. */
    private const val EXPIRY_MARGIN_MS = 10_000L
    /** A ticket with this much life left is reused instead of preparing again. */
    private const val REUSE_MIN_LEFT_MS = 25_000L

    private class Ticket(val value: String, val expiresAtElapsedMs: Long, val source: String)

    private val ticket = AtomicReference<Ticket?>(null)
    private val inFlight = AtomicBoolean(false)

    fun start(context: Context) {
        val now = SystemClock.elapsedRealtime()
        val current = ticket.get()
        if (current != null && current.expiresAtElapsedMs - now > REUSE_MIN_LEFT_MS) return
        val token = runCatching { ProSubscriptionServerPrefs.getApiToken(context) }.getOrDefault("").trim()
        val baseUrl = runCatching { AiProviderPrefs.getRelayBaseUrl(context) }.getOrNull()?.trim()?.trimEnd('/')
        if (token.isBlank() || baseUrl == null || !(baseUrl.startsWith("https://") || baseUrl.startsWith("http://"))) return
        if (!inFlight.compareAndSet(false, true)) return
        val request = runCatching {
            Request.Builder()
                .url("$baseUrl/api/relay/prepare")
                .header("Authorization", "Bearer $token")
                .post("{}".toRequestBody("application/json; charset=utf-8".toMediaType()))
                .build()
        }.getOrNull()
        if (request == null) {
            inFlight.set(false)
            return
        }
        UrlConnectionHttpTransport.client.newCall(request).enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                inFlight.set(false)
                Log.d(TAG, "Relay prepare failed: ${e.javaClass.simpleName}")
            }

            override fun onResponse(call: Call, response: Response) {
                response.use {
                    val value = if (it.isSuccessful) {
                        runCatching { JSONObject(it.body?.string().orEmpty()).optString("ticket") }.getOrNull()
                    } else {
                        null
                    }
                    if (!value.isNullOrBlank() && value != "null") {
                        keep(Ticket(value, now + TICKET_TTL_MS, "prepare"))
                    }
                    Log.d(TAG, "Relay prepared status=${it.code} ticket=${!value.isNullOrBlank()} (${SystemClock.elapsedRealtime() - now} ms)")
                }
                inFlight.set(false)
            }
        })
    }

    /**
     * A ticket a reply chained for the next reply request, expiring at [expiresAtEpochMs] (server
     * clock). Its local expiry is never later than the relay's ticket lifetime from now.
     */
    fun offerTicket(value: String, expiresAtEpochMs: Long) {
        if (value.isBlank()) return
        val now = SystemClock.elapsedRealtime()
        val left = (expiresAtEpochMs - System.currentTimeMillis()).coerceAtMost(TICKET_TTL_MS)
        if (left <= EXPIRY_MARGIN_MS) return
        keep(Ticket(value, now + left, "chained"))
        Log.d(TAG, "Relay reply chained a ticket (${left / 1000} s left)")
    }

    /** Keeps [candidate] unless the kept ticket expires later (a fresh prepare is not replaced by an older one). */
    private fun keep(candidate: Ticket) {
        ticket.updateAndGet { current ->
            if (current == null || candidate.expiresAtElapsedMs > current.expiresAtElapsedMs) candidate else current
        }
    }

    /** The prepared ticket if it is still usable; taking it clears it (one request per ticket). */
    fun takeTicket(): String? {
        val taken = ticket.getAndSet(null) ?: return null
        val left = taken.expiresAtElapsedMs - SystemClock.elapsedRealtime()
        val usable = left - EXPIRY_MARGIN_MS > 0
        Log.d(TAG, "Relay ticket ${if (usable) "used" else "expired"} source=${taken.source} (${left / 1000} s left)")
        return taken.value.takeIf { usable }
    }
}
