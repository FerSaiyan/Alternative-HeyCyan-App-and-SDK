package com.fersaiyan.cyanbridge.shared.devices.memomind

import com.fersaiyan.cyanbridge.bridge.core.BridgeError
import com.fersaiyan.cyanbridge.bridge.core.DeviceInfo
import com.fersaiyan.cyanbridge.bridge.core.GestureType
import com.fersaiyan.cyanbridge.bridge.core.GlassesBridgeState
import com.fersaiyan.cyanbridge.bridge.core.GlassesCapability
import com.fersaiyan.cyanbridge.bridge.core.GlassesDeviceAdapter
import com.fersaiyan.cyanbridge.bridge.core.InputEvent
import com.fersaiyan.cyanbridge.shared.display.DisplayContent
import com.fersaiyan.cyanbridge.shared.display.DisplayHandling
import com.fersaiyan.cyanbridge.shared.display.DisplayProfile
import com.fersaiyan.cyanbridge.shared.display.DisplayRenderer
import com.fersaiyan.cyanbridge.shared.display.DisplayScreen
import com.fersaiyan.cyanbridge.shared.platform.PlatformLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.mapNotNull

/**
 * MemoMind's display. With a Web Bridge plugin running on the glasses, content is drawn as Web Bridge objects;
 * otherwise phone notifications and cards become native notification cards (which the glasses lay over whatever is
 * shown), translations the native translation screen and everything else pages on the native teleprompter.
 *
 * [localEpochSeconds] is the phone's wall clock in seconds adjusted by its zone offset (the
 * notification `ts` convention).
 */
