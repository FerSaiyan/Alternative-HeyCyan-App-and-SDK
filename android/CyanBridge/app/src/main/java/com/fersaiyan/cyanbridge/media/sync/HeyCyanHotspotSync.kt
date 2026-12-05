package com.fersaiyan.cyanbridge.media.sync

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.os.SystemClock
import android.util.Log
import com.fersaiyan.cyanbridge.devices.DeviceProfileStore
import com.fersaiyan.cyanbridge.devices.mentra.MentraHotspotNetwork
import com.fersaiyan.cyanbridge.network.GlassesNetworkSessionCoordinator
import com.fersaiyan.cyanbridge.shared.diagnostics.DiagnosticEvents
import com.fersaiyan.cyanbridge.shared.diagnostics.DiagnosticSubsystem
import com.fersaiyan.cyanbridge.shared.glasses.AqcHotspotProtocol
import com.fersaiyan.cyanbridge.shared.network.GlassesWifiNotify
import com.fersaiyan.cyanbridge.shared.network.session.GlassesLinkClient
import com.oudmon.ble.base.bluetooth.DeviceManager
import com.oudmon.ble.base.communication.LargeDataHandler
import com.oudmon.ble.base.communication.bigData.resp.GlassesDeviceNotifyListener
import com.oudmon.ble.base.communication.bigData.resp.GlassesDeviceNotifyRsp
import java.io.File
import java.io.IOException
import java.net.Inet4Address
import java.util.concurrent.TimeUnit
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request

/** A file the glasses listed for download. */
internal data class HotspotMediaFile(val url: String, val fileName: String, val type: VendorMediaType)

/**
 * HeyCyan-protocol media download over the glasses' own hotspot, the "AP import" of the vendor
 * apps and the only route AQC glasses (Allwinner Wi-Fi) reliably take. See [AqcHotspotProtocol]
 * for the wire steps. Serves both media layouts: AQC's `vf_list.txt` JSON and HeyCyan's
 * `media.config` name list.
 */
internal class HeyCyanHotspotSync(context: Context) {
    private val context = context.applicationContext

    @Volatile private var bleIp: String? = null

    private val notifyListener = object : GlassesDeviceNotifyListener() {
        override fun parseData(cmdType: Int, response: GlassesDeviceNotifyRsp) {
            val notify = GlassesWifiNotify.parse(response.loadData) as? GlassesWifiNotify.GlassesIp ?: return
            Log.i(TAG, "Glasses reported IP ${notify.ip} over BLE")
            bleIp = notify.ip
        }
    }

