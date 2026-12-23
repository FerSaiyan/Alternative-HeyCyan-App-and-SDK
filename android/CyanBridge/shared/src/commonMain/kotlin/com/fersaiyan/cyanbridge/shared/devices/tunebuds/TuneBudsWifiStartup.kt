package com.fersaiyan.cyanbridge.shared.devices.tunebuds

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull

enum class TuneBudsWifiProblem {
    NOT_CONNECTED,
    RECORDING,
    LOW_BATTERY,

    /** The camera stayed busy, or the glasses refused the Wi-Fi settings. */
    BUSY,

    /** These glasses cannot open a hotspot of their own. */
    NO_HOTSPOT,

    /** These glasses have no live video. */
    NO_LIVE_VIDEO,

    /** The glasses accepted, but their Wi-Fi never came up, or went down again. */
    WIFI_FAILED,

    /** They never said where their files or their video are. */
    NO_ADDRESS,

    /** The phone is not on their network, or nothing answers there. */
    UNREACHABLE,
    FAILED,
}

open class TuneBudsWifiException(
    val problem: TuneBudsWifiProblem,
    message: String,
    cause: Throwable? = null,
) : Exception(message, cause)

class TuneBudsFileModeException(val status: Int?) : TuneBudsWifiException(
    if (status == 4) TuneBudsWifiProblem.LOW_BATTERY else TuneBudsWifiProblem.FAILED,
    if (status == 4) "TuneBuds file manager cannot start: low battery (status 4)"
    else "TuneBuds file manager failed with status $status",
)

/** Subscribe before E6/E7: endpoint, peer and open notifications may precede replies. */
class TuneBudsFileStartup(
    private val frames: Flow<TuneBudsFrame>,
    private val request: suspend (Int, ByteArray) -> TuneBudsFrame,
) {
    /** Work state 0x0D (download) followed by 0x03 (connected): the firmware left the download it just accepted. */
    private suspend fun awaitDroppedDownload() {
        var entered = false
        frames.first {
            if (it.type != TuneBudsFrameType.NOTIFICATION || it.command != TuneBudsProtocol.CMD_WORK_STATE) return@first false
            when (TuneBudsProtocol.parseStatus(it.payload)) {
                WORK_STATE_DOWNLOAD -> { entered = true; false }
                WORK_STATE_CONNECTED -> entered
                else -> false
            }
        }
    }

    /**
     * Starts the file server and returns its address. [mode]: one of [TuneBudsProtocol]'s `WIFI_MODE_*`. When the
     * glasses open the network themselves, [connect] joins it: with their peer address (Wi-Fi Direct) or [ssid] (their
     * hotspot). For the hotspot the address must follow within [endpointTimeoutMs] of the join.
     */
    suspend fun open(
        mode: Int,
        ssid: String,
        password: String,
        channel: Int = 0,
        timeoutMs: Long = 60_000L,
        endpointTimeoutMs: () -> Long = { Long.MAX_VALUE },
        connect: suspend (String) -> Unit = {},
    ): String = withTimeout(timeoutMs) {
        coroutineScope {
            val endpoint = async(start = CoroutineStart.UNDISPATCHED) {
                TuneBudsProtocol.parseString(frames.first {
                    it.type == TuneBudsFrameType.NOTIFICATION && it.command == TuneBudsProtocol.CMD_FILE_MANAGER
                }.payload) ?: throw TuneBudsWifiException(
                    TuneBudsWifiProblem.NO_ADDRESS,
                    "TuneBuds returned an empty media server address",
                )
            }
            val peer = if (mode == TuneBudsProtocol.WIFI_MODE_P2P) async(start = CoroutineStart.UNDISPATCHED) {
                TuneBudsProtocol.parseP2pAddress(frames.first {
                    it.type == TuneBudsFrameType.NOTIFICATION && it.command == TuneBudsProtocol.CMD_P2P_ADDRESS
                }.payload) ?: throw TuneBudsWifiException(
                    TuneBudsWifiProblem.WIFI_FAILED,
                    "TuneBuds returned an invalid P2P peer address",
                )
            } else null
            val opened = frames.openedIn(mode)?.let { notification ->
                async(start = CoroutineStart.UNDISPATCHED) { notification() }
            }
            val failure = launch(start = CoroutineStart.UNDISPATCHED) { throw frames.wifiFailure() }
            try {
                val configured = request(TuneBudsProtocol.CMD_CONFIGURE_WIFI,
                    TuneBudsProtocol.buildWifiPayload(mode, ssid, password, channel))
                requireConfigured(configured)
                for (attempt in 1..30) {
                    // Subscribe before E7: the work-state notifications follow its reply within milliseconds.
                    val dropped = async(start = CoroutineStart.UNDISPATCHED) { awaitDroppedDownload() }
                    when (val status = TuneBudsProtocol.parseStatus(request(TuneBudsProtocol.CMD_FILE_MANAGER, byteArrayOf()).payload)) {
                        0 -> {
                            // The glasses can accept E7 and then leave the download state at once (a queued media-count
                            // session won the camera's power-up): work state 0x0D then 0x03, no endpoint.
                            val ready = async(start = CoroutineStart.UNDISPATCHED) {
                                when {
                                    peer != null -> { opened?.await(); peer.await() }
                                    opened != null -> awaitOpenedOrAddress(opened, endpoint)
                                    else -> endpoint.await()
                                }
                                Unit
                            }
                            val race: suspend () -> Boolean = {
                                select {
                                    ready.onAwait { false }
                                    dropped.onAwait { true }
                                }
                            }
                            val wasDropped = if (opened != null) withTimeout(OPEN_TIMEOUT_MS) { race() } else race()
                            dropped.cancel()
                            ready.cancel()
                            if (wasDropped) {
                                if (attempt == 30) {
                                    throw TuneBudsWifiException(
                                        TuneBudsWifiProblem.BUSY,
                                        "TuneBuds dropped every file-manager session",
                                    )
                                }
                                delay(1_000L)
                                continue
                            }
                            if (opened != null) connect(peer?.await() ?: ssid)
                            return@coroutineScope endpoint.awaitAddress(endpointTimeoutMs())
                        }
                        // The official app reports all three as busy.
                        1, 3, 5 -> {
                            dropped.cancel()
                            if (attempt == 30) {
                                throw TuneBudsWifiException(TuneBudsWifiProblem.BUSY, "TuneBuds file manager remained busy")
                            }
                            delay(1_000L)
                        }
                        else -> {
                            dropped.cancel()
                            throw TuneBudsFileModeException(status)
                        }
                    }
                }
                error("Unreachable")
            } finally {
                failure.cancel()
                endpoint.cancel()
                peer?.cancel()
                opened?.cancel()
            }
        }
    }

    private companion object {
        const val WORK_STATE_CONNECTED = 0x03
        const val WORK_STATE_DOWNLOAD = 0x0D
    }
}