class MemoMindHud(
    private val session: MemoMindSession,
    private val localEpochSeconds: () -> Long,
    private val appName: String = DEFAULT_APP_NAME,
    private val packageName: String = DEFAULT_PACKAGE,
) : DisplayRenderer {
    override val profile = DisplayProfile(columns = 44, lines = 8, maxBytes = 1_200)

    private val webBridge: Boolean get() = session.state.value.webBridgeRunning == true

    /** The native translation screen is open, and may only be left by closing it. */
    private var translating = false

    override fun handling(content: DisplayContent): DisplayHandling = when (content) {
        is DisplayContent.Notification -> DisplayHandling.OVERLAY
        is DisplayContent.Card -> if (webBridge) DisplayHandling.NATIVE else DisplayHandling.OVERLAY
        is DisplayContent.Translation -> if (webBridge) DisplayHandling.PAGES else DisplayHandling.NATIVE
        else -> DisplayHandling.PAGES
    }

    override suspend fun show(screen: DisplayScreen) {
        when (val content = screen.content) {
            is DisplayContent.Notification -> showNotification(content.appName, content.title, content.body, content.packageName)
            is DisplayContent.Card ->
                if (!drawOnWebBridge { webBridgeCard(content.title, content.body) }) showNotification(appName, content.title, content.body, packageName)
            is DisplayContent.Translation -> showTranslation(content, screen.text)
            else -> showText(screen.text)
        }
    }

    private suspend fun showText(text: String) {
        if (drawOnWebBridge { webBridgeText(text) }) return
        closeTranslation()
        session.showTeleprompter(text.lines())
    }

    private suspend fun showTranslation(content: DisplayContent.Translation, text: String) {
        if (drawOnWebBridge { webBridgeText(text) }) return
        if (!translating) {
            if (session.state.value.teleprompterActive) session.stopTeleprompter()
            session.startTranslation(appName)
            translating = true
        }
        session.showTranslation(content.current, content.source, content.final)
    }

    private suspend fun closeTranslation() {
        if (!translating) return
        translating = false
        session.stopTranslation()
    }

    /** A native card (never drawn over a running plugin). */
    suspend fun showNotification(sourceApp: String, title: String, body: String, sourcePackage: String) {
        session.showNotification(
            title = title,
            content = body,
            appName = sourceApp,
            packageName = sourcePackage,
            timestampSeconds = localEpochSeconds(),
        )
    }

    /** Clears what this app drew: Web Bridge objects and the native screens. */
    override suspend fun clear() {
        if (webBridge) {
            runCatching { session.sendWebBridge(MemoMindWebBridge.CHANNEL_CLEAR, MemoMindWebBridge.clear()) }
                .onFailure { rethrowCancellation(it) }
        }
        closeTranslation()
        if (session.state.value.teleprompterActive) session.stopTeleprompter()
    }

    /** The glasses are connected anew, with their own screens closed. */
    fun onConnected() {
        translating = false
    }

    private suspend fun webBridgeText(text: String) {
        session.sendWebBridge(MemoMindWebBridge.CHANNEL_CLEAR, MemoMindWebBridge.clear())
        session.sendWebBridge(
            MemoMindWebBridge.CHANNEL_TEXT,
            MemoMindWebBridge.text(TEXT_ID, MARGIN, MARGIN, CONTENT_WIDTH, MemoMindWebBridge.DISPLAY_HEIGHT - 2 * MARGIN, text),
        )
    }

    private suspend fun webBridgeCard(title: String, body: String) {
        session.sendWebBridge(MemoMindWebBridge.CHANNEL_CLEAR, MemoMindWebBridge.clear())
        session.sendWebBridge(
            MemoMindWebBridge.CHANNEL_TEXT,
            MemoMindWebBridge.text(TEXT_ID, MARGIN, MARGIN, CONTENT_WIDTH, TITLE_HEIGHT, title),
        )
        session.sendWebBridge(
            MemoMindWebBridge.CHANNEL_TEXT,
            MemoMindWebBridge.text(
                BODY_ID,
                MARGIN,
                MARGIN + TITLE_HEIGHT + MARGIN,
                CONTENT_WIDTH,
                MemoMindWebBridge.DISPLAY_HEIGHT - TITLE_HEIGHT - 3 * MARGIN,
                body,
            ),
        )
    }

    /** Draws with the Web Bridge when it runs; on a rejection falls back to the native screens. */
    private suspend fun drawOnWebBridge(draw: suspend () -> Unit): Boolean {
        if (session.state.value.webBridgeRunning != true) return false
        return try {
            draw()
            true
        } catch (error: Throwable) {
            rethrowCancellation(error)
            PlatformLogger.w(TAG, "Web Bridge drawing failed, using native screens: ${error.message}")
            session.markWebBridgeStopped()
            false
        }
    }

    private fun rethrowCancellation(error: Throwable) {
        if (error is CancellationException) throw error
    }

    companion object {
        private const val TAG = "MemoMindHud"
        const val DEFAULT_APP_NAME = "CyanBridge"
        const val DEFAULT_PACKAGE = "com.fersaiyan.cyanbridge"
        private const val TEXT_ID = 1
        private const val BODY_ID = 2
        private const val MARGIN = 16
        private const val TITLE_HEIGHT = 48
        private const val CONTENT_WIDTH = MemoMindWebBridge.DISPLAY_WIDTH - 2 * MARGIN
    }
}

/** Which glasses input starts an assistant voice question. */
object MemoMindAssistantTrigger {
    /** A long press of the primary button, reported by the Web Bridge plugin. */
    fun isVoiceQuestion(event: MemoMindEvent): Boolean =
        event is MemoMindEvent.Button && event.button == MemoMindButton.PRIMARY && event.action == MemoMindButtonAction.LONG

