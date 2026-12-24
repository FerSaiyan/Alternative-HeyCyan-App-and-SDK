package com.fersaiyan.cyanbridge.shared.platform

import com.fersaiyan.cyanbridge.shared.ble.VendorGlassesBridge
import com.fersaiyan.cyanbridge.shared.ble.VendorWifiCredentials
import com.fersaiyan.cyanbridge.shared.ble.awaitClassicMac
import com.fersaiyan.cyanbridge.shared.ble.awaitGlassesControl
import com.fersaiyan.cyanbridge.shared.diagnostics.DiagnosticEvents
import com.fersaiyan.cyanbridge.shared.diagnostics.DiagnosticSubsystem
import com.fersaiyan.cyanbridge.shared.generated.resources.*
import com.fersaiyan.cyanbridge.shared.glasses.AqcHotspotProtocol
import com.fersaiyan.cyanbridge.shared.glasses.GlassesBusyWork
import com.fersaiyan.cyanbridge.shared.glasses.GlassesVideoRefusal
import com.fersaiyan.cyanbridge.shared.glasses.HeyCyanCommandWatch
import com.fersaiyan.cyanbridge.shared.glasses.HeyCyanControlReply
import com.fersaiyan.cyanbridge.shared.glasses.HeyCyanLiveMode
import com.fersaiyan.cyanbridge.shared.glasses.HeyCyanSyncChecks
import com.fersaiyan.cyanbridge.shared.glasses.HotspotStep
import com.fersaiyan.cyanbridge.shared.glasses.TransferReply
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import org.jetbrains.compose.resources.getString

/** The glasses' hotspot, and where its name came from ("QCSDK", "announced", "derived"). */
internal data class TransferHotspot(val credentials: VendorWifiCredentials, val source: String)

/** What came of asking the glasses for their hotspot. */
internal sealed interface HotspotStart {
    class Ready(val hotspot: TransferHotspot) : HotspotStart

    /** Nothing to join. [stage]: a short word for support reports; [message]: what the user reads. */
    class Stopped(val stage: String, val message: String) : HotspotStart
}

/**
 * Asks the glasses for a hotspot with a raw command and reads their answer (Android: HeyCyanHotspotSync): busy and
 * refusing glasses are told apart from silent ones, and the phone only joins a hotspot the glasses accepted or announced.
 */
