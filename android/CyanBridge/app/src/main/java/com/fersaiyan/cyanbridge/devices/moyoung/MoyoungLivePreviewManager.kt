package com.fersaiyan.cyanbridge.devices.moyoung

import android.content.Context
import com.fersaiyan.cyanbridge.media.rtsp.LibVlcLivePreviewManager

/** MoYoung's live preview on the shared LibVLC lifecycle ([MoyoungLiveConnection]). */
class MoyoungLivePreviewManager(context: Context) : LibVlcLivePreviewManager(
    context.applicationContext,
    MoyoungLiveConnection(context.applicationContext, MoyoungW620Manager.getInstance(context)),
    deviceName = "MoYoung",
    tag = "MoyoungLive",
    networkCachingMs = 300,
    fileCachingMs = 300,
    liveCachingMs = 300,
    lowLatency = true,
) {
    companion object {
        @Volatile private var dashboard: MoyoungLivePreviewManager? = null

        /** The preview the dashboard card shows; it outlives the main screen, like Mentra Live's. */
        fun forDashboard(context: Context): MoyoungLivePreviewManager =
            dashboard ?: synchronized(this) {
                dashboard ?: MoyoungLivePreviewManager(context.applicationContext).also { dashboard = it }
            }

        fun dashboardOrNull(): MoyoungLivePreviewManager? = dashboard
    }
}
