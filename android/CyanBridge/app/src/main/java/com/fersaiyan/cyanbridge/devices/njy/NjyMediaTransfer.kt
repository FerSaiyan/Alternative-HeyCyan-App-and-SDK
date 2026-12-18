package com.fersaiyan.cyanbridge.devices.njy

import android.content.Context
import android.util.Log
import com.fersaiyan.cyanbridge.network.GlassesNetworkSessionCoordinator
import com.fersaiyan.cyanbridge.shared.devices.njy.NjyMediaManifest
import com.fersaiyan.cyanbridge.shared.devices.njy.NjyMessage
import com.fersaiyan.cyanbridge.shared.devices.njy.NjyProtocol
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.coroutineContext

/**
 * One media import from Microwear W AI glasses, the way MActive Pro does it: a BLE command turns the glasses into
 * a Wi-Fi Direct group owner, the phone joins and downloads over plain HTTP. A file is deleted from the glasses
 * when the phone confirms it over BLE, so [Listener.onFileDownloaded] decides that for each one.
 */
internal class NjyMediaTransfer(
    context: Context,
    private val manager: NjyManager,
    private val temporaryDirectory: File,
) {
    interface Listener {
        suspend fun onStatus(status: String)

        suspend fun onFileList(fileNames: List<String>)

        /** True once [file] is safely stored on the phone; the glasses then delete their copy. */
        suspend fun onFileDownloaded(file: File): Boolean
    }

    private val appContext = context.applicationContext
    private val p2p = NjyP2pTransport(appContext)

    /** Downloads every file on the glasses; returns how many the listener kept. */
    suspend fun run(listener: Listener): Int = withContext(Dispatchers.IO) {
        val address = manager.state.value.deviceAddress
            ?: throw IOException("Connect the Microwear W AI glasses first")
        val peerName = NjyProtocol.p2pName(address)

        try {
            coroutineScope {
                // Subscribed before Wi-Fi Direct starts: the glasses announce the URL as soon as the phone joins.
                val mediaUrl = async(start = CoroutineStart.UNDISPATCHED) {
                    manager.messages.filterIsInstance<NjyMessage.MediaUrl>().first().url
                }

                listener.onStatus("Starting Wi-Fi Direct on the glasses")
                startGlassesP2p(peerName)

                listener.onStatus("Joining the glasses over Wi-Fi Direct")
                val network = p2p.connect(peerName)
                val http = network
                    ?.let { GlassesNetworkSessionCoordinator.routes(appContext).networkBoundHttpClient(HTTP, it) }
                    ?: HTTP
                val baseUrl = withTimeout(MEDIA_URL_TIMEOUT_MS) { mediaUrl.await() }

                downloadAll(http, baseUrl, listener)
            }
        } finally {
            withContext(NonCancellable) {
                manager.send(NjyProtocol.mediaEnd())
                p2p.close()
            }
        }
    }

    /** Asks for Wi-Fi Direct and polls its status, as MActive Pro does, until the glasses confirm it started. */
    private suspend fun startGlassesP2p(peerName: String) = coroutineScope {
        val started = async(start = CoroutineStart.UNDISPATCHED) {
            manager.messages.filterIsInstance<NjyMessage.P2pStarted>().first().success
        }
        if (!manager.send(NjyProtocol.startP2p(peerName, NjyProtocol.P2P_PASSWORD))) {
            throw IOException("The glasses disconnected")
        }

        val poll = launch {
            while (true) {
                delay(P2P_STATUS_POLL_MS)
                manager.send(NjyProtocol.p2pStatusRequest())
            }
        }

        try {
            if (!withTimeout(P2P_START_TIMEOUT_MS) { started.await() }) {
                throw IOException("The glasses could not start Wi-Fi Direct")
            }
        } finally {
            poll.cancel()
        }
    }

    private suspend fun downloadAll(http: OkHttpClient, baseUrl: String, listener: Listener): Int {
        val manifest = fetchText(http, fileUrl(baseUrl, NjyMediaManifest.FILE_NAME))
        val fileNames = NjyMediaManifest.fileNames(manifest)
        Log.i(TAG, "File list: ${fileNames.size} files in ${manifest.length} characters")
        Log.d(TAG, "File list starts with: ${manifest.take(MANIFEST_LOG_LIMIT)}")
        listener.onFileList(fileNames)
        var kept = 0

        for (fileName in fileNames) {
            coroutineContext.ensureActive()
            val file = download(http, fileUrl(baseUrl, fileName), fileName)

            val stored = listener.onFileDownloaded(file)
            Log.i(TAG, if (stored) "Stored $fileName" else "Could not store $fileName, it stays on the glasses")

            if (stored) {
                manager.send(NjyProtocol.fileDownloaded(fileName))
                kept++
            }
            file.delete()
        }

        return kept
    }

    private fun fetchText(http: OkHttpClient, url: String): String =
        http.newCall(request(url)).execute().use { response ->
            if (!response.isSuccessful) throw IOException("The glasses answered HTTP ${response.code} for the file list")

            response.body?.string().orEmpty()
        }

    private fun download(http: OkHttpClient, url: String, fileName: String): File {
        val target = File(temporaryDirectory.apply { mkdirs() }, fileName)

        http.newCall(request(url)).execute().use { response ->
            val body = response.body
            if (!response.isSuccessful || body == null) {
                throw IOException("The glasses answered HTTP ${response.code} for $fileName")
            }

            val expected = body.contentLength()
            val copied = body.byteStream().use { input -> target.outputStream().use { input.copyTo(it) } }
            if (copied == 0L || (expected >= 0 && copied != expected)) {
                target.delete()
                throw IOException("Incomplete download of $fileName: $copied of $expected bytes")
            }
        }
        Log.i(TAG, "Downloaded $fileName (${target.length()} bytes)")

        return target
    }

    private fun request(url: String): Request = Request.Builder().url(url).header("Connection", "close").get().build()

    private fun fileUrl(baseUrl: String, fileName: String): String =
        baseUrl.toHttpUrl().newBuilder().addPathSegment(fileName).build().toString()

    private companion object {
        const val TAG = "NjyMediaTransfer"
        const val P2P_STATUS_POLL_MS = 3_000L
        const val P2P_START_TIMEOUT_MS = 30_000L
        const val MEDIA_URL_TIMEOUT_MS = 20_000L
        const val HTTP_CONNECT_TIMEOUT_SECONDS = 10L
        const val HTTP_READ_TIMEOUT_SECONDS = 60L
        const val MANIFEST_LOG_LIMIT = 600
        val HTTP: OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(HTTP_CONNECT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .readTimeout(HTTP_READ_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .build()
    }
}
