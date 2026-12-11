package com.fersaiyan.cyanbridge.devices

import android.content.Context
import android.util.Log
import com.fersaiyan.cyanbridge.ai.router.AiProviderPrefs
import com.fersaiyan.cyanbridge.shared.devices.GlassesCatalog
import com.fersaiyan.cyanbridge.shared.devices.GlassesNameHints
import com.fersaiyan.cyanbridge.shared.prefs.AppPrefs
import com.fersaiyan.cyanbridge.shared.prefs.get
import com.fersaiyan.cyanbridge.shared.prefs.set
import java.net.HttpURLConnection
import java.net.URL
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * Loads the vendor glasses scan-name hints the website serves (/api/public/glasses-catalog) into
 * [GlassesNameHints], refreshing about weekly. The hints only pre-select a family in the pairing scan
 * list; the advertised service UUID / company id stays authoritative, so this never blocks pairing and
 * the built-in lists cover an offline phone or a failed fetch.
 */
object GlassesCatalogClient {
    private const val TAG = "GlassesCatalog"
    private const val REFRESH_INTERVAL_MS = 7L * 24 * 60 * 60 * 1000

    /** Apply the cached catalogue at startup, then refresh from the website when it is due. */
    fun loadAndRefresh(context: Context) {
        applyCached(context)
        val lastFetch = AppPrefs.GlassesCatalog.lastFetch[context]
        val now = System.currentTimeMillis()
        if (lastFetch != 0L && now - lastFetch < REFRESH_INTERVAL_MS) return
        CoroutineScope(Dispatchers.IO).launch { runCatching { refresh(context) }.onFailure { Log.w(TAG, "refresh failed", it) } }
    }

    private fun applyCached(context: Context) {
        val cached = AppPrefs.GlassesCatalog.payload[context]
        if (cached.isEmpty()) return
        GlassesCatalog.parse(cached)?.let { GlassesNameHints.update(it) }
            ?: Log.w(TAG, "cached catalogue did not parse; keeping built-in hints")
    }

    private fun refresh(context: Context) {
        val url = URL("${AiProviderPrefs.getRelayBaseUrl(context).trimEnd('/')}/api/public/glasses-catalog")
        val connection = (url.openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 5000
            readTimeout = 5000
            val etag = AppPrefs.GlassesCatalog.etag[context]
            if (etag.isNotEmpty()) setRequestProperty("If-None-Match", etag)
        }
        try {
            when (val code = connection.responseCode) {
                HttpURLConnection.HTTP_NOT_MODIFIED -> {
                    AppPrefs.GlassesCatalog.lastFetch[context] = System.currentTimeMillis()
                    Log.i(TAG, "catalogue unchanged (304)")
                }
                HttpURLConnection.HTTP_OK -> {
                    val body = connection.inputStream.bufferedReader().use { it.readText() }
                    val catalog = GlassesCatalog.parse(body)
                    if (catalog == null) {
                        Log.w(TAG, "fetched catalogue did not parse; keeping current hints")
                        return
                    }
                    GlassesNameHints.update(catalog)
                    AppPrefs.GlassesCatalog.payload[context] = body
                    connection.getHeaderField("ETag")?.let { AppPrefs.GlassesCatalog.etag[context] = it }
                    AppPrefs.GlassesCatalog.lastFetch[context] = System.currentTimeMillis()
                    Log.i(TAG, "catalogue updated (version=${catalog.version})")
                }
                else -> Log.w(TAG, "catalogue fetch HTTP $code")
            }
        } finally {
            connection.disconnect()
        }
    }
}
