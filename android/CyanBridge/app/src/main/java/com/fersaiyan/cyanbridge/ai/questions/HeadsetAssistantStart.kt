package com.fersaiyan.cyanbridge.ai.questions

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothHeadset
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioManager
import android.os.SystemClock
import android.util.Log
import android.view.KeyEvent
import com.fersaiyan.cyanbridge.devices.DeviceProfileStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume

/**
 * Opens the phone's default assistant the way a Bluetooth headset does when its button is held: the glasses' headset
 * starts voice recognition, then the button is held. Google refuses every other start by an app. Only for the Phone
 * Assistant provider.
 *
 * The glasses' call microphone stays open for the assistant until it is quiet for [QUIET_MS], at most [MAX_MS], and is
 * released on every way out.
 */
internal class HeadsetAssistantStart(
    private val scope: CoroutineScope,
    private val headsets: Headsets,
    private val now: () -> Long = SystemClock::elapsedRealtime,
) {
    data class Headset(val address: String, val name: String)

    interface Headsets {
        /** The connected call headsets; empty without the Bluetooth permission. */
        suspend fun connected(): List<Headset>

        /** The address and names of the selected glasses. */
        val glassesAddress: String?
        val glassesNames: Set<String>

        /** A phone or internet call is on. */
        val inCall: Boolean

        /** Someone records, or an assistant speaks. */
        val assistantBusy: Boolean

        fun isConnected(headset: Headset): Boolean
        fun startVoice(headset: Headset): Boolean
        fun stopVoice(headset: Headset)
        fun holdButton()

        /** Gives the Bluetooth service back. */
        fun close()
    }

    enum class Result { OPENED, NOT_OPENED, NO_HEADSET, BUSY, ALREADY_RUNNING }

    private var running: Job? = null
    private var startedAt = 0L

    /** [opened] waits for the assistant and tells whether it came. */
    suspend fun start(opened: suspend () -> Boolean): Result {
        val before = running
        if (before?.isActive == true) {
            // One press can arrive twice; a later one starts over.
            if (now() - startedAt < REPEAT_MS) return Result.ALREADY_RUNNING
            before.cancel()
            before.join()
        }
        if (headsets.inCall) return Result.BUSY
        startedAt = now()
        var result = Result.NOT_OPENED
        val decided = Job()
        running = scope.launch {
            var headset: Headset? = null
            try {
                headset = glassesHeadset(headsets.connected())
                if (headset == null) {
                    result = Result.NO_HEADSET
                    return@launch
                }
                if (!headsets.startVoice(headset)) return@launch
                delay(BEFORE_BUTTON_MS)
                headsets.holdButton()
                if (!opened()) return@launch
                result = Result.OPENED
                decided.complete()
                waitUntilQuiet(headset)
            } finally {
                withContext(NonCancellable) {
                    headset?.let(headsets::stopVoice)
                    headsets.close()
                }
                decided.complete()
            }
        }
        decided.join()
        return result
    }

    /** Never another headset: earbuds or a car would get the question instead. */
    private fun glassesHeadset(connected: List<Headset>): Headset? =
        connected.firstOrNull { it.address.equals(headsets.glassesAddress, ignoreCase = true) }
            ?: connected.filter { headset -> headsets.glassesNames.any { it.equals(headset.name, ignoreCase = true) } }.singleOrNull()

    private suspend fun waitUntilQuiet(headset: Headset) {
        val until = now() + MAX_MS
        var quietSince = now()
        while (now() < until && headsets.isConnected(headset)) {
            delay(CHECK_MS)
            if (headsets.assistantBusy) quietSince = now() else if (now() - quietSince >= QUIET_MS) return
        }
    }

    companion object {
        const val BEFORE_BUTTON_MS = 700L
        const val REPEAT_MS = 5_000L
        const val QUIET_MS = 8_000L
        const val MAX_MS = 90_000L
        const val CHECK_MS = 500L
    }
}

