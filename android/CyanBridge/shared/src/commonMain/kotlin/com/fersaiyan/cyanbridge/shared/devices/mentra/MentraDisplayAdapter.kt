package com.fersaiyan.cyanbridge.shared.devices.mentra

import com.fersaiyan.cyanbridge.bridge.core.BridgeError
import com.fersaiyan.cyanbridge.bridge.core.DeviceInfo
import com.fersaiyan.cyanbridge.bridge.core.DisplayGestures
import com.fersaiyan.cyanbridge.bridge.core.GestureType
import com.fersaiyan.cyanbridge.bridge.core.GlassesBridgeState
import com.fersaiyan.cyanbridge.bridge.core.GlassesCapability
import com.fersaiyan.cyanbridge.bridge.core.GlassesDeviceAdapter
import com.fersaiyan.cyanbridge.bridge.core.InputEvent
import com.fersaiyan.cyanbridge.shared.devices.GlassesFamilyProfiles
import com.fersaiyan.cyanbridge.shared.display.DisplayProfile
import com.fersaiyan.cyanbridge.shared.display.DisplayRenderer
import com.fersaiyan.cyanbridge.shared.display.DisplayScreen
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

/** What the platform's Mentra SDK owner provides behind a [MentraDisplayAdapter]. */
interface MentraDisplayPort {
    /** The selected Mentra display model; null while other glasses (or Mentra Live) are selected. */
    val displayModel: MentraSdkModel?
    val bridgeState: StateFlow<GlassesBridgeState>
    val inputEvents: Flow<InputEvent>
    fun batteryLevel(): Int?

    /** The SDK's `displayText`; the text is already wrapped and fits one screen. Throws when the glasses refuse it. */
    suspend fun displayText(text: String)
    suspend fun clearDisplay()
    suspend fun connect(device: DeviceInfo)
    suspend fun disconnect()

    /** Starts or stops the glasses microphone for [owner]; throws when the glasses cannot stream. */
    fun openMicrophone(owner: String)
    fun closeMicrophone(owner: String)
}

/**
 * Mentra SDK display glasses in the display bridge. They take plain text only, so every content reaches them as the
 * text pages of the model's [DisplayProfile].
 */
class MentraDisplayAdapter(private val port: MentraDisplayPort) : GlassesDeviceAdapter {
    override val adapterId: String = ADAPTER_ID
    override val displayName: String get() = port.displayModel?.deviceClass?.displayName() ?: "Mentra display glasses"
    override val capabilities: Set<GlassesCapability>
        get() = port.displayModel?.let { GlassesFamilyProfiles.forClass(it.deviceClass).capabilities.intersect(ADAPTER_CAPABILITIES) }
            ?: emptySet()
    override val state: StateFlow<GlassesBridgeState> get() = port.bridgeState
    override val events: Flow<InputEvent> get() = port.inputEvents

    override val display = object : DisplayRenderer {
        override val profile: DisplayProfile? get() = port.displayModel?.display
        override suspend fun show(screen: DisplayScreen) = port.displayText(screen.text)
        override suspend fun clear() = port.clearDisplay()
    }

    override suspend fun scan(): List<DeviceInfo> = emptyList()
    override suspend fun connect(device: DeviceInfo) = port.connect(device)
    override suspend fun disconnect() = port.disconnect()

    // The 3.2 SDK keeps its brightness call internal.
    override suspend fun setBrightness(level: Int): Result<Unit> =
        Result.failure(BridgeError.UnsupportedCapability(GlassesCapability.BRIGHTNESS_CONTROL))

    override suspend fun requestBattery(): Result<Int> =
        port.batteryLevel()?.let { Result.success(it) } ?: Result.failure(BridgeError.NotConnected())

    override suspend fun startMic(): Result<Unit> = runCatching { port.openMicrophone(adapterId) }
    override suspend fun stopMic(): Result<Unit> = runCatching { port.closeMicrophone(adapterId) }

    companion object {
        const val ADAPTER_ID = "mentra_display"

        /** What this adapter implements; the selected model's profile narrows it. */
        private val ADAPTER_CAPABILITIES = setOf(
            GlassesCapability.TEXT_DISPLAY,
            GlassesCapability.LINE_DISPLAY,
            GlassesCapability.CARD_DISPLAY,
            GlassesCapability.CLEAR_DISPLAY,
            GlassesCapability.PAGINATION,
            GlassesCapability.NOTIFICATIONS,
            GlassesCapability.BATTERY_STATUS,
            GlassesCapability.MICROPHONE_AUDIO,
            GlassesCapability.TOUCH_INPUT,
            GlassesCapability.BUTTON_INPUT,
            GlassesCapability.HEAD_GESTURE_INPUT,
        )
    }
}

/** The Mentra SDK's input events as [InputEvent]s; [DisplayGestures] says what they mean. */
object MentraDisplayInput {
    const val TOUCH = "touch"

    /** A `TouchEvent.gestureName` ("single_tap", "double_tap", "long_press", "…swipe…"). */
    fun touch(gestureName: String?): InputEvent.Button? {
        val name = gestureName?.lowercase().orEmpty()
        val gesture = when {
            name.contains("swipe") && (name.contains("forward") || name.contains("right")) -> GestureType.SWIPE_RIGHT
            name.contains("swipe") && (name.contains("back") || name.contains("left")) -> GestureType.SWIPE_LEFT
            name.contains("swipe") && name.contains("up") -> GestureType.SWIPE_UP
            name.contains("swipe") && name.contains("down") -> GestureType.SWIPE_DOWN
            name.startsWith("double") -> GestureType.DOUBLE_TAP
            name.startsWith("long") || name == "hold" -> GestureType.LONG_PRESS
            name.startsWith("single") || name == "tap" || name == "press" -> GestureType.SINGLE_TAP
            else -> return null
        }
        return InputEvent.Button(TOUCH, gesture)
    }

    /** A `ButtonPressEvent.pressType` ("short", "long", "double"). */
    fun button(buttonId: String, pressType: String): InputEvent.Button {
        val gesture = when (pressType.lowercase()) {
            "long", "long_press", "hold" -> GestureType.LONG_PRESS
            "double", "double_tap", "double_press" -> GestureType.DOUBLE_TAP
            else -> GestureType.SINGLE_TAP
        }
        return InputEvent.Button(buttonId, gesture)
    }

    /** Looking up: [GestureType.SWIPE_UP], down: [GestureType.SWIPE_DOWN]. */
    fun headUp(up: Boolean): InputEvent.Button = InputEvent.Button(DisplayGestures.HEAD, if (up) GestureType.SWIPE_UP else GestureType.SWIPE_DOWN)
}
