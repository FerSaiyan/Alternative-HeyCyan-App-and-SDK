package com.fersaiyan.cyanbridge.bridge.core

import com.fersaiyan.cyanbridge.shared.display.DisplayRenderer
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.emptyFlow

/** The [display] of glasses whose own manager keeps their connection, recordings and settings. */
class DisplayOnlyAdapter(
    override val adapterId: String,
    override val displayName: String,
    override val display: DisplayRenderer,
) : GlassesDeviceAdapter {
    private val _state = MutableStateFlow<GlassesBridgeState>(GlassesBridgeState.Disconnected)

    override val capabilities = setOf(
        GlassesCapability.TEXT_DISPLAY, GlassesCapability.CARD_DISPLAY, GlassesCapability.CLEAR_DISPLAY, GlassesCapability.NOTIFICATIONS,
    )
    override val state: StateFlow<GlassesBridgeState> = _state.asStateFlow()
    override val events: Flow<InputEvent> = emptyFlow()

    /** Whether the display takes screens now. */
    fun setReady(ready: Boolean) {
        _state.value = if (ready) GlassesBridgeState.Connected else GlassesBridgeState.Disconnected
    }

    override suspend fun scan(): List<DeviceInfo> = emptyList()
    override suspend fun connect(device: DeviceInfo) = throw BridgeError.ConnectionFailed("$displayName connects on its own")
    override suspend fun disconnect() = Unit
    override suspend fun setBrightness(level: Int): Result<Unit> = unsupported(GlassesCapability.BRIGHTNESS_CONTROL)
    override suspend fun requestBattery(): Result<Int> = unsupported(GlassesCapability.BATTERY_STATUS)
    override suspend fun startMic(): Result<Unit> = unsupported(GlassesCapability.MICROPHONE_AUDIO)
    override suspend fun stopMic(): Result<Unit> = unsupported(GlassesCapability.MICROPHONE_AUDIO)

    private fun <T> unsupported(capability: GlassesCapability): Result<T> = Result.failure(BridgeError.UnsupportedCapability(capability))
}
