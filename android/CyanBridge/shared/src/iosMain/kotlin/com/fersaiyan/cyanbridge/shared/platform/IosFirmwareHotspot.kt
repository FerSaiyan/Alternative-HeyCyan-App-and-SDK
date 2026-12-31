package com.fersaiyan.cyanbridge.shared.platform

import com.fersaiyan.cyanbridge.shared.live.video.IosIncomingServer
import com.fersaiyan.cyanbridge.shared.ota.ServedFirmware
import com.fersaiyan.cyanbridge.shared.ota.SingleFileServer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The glasses' own hotspot during a firmware update (HeyCyan's `.swu`, MoYoung's camera chip): the iPhone joins it and
 * serves the file there. Android does the same over Wi-Fi Direct, which iPhones do not have.
 */
internal class IosFirmwareHotspot(private val scope: CoroutineScope, private val tag: String) {
    private val network = IosGlassesNetwork()
    private var server: SingleFileServer? = null
    private var joinAsked = false

    val joinDeclined: Boolean get() = network.joinDeclined

    /** Null when the iPhone joined, else why not. */
    suspend fun join(ssid: String, password: String): String? {
        joinAsked = true
        return network.join(ssid, password)
    }

    suspend fun leave() {
        if (joinAsked) runCatching { network.leave() }
        joinAsked = false
    }

    /** The iPhone's address in the network of [glassesIp], or in the joined one when the glasses did not say theirs. */
    suspend fun phoneAddress(glassesIp: String?): String? = withTimeoutOrNull(ADDRESS_TIMEOUT_MS) {
        fun current() = IosNetworkInterfaces.wifiIpv4()?.address?.takeUnless { it.startsWith("169.254.") }
        while (true) {
            val address = current()
            // iOS may still report the network it is leaving.
            if (address != null && (glassesIp == null || network.isOnNetworkOf(glassesIp))) {
                delay(if (glassesIp == null) UNKNOWN_SETTLE_MS else SETTLE_MS)
                if (current() == address) return@withTimeoutOrNull address
            }
            delay(POLL_MS)
        }
        @Suppress("UNREACHABLE_CODE")
        null
    }

    fun serve(address: String, fileName: String, image: ByteArray): () -> ServedFirmware {
        val listener = IosIncomingServer(address, HTTP_PORT)
        val files = SingleFileServer(listener, "http://$address:${listener.port}/$fileName", image, scope) { PlatformLogger.i(tag, it) }
        server = files
        files.start()
        return { files.state }
    }

    suspend fun close() {
        server?.close()
        server = null
        leave()
    }

    private companion object {
        const val HTTP_PORT = 8080
        const val ADDRESS_TIMEOUT_MS = 15_000L
        const val SETTLE_MS = 1_000L
        const val UNKNOWN_SETTLE_MS = 3_000L
        const val POLL_MS = 250L
    }
}
