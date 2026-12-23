package com.fersaiyan.cyanbridge.devices.eyevue

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.coroutineContext

// The model profile and the media list are shared with iOS.
typealias EyevueMediaType = com.fersaiyan.cyanbridge.shared.devices.eyevue.EyevueMediaType
typealias EyevueMediaProfile = com.fersaiyan.cyanbridge.shared.devices.eyevue.EyevueMediaProfile
typealias EyevueMediaItem = com.fersaiyan.cyanbridge.shared.devices.eyevue.EyevueMediaItem

object EyevueLivePreviewPolicy {
    const val MIN_ANDROID_SDK = 29

    fun isSupported(androidSdk: Int): Boolean = androidSdk >= MIN_ANDROID_SDK
}

data class EyevueMediaSyncState(
    val isActive: Boolean = false,
    val detail: String = "Idle",
    val completed: Int = 0,
    val total: Int = 0,
    val lastError: String? = null,
)

/** Eyevue media manifest and HTTP downloader. BLE/P2P ownership stays outside this class. */
class EyevueMediaSync(
    private val manager: EyevueManager,
    private val transport: EyevueWifiTransport,
    private val temporaryDirectory: File,
) {
    companion object {
        private const val TAG = "EyevueMedia"
        private val CLIENT = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(120, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .build()
    }

    suspend fun sync(
        profile: EyevueMediaProfile,
        onState: suspend (EyevueMediaSyncState) -> Unit = {},
        onProgress: suspend (EyevueMediaItem, Long, Long) -> Unit = { _, _, _ -> },
        onFile: suspend (EyevueMediaItem, File) -> Boolean,
    ): Result<Int> {
        var state = EyevueMediaSyncState(isActive = true, detail = "Starting Eyevue Wi-Fi mode")
        onState(state)
        temporaryDirectory.mkdirs()
        var completed = 0
        var total = 0
        try {
            // Vendor qfc.connectP2pWifitoReceivePhoto uses 0x39 for media import.
            // 0x67 belongs to live preview; both return the SSID through 0x25.
            val ssid = manager.awaitWifiSsid(p2p = profile.mode == EyevueWifiMode.P2P)
                ?: throw IOException("Eyevue did not report a Wi-Fi SSID after starting Wi-Fi mode")
            state = state.copy(detail = "Connecting to ${profile.mode.name} Wi-Fi")
            onState(state)
            transport.connect(
                mode = profile.mode,
                ssid = ssid,
                password = "12345678",
                baseIp = profile.baseIp,
            ).getOrElse { throw it }

            val items = fetchManifest(profile)
            if (items.isEmpty()) throw IOException("Eyevue returned an empty media list")
            total = items.size
            state = state.copy(total = items.size, detail = "Downloading 0/${items.size}")
            onState(state)

            var failed = 0
            var lastError: Throwable? = null
            for (item in items) {
                coroutineContext.ensureActive()
                try {
                    val file = download(profile, item, onProgress)
                    val imported = try {
                        onFile(item, file)
                    } finally {
                        file.delete()
                    }
                    if (!imported) throw IOException("Could not import ${item.fileName}")
                    completed++
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Throwable) {
                    // One bad file must not abort the whole sync; keep the rest.
                    failed++
                    lastError = error
                    Log.w(TAG, "Eyevue sync skipped ${item.fileName}: ${error.message}")
                }
                state = state.copy(
                    completed = completed,
                    detail = if (failed == 0) {
                        "Downloaded $completed/${items.size}"
                    } else {
                        "Downloaded $completed/${items.size} ($failed failed)"
                    },
                )
                onState(state)
            }
            if (completed == 0 && failed > 0) throw lastError ?: IOException("Eyevue sync failed")
            state = state.copy(isActive = false, detail = "Completed")
            onState(state)
            return Result.success(completed)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            state = state.copy(
                isActive = false,
                detail = "Failed",
                lastError = error.message ?: error.javaClass.simpleName,
            )
            onState(state)
            Log.e(TAG, "Eyevue media sync failed", error)
            return Result.failure(error)
        } finally {
            // Match the vendor cleanup order: tell the glasses to leave transfer/live mode
            // before tearing down the Android Wi-Fi route. Like the official app, report
            // the per-file result so the glasses delete files only after a full sync.
            kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                manager.finishMediaSync(completed, total)
                transport.disconnect()
                temporaryDirectory.deleteRecursively()
            }
        }
    }

    suspend fun fetchManifest(profile: EyevueMediaProfile): List<EyevueMediaItem> =
        withContext(Dispatchers.IO) {
            val url = profile.manifestUrl
            val body = getText(url)
            Log.d(TAG, "Eyevue manifest response from $url: ${body.take(300)}")
            profile.parseManifest(body).items
        }

    private suspend fun download(
        profile: EyevueMediaProfile,
        item: EyevueMediaItem,
        onProgress: suspend (EyevueMediaItem, Long, Long) -> Unit,
    ): File = withContext(Dispatchers.IO) {
        val url = profile.mediaUrl(item)
        val output = File(temporaryDirectory, item.fileName).apply {
            parentFile?.mkdirs()
            delete()
        }
        val request = Request.Builder().url(url).get().build()
        CLIENT.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw IOException("Eyevue HTTP ${response.code} for $url")
            val body = response.body ?: throw IOException("Eyevue returned an empty body for ${item.fileName}")
            val total = body.contentLength()
            var copied = 0L
            body.byteStream().use { input ->
                output.outputStream().buffered(128 * 1024).use { outputStream ->
                    val buffer = ByteArray(128 * 1024)
                    while (true) {
                        coroutineContext.ensureActive()
                        val count = input.read(buffer)
                        if (count <= 0) break
                        outputStream.write(buffer, 0, count)
                        copied += count
                        onProgress(item, copied, total)
                    }
                }
            }
        }
        output
    }

    private fun getText(url: String): String {
        val request = Request.Builder().url(url).get().build()
        CLIENT.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw IOException("Eyevue HTTP ${response.code} for $url")
            return response.body?.string() ?: throw IOException("Eyevue returned an empty response for $url")
        }
    }
}
