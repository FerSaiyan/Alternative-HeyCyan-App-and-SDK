package com.fersaiyan.cyanbridge.ai.router

import android.content.Context
import android.os.SystemClock
import android.util.Log
import java.io.IOException
import java.util.concurrent.atomic.AtomicLong
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Request
import okhttp3.Response

/**
 * Opens the TLS connection to the Pro relay while a question is still being recorded, so the
 * question request reuses it instead of paying for the connection setup (most of it on mobile data).
 * It asks for the relay's static robots.txt (HEAD): served by the CDN edge, it runs no server code.
 */
object RelayConnectionWarmer {
    private const val TAG = "RelayWarmup"
    /** A pooled connection stays open for minutes; warming more often than this adds nothing. */
    private const val MIN_INTERVAL_MS = 20_000L
    private val lastWarmAtMs = AtomicLong(-MIN_INTERVAL_MS)

    fun warm(context: Context) {
        val now = SystemClock.elapsedRealtime()
        val last = lastWarmAtMs.get()
        if (now - last < MIN_INTERVAL_MS || !lastWarmAtMs.compareAndSet(last, now)) return
        val baseUrl = runCatching { AiProviderPrefs.getRelayBaseUrl(context) }.getOrNull()
            ?.trim()?.trimEnd('/')?.takeIf { it.startsWith("https://") || it.startsWith("http://") }
            ?: return
        val request = runCatching { Request.Builder().url("$baseUrl/robots.txt").head().build() }.getOrNull() ?: return
        UrlConnectionHttpTransport.client.newCall(request).enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                Log.d(TAG, "Relay warm-up failed: ${e.javaClass.simpleName}")
            }

            override fun onResponse(call: Call, response: Response) {
                response.close()
                Log.d(TAG, "Relay connection warm (${SystemClock.elapsedRealtime() - now} ms)")
            }
        })
    }
}
