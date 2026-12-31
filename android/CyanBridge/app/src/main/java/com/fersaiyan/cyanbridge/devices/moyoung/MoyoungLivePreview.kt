package com.fersaiyan.cyanbridge.devices.moyoung

import android.content.Context
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView
import com.fersaiyan.cyanbridge.devices.tunebuds.TuneBudsLiveVideoView
import com.fersaiyan.cyanbridge.media.rtsp.GlassesLiveConnection
import com.fersaiyan.cyanbridge.media.rtsp.LibVlcLivePreviewManager
import com.fersaiyan.cyanbridge.shared.glasses.InlineLiveVideo
import com.fersaiyan.cyanbridge.ui.hasWifiP2pPermission
import kotlinx.coroutines.flow.first
import java.io.IOException

/**
 * The glasses' camera over their own Wi-Fi, in the shared player. Picture only.
 *
 * shortcut: no foreground service, so Android may end it in the background; add one like TuneBuds' if it does.
 */
internal fun moyoungLivePreview(context: Context, manager: MoyoungW620Manager) = LibVlcLivePreviewManager(
    context,
    object : GlassesLiveConnection {
        /** Set once the glasses are asked for their Wi-Fi: a refused start must not touch them. */
        private var asked = false

        override suspend fun open(onStatus: (String, String) -> Unit): String {
            // The dashboard checks these first; Gemini Live and Walking Aid come straight here.
            if (!hasWifiP2pPermission(context)) {
                throw IOException("Grant Nearby devices or Location permission before starting preview.")
            }
            if (manager.state.value.run { isVideoRecording || isAudioRecording }) {
                throw IOException("Stop the recording before starting live preview.")
            }
            onStatus("Connecting", "Asking the glasses for their Wi-Fi...")
            asked = true
            return manager.openLiveView(moyoungWifi(context))
        }

        override suspend fun close() {
            if (!asked) return
            asked = false
            manager.closeLiveView()
        }

        override suspend fun awaitFailure(): Throwable {
            manager.state.first { it.protocolState != "CONNECTED" }
            return IOException("The glasses disconnected")
        }
    },
    deviceName = "MoYoung", tag = "MoyoungLive",
    networkCachingMs = 300, fileCachingMs = 300, liveCachingMs = 300, lowLatency = true,
    // Upright as sent: the official app's player never rotates it.
    frameRotationDegrees = 0f,
)

/** The live picture inside the glasses screen; TuneBuds' view only keeps the stream's own orientation. */
internal data class MoyoungInlineLiveVideo(private val preview: LibVlcLivePreviewManager) : InlineLiveVideo {
    @Composable
    override fun Content() = AndroidView(
        factory = ::TuneBudsLiveVideoView,
        update = preview::attachVideoView,
        onRelease = preview::detachVideoView,
        modifier = Modifier.fillMaxWidth().aspectRatio(4f / 3f),
    )
}
