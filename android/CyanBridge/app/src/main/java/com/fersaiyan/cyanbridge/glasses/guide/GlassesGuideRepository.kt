package com.fersaiyan.cyanbridge.glasses.guide

import android.content.Context
import android.net.Uri
import android.util.Log
import com.fersaiyan.cyanbridge.agent.ProSubscriptionServerPrefs
import com.fersaiyan.cyanbridge.ota.allowsDebugLocalHttp
import com.fersaiyan.cyanbridge.ota.firmwareRelayBaseUrl
import com.fersaiyan.cyanbridge.shared.glasses.guide.GlassesControlsGuide
import com.fersaiyan.cyanbridge.shared.glasses.guide.GuideCacheMeta
import com.fersaiyan.cyanbridge.shared.glasses.guide.GuideCachePolicy
import com.fersaiyan.cyanbridge.shared.glasses.guide.GuideFetchDecision
import com.fersaiyan.cyanbridge.shared.glasses.guide.GuideLoopPass
import com.fersaiyan.cyanbridge.shared.glasses.guide.GuideRequestKey
import com.fersaiyan.cyanbridge.shared.glasses.guide.parseGlassesControlsGuide
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/** A cached guide with the local files of its loops (missing entries: not downloaded yet). */
internal data class CachedGlassesGuide(
    val guide: GlassesControlsGuide,
    val meta: GuideCacheMeta,
    /** Gesture id → local MP4. */
    val videos: Map<String, File>,
    /** Gesture id → local PNG still. */
    val stills: Map<String, File>,
)

/** One guide reply from the server. */
internal sealed interface GuideHttpResult {
    data class Ok(val body: String, val etag: String?) : GuideHttpResult
    data object NotModified : GuideHttpResult
    data class Failed(val reason: String) : GuideHttpResult
}

/** The network side of [GlassesGuideRepository]; replaced in tests. */
internal interface GuideTransport {
    fun fetchGuide(request: GuideRequestKey, etag: String?): GuideHttpResult

    /** Downloads [url] into [target]; false when the server refused or it was too large, null without an answer. */
    fun download(url: String, target: File): Boolean?
}

/**
 * The controls guide of each pair of glasses, kept in app storage for offline use: the server reply
 * plus its MP4 loops and PNG stills, one folder per pair (normalized MAC). [refresh] asks the server
 * only when [GuideCachePolicy] says so, with `If-None-Match` when it has an ETag.
 */