@SuppressLint("MissingPermission") // Without it, calls throw SecurityException, which reads as "no headset".
internal class AndroidHeadsets(private val context: Context) : HeadsetAssistantStart.Headsets {
    private val audio get() = context.getSystemService(AudioManager::class.java)
    private val adapter get() = context.getSystemService(BluetoothManager::class.java)?.adapter
    private var service: BluetoothHeadset? = null
    private var devices = emptyMap<String, BluetoothDevice>()

    override val glassesAddress: String? get() = DeviceProfileStore.loadLastSelected(context)?.macAddress

    override val glassesNames: Set<String>
        get() = setOfNotNull(
            QuestionMicrophone.selectedGlassesHeadsetName(context),
            DeviceProfileStore.loadLastSelected(context)?.advertisedName,
        ).filter { it.isNotBlank() }.toSet()

    override val inCall: Boolean get() = audio.mode != AudioManager.MODE_NORMAL

    override val assistantBusy: Boolean
        get() = audio.activeRecordingConfigurations.any { it.clientAudioSource != AndroidPhoneState.HOTWORD_SOURCE } || audio.activePlaybackConfigurations.any {
            it.audioAttributes.usage == AudioAttributes.USAGE_ASSISTANT ||
                it.audioAttributes.contentType == AudioAttributes.CONTENT_TYPE_SPEECH
        }

    override suspend fun connected(): List<HeadsetAssistantStart.Headset> = runCatching {
        val headset = service ?: withTimeoutOrNull(SERVICE_TIMEOUT_MS) { bind() } ?: return emptyList()
        service = headset
        devices = headset.connectedDevices.associateBy { it.address }
        devices.values.map { HeadsetAssistantStart.Headset(it.address, it.name.orEmpty()) }
    }.onFailure { Log.w(TAG, "No headset list: ${it.message}") }.getOrDefault(emptyList())

    private suspend fun bind(): BluetoothHeadset? = suspendCancellableCoroutine { continuation ->
        val listener = object : BluetoothProfile.ServiceListener {
            override fun onServiceConnected(profile: Int, proxy: BluetoothProfile) {
                if (continuation.isActive) continuation.resume(proxy as? BluetoothHeadset)
                else adapter?.closeProfileProxy(BluetoothProfile.HEADSET, proxy)
            }

            override fun onServiceDisconnected(profile: Int) {
                service = null
            }
        }
        val asked = adapter?.getProfileProxy(context, listener, BluetoothProfile.HEADSET) == true
        if (!asked && continuation.isActive) continuation.resume(null)
    }

    override fun isConnected(headset: HeadsetAssistantStart.Headset): Boolean = runCatching {
        service?.getConnectionState(devices.getValue(headset.address)) == BluetoothProfile.STATE_CONNECTED
    }.getOrDefault(false)

    override fun startVoice(headset: HeadsetAssistantStart.Headset): Boolean =
        runCatching { service?.startVoiceRecognition(devices.getValue(headset.address)) == true }.getOrDefault(false)
            .also { Log.i(TAG, "Glasses headset voice start: $it") }

    override fun stopVoice(headset: HeadsetAssistantStart.Headset) {
        val stopped = runCatching { service?.stopVoiceRecognition(devices.getValue(headset.address)) }.getOrNull()
        Log.i(TAG, "Glasses headset voice stop: $stopped")
    }

    override fun holdButton() {
        val at = SystemClock.uptimeMillis()
        fun key(after: Long, action: Int, repeat: Int, flags: Int = 0) = audio.dispatchMediaKeyEvent(
            KeyEvent(at, at + after, action, KeyEvent.KEYCODE_HEADSETHOOK, repeat, 0, -1, 0, flags),
        )
        key(0, KeyEvent.ACTION_DOWN, 0)
        key(500, KeyEvent.ACTION_DOWN, 1, KeyEvent.FLAG_LONG_PRESS)
        key(600, KeyEvent.ACTION_UP, 0)
    }

    override fun close() {
        service?.let { proxy -> runCatching { adapter?.closeProfileProxy(BluetoothProfile.HEADSET, proxy) } }
        service = null
        devices = emptyMap()
    }

    private companion object {
        const val TAG = "AIHijack"
        const val SERVICE_TIMEOUT_MS = 3_000L
    }
}