internal class IosHeyCyanHotspotStarter(
    private val activation: IosHeyCyanActivation,
    private val bluetoothName: () -> String?,
) {
    private val announcements = HotspotAnnouncements()
    private var watch: HeyCyanCommandWatch? = null

    fun onFrame(frame: HeyCyanSerialFrame) {
        HeyCyanFrames.publish(frame)
        watch?.onFrame(frame.opcode, frame.payload)
        val announced = frame.hotspotAnnouncement() ?: HeyCyanControlReply.liveHotspot(frame.opcode, frame.payload) ?: return
        PlatformLogger.i(TAG, "Glasses announced hotspot ${announced.ssid}")
        announcements.onAnnouncement(announced)
    }

    /** Watches the answer to a start command sent another way (QCSDK's openWifi). */
    fun watch(workType: Int): HeyCyanCommandWatch = HeyCyanCommandWatch(workType).also { watch = it }

    /** Waits for the glasses' answer to the last start; false when there is none in time. */
    suspend fun awaitAnswer(limitMs: Long): Boolean = withTimeoutOrNull(limitMs) {
        while (watch?.answered == false) delay(100)
        true
    } ?: false

    /**
     * Sends [command] (work type [workType]). A refusal waits for the activation and asks once more; [onActivating]
     * tells the user. [previous]: the hotspot to join again when a repeated command brings no new announcement.
     */
    suspend fun start(
        bridge: VendorGlassesBridge,
        workType: Int,
        command: ByteArray,
        previous: TransferHotspot? = null,
        onActivating: suspend () -> Unit = {},
    ): HotspotStart {
        val label = command.joinToString(" ") { (it.toInt() and 0xFF).toString(16).padStart(2, '0') }
        var retried = false
        while (true) {
            val watch = watch(workType)
            val sentAt = platformElapsedRealtimeMillis()
            if (!bridge.awaitGlassesControl(command)) return stopped("not_written", label, watch, getString(Res.string.ios_heycyan_not_responding))
            val live = workType == HeyCyanControlReply.LIVE_START
            withTimeoutOrNull(if (live) HeyCyanLiveMode.START_REPLY_MS else REPLY_TIMEOUT_MS) {
                while (!watch.answered && announcements.since(sentAt) == null) delay(100)
            }
            if (watch.transferReply == TransferReply.REFUSED) {
                onActivating()
                if (!retried && activation.awaitActivated()) {
                    retried = true
                    PlatformLogger.i(TAG, "Glasses activated; sending $label again")
                    continue
                }
                return stopped(STAGE_REFUSED, label, watch, activation.refusalMessage())
            }
            if (watch.lowBattery) return stopped(STAGE_LOW_BATTERY, label, watch, GlassesVideoRefusal.LOW_BATTERY.text(platformLanguageTag()))
            // The acknowledgement of live video names the hotspot: without it there is nothing to wait for.
            if (live && !watch.answered && announcements.since(sentAt) == null) {
                return stopped(STAGE_NO_ANSWER, label, watch, GlassesVideoRefusal.CAMERA_STUCK.text(platformLanguageTag()))
            }
            // Only the transfer command's reply is known to carry the glasses' current work.
            if (workType == HeyCyanControlReply.TRANSFER) {
                watch.busyWork?.let { return stopped(STAGE_BUSY, label, watch, busyMessage(it)) }
            }
            val announced = announcements.await(sentAt, ANNOUNCEMENT_WAIT_MS)
            if (HeyCyanSyncChecks.hotspotStep(watch.transferReply, announced != null) != HotspotStep.JOIN) {
                return stopped("not_responding", label, watch, getString(Res.string.ios_heycyan_not_responding))
            }
            val hotspot = announced?.let { TransferHotspot(VendorWifiCredentials(it.ssid, it.password), "announced") }
                ?: previous
                ?: derived(bridge)
                ?: return stopped("no_name", label, watch, getString(Res.string.ios_heycyan_live_no_hotspot))
            report("hotspot started", label, watch, mapOf("ssid_source" to hotspot.source))
            return HotspotStart.Ready(hotspot)
        }
    }

    /**
     * The name the vendor apps build, only when iOS can verify it ([HeyCyanHotspotPlan.derivedSsid]: the rule needs the
     * Bluetooth LE address, which iOS hides).
     */
    private suspend fun derived(bridge: VendorGlassesBridge): TransferHotspot? =
        HeyCyanHotspotPlan.derivedSsid(bluetoothName(), bridge.awaitClassicMac())
            ?.let { TransferHotspot(VendorWifiCredentials(it, AqcHotspotProtocol.HOTSPOT_PASSWORD), "derived") }

    private fun stopped(stage: String, label: String, watch: HeyCyanCommandWatch, message: String): HotspotStart {
        report("hotspot not started", label, watch, mapOf("stage" to stage))
        return HotspotStart.Stopped(stage, message)
    }

    private fun report(what: String, label: String, watch: HeyCyanCommandWatch, more: Map<String, String>) {
        PlatformLogger.i(TAG, "$what: command $label, ${watch.describe()}, $more")
        DiagnosticEvents.info(DiagnosticSubsystem.SYNC, what, mapOf("command" to label, "reply" to watch.describe()) + more)
    }

    companion object {
        private const val TAG = "HeyCyanHotspot"
        const val STAGE_REFUSED = "transfer_refused"
        const val STAGE_BUSY = "glasses_busy"
        const val STAGE_LOW_BATTERY = "low_battery"
        const val STAGE_NO_ANSWER = "no_answer"
        private const val REPLY_TIMEOUT_MS = 10_000L

        /** The announcement follows the acknowledgement once the glasses' Wi-Fi chip has the hotspot up. */
        private const val ANNOUNCEMENT_WAIT_MS = 6_000L

        suspend fun busyMessage(work: GlassesBusyWork): String = getString(
            when (work) {
                GlassesBusyWork.CAMERA -> Res.string.ios_heycyan_busy_camera
                GlassesBusyWork.VIDEO_RECORDING -> Res.string.ios_heycyan_busy_video
                GlassesBusyWork.OTA -> Res.string.ios_heycyan_busy_update
                GlassesBusyWork.AI_CONVERSATION -> Res.string.ios_heycyan_busy_ai
                GlassesBusyWork.AUDIO_RECORDING -> Res.string.ios_heycyan_busy_audio
            },
        )
    }
}
