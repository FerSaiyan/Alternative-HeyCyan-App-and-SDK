package com.fersaiyan.cyanbridge.showcase

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import com.fersaiyan.cyanbridge.shared.glasses.GlassesDashboardAction
import com.fersaiyan.cyanbridge.shared.glasses.GlassesDashboardUiState
import com.fersaiyan.cyanbridge.shared.glasses.GlassesTransferUiState
import com.fersaiyan.cyanbridge.shared.glasses.LivePreviewUiState
import com.fersaiyan.cyanbridge.shared.glasses.LiveQualitySupport
import com.fersaiyan.cyanbridge.shared.glasses.LiveQualityUiState
import com.fersaiyan.cyanbridge.shared.glasses.WifiAdbDebugUiState
import com.fersaiyan.cyanbridge.shared.media.rtsp.LiveVideoProfile
import com.fersaiyan.cyanbridge.shared.navigation.AppDestination
import com.fersaiyan.cyanbridge.shared.ui.CyanBridgeNavShell
import com.fersaiyan.cyanbridge.shared.ui.glasses.GlassesDashboardScreen
import com.fersaiyan.cyanbridge.shared.ui.theme.CyanBridgeMaterialTheme
import kotlinx.coroutines.delay

/**
 * Debug-only showcase for states an emulator cannot reach without real glasses: the real
 * GlassesDashboardScreen fed sample state (connected HeyCyan glasses, then a Wi-Fi P2P media sync
 * that runs to completion). Used to record the ASCII-animation walkthrough video.
 *
 *   adb shell am start -n com.fersaiyan.cyanbridge/.showcase.AsciiShowcaseActivity --es mode sync
 * modes: connected (default), sync, disconnected, live-quality (HeyCyan stream quality card; extra
 * "support": supported, unsupported or unknown)
 */
class AsciiShowcaseActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val mode = intent.getStringExtra("mode") ?: "connected"
        setContent {
            CyanBridgeMaterialTheme {
                var progress by remember { mutableFloatStateOf(0f) }
                LaunchedEffect(mode) {
                    if (mode != "sync") return@LaunchedEffect
                    delay(2500)
                    val steps = 120
                    for (i in 1..steps) { progress = i / steps.toFloat(); delay(100) }
                }
                var quality by remember { mutableStateOf<LiveVideoProfile?>(LiveVideoProfile.STEADY) }
                val photos = (progress * 24).toInt()
                val videos = (progress * 4).toInt()
                val done = progress >= 1f
                val state = GlassesDashboardUiState(
                    connectionLabel = if (mode == "disconnected") "Disconnected" else "Connected",
                    deviceClassLabel = "HeyCyan",
                    batteryPercent = if (mode == "disconnected") null else 82,
                    showBattery = true,
                    storageLabel = if (mode == "disconnected") "--" else "3.1 GB free",
                    showStorage = true,
                    transfer = GlassesTransferUiState(
                        isVisible = mode == "sync",
                        flowLabel = "Wi-Fi P2P",
                        countsLabel = "Photos: $photos/24  Videos: $videos/4  Audio: 0/0",
                        detail = when {
                            done -> "Complete: 28 files saved to DCIM/CyanBridge"
                            progress == 0f -> "Connecting to the glasses' Wi-Fi Direct group…"
                            else -> "Receiving IMG_20261203_${(1000 + photos).toString().padStart(4, '0')}.jpg over Wi-Fi Direct"
                        },
                        progress = if (progress == 0f) null else progress,
                    ),
                    wifiAdbDebug = WifiAdbDebugUiState(isAvailable = mode == "connected" || mode == "sync"),
                    livePreview = if (mode == "live-quality") livePreview(quality) else LivePreviewUiState(),
                    showHeyCyanControls = mode == "live-quality",
                )
                // same shell as the app, so the bottom bar shows with the Glasses tab selected
                CyanBridgeNavShell(currentDestination = AppDestination.GLASSES, onNavigate = {}) {
                    GlassesDashboardScreen(state = state, onAction = { action ->
                        if (action is GlassesDashboardAction.SetLiveVideoQuality) quality = action.profile
                    })
                }
            }
        }
    }

    private fun livePreview(selected: LiveVideoProfile?): LivePreviewUiState {
        val support = LiveQualitySupport.valueOf((intent.getStringExtra("support") ?: "supported").uppercase())
        val active = (selected ?: LiveVideoProfile.SHARP).takeIf { support == LiveQualitySupport.SUPPORTED }
        return LivePreviewUiState(
            isAvailable = true,
            quality = LiveQualityUiState(selected, support, active, active?.let { it.bitrateBps / 1_000 - 12 }),
        )
    }
}