    /**
     * Runs one transfer: transfer mode (hotspot), join, list, then [onFile] for each downloaded
     * file (only the newest photo when [latestPhotoOnly]). Returns the files [onFile] accepted.
     * Throws [IOException] with a user-readable message when a step fails.
     */
    suspend fun run(
        temporaryDirectory: File,
        latestPhotoOnly: Boolean,
        onDetail: suspend (String) -> Unit,
        onListed: suspend (List<HotspotMediaFile>) -> Unit,
        onBytes: (HotspotMediaFile, Long, Long) -> Unit,
        onFile: suspend (HotspotMediaFile, File) -> Boolean,
    ): Int {
        val link = MentraHotspotNetwork(context, GlassesLinkClient.HEYCYAN_HOTSPOT_SYNC, TAG)
        bleIp = null
        temporaryDirectory.mkdirs()
        LargeDataHandler.getInstance().addOutDeviceListener(NOTIFY_LISTENER_ID, notifyListener)
        var transferModeSent = false
        try {
            onDetail("Asking the glasses to turn on their hotspot…")
            val sentAt = SystemClock.uptimeMillis()
            val reply = sendTransferMode(AqcHotspotProtocol.TRANSFER_MODE_HOTSPOT)
            transferModeSent = true
            var hotspot = announcedOrDerivedHotspot(sentAt)
            Log.i(TAG, "Transfer mode (hotspot) reply: $reply; joining ${hotspot.credentials.ssid} (${hotspot.source})")
            DiagnosticEvents.info(
                DiagnosticSubsystem.SYNC,
                "hotspot transfer mode",
                mapOf(
                    "reply" to reply,
                    "ssid_source" to hotspot.source,
                    "aqc" to DeviceProfileStore.isAqcModeSelected(context).toString(),
                ),
            )

            onDetail("Joining the glasses hotspot ${hotspot.credentials.ssid}…")
            val network = try {
                link.join(hotspot.credentials.ssid, hotspot.credentials.password, JOIN_TIMEOUT_MS)
            } catch (error: IOException) {
                // C11M10A starts its hotspot on 5 GHz, which some phones cannot join: ask for 2.4 GHz once.
                if (!isFiveGhzHotspotFirmware()) throw error
                Log.w(TAG, "Hotspot join failed (${error.message}); asking the glasses for 2.4 GHz", error)
                DiagnosticEvents.info(DiagnosticSubsystem.SYNC, "hotspot 2.4 GHz retry", mapOf("reason" to (error.message ?: "")))
                onDetail("Asking the glasses for a 2.4 GHz hotspot…")
                val retryAt = SystemClock.uptimeMillis()
                sendTransferMode(AqcHotspotProtocol.TRANSFER_MODE_HOTSPOT_24GHZ)
                hotspot = announcedOrDerivedHotspot(retryAt)
                onDetail("Joining the glasses hotspot ${hotspot.credentials.ssid}…")
                link.join(hotspot.credentials.ssid, hotspot.credentials.password, JOIN_TIMEOUT_MS)
            }
            val ip = glassesIp(network)
                ?: throw IOException("Joined the glasses hotspot, but the glasses did not report their address.")
            Log.i(TAG, "Glasses hotspot address $ip (BLE=${bleIp ?: "none"})")
            val client = GlassesNetworkSessionCoordinator.routes(context).networkBoundHttpClient(BASE_CLIENT, network)

            onDetail("Reading the glasses media list…")
            val files = listMedia(client, ip, link)
            DiagnosticEvents.info(DiagnosticSubsystem.SYNC, "hotspot media listed", mapOf("files" to files.size.toString()))
            val wanted = if (latestPhotoOnly) {
                listOfNotNull(files.filter { it.type == VendorMediaType.PHOTO }.maxByOrNull { it.fileName })
            } else {
                files
            }
            if (latestPhotoOnly && wanted.isEmpty()) throw IOException("The glasses have no photo to send.")
            onListed(wanted)

            var accepted = 0
            for (file in wanted) {
                coroutineContext.ensureActive()
                if (link.lost.value) throw IOException("The glasses hotspot connection was lost.")
                val local = download(client, file, temporaryDirectory, onBytes)
                try {
                    if (onFile(file, local)) accepted++
                } finally {
                    local.delete()
                }
            }
            return accepted
        } finally {
            LargeDataHandler.getInstance().removeOutDeviceListener(NOTIFY_LISTENER_ID)
            if (transferModeSent) exitTransferMode()
            link.close()
        }
    }

    private class Hotspot(val credentials: AqcHotspotProtocol.HotspotCredentials, val source: String)

    /**
     * The name and password the glasses announce after the transfer command; when no announcement
     * arrives in time, the name the vendor apps derive from the Bluetooth name and address.
     */
    private suspend fun announcedOrDerivedHotspot(sinceUptimeMs: Long): Hotspot {
        val announced = withTimeoutOrNull(ANNOUNCEMENT_WAIT_MS) {
            var credentials = HeyCyanHotspotAnnouncement.since(sinceUptimeMs)
            while (credentials == null) {
                delay(150)
                credentials = HeyCyanHotspotAnnouncement.since(sinceUptimeMs)
            }
            credentials
        }
        if (announced != null) return Hotspot(announced, "announced")
        val (name, mac) = glassesIdentity()
            ?: throw IOException("The glasses' Bluetooth name or address is unknown; reconnect them and retry.")
        return Hotspot(
            AqcHotspotProtocol.HotspotCredentials(AqcHotspotProtocol.hotspotSsid(name, mac), AqcHotspotProtocol.HOTSPOT_PASSWORD),
            "derived",
        )
    }

    private fun isFiveGhzHotspotFirmware(): Boolean =
        runCatching { com.fersaiyan.cyanbridge.ui.MyApplication.getInstance().firmwareVersion }
            .getOrNull().orEmpty().trim().startsWith("C11M10A", ignoreCase = true)

