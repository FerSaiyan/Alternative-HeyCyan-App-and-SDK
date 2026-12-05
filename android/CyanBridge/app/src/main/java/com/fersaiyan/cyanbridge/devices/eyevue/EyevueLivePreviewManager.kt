package com.fersaiyan.cyanbridge.devices.eyevue

import android.content.Context
import com.fersaiyan.cyanbridge.media.rtsp.LibVlcLivePreviewManager

/** Vendor EyeVue transport and player defaults, including the rotated inline view. */
class EyevueLivePreviewManager internal constructor(context: Context, connection: EyevueLiveConnection) :
    LibVlcLivePreviewManager(
        context, connection, deviceName = "Eyevue", tag = "EyevueLive",
        // The default 1 s network cache was most of the visible delay; 200 ms is enough on Wi-Fi Direct.
        networkCachingMs = 200, fileCachingMs = 200, lowLatency = true,
    ) {
    constructor(context: Context, eyevueManager: EyevueManager) :
        this(context, EyevueGlassesLiveConnection(context, eyevueManager))
}
