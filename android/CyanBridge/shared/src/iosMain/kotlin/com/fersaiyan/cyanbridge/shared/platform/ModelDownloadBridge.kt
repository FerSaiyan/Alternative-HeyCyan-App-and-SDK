package com.fersaiyan.cyanbridge.shared.platform

/**
 * Events of the Swift background download session ([ModelDownloadBridge]), always on the main thread.
 */
interface ModelDownloadListener {
    /**
     * A download is running ([expected] <= 0: size not known yet). [ModelDownloadBridge.attach] also sends one for each
     * download that is still running from an earlier launch, so the app can show it again.
     */
    fun onProgress(modelId: String, received: Long, expected: Long)

    /**
     * The download ended. [saved]: the whole file is at the `.part` path given to [ModelDownloadBridge.start] (moved
     * there before iOS deleted its temporary copy). [errorMessage] is empty unless the transfer failed. [interrupted]:
     * iOS stopped it (the app was closed from the app switcher, or the system cancelled it), so it can start again.
     */
    fun onFinished(modelId: String, httpStatus: Int, errorMessage: String, saved: Boolean, interrupted: Boolean)
}

/**
 * Model downloads in a background `URLSession`, implemented by the Swift host (ModelDownloadSession.swift). iOS keeps
 * them going while CyanBridge is suspended, and relaunches the app in the background when one ends. Kotlin
 * ([IosLocalModels]) still checks and installs the file. Without a registered bridge the app downloads in the
 * foreground as before.
 */
interface ModelDownloadBridge {
    /** Starts downloading [url] to [partPath]; [authorization] is the Authorization header value, or empty. */
    fun start(modelId: String, url: String, authorization: String, partPath: String): Boolean

    /** Cancels the download; [ModelDownloadListener.onFinished] follows. */
    fun cancel(modelId: String)

    /**
     * Sets the listener. Downloads still running from an earlier launch are reported at once through
     * [ModelDownloadListener.onProgress], and results that came while nobody listened through
     * [ModelDownloadListener.onFinished].
     */
    fun attach(listener: ModelDownloadListener)
}

object ModelDownloadRegistry {
    var bridge: ModelDownloadBridge? = null
}

/**
 * The CyanBridge status on the lock screen and in the Dynamic Island: a Live Activity (ActivityKit), the closest iOS
 * match for Android's ongoing glasses / model-download notification. Implemented by the Swift host
 * (StatusActivityController.swift); [IosStatusPresence] sends the texts in the app language.
 */
interface StatusActivityBridge {
    /**
     * Shows or updates the status, or ends it when [glassesConnected] and [downloading] are both false.
     * [downloadPercent] is 0-100, or -1 when not known.
     */
    fun update(
        glassesConnected: Boolean,
        glassesTitle: String,
        glassesDetail: String,
        downloading: Boolean,
        downloadText: String,
        downloadPercent: Int,
        /** Instead of [glassesTitle] once the status is old: iOS keeps it on the lock screen after it ended the app. */
        staleTitle: String,
    )
}

object StatusActivityRegistry {
    var bridge: StatusActivityBridge? = null
}
