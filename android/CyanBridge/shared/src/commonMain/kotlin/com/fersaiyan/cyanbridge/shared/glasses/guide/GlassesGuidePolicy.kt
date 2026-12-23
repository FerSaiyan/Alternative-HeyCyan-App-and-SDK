package com.fersaiyan.cyanbridge.shared.glasses.guide

/** The control-layout id the glasses report in their capability reply, as the guide endpoint expects it. */
object GuideLayout {
    /** `0x09`, never `0x9`: always two lowercase hex digits. Null outside one byte. */
    fun format(id: Int?): String? {
        if (id == null || id !in 0..0xFF) return null
        return "0x" + id.toString(16).padStart(2, '0')
    }

    /**
     * Accepts `0x9`, `9`, `0x09`, `v0x9` (any case) and returns the two-digit form, or null when it is not
     * a one-byte hex id. A bare number is read as hex, like the server does.
     */
    fun normalize(raw: String?): String? {
        var text = raw?.trim()?.lowercase() ?: return null
        if (text.startsWith("v")) text = text.substring(1)
        if (text.startsWith("0x")) text = text.substring(2)
        if (text.isEmpty() || text.length > 2 || text.any { it !in HEX }) return null
        return format(text.toInt(16))
    }

    private const val HEX = "0123456789abcdef"
}

/** The guide is served in the app's languages; anything else falls back to English. */
object GuideLocale {
    val SUPPORTED = listOf("en", "de", "es", "fr", "it", "ko", "pt-BR", "ru", "zh-CN")

    /** Maps an app or system language tag (`pt_BR`, `zh-Hans-CN`, `de-AT`) to a supported guide locale. */
    fun of(tag: String?): String {
        val parts = tag?.trim()?.replace('_', '-')?.split('-')?.filter { it.isNotEmpty() }.orEmpty()
        val language = parts.firstOrNull()?.lowercase() ?: return DEFAULT
        return when (language) {
            "pt" -> "pt-BR"
            "zh" -> "zh-CN"
            else -> SUPPORTED.firstOrNull { it == language } ?: DEFAULT
        }
    }

    const val DEFAULT = "en"
}

/** What one guide request asks for. Equal keys share a cached reply. */
data class GuideRequestKey(
    val layout: String?,
    val hardware: String,
    val firmware: String,
    val locale: String,
) {
    /** Query parameters in the endpoint's order; missing values are left out. */
    fun queryParameters(): List<Pair<String, String>> = buildList {
        layout?.let { add("layout" to it) }
        if (hardware.isNotBlank()) add("hw" to hardware)
        if (firmware.isNotBlank()) add("fw" to firmware)
        add("locale" to locale)
    }

    companion object {
        /** Trims the BLE strings and caps them like the server does; [layoutId] is the raw capability byte. */
        fun of(layoutId: Int?, hardware: String?, firmware: String?, locale: String): GuideRequestKey =
            GuideRequestKey(
                layout = GuideLayout.format(layoutId),
                hardware = hardware.orEmpty().trim().take(MAX_VERSION_LENGTH),
                firmware = firmware.orEmpty().trim().take(MAX_VERSION_LENGTH),
                locale = GuideLocale.of(locale),
            )

        const val MAX_VERSION_LENGTH = 64
    }
}

/** What was stored with the cached guide. */
data class GuideCacheMeta(
    val key: GuideRequestKey,
    val etag: String?,
    /** Last time the server confirmed or replaced the cached guide. */
    val checkedAtMs: Long,
)

sealed interface GuideFetchDecision {
    /** The cached guide is current: no request. */
    data object UseCache : GuideFetchDecision

    /** Ask whether the cached guide changed (`If-None-Match`). */
    data class Revalidate(val etag: String?) : GuideFetchDecision

    /** Nothing usable cached for this request (first time, other firmware, other language). */
    data object Fetch : GuideFetchDecision
}

/** When to ask the server again: on a new request (firmware, layout or language changed) or weekly. */
object GuideCachePolicy {
    const val RECHECK_MS = 7L * 24L * 60L * 60L * 1000L

    fun decide(cached: GuideCacheMeta?, request: GuideRequestKey, nowMs: Long): GuideFetchDecision = when {
        cached == null || cached.key != request -> GuideFetchDecision.Fetch
        // A clock that moved back does not keep the cache fresh forever.
        nowMs < cached.checkedAtMs || nowMs - cached.checkedAtMs >= RECHECK_MS -> GuideFetchDecision.Revalidate(cached.etag)
        else -> GuideFetchDecision.UseCache
    }