internal class GlassesGuideRepository(
    private val root: File,
    private val transport: GuideTransport,
    private val now: () -> Long = System::currentTimeMillis,
) {
    constructor(context: Context) : this(File(context.filesDir, DIR), HttpGuideTransport(context.applicationContext))

    /** The cached guide for [mac], or null when there is none (or it no longer parses). */
    fun load(mac: String): CachedGlassesGuide? {
        val dir = dirFor(mac)
        val meta = readMeta(dir) ?: return null
        val body = File(dir, GUIDE_FILE).takeIf(File::isFile)?.readText() ?: return null
        val guide = parseGlassesControlsGuide(body) ?: return null
        val assets = File(dir, ASSETS_DIR)
        val videos = LinkedHashMap<String, File>()
        val stills = LinkedHashMap<String, File>()
        for (gesture in guide.gestures.values) {
            gesture.assets.mp4?.let { File(assets, assetFileName(it, "mp4")) }?.takeIf(File::isFile)?.let { videos[gesture.id] = it }
            gesture.assets.still?.let { File(assets, assetFileName(it, "png")) }?.takeIf(File::isFile)?.let { stills[gesture.id] = it }
        }
        return CachedGlassesGuide(guide, meta, videos, stills)
    }

    /**
     * Brings the cache for [mac] up to date for [request] and downloads missing loops. Returns the guide to
     * show: the fresh one, the confirmed cached one, or (offline, server trouble) the older cached one.
     */
    fun refresh(mac: String, request: GuideRequestKey): CachedGlassesGuide? {
        val dir = dirFor(mac)
        val cachedMeta = readMeta(dir)?.takeIf { File(dir, GUIDE_FILE).isFile }
        val effective = GuideCachePolicy.withKnownLayout(request, cachedMeta)
        when (val decision = GuideCachePolicy.decide(cachedMeta, effective, now())) {
            GuideFetchDecision.UseCache -> Unit
            is GuideFetchDecision.Revalidate, GuideFetchDecision.Fetch -> {
                val etag = (decision as? GuideFetchDecision.Revalidate)?.etag
                when (val reply = transport.fetchGuide(effective, etag)) {
                    is GuideHttpResult.Ok -> {
                        if (parseGlassesControlsGuide(reply.body) == null) {
                            Log.w(TAG, "guide reply is not a usable guide; keeping the cache")
                        } else {
                            dir.mkdirs()
                            writeAtomically(File(dir, GUIDE_FILE), reply.body)
                            writeMeta(dir, GuideCacheMeta(effective, reply.etag, now()), assetsCheckedAtMs = 0L)
                        }
                    }
                    GuideHttpResult.NotModified ->
                        if (cachedMeta != null && etag != null) {
                            writeMeta(dir, cachedMeta.copy(checkedAtMs = now()), readAssetsCheckedAt(dir))
                        }
                    is GuideHttpResult.Failed -> Log.i(TAG, "guide request failed (${reply.reason}); using the cache")
                }
            }
        }
        val current = load(mac) ?: return null
        downloadMissingAssets(dir, current)
        return load(mac)
    }

    /**
     * Fetches loops the cache lacks. A missing file is retried at most once a day, so glasses whose loops
     * are not published yet do not cause downloads on every connection. Files no longer used are removed.
     */
    private fun downloadMissingAssets(dir: File, cached: CachedGlassesGuide) {
        val assetsDir = File(dir, ASSETS_DIR)
        val wanted = LinkedHashMap<String, String>() // file name -> url
        for (gesture in cached.guide.gestures.values) {
            gesture.assets.mp4?.let { wanted[assetFileName(it, "mp4")] = it }
            gesture.assets.still?.let { wanted[assetFileName(it, "png")] = it }
        }
        assetsDir.listFiles()?.forEach { file -> if (file.name !in wanted) file.delete() }
        val missing = wanted.filterKeys { !File(assetsDir, it).isFile }
        if (missing.isEmpty()) return
        val lastTry = readAssetsCheckedAt(dir)
        val nowMs = now()
        if (lastTry in 1..nowMs && nowMs - lastTry < ASSET_RETRY_MS) return
        assetsDir.mkdirs()
        var saved = 0
        val pass = GuideLoopPass()
        for ((name, url) in missing) {
            val result = if (isAllowedAssetUrl(url)) transport.download(url, File(assetsDir, name)) else false
            if (result == true) saved++
            if (!pass.goOn(result)) break
        }
        if (saved < missing.size) Log.i(TAG, "guide loops: $saved of ${missing.size} downloaded")
        writeMeta(dir, cached.meta, assetsCheckedAtMs = nowMs)
    }

    private fun dirFor(mac: String): File = File(root, macKey(mac))

    private fun readMeta(dir: File): GuideCacheMeta? {
        val json = File(dir, META_FILE).takeIf(File::isFile)
            ?.let { runCatching { JSONObject(it.readText()) }.getOrNull() } ?: return null
        val key = GuideRequestKey(
            layout = json.optString("layout").takeIf { it.isNotEmpty() },
            hardware = json.optString("hw"),
            firmware = json.optString("fw"),
            locale = json.optString("locale"),
        )
        return GuideCacheMeta(key, json.optString("etag").takeIf { it.isNotEmpty() }, json.optLong("checked_at"))
    }

    private fun readAssetsCheckedAt(dir: File): Long =
        File(dir, META_FILE).takeIf(File::isFile)
            ?.let { runCatching { JSONObject(it.readText()).optLong("assets_checked_at") }.getOrNull() } ?: 0L

    private fun writeMeta(dir: File, meta: GuideCacheMeta, assetsCheckedAtMs: Long) {
        dir.mkdirs()
        val json = JSONObject()
            .put("layout", meta.key.layout.orEmpty())
            .put("hw", meta.key.hardware)
            .put("fw", meta.key.firmware)
            .put("locale", meta.key.locale)
            .put("etag", meta.etag.orEmpty())
            .put("checked_at", meta.checkedAtMs)
            .put("assets_checked_at", assetsCheckedAtMs)
        writeAtomically(File(dir, META_FILE), json.toString())
    }

    private fun writeAtomically(target: File, text: String) {
        val tmp = File(target.parentFile, target.name + ".tmp")
        tmp.writeText(text)
        if (!tmp.renameTo(target)) {
            target.delete()
            tmp.renameTo(target)
        }
    }

    companion object {
        private const val TAG = "GlassesGuide"
        const val DIR = "glasses_guide"
        private const val GUIDE_FILE = "guide.json"
        private const val META_FILE = "meta.json"
        private const val ASSETS_DIR = "assets"
        const val ASSET_RETRY_MS = 24L * 60L * 60L * 1000L

        fun macKey(mac: String): String =
            mac.trim().uppercase().replace(':', '_').replace(Regex("[^A-Z0-9_]"), "_").ifEmpty { "unknown" }

        /**
         * A local file name for an asset URL: the URL's own (content-hashed) file name when it is plain and
         * has the expected extension, else a hash of the URL. Nothing from the URL can leave the folder.
         */
        fun assetFileName(url: String, extension: String): String {
            val last = runCatching { Uri.parse(url).lastPathSegment }.getOrNull()
                ?: url.substringBefore('?').substringAfterLast('/')
            if (last.matches(Regex("[A-Za-z0-9._-]{1,120}")) && last.endsWith(".$extension", ignoreCase = true) &&
                !last.startsWith(".")
            ) {
                return last
            }
            val digest = MessageDigest.getInstance("SHA-256").digest(url.toByteArray())
            return digest.take(12).joinToString("") { "%02x".format(it) } + "." + extension
        }

        fun isAllowedAssetUrl(url: String): Boolean {
            val parsed = runCatching { URL(url) }.getOrNull() ?: return false
            if (parsed.host.isNullOrBlank()) return false
            return parsed.protocol.equals("https", ignoreCase = true) || allowsDebugLocalHttp(url)
        }
    }
}