    private fun glassesIdentity(): Pair<String, String>? {
        val profile = DeviceProfileStore.loadLastSelected(context)
        val name = profile?.advertisedName?.takeIf { it.isNotBlank() }
            ?: runCatching { DeviceManager.getInstance().deviceName }.getOrNull()?.takeIf { it.isNotBlank() }
        val mac = profile?.macAddress?.takeIf { it.isNotBlank() }
            ?: runCatching { DeviceManager.getInstance().deviceAddress }.getOrNull()?.takeIf { it.isNotBlank() }
        return if (name != null && mac != null) name to mac else null
    }

    /**
     * Sends `02 01 04 02`. The reply is only logged: the join that follows is the real proof that
     * the hotspot is up, and a slow or missing reply must not stop it. Gated firmware answers
     * with the 0x03 NAK; the gate trigger unlocks and resends the command once.
     */
    private suspend fun sendTransferMode(command: ByteArray): String {
        hotspotModeRequested = true
        val reply = CompletableDeferred<String>()
        com.fersaiyan.cyanbridge.glasses.offlineauth.HeyCyanGateTrigger.registerGatedRetry {
            LargeDataHandler.getInstance().glassesControl(command) { _, resp ->
                Log.i(TAG, "Transfer mode (hotspot) after unlock -> dataType=${resp.dataType}, error=${resp.errorCode}")
            }
        }
        LargeDataHandler.getInstance().glassesControl(command) { _, resp ->
            reply.complete("dataType=${resp.dataType},error=${resp.errorCode}")
        }
        return withTimeoutOrNull(TRANSFER_REPLY_TIMEOUT_MS) { reply.await() } ?: "no reply"
    }

    private fun exitTransferMode() {
        runCatching {
            LargeDataHandler.getInstance().glassesControl(AqcHotspotProtocol.EXIT_TRANSFER_MODE) { _, resp ->
                Log.i(TAG, "Exit transfer mode -> dataType=${resp.dataType}, error=${resp.errorCode}")
            }
        }.onFailure { Log.w(TAG, "Could not send exit transfer mode", it) }
    }