    /**
     * The layout id comes from a reply that some connections miss. When this connection has none but the
     * same glasses build was cached with one, keep asking with the cached layout instead of starting over.
     */
    fun withKnownLayout(request: GuideRequestKey, cached: GuideCacheMeta?): GuideRequestKey {
        if (request.layout != null || cached == null) return request
        val same = cached.key.copy(layout = null) == request
        return if (same) request.copy(layout = cached.key.layout) else request
    }
}

/** One pass over the guide's missing loops: it ends early when their server does not answer. */
class GuideLoopPass {
    private var unanswered = 0

    /** After one download: true saved, false refused or unusable, null no answer. False ends the pass until tomorrow. */
    fun goOn(result: Boolean?): Boolean {
        unanswered = if (result == null) unanswered + 1 else 0
        return unanswered < MAX_UNANSWERED
    }

    companion object {
        const val MAX_UNANSWERED = 3
    }
}

/** The daily gestures the short tour shows, in this order. */
enum class EssentialGesture { PHOTO, TALK_TO_AI, VOLUME, PLAY_PAUSE }

object GuideEssentials {
    const val MAX_CARDS = 4

    /** Up to one gesture per [EssentialGesture], from the gestures in the guide's own order. */
    fun pick(guide: GlassesControlsGuide): List<GuideGesture> {
        val ordered = guide.orderedGestures()
        val picked = EssentialGesture.entries.mapNotNull { kind ->
            ordered.firstOrNull { classify(it) == kind }
                ?: if (kind == EssentialGesture.TALK_TO_AI) ordered.firstOrNull(::isPhoneAssistant) else null
        }
        return picked.distinctBy { it.id }.take(MAX_CARDS)
    }

    /** What a gesture does, from its action name, falling back to the words of its id. */
    fun classify(gesture: GuideGesture): EssentialGesture? {
        val action = words(gesture.action)
        val all = action + words(gesture.id)
        val source = if (action.isNotEmpty()) action else all
        return when {
            "volume" in source || "vol" in source -> EssentialGesture.VOLUME
            "play" in source || "pause" in source -> EssentialGesture.PLAY_PAUSE
            "ai" in source && ("photo" in source || "image" in source) -> null // AI photo question
            "ai" in source || "voice" in source && "ai" in all -> EssentialGesture.TALK_TO_AI
            "photo" in source && "stop" !in source -> EssentialGesture.PHOTO
            else -> null
        }
    }

    private fun isPhoneAssistant(gesture: GuideGesture): Boolean {
        val all = words(gesture.action) + words(gesture.id)
        return "assistant" in all
    }

    private fun words(text: String): Set<String> =
        text.lowercase().split('_', '-', ' ', '.').filter { it.isNotEmpty() }.toSet()
}

/** What the walkthrough offer should do right now. */
enum class WalkthroughDecision {
    /** Show the offer now. */
    OFFER,

    /** Not now; look again shortly (something else is on screen, or the glasses are busy). */
    WAIT,

    /** Not on this connection (already offered for these glasses, or no guide to show). */
    SKIP,
}

/** The facts the walkthrough offer depends on, gathered by the platform. */
data class WalkthroughSignals(
    val alreadyOffered: Boolean,
    val guideReady: Boolean,
    val onboardingCompleted: Boolean,
    val onboardingOnScreen: Boolean,
    /** The firmware update offer is deciding, showing, or installing; it goes first. */
    val firmwareOfferActive: Boolean,
    val otherPopupShowing: Boolean,
    val appInForeground: Boolean,
    val glassesBusy: Boolean,
)

/** "Learn your glasses' controls" is offered once per pair of glasses, after setup, one popup at a time. */
object WalkthroughPolicy {
    fun decide(signals: WalkthroughSignals): WalkthroughDecision = with(signals) {
        when {
            alreadyOffered -> WalkthroughDecision.SKIP
            !guideReady -> WalkthroughDecision.SKIP
            !onboardingCompleted || onboardingOnScreen -> WalkthroughDecision.WAIT
            firmwareOfferActive || otherPopupShowing || !appInForeground || glassesBusy -> WalkthroughDecision.WAIT
            else -> WalkthroughDecision.OFFER
        }
    }

    /** Preference key part for one pair of glasses (normalized MAC). */
    fun offerKey(mac: String): String =
        mac.trim().uppercase().replace(':', '_').replace(Regex("[^A-Z0-9_]"), "_")
}
