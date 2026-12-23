package com.fersaiyan.cyanbridge.media.sync

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.os.SystemClock
import android.util.Log
import com.fersaiyan.cyanbridge.devices.DeviceProfileStore
import com.fersaiyan.cyanbridge.devices.mentra.HotspotJoinException
import com.fersaiyan.cyanbridge.devices.mentra.MentraHotspotNetwork
import com.fersaiyan.cyanbridge.glasses.offlineauth.HeyCyanGateTrigger
import com.fersaiyan.cyanbridge.network.GlassesNetworkSessionCoordinator
import com.fersaiyan.cyanbridge.shared.diagnostics.DiagnosticEvents
import com.fersaiyan.cyanbridge.shared.diagnostics.DiagnosticSubsystem
import com.fersaiyan.cyanbridge.shared.glasses.AqcHotspotProtocol
import com.fersaiyan.cyanbridge.shared.glasses.HeyCyanSyncChecks
import com.fersaiyan.cyanbridge.shared.glasses.HotspotStep
import com.fersaiyan.cyanbridge.shared.glasses.MediaSyncTally
import com.fersaiyan.cyanbridge.shared.glasses.TransferReply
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
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * A hotspot sync step failed. [stage] is a short census token (docs/GLASSES_CENSUS.md on the website) naming the
 * step, e.g. `join_timeout`, `no_ip`, `list_failed`; the message stays user-readable.
 */