    /** The BLE-reported address when it arrives in time, else the hotspot's gateway (the glasses). */
    private suspend fun glassesIp(network: Network): String? {
        withTimeoutOrNull(BLE_IP_WAIT_MS) {
            while (bleIp == null) delay(200)
        }
        bleIp?.let { return it }
        val connectivity = context.getSystemService(ConnectivityManager::class.java)
        val properties = connectivity.getLinkProperties(network) ?: return null
        val gateway = properties.routes
            .firstOrNull { it.isDefaultRoute && it.gateway is Inet4Address }
            ?.gateway?.hostAddress
        val dhcp = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
            (properties.dhcpServerAddress as? Inet4Address)?.hostAddress
        } else {
            null
        }
        return gateway ?: dhcp
    }

    private suspend fun listMedia(client: OkHttpClient, ip: String, link: MentraHotspotNetwork): List<HotspotMediaFile> {
        var lastError = "no answer"
        val deadline = System.currentTimeMillis() + LIST_TIMEOUT_MS
        while (System.currentTimeMillis() < deadline) {
            coroutineContext.ensureActive()
            if (link.lost.value) throw IOException("The glasses hotspot connection was lost.")
            val aqc = fetch(client, AqcHotspotProtocol.fileListUrl(ip))
            if (aqc.code == 200) {
                val paths = AqcHotspotProtocol.parseFileList(aqc.body)
                    ?: throw IOException("The glasses sent a media list CyanBridge cannot read.")
                Log.i(TAG, "AQC media list: ${paths.size} files")
                return paths.mapNotNull { path -> mediaFile(AqcHotspotProtocol.fileUrl(ip, path), path.substringAfterLast('/')) }
            }
            if (aqc.code > 0) {
                // HeyCyan Wi-Fi firmware serves only the classic layout and answers vf_list.txt with 400, 404 or 500.
                val heyCyan = fetch(client, "http://$ip/files/media.config")
                if (heyCyan.code == 200) {
                    val names = heyCyan.body.lines().map { it.trim() }.filter { it.isNotEmpty() }
                    Log.i(TAG, "HeyCyan media list: ${names.size} files")
                    return names.mapNotNull { mediaFile("http://$ip/files/$it", it) }
                }
                lastError = "no media list (vf_list.txt HTTP ${aqc.code}, media.config ${heyCyan.error ?: "HTTP ${heyCyan.code}"})"
            } else {
                lastError = aqc.error ?: "no answer"
            }
            delay(LIST_RETRY_MS)
        }
        throw IOException("The glasses hotspot did not serve the media list ($lastError).")
    }

    private fun mediaFile(url: String, fileName: String): HotspotMediaFile? {
        val type = when (fileName.substringAfterLast('.', "").lowercase()) {
            "jpg", "jpeg", "png", "heic" -> VendorMediaType.PHOTO
            "mp4", "mov", "m4v" -> VendorMediaType.VIDEO
            "opus", "ogg", "wav", "mp3", "aac", "m4a" -> VendorMediaType.AUDIO
            else -> return null
        }
        return HotspotMediaFile(url, fileName, type)
    }

    private class Fetched(val code: Int, val body: String, val error: String? = null)

    private fun fetch(client: OkHttpClient, url: String): Fetched = try {
        client.newCall(Request.Builder().url(url).build()).execute().use { response ->
            Fetched(response.code, if (response.isSuccessful) response.body?.string().orEmpty() else "")
        }
    } catch (error: IOException) {
        Fetched(-1, "", error.message ?: error.javaClass.simpleName)
    }

    private suspend fun download(
        client: OkHttpClient,
        file: HotspotMediaFile,
        directory: File,
        onBytes: (HotspotMediaFile, Long, Long) -> Unit,
    ): File {
        var lastError: IOException? = null
        repeat(DOWNLOAD_ATTEMPTS) { attempt ->
            coroutineContext.ensureActive()
            val target = File(directory, "${System.nanoTime()}_${file.fileName}")
            try {
                client.newCall(Request.Builder().url(file.url).build()).execute().use { response ->
                    if (!response.isSuccessful) throw IOException("HTTP ${response.code} for ${file.fileName}")
                    val body = response.body ?: throw IOException("Empty response for ${file.fileName}")
                    val total = body.contentLength()
                    body.byteStream().use { input ->
                        target.outputStream().use { output ->
                            val buffer = ByteArray(64 * 1024)
                            var copied = 0L
                            while (true) {
                                val read = input.read(buffer)
                                if (read < 0) break
                                output.write(buffer, 0, read)
                                copied += read
                                onBytes(file, copied, total)
                            }
                        }
                    }
                }
                return target
            } catch (error: IOException) {
                target.delete()
                lastError = error
                Log.w(TAG, "Download of ${file.fileName} failed (attempt ${attempt + 1}/$DOWNLOAD_ATTEMPTS)", error)
            }
        }
        throw IOException("Could not download ${file.fileName}: ${lastError?.message}", lastError)
    }

    companion object {
        const val TAG = "HotspotSync"

        /**
         * The glasses keep the transfer mode last set by a 4-byte command until their next time sync, and the 3-byte
         * form reuses it: once a hotspot start was sent, Wi-Fi Direct starts must name their mode (`02 01 04 01`).
         */
        @Volatile var hotspotModeRequested = false
            private set
        private const val NOTIFY_LISTENER_ID = 7_106
        private const val TRANSFER_REPLY_TIMEOUT_MS = 10_000L

        /** The announcement follows the acknowledgement once the Wi-Fi chip has the hotspot up. */
        private const val ANNOUNCEMENT_WAIT_MS = 6_000L

        /** The glasses close an unjoined hotspot about 32 s after starting it. */
        private const val JOIN_TIMEOUT_MS = 30_000L
        private const val BLE_IP_WAIT_MS = 6_000L
        private const val LIST_TIMEOUT_MS = 30_000L
        private const val LIST_RETRY_MS = 2_000L
        private const val DOWNLOAD_ATTEMPTS = 2

        private val BASE_CLIENT = OkHttpClient.Builder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .build()
    }
}
