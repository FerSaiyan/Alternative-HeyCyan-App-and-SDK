package com.fersaiyan.cyanbridge.shared.media.rtsp

import com.fersaiyan.cyanbridge.shared.media.video.LiveVideoUser

/**
 * Size, frame rate and bitrate of a glasses live stream, for HeyCyan camera firmware that lets the phone choose them
 * (RTSP GET_PARAMETER / SET_PARAMETER, `cb-livectl`). Stock firmware ignores the request.
 */
data class LiveVideoProfile(
    val width: Int,
    val height: Int,
    val fps: Int,
    val bitrateBps: Int,
    /** Frames between keyframes; about one second, so a lost frame heals quickly. */
    val keyframeInterval: Int = fps.coerceAtLeast(4),
) {
    /** The glasses refuse a profile whose encoder buffer would outgrow the stock one. */
    val isAccepted: Boolean
        get() = fps in 1..30 && bitrateBps in 100_000..MAX_BITRATE_BPS && keyframeInterval in 1..300 &&
            width in 192..1600 && width % 64 == 0 && width * 3 == height * 4 &&
            bitrateBps / 8 / fps * 15 + bitrateBps / 2 <= MAX_BUFFER_BYTES

    /** The same picture, whatever the keyframe spacing. */
    fun sameStreamAs(other: LiveVideoProfile?): Boolean =
        other != null && copy(keyframeInterval = 1) == other.copy(keyframeInterval = 1)

    /** Another size, rate or bitrate, lowered to the highest bitrate step the glasses accept at that frame rate. */
    fun with(size: Pair<Int, Int> = width to height, fps: Int = this.fps, bitrateBps: Int = this.bitrateBps): LiveVideoProfile {
        val wanted = LiveVideoProfile(size.first, size.second, fps, bitrateBps)
        if (wanted.isAccepted) return wanted
        return BITRATES_BPS.filter { it <= bitrateBps }.map { wanted.copy(bitrateBps = it) }.lastOrNull { it.isAccepted }
            ?: wanted.copy(bitrateBps = BITRATES_BPS.first())
    }

    fun encode(): String = "${width}x$height@$fps/$bitrateBps"

    companion object {
        const val MAX_BITRATE_BPS = 1_500_000
        private const val MAX_BUFFER_BYTES = 843_750

        /** The sizes the glasses' AI pictures have at the levels Quick, Smooth, Fine, Clearer and Detailed, then the stock video. */
        val SIZES = listOf(320 to 240, 384 to 288, 512 to 384, 640 to 480, 960 to 720, 1600 to 1200)
        val FRAME_RATES = listOf(2, 5, 10, 15, 20, 30)
        val BITRATES_BPS = listOf(150_000, 300_000, 500_000, 700_000, 1_000_000, 1_500_000)

        /** Least Wi-Fi traffic that still follows a conversation. */
        val STEADY = LiveVideoProfile(640, 480, fps = 5, bitrateBps = 300_000)
        val BALANCED = LiveVideoProfile(640, 480, fps = 10, bitrateBps = 500_000)
        val SHARP = LiveVideoProfile(960, 720, fps = 15, bitrateBps = 700_000)

        /**
         * Walking Aid looks at 640x480 frames and 10 a second are enough; below about 800 kbit/s it reads fewer bus
         * signs than from the stock stream (203 signs in real street video, 2026-12-22: 45 at 500 kbit/s, 63 at 800).
         */
        val WALKING_AID = LiveVideoProfile(640, 480, fps = 10, bitrateBps = 800_000)
        /** Gemini looks at single pictures; the rest of the radio is for its voice. */
        val GEMINI_LIVE = LiveVideoProfile(640, 480, fps = 15, bitrateBps = 300_000)

        private val encoded = Regex("""(\d{1,5})x(\d{1,5})@(\d{1,3})/(\d{1,8})""")

        fun decode(text: String?): LiveVideoProfile? {
            val (w, h, fps, bitrate) = text?.let(encoded::matchEntire)?.destructured ?: return null
            return LiveVideoProfile(w.toInt(), h.toInt(), fps.toInt(), bitrate.toInt()).takeIf { it.isAccepted }
        }
    }
}

/**
 * Which HeyCyan streams get a video profile of their own. CyanBridge's camera firmware lets the phone choose the video;
 * every other camera firmware streams as it always did.
 */
object LiveVideoRule {
    /** What [user] needs; null: the glasses' own video. */
    fun profileFor(user: LiveVideoUser): LiveVideoProfile? = when (user) {
        LiveVideoUser.PREVIEW -> null
        LiveVideoUser.GEMINI_LIVE -> LiveVideoProfile.GEMINI_LIVE
        LiveVideoUser.WALKING_AID -> LiveVideoProfile.WALKING_AID
    }

    /** CyanBridge numbers its camera versions 91 to 99 in the last place, e.g. `WIFIAM01G1_1.00.91_2612231200`. */
    fun isCyanBridgeCamera(version: String): Boolean = cyanBridgeVersion.matches(version.trim())

    /** One stream serves everyone: Walking Aid needs the most detail, and a preview takes what the others chose. */
    fun leadingUser(users: Set<LiveVideoUser>): LiveVideoUser? =
        listOf(LiveVideoUser.WALKING_AID, LiveVideoUser.GEMINI_LIVE, LiveVideoUser.PREVIEW).firstOrNull { it in users }

    /**
     * Whether the glasses are asked for their live video control before the stream opens; only their answer decides
     * what is set. [cameraVersion] null or blank: not known yet, so they are asked. Debug builds always ask.
     */
    fun asksGlasses(user: LiveVideoUser, cameraVersion: String?, debugBuild: Boolean): Boolean =
        debugBuild || profileFor(user) != null && (cameraVersion.isNullOrBlank() || isCyanBridgeCamera(cameraVersion))

    private val cyanBridgeVersion = Regex("""[A-Za-z0-9]+_\d+\.\d+\.9[1-9](_.*)?""")
}

/** The text bodies of the glasses' live video control. */
object LiveVideoControl {
    const val CONTENT_TYPE = "text/parameters"

    fun requestBody(profile: LiveVideoProfile): ByteArray = rtspAsciiBytes(
        listOf(
            "fps: ${profile.fps}",
            "bitrate: ${profile.bitrateBps}",
            "gop: ${profile.keyframeInterval}",
            "resolution: ${profile.width}x${profile.height}",
        ).joinToString("\r\n", postfix = "\r\n"),
    )

    /** What the glasses stream now, or null when they have no live video control (stock firmware). */
    fun parseProfile(body: ByteArray): LiveVideoProfile? {
        val values = rtspAsciiString(body).lineSequence().filter { ':' in it }
            .associate { it.substringBefore(':').trim().lowercase() to it.substringAfter(':').trim() }
        if (values["cb-livectl"] != "1") return null
        val size = values["resolution"]?.split('x')?.mapNotNull(String::toIntOrNull)?.takeIf { it.size == 2 } ?: return null
        return LiveVideoProfile(
            width = size[0],
            height = size[1],
            fps = values["fps"]?.toIntOrNull() ?: return null,
            bitrateBps = values["bitrate"]?.toIntOrNull() ?: return null,
            keyframeInterval = values["gop"]?.toIntOrNull() ?: return null,
        )
    }
}