/** Vendor E6/E8 handshake; subscribe before requests so immediate URLs aren't lost. */
class TuneBudsRtspStartup(
    private val frames: Flow<TuneBudsFrame>,
    private val request: suspend (Int, ByteArray) -> TuneBudsFrame,
) {
    /** Starts the video and returns its RTSP address; [mode], [connect] and [endpointTimeoutMs] as in [TuneBudsFileStartup.open]. */
    suspend fun open(
        ssid: String,
        password: String,
        channel: Int,
        quality: Int = -1,
        timeoutMs: Long = 60_000L,
        mode: Int = TuneBudsProtocol.WIFI_MODE_PHONE_HOTSPOT,
        endpointTimeoutMs: () -> Long = { Long.MAX_VALUE },
        connect: suspend (String) -> Unit = {},
    ): String = withTimeout(timeoutMs) {
        coroutineScope {
            val endpoint = async(start = CoroutineStart.UNDISPATCHED) {
                val frame = frames.first {
                    it.type == TuneBudsFrameType.NOTIFICATION && it.command == TuneBudsProtocol.CMD_START_RTSP
                }
                val url = TuneBudsProtocol.parseString(frame.payload)
                    ?: throw TuneBudsWifiException(TuneBudsWifiProblem.NO_ADDRESS, "TuneBuds returned an empty RTSP URL")
                TuneBudsRtspEndpoint.parse(url)
                url
            }
            val opened = frames.openedIn(mode)?.let { notification ->
                async(start = CoroutineStart.UNDISPATCHED) { notification() }
            }
            val wifiFailure = launch(start = CoroutineStart.UNDISPATCHED) { throw frames.wifiFailure() }
            try {
                requireConfigured(
                    request(
                        TuneBudsProtocol.CMD_CONFIGURE_WIFI,
                        TuneBudsProtocol.buildWifiPayload(mode, ssid, password, channel),
                    ),
                )
                // Official AB Mate maps 1/3/5 to busy; 6 means unsupported, and so does 0xFE (no handler for it).
                for (attempt in 1..30) {
                    val response = request(TuneBudsProtocol.CMD_START_RTSP, TuneBudsProtocol.rtspQualityPayload(quality))
                    when (val status = TuneBudsProtocol.parseStatus(response.payload)) {
                        0 -> {
                            if (opened != null) {
                                withTimeout(OPEN_TIMEOUT_MS) { awaitOpenedOrAddress(opened, endpoint) }
                                connect(ssid)
                            }
                            return@coroutineScope endpoint.awaitAddress(endpointTimeoutMs())
                        }
                        1, 3, 5 -> {
                            if (attempt == 30) {
                                throw TuneBudsWifiException(TuneBudsWifiProblem.BUSY, "TuneBuds livestream remained busy")
                            }
                            delay(1_000L)
                        }
                        6 -> throw TuneBudsWifiException(
                            TuneBudsWifiProblem.NO_LIVE_VIDEO,
                            "This TuneBuds firmware does not support livestream",
                        )
                        else -> throw TuneBudsWifiException(
                            when (status) {
                                0xFE -> TuneBudsWifiProblem.NO_LIVE_VIDEO
                                4 -> TuneBudsWifiProblem.LOW_BATTERY
                                else -> TuneBudsWifiProblem.FAILED
                            },
                            "TuneBuds livestream failed (status $status)",
                        )
                    }
                }
                error("Unreachable")
            } finally {
                endpoint.cancel()
                opened?.cancel()
                wifiFailure.cancel()
            }
        }
    }
}