/** `GET {relay}/api/glasses/guide`, public; sends the relay token only when there is one. */
internal class HttpGuideTransport(private val context: Context) : GuideTransport {

    override fun fetchGuide(request: GuideRequestKey, etag: String?): GuideHttpResult {
        val base = firmwareRelayBaseUrl(context).trimEnd('/')
        if (!base.startsWith("https://", ignoreCase = true) && !allowsDebugLocalHttp(base)) {
            return GuideHttpResult.Failed("relay is not HTTPS")
        }
        val url = Uri.parse("$base/api/glasses/guide").buildUpon()
            .apply { request.queryParameters().forEach { (name, value) -> appendQueryParameter(name, value) } }
            .build().toString()
        val token = runCatching { ProSubscriptionServerPrefs.getApiToken(context) }.getOrDefault("")
        return try {
            val conn = URL(url).openConnection() as HttpURLConnection
            try {
                conn.requestMethod = "GET"
                conn.setRequestProperty("Accept", "application/json")
                // The token is optional; never log it.
                if (token.isNotBlank()) conn.setRequestProperty("Authorization", "Bearer $token")
                if (!etag.isNullOrBlank()) conn.setRequestProperty("If-None-Match", etag)
                conn.useCaches = false
                conn.connectTimeout = 15_000
                conn.readTimeout = 30_000
                conn.instanceFollowRedirects = false
                when (val status = conn.responseCode) {
                    HttpURLConnection.HTTP_NOT_MODIFIED -> GuideHttpResult.NotModified
                    HttpURLConnection.HTTP_OK -> {
                        val body = conn.inputStream.bufferedReader().use { it.readText() }
                        if (body.length > MAX_GUIDE_CHARS) GuideHttpResult.Failed("too large")
                        else GuideHttpResult.Ok(body, conn.getHeaderField("ETag")?.trim()?.takeIf { it.isNotEmpty() })
                    }
                    else -> GuideHttpResult.Failed("HTTP $status")
                }
            } finally {
                conn.disconnect()
            }
        } catch (error: Exception) {
            GuideHttpResult.Failed(error.javaClass.simpleName)
        }
    }

    override fun download(url: String, target: File): Boolean? {
        val tmp = File(target.parentFile, target.name + ".part")
        return try {
            val conn = URL(url).openConnection() as HttpURLConnection
            try {
                conn.connectTimeout = 15_000
                conn.readTimeout = 30_000
                conn.instanceFollowRedirects = false
                if (conn.responseCode != HttpURLConnection.HTTP_OK) return false
                var total = 0L
                conn.inputStream.use { input ->
                    tmp.outputStream().use { output ->
                        val buffer = ByteArray(16 * 1024)
                        while (true) {
                            val read = input.read(buffer)
                            if (read <= 0) break
                            total += read
                            if (total > MAX_ASSET_BYTES) return false
                            output.write(buffer, 0, read)
                        }
                    }
                }
                total > 0 && tmp.renameTo(target)
            } finally {
                conn.disconnect()
            }
        } catch (error: Exception) {
            Log.i("GlassesGuide", "loop download failed: ${error.javaClass.simpleName}")
            null
        } finally {
            tmp.delete()
        }
    }

    private companion object {
        const val MAX_GUIDE_CHARS = 512 * 1024
        const val MAX_ASSET_BYTES = 4L * 1024L * 1024L
    }
}