internal class HotspotSyncException(val stage: String, message: String, cause: Throwable? = null) : IOException(message, cause)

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

    /** The last transfer-mode reply: dataType, errorCode, workTypeIng (busy work when errorCode is 0). */
    @Volatile private var lastTransferReply: Triple<Int, Int, Int>? = null

    /** When the transfer command was last sent (uptime). */
    @Volatile private var transferSentAt = 0L

    /** When the unlock resent the transfer command (uptime), or null. */
    @Volatile private var resentAfterUnlockAt: Long? = null

    private val notifyListener = object : GlassesDeviceNotifyListener() {
        override fun parseData(cmdType: Int, response: GlassesDeviceNotifyRsp) {
            val notify = GlassesWifiNotify.parse(response.loadData) as? GlassesWifiNotify.GlassesIp ?: return
            Log.i(TAG, "Glasses reported IP ${notify.ip} over BLE")
            bleIp = notify.ip
        }
    }

    /**
     * Runs one transfer: transfer mode (hotspot), join, list, then [onFile] for each downloaded
     * file (only the newest photo when [latestPhotoOnly]). Returns what was stored and what was left out.
     * [firstJoin]: the phone never joined these glasses' hotspot, so Android shows its approval dialog. The glasses
     * close an unjoined hotspot about 32 s after starting it, so while that dialog is open the request stays alive
     * (up to [FIRST_JOIN_TIMEOUT_MS]) and the glasses' hotspot is restarted every [HOTSPOT_REFRESH_AFTER_MS]: the
     * user can take their time, and sees one dialog.
     * Throws [IOException] with a user-readable message when a step fails.
     */
    suspend fun run(
        temporaryDirectory: File,
        latestPhotoOnly: Boolean,
        firstJoin: Boolean,
        onDetail: suspend (String) -> Unit,
        onListed: suspend (List<HotspotMediaFile>) -> Unit,
        onBytes: (HotspotMediaFile, Long, Long) -> Unit,
        onFile: suspend (HotspotMediaFile, File) -> Boolean,
    ): MediaSyncTally {
        val link = MentraHotspotNetwork(context, GlassesLinkClient.HEYCYAN_HOTSPOT_SYNC, TAG)
        bleIp = null
        temporaryDirectory.mkdirs()
        LargeDataHandler.getInstance().addOutDeviceListener(NOTIFY_LISTENER_ID, notifyListener)
        var transferModeSent = false
        try {
            onDetail("Asking the glasses to turn on their hotspot…")
            var sentAt = SystemClock.uptimeMillis()
            // C11M10A (M10A) starts its hotspot on 5 GHz by default, which many phones cannot join: ask it for 2.4 GHz
            // from the start. Only that firmware reads the 5th (band) byte; every other model stores the hotspot mode
            // only from the exact 4-byte command and already runs its hotspot on 2.4 GHz (channel 9).
            val fiveGhzFirmware = isFiveGhzHotspotFirmware()
            val firstCommand =
                if (fiveGhzFirmware) AqcHotspotProtocol.TRANSFER_MODE_HOTSPOT_24GHZ else AqcHotspotProtocol.TRANSFER_MODE_HOTSPOT
            transferModeSent = true
            var reply = sendTransferMode(firstCommand)
            if (transferReply() == TransferReply.REFUSED) {
                // Not activated yet: the unlock (and its front-button prompt) is already running and sends the command
                // again when it succeeds. Wait for that instead of joining a hotspot the glasses refused to start.
                onDetail("Your glasses need to be activated first…")
                val resentAt = awaitActivation()
                if (resentAt != null) {
                    sentAt = resentAt
                    reply = "activated, then ${describeLastReply()}"
                }
                if (transferReply() == TransferReply.REFUSED) {
                    DiagnosticEvents.info(DiagnosticSubsystem.SYNC, "hotspot not joined", mapOf("reply" to reply, "step" to HotspotStep.STOP_REFUSED.name))
                    // Glasses that refuse this command refuse the exit command too; it would only start the unlock again.
                    transferModeSent = false
                    throw HotspotSyncException(STAGE_REFUSED, HeyCyanGateTrigger.refusalMessage())
                }
            }
            // Busy glasses (recording, camera, AI conversation, update) refuse the transfer: say so, as the official app
            // does, instead of joining a hotspot that never comes. A photo question goes on (its camera use is the photo).
            if (!latestPhotoOnly) {
                lastTransferReply?.let { (dataType, errorCode, work) ->
                    HeyCyanSyncChecks.busyWork(dataType, errorCode, work)?.let { busy ->
                        throw HotspotSyncException("glasses_busy", HeyCyanSyncChecks.busyMessage(busy))
                    }
                }
            }
            var hotspot = announcedOrDerivedHotspot(sentAt)
            val step = HeyCyanSyncChecks.hotspotStep(transferReply(), announced = hotspot.source == "announced")
            if (step != HotspotStep.JOIN) {
                Log.w(TAG, "Transfer mode (hotspot) reply: $reply; no hotspot announced, not joining")
                DiagnosticEvents.info(DiagnosticSubsystem.SYNC, "hotspot not joined", mapOf("reply" to reply, "step" to step.name))
                if (step == HotspotStep.STOP_REFUSED) throw HotspotSyncException(STAGE_REFUSED, HeyCyanGateTrigger.refusalMessage())
                throw HotspotSyncException(STAGE_NOT_RESPONDING, HeyCyanSyncChecks.NOT_RESPONDING)
            }
            Log.i(TAG, "Transfer mode (hotspot) reply: $reply; joining ${hotspot.credentials.ssid} (${hotspot.source})")
            DiagnosticEvents.info(
                DiagnosticSubsystem.SYNC,
                "hotspot transfer mode",
                mapOf(
                    "reply" to reply,
                    "ssid_source" to hotspot.source,
                    "aqc" to DeviceProfileStore.isAqcModeSelected(context).toString(),
                    "band" to if (fiveGhzFirmware) "2.4 GHz requested" else "firmware default",
                ),
            )

            onDetail(
                if (firstJoin) "In Android's dialog, choose ${hotspot.credentials.ssid} and tap Connect…"
                else "Joining the glasses hotspot ${hotspot.credentials.ssid}…",
            )
            val network = try {
                if (firstJoin) {
                    // Announced: the hotspot just came up. Not announced: it may have been up since soon after the
                    // command, so count from then and restart it early rather than late.
                    val startedAt = if (hotspot.source == "announced") SystemClock.uptimeMillis() else sentAt
                    joinKeepingHotspotAlive(link, hotspot, firstCommand, hotspotStartedAt = startedAt)
                } else {
                    joinOrThrowStage(link, hotspot, JOIN_TIMEOUT_MS)
                }
            } catch (error: HotspotSyncException) {
                // M10A already approved (no dialog): the band byte is read from the firmware but not yet confirmed on a
                // unit, so if the phone never found the 2.4 GHz hotspot, try the firmware's default band once.
                if (!error.stage.startsWith("join_timeout") || !fiveGhzFirmware || firstJoin) throw error
                Log.w(TAG, "2.4 GHz hotspot join timed out (${error.message}); trying the firmware's default band", error)
                DiagnosticEvents.info(DiagnosticSubsystem.SYNC, "hotspot default-band retry", mapOf("reason" to (error.message ?: "")))
                onDetail("Asking the glasses for their default hotspot…")
                val retryAt = SystemClock.uptimeMillis()
                restartHotspot(AqcHotspotProtocol.TRANSFER_MODE_HOTSPOT)
                hotspot = announcedOrDerivedHotspot(retryAt)
                onDetail("Joining the glasses hotspot ${hotspot.credentials.ssid}…")
                joinOrThrowStage(link, hotspot, JOIN_TIMEOUT_MS)
            }
            // Android now holds the user's approval for this hotspot: no explanation or dialog next time.
            DeviceProfileStore.setHotspotJoinApprovedSelected(context)
            val ip = glassesIp(network)
                ?: throw HotspotSyncException("no_ip", "Joined the glasses hotspot, but the glasses did not report their address.")
            Log.i(TAG, "Glasses hotspot address $ip (BLE=${bleIp ?: "none"})")
            val client = GlassesNetworkSessionCoordinator.routes(context).networkBoundHttpClient(BASE_CLIENT, network)

            onDetail("Reading the glasses media list…")
            // The official app waits 2 s after the link and the glasses' address before its first request.
            delay(HTTP_SETTLE_MS)
            val files = listMedia(client, ip, link)
            DiagnosticEvents.info(DiagnosticSubsystem.SYNC, "hotspot media listed", mapOf("files" to files.size.toString()))
            val wanted = if (latestPhotoOnly) {
                listOfNotNull(files.filter { it.type == VendorMediaType.PHOTO }.maxByOrNull { it.fileName })
            } else {
                files
            }
            if (latestPhotoOnly && wanted.isEmpty()) throw HotspotSyncException("no_photo", "The glasses have no photo to send.")
            onListed(wanted)

            // One photo for a question is small, and is not kept: it needs no room check.
            val hasRoom = { file: HotspotMediaFile -> latestPhotoOnly || PhoneRoomForSync.hasRoom(temporaryDirectory, file.type) }
            return HotspotFileQueue(client, temporaryDirectory, { link.lost.value }, hasRoom, onBytes, onFile).run(wanted)
        } finally {
            HeyCyanGateTrigger.clearGatedRetry()
            LargeDataHandler.getInstance().removeOutDeviceListener(NOTIFY_LISTENER_ID)
            if (transferModeSent) exitTransferMode()
            link.close()
        }
    }

    private class Hotspot(val credentials: AqcHotspotProtocol.HotspotCredentials, val source: String)

    /**
     * Joins [hotspot]; a failure becomes a [HotspotSyncException] whose stage says why, with `_guessed_name` when
     * the glasses never announced their hotspot and the name came from the vendor naming rule.
     */
    /**
     * First join: Android's request (and its dialog) stays open up to [FIRST_JOIN_TIMEOUT_MS] while the glasses'
     * hotspot is restarted every [HOTSPOT_REFRESH_AFTER_MS], before their ~32 s no-client timer closes it. Same SSID
     * and password each time, so the entry the user is looking at stays valid. Stops as soon as the join resolves.
     *
     * A restart leaves the hotspot down for a few seconds. A Connect tap in that gap makes Android give up at once
     * (the join reads as refused), although Android has already stored the user's approval: so a refusal within
     * [RESTART_GAP_GRACE_MS] of a restart waits for the new hotspot and asks once more, which Android then approves
     * on its own. A refusal far from any restart is the user's Cancel and ends the join.
     */
    private suspend fun joinKeepingHotspotAlive(
        link: MentraHotspotNetwork,
        hotspot: Hotspot,
        command: ByteArray,
        hotspotStartedAt: Long,
    ): Network = coroutineScope {
        val deadline = SystemClock.uptimeMillis() + FIRST_JOIN_TIMEOUT_MS
        val lastRestartAt = java.util.concurrent.atomic.AtomicLong(0L)
        val refresher = launch {
            var startedAt = hotspotStartedAt
            while (true) {
                val restartAt = startedAt + HOTSPOT_REFRESH_AFTER_MS
                // Not worth a restart (and a gap) when the request ends soon anyway.
                if (restartAt > deadline - LAST_RESTART_MARGIN_MS) break
                delay((restartAt - SystemClock.uptimeMillis()).coerceAtLeast(0L))
                Log.i(TAG, "Android's dialog is still open; restarting the glasses' hotspot before it closes")
                DiagnosticEvents.info(DiagnosticSubsystem.SYNC, "hotspot keep-alive restart")
                val sentAt = SystemClock.uptimeMillis()
                lastRestartAt.set(sentAt)
                restartHotspot(command)
                // The glasses announce again once the new hotspot is up; that is when their timer restarts.
                startedAt = waitForAnnouncement(sentAt) ?: SystemClock.uptimeMillis()
            }
        }
        try {
            var retriedAfterGap = false
            while (true) {
                val remaining = deadline - SystemClock.uptimeMillis()
                if (remaining <= 0L) {
                    throw HotspotSyncException("join_timeout", "Timed out joining the glasses hotspot ${hotspot.credentials.ssid}")
                }
                try {
                    return@coroutineScope joinOrThrowStage(link, hotspot, remaining)
                } catch (error: HotspotSyncException) {
                    val restartedAt = lastRestartAt.get()
                    val nearRestart = restartedAt > 0L && SystemClock.uptimeMillis() - restartedAt < RESTART_GAP_GRACE_MS
                    if (retriedAfterGap || !nearRestart || !error.stage.startsWith("join_refused")) throw error
                    retriedAfterGap = true
                    Log.w(TAG, "Join refused right after a hotspot restart (a Connect tap in the gap?); asking again once the hotspot is back")
                    DiagnosticEvents.info(DiagnosticSubsystem.SYNC, "hotspot join retry after restart gap", mapOf("reason" to (error.message ?: "")))
                    waitForAnnouncement(restartedAt)
                }
            }
            @Suppress("UNREACHABLE_CODE")
            throw IllegalStateException("unreachable")
        } finally {
            refresher.cancel()
        }
    }

    /** Uptime when the glasses announced a hotspot started after [sinceUptimeMs], or null after [ANNOUNCEMENT_WAIT_MS]. */
    private suspend fun waitForAnnouncement(sinceUptimeMs: Long): Long? = withTimeoutOrNull(ANNOUNCEMENT_WAIT_MS) {
        while (HeyCyanHotspotAnnouncement.since(sinceUptimeMs) == null) delay(150)
        SystemClock.uptimeMillis()
    }

    /** Leave transfer mode, let the glasses close the old hotspot, then ask for a new one with [command]. */
    private suspend fun restartHotspot(command: ByteArray) {
        exitTransferMode()
        delay(HOTSPOT_RESTART_DELAY_MS)
        sendTransferMode(command)
    }

    private suspend fun joinOrThrowStage(link: MentraHotspotNetwork, hotspot: Hotspot, timeoutMs: Long): Network = try {
        link.join(hotspot.credentials.ssid, hotspot.credentials.password, timeoutMs)
    } catch (error: HotspotJoinException) {
        val base = when (error.reason) {
            HotspotJoinException.Reason.UNSUPPORTED -> "join_unsupported"
            HotspotJoinException.Reason.LINK_BUSY -> "link_busy"
            HotspotJoinException.Reason.TIMEOUT -> "join_timeout"
            HotspotJoinException.Reason.UNAVAILABLE -> "join_refused"
            HotspotJoinException.Reason.REQUEST_FAILED -> "join_error"
        }
        val guessed = hotspot.source != "announced" &&
            (error.reason == HotspotJoinException.Reason.TIMEOUT || error.reason == HotspotJoinException.Reason.UNAVAILABLE)
        throw HotspotSyncException(if (guessed) "${base}_guessed_name" else base, error.message ?: base, error)
    }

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
            ?: throw HotspotSyncException("no_identity", "The glasses' Bluetooth name or address is unknown; reconnect them and retry.")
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
     * Sends `02 01 04 02` and waits for the reply ([lastTransferReply]; "no reply" after [TRANSFER_REPLY_TIMEOUT_MS]).
     * Glasses that are not activated answer with the 0x03 NAK; the gate trigger unlocks them and resends the command once.
     */
    private suspend fun sendTransferMode(command: ByteArray): String {
        hotspotModeRequested = true
        resentAfterUnlockAt = null
        HeyCyanGateTrigger.registerGatedRetry {
            Log.i(TAG, "Glasses unlocked; sending transfer mode (hotspot) again")
            writeTransferMode(command)
            resentAfterUnlockAt = transferSentAt
        }
        writeTransferMode(command)
        awaitTransferReply()
        return describeLastReply()
    }

    private fun writeTransferMode(command: ByteArray) {
        lastTransferReply = null
        transferSentAt = SystemClock.uptimeMillis()
        LargeDataHandler.getInstance().glassesControl(command) { _, resp ->
            // Media counts and empty frames share this callback: they must not replace the real reply (dataType 1).
            if (lastTransferReply?.first != 1) lastTransferReply = Triple(resp.dataType, resp.errorCode, resp.workTypeIng)
        }
    }

    /** Until the glasses answered, refused or announced their hotspot; at most [TRANSFER_REPLY_TIMEOUT_MS]. */
    private suspend fun awaitTransferReply() {
        withTimeoutOrNull(TRANSFER_REPLY_TIMEOUT_MS) {
            while (lastTransferReply?.first != 1 && !transferRefused() && HeyCyanHotspotAnnouncement.since(transferSentAt) == null) delay(100)
        }
    }

    private fun transferRefused(): Boolean = HeyCyanGateTrigger.lastControlRefusalAt >= transferSentAt

    private fun describeLastReply(): String =
        lastTransferReply?.let { (dataType, error, work) -> "dataType=$dataType,error=$error,work=$work" } ?: "no reply"

    private fun transferReply(): TransferReply =
        HeyCyanSyncChecks.transferReply(lastTransferReply?.first, lastTransferReply?.second, transferRefused())

    /**
     * After a refusal: waits until the unlock ended and, when it resent the command, for the new reply. Returns when
     * the command was resent, or null when the glasses stay locked.
     */
    private suspend fun awaitActivation(): Long? {
        HeyCyanGateTrigger.awaitUnlock { resentAfterUnlockAt != null }
        val resentAt = resentAfterUnlockAt ?: return null
        awaitTransferReply()
        return resentAt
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

    /**
     * The media list, by layout: AQC glasses serve `vf_list.txt` (JSON), HeyCyan glasses only `/files/media.config`
     * (they answer vf_list.txt with 400/500), so HeyCyan glasses are asked for media.config alone, as the official app
     * does. A media.config closed without response or answered 500 is the glasses' missing/locked media index
     * (HeyCyanSyncChecks): retried [MEDIA_INDEX_ATTEMPTS] times, [MEDIA_INDEX_RETRY_MS] apart, then reported as such.
     */
    private suspend fun listMedia(client: OkHttpClient, ip: String, link: MentraHotspotNetwork): List<HotspotMediaFile> {
        val aqcLayout = DeviceProfileStore.isAqcModeSelected(context)
        var lastError = "no answer"
        var mediaIndexFailures = 0
        val deadline = System.currentTimeMillis() + LIST_TIMEOUT_MS
        while (System.currentTimeMillis() < deadline) {
            coroutineContext.ensureActive()
            if (link.lost.value) throw HotspotSyncException("connection_lost", "The glasses hotspot connection was lost.")
            var vfListCode = 0
            if (aqcLayout) {
                val aqc = fetch(client, AqcHotspotProtocol.fileListUrl(ip))
                if (aqc.code == 200) {
                    val paths = AqcHotspotProtocol.parseFileList(aqc.body)
                        ?: throw HotspotSyncException("list_unreadable", "The glasses sent a media list CyanBridge cannot read.")
                    Log.i(TAG, "AQC media list: ${paths.size} files")
                    return paths.mapNotNull { path -> mediaFile(AqcHotspotProtocol.fileUrl(ip, path), path.substringAfterLast('/')) }
                }
                if (aqc.code <= 0) {
                    lastError = aqc.error ?: "no answer"
                    delay(LIST_RETRY_MS)
                    continue
                }
                vfListCode = aqc.code
            }
            val heyCyan = fetch(client, "http://$ip/files/media.config")
            if (heyCyan.code == 200) {
                val names = heyCyan.body.lines().map { it.trim() }.filter { it.isNotEmpty() }
                Log.i(TAG, "HeyCyan media list: ${names.size} files")
                return names.mapNotNull { mediaFile("http://$ip/files/$it", it) }
            }
            val mediaConfigResult = heyCyan.error ?: "HTTP ${heyCyan.code}"
            lastError = if (aqcLayout) {
                "no media list (vf_list.txt HTTP $vfListCode, media.config $mediaConfigResult)"
            } else {
                "no media list (media.config $mediaConfigResult)"
            }
            val indexMissing = HeyCyanSyncChecks.isMediaIndexFailure("media.config $mediaConfigResult")
            if (indexMissing && ++mediaIndexFailures >= MEDIA_INDEX_ATTEMPTS) {
                throw HotspotSyncException("media_index", "${HeyCyanSyncChecks.MEDIA_INDEX_HINT} ($lastError)")
            }
            delay(if (indexMissing) MEDIA_INDEX_RETRY_MS else LIST_RETRY_MS)
        }
        throw HotspotSyncException("list_failed", "The glasses hotspot did not serve the media list ($lastError).")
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

        /** The glasses answered the transfer command with a refusal, or not at all: nothing was joined. */
        const val STAGE_REFUSED = "transfer_refused"
        const val STAGE_NOT_RESPONDING = "not_responding"

        /** The announcement follows the acknowledgement once the Wi-Fi chip has the hotspot up. */
        private const val ANNOUNCEMENT_WAIT_MS = 6_000L

        /** Between "exit transfer" and the next hotspot command, so the glasses close the old hotspot first. */
        private const val HOTSPOT_RESTART_DELAY_MS = 1_500L

        /** First join: how long Android's dialog may stay open while the glasses' hotspot is kept alive. */
        private const val FIRST_JOIN_TIMEOUT_MS = 90_000L

        /** Restart the glasses' hotspot this long after it came up, ahead of their ~32 s no-client timer. */
        private const val HOTSPOT_REFRESH_AFTER_MS = 24_000L

        /** No keep-alive restart when the first-join request has less than this left. */
        private const val LAST_RESTART_MARGIN_MS = 10_000L

        /** A refused join this soon after a keep-alive restart is treated as a Connect tap in the restart gap. */
        private const val RESTART_GAP_GRACE_MS = 12_000L

        /** The glasses close an unjoined hotspot about 32 s after starting it. */
        private const val JOIN_TIMEOUT_MS = 30_000L
        private const val BLE_IP_WAIT_MS = 6_000L
        private const val LIST_TIMEOUT_MS = 30_000L
        private const val LIST_RETRY_MS = 2_000L
        /** The official app waits 2 s after both readiness signals before its first HTTP request. */
        private const val HTTP_SETTLE_MS = 2_000L
        /** The glasses' server waits 5 s for its media index before closing: space retries past that, stop after 3. */
        private const val MEDIA_INDEX_ATTEMPTS = 3
        private const val MEDIA_INDEX_RETRY_MS = 6_000L

        private val BASE_CLIENT = OkHttpClient.Builder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .build()
    }
}