data class TuneBudsRtspEndpoint(val host: String, val port: Int, val path: String) {
    companion object {
        fun parse(url: String): TuneBudsRtspEndpoint {
            val parsed = TuneBudsUrl.parse(url)?.takeIf { it.scheme.equals("rtsp", ignoreCase = true) }
                ?: throw TuneBudsWifiException(TuneBudsWifiProblem.NO_ADDRESS, "Invalid TuneBuds RTSP URL")
            return TuneBudsRtspEndpoint(
                parsed.host,
                parsed.port ?: 554,
                parsed.path.ifEmpty { "/" } + (parsed.query?.let { "?$it" } ?: ""),
            )
        }
    }
}

/** An address the glasses report, with its parts exactly as sent (nothing is decoded). */
internal class TuneBudsUrl private constructor(
    val scheme: String,
    val host: String,
    val port: Int?,
    val path: String,
    val query: String?,
) {
    companion object {
        private val SHAPE = Regex("""([A-Za-z][A-Za-z0-9+.-]*)://([A-Za-z0-9.-]+)(?::(\d{1,5}))?(/[^\s?#]*)?(?:\?([^\s#]*))?""")

        /** Null for anything that is not a plain `scheme://host[:port][/path][?query]`. */
        fun parse(value: String): TuneBudsUrl? {
            val (scheme, host, port, path, query) = SHAPE.matchEntire(value.trim())?.destructured ?: return null
            val number = port.takeIf { it.isNotEmpty() }?.toInt()
            if (number != null && number !in 1..65535) return null
            return TuneBudsUrl(scheme, host, number, path, query.takeIf { '?' in value })
        }
    }
}

/** How long the glasses may take to bring up their own network. */
private const val OPEN_TIMEOUT_MS = 30_000L

/** Waits for the notification that the glasses' own network is up; null when the phone runs the network. */
private fun Flow<TuneBudsFrame>.openedIn(mode: Int): (suspend () -> Unit)? {
    val state = when (mode) {
        TuneBudsProtocol.WIFI_MODE_GLASSES_HOTSPOT -> 1
        TuneBudsProtocol.WIFI_MODE_P2P -> 2
        else -> return null
    }
    return {
        first {
            it.type == TuneBudsFrameType.NOTIFICATION && it.command == TuneBudsProtocol.CMD_WIFI_STATE &&
                TuneBudsProtocol.parseStatus(it.payload) == state
        }
    }
}

/** Returns when the glasses report that their Wi-Fi failed or went down. */
private suspend fun Flow<TuneBudsFrame>.wifiFailure(): TuneBudsWifiException {
    val frame = first {
        it.type == TuneBudsFrameType.NOTIFICATION && it.command == TuneBudsProtocol.CMD_WIFI_STATE &&
            TuneBudsProtocol.parseStatus(it.payload) in TuneBudsProtocol.WIFI_FAILURE_STATES
    }
    return TuneBudsWifiException(
        TuneBudsWifiProblem.WIFI_FAILED,
        "TuneBuds Wi-Fi failed (state ${TuneBudsProtocol.parseStatus(frame.payload)})",
    )
}

private fun requireConfigured(reply: TuneBudsFrame) {
    if (TuneBudsProtocol.parseStatus(reply.payload) == 0) return
    throw TuneBudsWifiException(TuneBudsWifiProblem.BUSY, "TuneBuds Wi-Fi configuration failed")
}

/** An address also means that the hotspot is up, should its own notification be missing. */
private suspend fun awaitOpenedOrAddress(opened: Deferred<Unit>, endpoint: Deferred<String>) {
    select {
        opened.onAwait { }
        endpoint.onAwait { }
    }
}

private suspend fun Deferred<String>.awaitAddress(timeoutMs: Long): String =
    withTimeoutOrNull(timeoutMs) { await() }
        ?: throw TuneBudsWifiException(TuneBudsWifiProblem.NO_ADDRESS, "TuneBuds did not send an address after the join")
