package com.fersaiyan.cyanbridge.devices.njy

import android.bluetooth.BluetoothAdapter
import android.content.Context
import android.os.SystemClock
import android.util.Log
import com.fersaiyan.cyanbridge.ai.questions.GlassesButtonQuestions
import com.fersaiyan.cyanbridge.glasses.GlassesLinkState
import com.fersaiyan.cyanbridge.shared.devices.DeviceClass
import com.fersaiyan.cyanbridge.shared.devices.njy.NjyFrame
import com.fersaiyan.cyanbridge.shared.devices.njy.NjyLink
import com.fersaiyan.cyanbridge.shared.devices.njy.NjyMessage
import com.fersaiyan.cyanbridge.shared.devices.njy.NjyProtocol
import com.fersaiyan.cyanbridge.shared.devices.njy.NjyState
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import java.util.TimeZone
import java.util.concurrent.TimeUnit

/**
 * Microwear W AI 3 Pro / W AI 4 glasses over their own BLE protocol (the one MActive Pro speaks): connection,
 * battery, media counts and the button that calls the assistant. Media import runs on top of [messages] and [send].
 */
class NjyManager private constructor(context: Context) {
    private val appContext = context.applicationContext
    private val _state = MutableStateFlow(NjyState())
    private val _messages = MutableSharedFlow<NjyMessage>(extraBufferCapacity = MESSAGE_BUFFER)
    private val _assistantButtonPresses = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    private var lastAssistantButtonPressMs = 0L

    val state: StateFlow<NjyState> = _state.asStateFlow()

    /** Every decoded reply and notification of the glasses. */
    val messages: SharedFlow<NjyMessage> = _messages.asSharedFlow()

    /** One event per press of the glasses button that calls the assistant, repeats within a moment left out. */
    val assistantButtonPresses: SharedFlow<Unit> = _assistantButtonPresses.asSharedFlow()

    private val client = NjyGattClient(
        context.applicationContext,
        object : NjyGattClient.Listener {
            override fun onReady() {
                _state.update { it.copy(link = NjyLink.CONNECTED, lastError = null) }
                syncClock()
                requestBattery()
                requestMediaCount()
            }

            override fun onFrame(frame: NjyFrame) {
                val message = NjyProtocol.parse(frame)
                Log.d(TAG, "Frame command=${frame.command} control=${frame.control} size=${frame.payload.size} -> $message")
                if (message == null) {
                    Log.d(TAG, "Undecoded payload: ${hex(frame.payload)}")
                    return
                }

                _state.update { it.after(message) }
                _messages.tryEmit(message)

                if (message is NjyMessage.ButtonPressed && message.callsAssistant) onAssistantButton()
            }

            override fun onDisconnected(reason: String?) {
                Log.i(TAG, "Disconnected: $reason")
                _state.update { NjyState(deviceAddress = it.deviceAddress, deviceName = it.deviceName) }
            }
        },
    )

    init {
        GlassesLinkState.follow(GlassesLinkState.Source.NJY, _state.map { it.isConnected })
    }

    fun connect(address: String, deviceName: String? = null) {
        val normalizedAddress = address.trim().uppercase()
        if (!BluetoothAdapter.checkBluetoothAddress(normalizedAddress)) {
            _state.value = NjyState(lastError = "No Microwear W AI Bluetooth address was selected")
            return
        }

        val current = _state.value
        if (current.link != NjyLink.DISCONNECTED && current.deviceAddress == normalizedAddress) return

        _state.value = NjyState(
            link = NjyLink.CONNECTING,
            deviceAddress = normalizedAddress,
            deviceName = deviceName ?: current.deviceName,
        )
        client.connect(normalizedAddress)
    }

    fun disconnect() {
        client.close()
        _state.value = NjyState()
    }

    fun isConnected(): Boolean = _state.value.isConnected

    /** The device-info reply carries the battery level; the glasses also push it on their own. */
    fun requestBattery() {
        send(NjyProtocol.deviceInfoRequest())
    }

    fun requestMediaCount() {
        send(NjyProtocol.mediaCountRequest())
    }

    /** The glasses name their media files after their own clock, which restarts from 2020 when they power on. */
    private fun syncClock() {
        val nowMs = System.currentTimeMillis()
        val utcOffsetSeconds = TimeUnit.MILLISECONDS.toSeconds(TimeZone.getDefault().getOffset(nowMs).toLong()).toInt()

        send(NjyProtocol.setTime(TimeUnit.MILLISECONDS.toSeconds(nowMs), utcOffsetSeconds))
    }

    /** Ends what the glasses started on their own when their button was pressed; the phone answers instead. */
    fun stopAssistant() {
        NjyProtocol.assistantStop().forEach(::send)
    }

    /** The glasses repeat the event while the wearer keeps pressing, so presses close together count as one. */
    private fun onAssistantButton() {
        val nowMs = SystemClock.elapsedRealtime()

        if (nowMs - lastAssistantButtonPressMs < ASSISTANT_BUTTON_REPEAT_MS) {
            Log.i(TAG, "Assistant button repeat ignored")
            return
        }

        lastAssistantButtonPressMs = nowMs
        Log.i(TAG, "Assistant button -> voice question")
        _assistantButtonPresses.tryEmit(Unit)
        // Without the main screen the button still asks the assistant.
        GlassesButtonQuestions.onVoiceButton(appContext, DeviceClass.NJY, QUESTION_SOURCE)
    }

    /** Sends one protocol frame; false when the glasses are not connected. */
    fun send(frame: ByteArray): Boolean = client.send(frame).also { queued ->
        Log.d(TAG, if (queued) "Sent ${hex(frame)}" else "Dropped ${hex(frame)}, the glasses are not connected")
    }

    private fun hex(bytes: ByteArray): String = bytes.joinToString("") { byte -> "%02X".format(byte) }

    companion object {
        private const val TAG = "NjyManager"
        private const val MESSAGE_BUFFER = 16
        private const val ASSISTANT_BUTTON_REPEAT_MS = 2_000L
        private const val QUESTION_SOURCE = "njy"

        @Volatile
        private var instance: NjyManager? = null

        fun getInstance(context: Context): NjyManager =
            instance ?: synchronized(this) {
                instance ?: NjyManager(context.applicationContext).also { instance = it }
            }
    }
}