    /** The generic [InputEvent] for a button event, or null for releases and unknown input. */
    fun inputEvent(event: MemoMindEvent): InputEvent? {
        if (event !is MemoMindEvent.Button) return null
        val gesture = when (event.button) {
            MemoMindButton.PRIMARY -> when (event.action) {
                MemoMindButtonAction.SINGLE -> GestureType.SINGLE_TAP
                MemoMindButtonAction.DOUBLE -> GestureType.DOUBLE_TAP
                MemoMindButtonAction.LONG, MemoMindButtonAction.VERY_LONG -> GestureType.LONG_PRESS
                else -> return null
            }
            MemoMindButton.UP, MemoMindButton.PAGE_UP, MemoMindButton.SCROLL_UP -> GestureType.SWIPE_UP
            MemoMindButton.DOWN, MemoMindButton.PAGE_DOWN, MemoMindButton.SCROLL_DOWN -> GestureType.SWIPE_DOWN
            MemoMindButton.LEFT -> GestureType.SWIPE_LEFT
            MemoMindButton.RIGHT -> GestureType.SWIPE_RIGHT
            MemoMindButton.BACK, MemoMindButton.HOME -> GestureType.SINGLE_TAP
            else -> return null
        }
        val name = when (event.button) {
            MemoMindButton.BACK -> "back"
            MemoMindButton.HOME -> "home"
            else -> "primary"
        }
        return InputEvent.Button(name, gesture)
    }
}

/** What the platform owns behind a [MemoMindDisplayAdapter]: the link and its state. */
interface MemoMindLinkControl {
    val bridgeState: StateFlow<GlassesBridgeState>
    val selectedDevice: DeviceInfo?
    suspend fun connect(device: DeviceInfo)
    suspend fun disconnect()
}

/** MemoMind as a [GlassesDeviceAdapter] for the display bridge (plugins, notifications, runtimes). */
class MemoMindDisplayAdapter(
    private val session: MemoMindSession,
    private val hud: MemoMindHud,
    private val link: MemoMindLinkControl,
) : GlassesDeviceAdapter {
    override val display: DisplayRenderer get() = hud
    override val adapterId: String = ADAPTER_ID
    override val displayName: String = "MemoMind"
    override val capabilities: Set<GlassesCapability> = setOf(
        GlassesCapability.TEXT_DISPLAY,
        GlassesCapability.LINE_DISPLAY,
        GlassesCapability.CARD_DISPLAY,
        GlassesCapability.CLEAR_DISPLAY,
        GlassesCapability.NOTIFICATIONS,
        GlassesCapability.BATTERY_STATUS,
        GlassesCapability.BRIGHTNESS_CONTROL,
        GlassesCapability.BUTTON_INPUT,
        GlassesCapability.MICROPHONE_AUDIO,
        GlassesCapability.SPEAKER_AUDIO,
    )
    override val state: StateFlow<GlassesBridgeState> get() = link.bridgeState
    override val events: Flow<InputEvent> = session.events.mapNotNull(MemoMindAssistantTrigger::inputEvent)

    override suspend fun scan(): List<DeviceInfo> = listOfNotNull(link.selectedDevice)
    override suspend fun connect(device: DeviceInfo) = link.connect(device)
    override suspend fun disconnect() = link.disconnect()

    /** [level] is a percentage, as for the other display adapters; MemoMind has 11 steps. */
    override suspend fun setBrightness(level: Int) = whenConnected { session.setBrightness((level.coerceIn(0, 100) + 5) / 10) }

    override suspend fun requestBattery(): Result<Int> = whenConnected {
        session.refreshStatus().batteryPercent ?: throw BridgeError.ProtocolError("MemoMind did not report a battery level")
    }

    // Voice features use the glasses' HFP microphone route; the Opus capture is a separate API.
    override suspend fun startMic(): Result<Unit> =
        if (link.bridgeState.value == GlassesBridgeState.Connected) Result.success(Unit) else Result.failure(BridgeError.NotConnected())

    override suspend fun stopMic(): Result<Unit> = Result.success(Unit)

    private suspend fun <T> whenConnected(block: suspend () -> T): Result<T> {
        if (link.bridgeState.value != GlassesBridgeState.Connected) return Result.failure(BridgeError.NotConnected())
        return try {
            Result.success(block())
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            Result.failure(error)
        }
    }

    companion object {
        const val ADAPTER_ID = "memomind"
    }
}
