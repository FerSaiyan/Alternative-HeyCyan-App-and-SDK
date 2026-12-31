package com.fersaiyan.cyanbridge.shared.media.video

import com.fersaiyan.cyanbridge.shared.media.rtsp.H264AccessUnit
import kotlinx.coroutines.awaitCancellation

/**
 * How one glasses family starts and stops its live camera on a platform. The app plays the RTSP stream
 * [open] returns itself ([GlassesLiveVideoController]); the family only does its Bluetooth commands and the Wi-Fi join.
 * Everything here is called on the main thread.
 *
 * [com.fersaiyan.cyanbridge.shared.glasses.GlassesDevice.liveVideo] exposes it; null hides live video.
 */
interface GlassesLiveVideoSource {
    /**
     * Puts the glasses in live mode, joins their network and returns the stream once it can be opened. Every wait
     * inside has its own time limit. Fails with [LiveVideoException] for a message the user should read. The caller
     * always calls [close] afterwards, also when this failed or was cancelled.
     */
    suspend fun open(onStep: (LiveVideoStep) -> Unit = {}): LiveVideoEndpoint

    /**
     * Stops live mode on the glasses (which also ends their hotspot), then leaves their network. Safe to call when
     * [open] never finished, and more than once. Called with cancellation switched off: it must return by itself.
     */
    suspend fun close()

    /**
     * True when these glasses may let the phone choose the video for [user] ([LiveVideoRule]): they are asked before the
     * stream opens. Only HeyCyan has such a control.
     */
    fun asksVideoFor(user: LiveVideoUser): Boolean = false

    /** Vendor heartbeat over Bluetooth, called every [LiveVideoEndpoint.heartbeatIntervalMs] while the video runs. */
    suspend fun heartbeat() = Unit

    /** Returns when the glasses ended live mode or the link broke, so the video stops at once; else never returns. */
    suspend fun awaitFailure(): LiveVideoException = awaitCancellation()
}

/** What [GlassesLiveVideoSource.open] is doing, for the status line. */
enum class LiveVideoStep { STARTING_GLASSES, JOINING_WIFI, OPENING_STREAM }

/** [message] is shown to the user as is; [detail] only goes to the log. */
class LiveVideoException(
    message: String,
    val detail: String? = null,
    cause: Throwable? = null,
    val problem: LiveVideoProblem = LiveVideoProblem.GLASSES,
) : Exception(message, cause)

/**
 * A stream that is ready to be opened.
 *
 * @param urls the RTSP address, or several to try in order (for example the vendor's path, then older firmware's).
 * @param ssid the glasses' network, for the log only.
 */
data class LiveVideoEndpoint(
    val urls: List<String>,
    val profile: LiveVideoStreamProfile,
    val network: LiveVideoNetwork = LiveVideoNetwork.GLASSES_HOTSPOT,
    val ssid: String? = null,
    val heartbeatIntervalMs: Long? = null,
    /** The glasses send their video to the phone by themselves; [urls] is only for the log then. */
    val incoming: IncomingLiveVideo? = null,
) {
    init {
        require(urls.isNotEmpty()) { "A live video endpoint needs at least one URL" }
    }
}

/** Video the glasses publish to the phone. */
interface IncomingLiveVideo {
    /** Hands over the pictures as they come; fails when none came in time or they stopped. */
    suspend fun play(onPicture: (H264AccessUnit) -> Unit): Nothing
}

enum class LiveVideoNetwork {
    /** The phone joined the glasses' own Wi-Fi, which has no internet: anything online needs mobile data. */
    GLASSES_HOTSPOT,

    /** The glasses joined a network the phone runs or shares; the phone keeps its internet. */
    SHARED_NETWORK,
}

/** What differs between the families' RTSP servers and cameras. */
data class LiveVideoStreamProfile(
    /** Clockwise turn that makes the picture upright: 0, 90, 180 or 270. */
    val rotationDegrees: Int = 0,
    /** `Range` header of PLAY; null sends none. */
    val playRange: String? = null,
    /** Track addresses go under the stream path (`/h264/track0`) instead of being resolved like a web link. */
    val appendTrackControl: Boolean = false,
    /** No video for this long means the session is dead. */
    val stallTimeoutMs: Long = 15_000L,
) {
    companion object {
        /** EyeVue only plays with a zero-based range, and its camera is mounted sideways. */
        val EYEVUE = LiveVideoStreamProfile(rotationDegrees = 270, playRange = "npt=0.000-")
        val HEYCYAN = LiveVideoStreamProfile()
        val TUNEBUDS = LiveVideoStreamProfile(appendTrackControl = true)
        val MENTRA_LIVE = LiveVideoStreamProfile()
        val MOYOUNG = LiveVideoStreamProfile(appendTrackControl = true)
    }
}
