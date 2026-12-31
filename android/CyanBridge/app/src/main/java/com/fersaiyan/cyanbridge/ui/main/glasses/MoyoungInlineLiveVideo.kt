package com.fersaiyan.cyanbridge.ui.main.glasses

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.fersaiyan.cyanbridge.devices.moyoung.MoyoungLivePreviewManager
import com.fersaiyan.cyanbridge.devices.tunebuds.TuneBudsLiveVideoView
import com.fersaiyan.cyanbridge.shared.glasses.InlineLiveVideo

/** The MoYoung preview inside the dashboard's live preview section, in the stream's own orientation. */
internal object MoyoungInlineLiveVideo : InlineLiveVideo {
    @Composable
    override fun Content() {
        val preview = MoyoungLivePreviewManager.forDashboard(LocalContext.current)
        Column(modifier = Modifier.fillMaxWidth()) {
            Spacer(Modifier.height(8.dp))
            AndroidView(
                factory = { context -> TuneBudsLiveVideoView(context) },
                update = { view -> preview.attachVideoView(view) },
                onRelease = { view -> preview.detachVideoView(view) },
                modifier = Modifier.fillMaxWidth().aspectRatio(4f / 3f),
            )
        }
    }
}
