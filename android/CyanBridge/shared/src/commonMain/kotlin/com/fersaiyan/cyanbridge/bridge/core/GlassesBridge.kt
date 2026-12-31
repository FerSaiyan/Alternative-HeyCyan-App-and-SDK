package com.fersaiyan.cyanbridge.bridge.core

import com.fersaiyan.cyanbridge.shared.display.DisplayContent
import com.fersaiyan.cyanbridge.shared.display.DisplayInput
import com.fersaiyan.cyanbridge.shared.display.DisplayPriority
import com.fersaiyan.cyanbridge.shared.display.DisplaySettings
import com.fersaiyan.cyanbridge.shared.display.GlassesDisplay
import com.fersaiyan.cyanbridge.shared.platform.PlatformLogger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlin.time.TimeSource

/**
 * The glasses in use, for the features that do not care which ones they are: [display] is what shows on them, and
 * [bridgeEvents] what the wearer does on them. The platform registers an adapter per family and makes one active.
 */
object GlassesBridge {
    private const val TAG = "GlassesBridge"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val adapters = mutableMapOf<String, GlassesDeviceAdapter>()
    private val _active = MutableStateFlow<GlassesDeviceAdapter?>(null)

    /** The adapter of the glasses in use. */
    val active: StateFlow<GlassesDeviceAdapter?> = _active.asStateFlow()

    private val _bridgeEvents = MutableSharedFlow<BridgeEvent>(extraBufferCapacity = 64)
    val bridgeEvents: SharedFlow<BridgeEvent> = _bridgeEvents

    private val started = TimeSource.Monotonic.markNow()

    /** The display of the glasses in use; without a connected one, what is shown fails and sessions wait for it. */
    val display = GlassesDisplay(
        scope,
        nowMs = { started.elapsedNow().inWholeMilliseconds },
        readingTimePercent = { DisplaySettings.readingTimePercent.get() },
    ) {
        _active.value?.takeIf { it.state.value == GlassesBridgeState.Connected }?.display
    }

    private val _hasDisplay = MutableStateFlow(false)

    /** Whether the glasses in use are connected and have a display. */
    val hasDisplay: StateFlow<Boolean> = _hasDisplay.asStateFlow()

    init {
        @OptIn(ExperimentalCoroutinesApi::class)
        scope.launch {
            _active
                .flatMapLatest { adapter -> adapter?.state?.map { adapter to (it == GlassesBridgeState.Connected) } ?: flowOf(null to false) }
                .distinctUntilChanged()
                .collect {
                    _hasDisplay.value = display.profile != null
                    display.refresh()
                }
        }
    }

    fun registerAdapter(adapter: GlassesDeviceAdapter) {
        adapters[adapter.adapterId] = adapter
        PlatformLogger.i(TAG, "Registered adapter: ${adapter.adapterId} (${adapter.displayName})")
    }

    fun getAdapter(adapterId: String): GlassesDeviceAdapter? = adapters[adapterId]

    fun setActiveAdapter(adapterId: String): Boolean {
        val adapter = adapters[adapterId]
        if (adapter == null) {
            PlatformLogger.w(TAG, "Adapter not found: $adapterId")
            return false
        }
        if (_active.value !== adapter) PlatformLogger.i(TAG, "Active adapter: $adapterId")
        _active.value = adapter
        return true
    }

    /** For platforms that know which adapter belongs to the selected glasses; null when they have none. */
    fun setActive(adapter: GlassesDeviceAdapter?) {
        _active.value = adapter
    }

    /** True when [adapterId] is the adapter in use. */
    fun isActiveAdapter(adapterId: String): Boolean = _active.value?.adapterId == adapterId

    /** Shows an assistant answer, unless the wearer turned that off. Does not wait for the glasses. */
    fun showAnswer(text: String, question: String? = null) {
        if (text.isBlank() || display.profile == null || !DisplaySettings.showAnswers.get()) return
        scope.launch {
            display.show("answer", DisplayContent.Answer(text, question), DisplayPriority.ANSWER)
                .onFailure { PlatformLogger.w(TAG, "Answer not shown on the glasses display: ${it.message}") }
        }
    }

    /** Shows a phone notification for a moment. */
    suspend fun showNotification(appName: String, title: String, text: String, packageName: String): Result<Unit> =
        display.show(
            "notification", DisplayContent.Notification(appName, title, text, packageName),
            DisplayPriority.ALERT, GlassesDisplay.ALERT_MS,
        )

    /**
     * Called by adapters with what the wearer did. It turns pages, closes and chooses on the [display]; returns
     * [DisplayInput.Ask] when the wearer wants the assistant, which only the platform can start.
     */
    fun onInputEvent(adapterId: String, event: InputEvent): DisplayInput? {
        _bridgeEvents.tryEmit(BridgeEvent.InputReceived(adapterId, event))
        if (!isActiveAdapter(adapterId)) return null
        val input = DisplayGestures.inputFor(event) ?: return null
        return if (!display.onInput(input) && input == DisplayInput.Ask) input else null
    }
}

/** What the gestures of display glasses mean. */
object DisplayGestures {
    /** The button name of head movements: they reach the listeners but do nothing on the display. */
    const val HEAD = "head"

    fun inputFor(event: InputEvent): DisplayInput? {
        val button = event as? InputEvent.Button ?: return null
        if (button.button == HEAD) return null
        return when (button.gesture) {
            GestureType.SINGLE_TAP -> DisplayInput.Select
            GestureType.DOUBLE_TAP -> DisplayInput.Dismiss
            GestureType.LONG_PRESS -> DisplayInput.Ask
            GestureType.SWIPE_RIGHT, GestureType.SWIPE_DOWN -> DisplayInput.Next
            GestureType.SWIPE_LEFT, GestureType.SWIPE_UP -> DisplayInput.Back
        }
    }
}

sealed class BridgeEvent {
    data class InputReceived(val adapterId: String, val event: InputEvent) : BridgeEvent()
}
