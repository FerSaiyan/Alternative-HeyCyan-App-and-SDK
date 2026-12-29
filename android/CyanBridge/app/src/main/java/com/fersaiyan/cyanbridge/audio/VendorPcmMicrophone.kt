package com.fersaiyan.cyanbridge.audio

import android.content.Context
import com.fersaiyan.cyanbridge.BuildConfig
import com.fersaiyan.cyanbridge.devices.DeviceProfileStore
import com.fersaiyan.cyanbridge.devices.eyevue.EyevueManager
import com.fersaiyan.cyanbridge.devices.heycyan.HeyCyanBleMicrophone
import com.fersaiyan.cyanbridge.devices.heycyan.HeyCyanLinkTuning
import com.fersaiyan.cyanbridge.devices.eyevue.EyevueBleMicrophone
import com.fersaiyan.cyanbridge.devices.memomind.MemoMindManager
import com.fersaiyan.cyanbridge.devices.memomind.MemoMindMicrophone
import com.fersaiyan.cyanbridge.devices.memomind.MemoMindOpusDecoder
import com.fersaiyan.cyanbridge.devices.mentra.MentraLiveManager
import com.fersaiyan.cyanbridge.devices.moyoung.MoyoungMicrophone
import com.fersaiyan.cyanbridge.devices.moyoung.MoyoungW620Manager
import com.fersaiyan.cyanbridge.shared.devices.DeviceClass
import com.fersaiyan.cyanbridge.shared.devices.GlassesAudioInput
import com.fersaiyan.cyanbridge.shared.devices.GlassesFamilyProfiles
import java.util.concurrent.ConcurrentHashMap

/**
 * A glasses microphone that arrives as PCM through the vendor SDK instead of an Android input
 * device (profiles whose questions record [GlassesAudioInput.VENDOR_PCM_STREAM]). Callers still
 * hold an [AudioSessionHandle] for arbitration; this only replaces the recorder.
 */
interface VendorPcmMicrophone {
    /** Sample rate of the 16-bit mono little-endian PCM delivered to listeners. */
    val sampleRateHz: Int

    /**
     * Starts delivering PCM to [onPcm] and returns once the glasses stream (MemoMind: after the
     * recording link started); throws when the glasses cannot stream now.
     */
    suspend fun open(owner: String, onPcm: (ByteArray) -> Unit)

    fun close(owner: String)

    /**
     * Called before a question's beep, cue and [open]: returns once audio will not disturb a
     * transfer on the glasses' link (EyeVue: an AI photo streaming over BLE), or after a cap.
     */
    suspend fun awaitQuietLink() = Unit

    /** True when the glasses' microphone hears their speaker: it opens after the beep and cue. */
    val opensAfterCue: Boolean get() = false

    /**
     * Audio dropped right after recording starts: the cue's tail still playing on the glasses (Android
     * reports it done early, and the stream arrives late) and any sound the glasses make on mic start.
     */
    val startDiscardMs: Long get() = 0L

    /**
     * In a follow-up window, sound this soon after recording starts is not taken as speech
     * ([com.fersaiyan.cyanbridge.shared.audio.QuestionEndpoint]); unlike [startDiscardMs] it stays in the recording.
     */
    val followUpGuardMs: Long get() = 0L

    companion object {
        /**
         * Debug builds only, for A/B timing tests: `adb shell setprop debug.cyanbridge.eyevue_mic sco`
         * sends EyeVue questions back to the headset (SCO) route; any other value keeps the glasses'
         * own stream. Read per question, so it switches without a restart.
         */
        private fun eyevueHeadsetOverride(): Boolean {
            if (!BuildConfig.DEBUG) return false
            val value = runCatching {
                Runtime.getRuntime().exec(arrayOf("getprop", "debug.cyanbridge.eyevue_mic"))
                    .inputStream.bufferedReader().use { it.readText() }.trim()
            }.getOrDefault("")
            if (value == "sco") android.util.Log.i("EyevueBleMic", "Debug override: EyeVue question uses the headset (SCO) route")
            return value == "sco"
        }

        /**
         * The selected glasses' SDK microphone for questions, when their profile records questions
         * from it and it can stream now; null sends the question to the profile's fallback route.
         */
        fun forSelectedGlasses(context: Context): VendorPcmMicrophone? {
            val deviceClass = DeviceProfileStore.selectedClass(context)
            if (deviceClass == DeviceClass.HEY_CYAN && HeyCyanLinkTuning.bleMicrophone()) {
                return if (com.oudmon.ble.base.bluetooth.BleOperateManager.getInstance().isConnected) HeyCyanBleMicrophone() else null
            }
            if (deviceClass == DeviceClass.TUNEBUDS && com.fersaiyan.cyanbridge.devices.tunebuds.TuneBudsLinkTuning.glassesMicrophone()) {
                return com.fersaiyan.cyanbridge.devices.tunebuds.TuneBudsManager.getInstance(context).takeIf { it.isConnected() }
                    ?.let { com.fersaiyan.cyanbridge.devices.tunebuds.TuneBudsSppMicrophone(it) }
            }
            if (GlassesFamilyProfiles.forClass(deviceClass).audio.questionInput != GlassesAudioInput.VENDOR_PCM_STREAM) return null
            return when (deviceClass) {
                DeviceClass.MENTRA_LIVE,
                DeviceClass.EVEN_G1,
                DeviceClass.EVEN_G2,
                DeviceClass.MENTRA_DISPLAY,
                DeviceClass.NIMO,
                DeviceClass.XINGYI_AR99,
                -> MentraLiveManager.instanceOrNull()?.takeIf { it.ready }?.let(::MentraMicrophone)
                DeviceClass.MEMOMIND -> MemoMindManager.instanceOrNull()
                    ?.takeIf { it.ready.value && it.session.recordingAvailable }
                    ?.let { MemoMindOpusMicrophone(it.microphone) }
                DeviceClass.EYEVUE -> if (eyevueHeadsetOverride()) null else
                    EyevueManager.instanceOrNull()?.takeIf { it.isConnected() }?.let(::EyevueBleMicrophone)
                // Only after the wake word; a question from a button records on the headset route.
                DeviceClass.MOYOUNG_W620 -> MoyoungW620Manager.getInstance(context).takeIf { it.isHearing }?.let(::MoyoungMicrophone)
                else -> null
            }
        }
    }
}

private class MentraMicrophone(private val manager: MentraLiveManager) : VendorPcmMicrophone {
    override val sampleRateHz: Int = MentraLiveManager.PCM_SAMPLE_RATE_HZ

    override suspend fun open(owner: String, onPcm: (ByteArray) -> Unit) = manager.openMicrophone(owner, onPcm)

    override fun close(owner: String) = manager.closeMicrophone(owner)
}

/** MemoMind's Opus recording link, decoded to 16 kHz PCM, inside the caller's audio session. */
private class MemoMindOpusMicrophone(private val microphone: MemoMindMicrophone) : VendorPcmMicrophone {
    private val captures = ConcurrentHashMap<String, MemoMindMicrophone.Capture>()

    override val sampleRateHz: Int = MemoMindOpusDecoder.SAMPLE_RATE

    override suspend fun open(owner: String, onPcm: (ByteArray) -> Unit) {
        val capture = microphone.capture(onPcm = { pcm -> onPcm(pcm) })
        captures.put(owner, capture)?.close()
        capture.start()
    }

    override fun close(owner: String) {
        captures.remove(owner)?.close()
    }
}
