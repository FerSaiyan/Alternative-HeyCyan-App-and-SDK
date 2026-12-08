package com.fersaiyan.cyanbridge.shared.glasses.guide

import com.fersaiyan.cyanbridge.shared.json.optJsonArray
import com.fersaiyan.cyanbridge.shared.json.optJsonObject
import com.fersaiyan.cyanbridge.shared.json.optStringOrNull
import com.fersaiyan.cyanbridge.shared.json.parseJsonObject
import com.fersaiyan.cyanbridge.shared.json.toBooleanOrNull
import com.fersaiyan.cyanbridge.shared.json.toIntOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/*
 * The glasses controls guide served by `GET /api/glasses/guide`: which button or touch gesture does
 * what on the connected glasses, in the app's language. The server picks the control map from the
 * model, firmware and layout id; the app shows the captions, the spoken sentences and the loops.
 * Parsing is lenient: unknown fields are ignored and a missing part only drops that part.
 */

/** How the server matched the glasses to a control map. */
enum class GuideMatch(val wire: String) {
    EXACT("exact"),
    MODEL_NEAREST("model_nearest"),
    LAYOUT("layout"),
    FAMILY("family"),
    NONE("none"),

    /** A value this app version does not know; treated like a generic guide. */
    UNKNOWN(""),
    ;

    /** The guide was picked for these glasses (model, firmware or layout), not a generic one. */
    val isSpecific: Boolean get() = this == EXACT || this == MODEL_NEAREST || this == LAYOUT

    companion object {
        fun fromWire(value: String?): GuideMatch {
            val key = value?.trim()?.lowercase().orEmpty()
            if (key.isEmpty()) return NONE
            return entries.firstOrNull { it != UNKNOWN && it.wire == key } ?: UNKNOWN
        }
    }
}

/** Whether the map was checked on real glasses ([VERIFIED]) or derived ([INFERRED]). */
enum class GuideConfidence(val wire: String) {
    VERIFIED("verified"),
    INFERRED("inferred"),
    UNKNOWN(""),
    ;

    companion object {
        fun fromWire(value: String?): GuideConfidence {
            val key = value?.trim()?.lowercase().orEmpty()
            return entries.firstOrNull { it != UNKNOWN && it.wire == key } ?: UNKNOWN
        }
    }
}

/**
 * [CAPTIONED] loops have the caption drawn into the picture; with [TEXT_FREE] the app draws the
 * caption itself (it then follows the system font size).
 */
enum class GuideAssetVariant(val wire: String) {
    CAPTIONED("captioned"),
    TEXT_FREE("text_free"),
    ;

    companion object {
        /** Absent means the loops are captioned; an unknown value gets the caption drawn by the app. */
        fun fromWire(value: String?): GuideAssetVariant? {
            val key = value?.trim()?.lowercase()
            if (key.isNullOrEmpty()) return null
            return entries.firstOrNull { it.wire == key } ?: TEXT_FREE
        }
    }
}

data class GuideResolved(
    val layout: String?,
    val model: String?,
    val match: GuideMatch,
    val confidence: GuideConfidence,
)

/** A physical control: a button or the touch area, with where it is on the frame. */
data class GuideControl(val id: String, val label: String, val where: String)

/** One situation (normal use, music, a call…) and the gestures that apply in it, in display order. */
data class GuideMode(val id: String, val label: String, val gestureIds: List<String>)

data class GuideAssets(
    val mp4: String? = null,
    val webp: String? = null,
    val gif: String? = null,
    val still: String? = null,
)

data class GuideGesture(
    val id: String,
    val control: String,
    val gesture: String,
    val action: String,
    /** Short caption ("Take a photo"). */
    val caption: String,
    /** The gesture line ("Upper button: press once"). */
    val gestureLabel: String,
    /** One complete sentence for screen readers and "Read aloud". */
    val spoken: String,
    /** The touch-gesture id the glasses report in practice mode; null for buttons. */
    val practiceEvent: Int?,
    val assets: GuideAssets,
    /** Per gesture: `text_free` loops need the caption drawn by the app. Null for text-only cards. */
    val assetVariant: GuideAssetVariant? = null,
) {
    val hasAssets: Boolean get() = assets.mp4 != null || assets.still != null

    /** What a screen reader says for the row: the full sentence, else the caption and gesture line. */
    val accessibilityText: String
        get() = spoken.ifBlank { listOf(caption, gestureLabel).filter { it.isNotBlank() }.joinToString(". ") }
}

data class GlassesControlsGuide(
    val manifestVersion: String,
    val resolved: GuideResolved,
    val locale: String,
    val assetVariant: GuideAssetVariant,
    val controls: List<GuideControl>,
    /** Only modes with at least one known gesture, each listing only gestures present in [gestures]. */
    val modes: List<GuideMode>,
    val gestures: Map<String, GuideGesture>,
    val warnings: List<String>,
) {
    val hasGestures: Boolean get() = modes.any { it.gestureIds.isNotEmpty() }

    /**
     * The map was derived rather than checked on these glasses (`inferred`): the app says the guide may
     * differ slightly. Not said for the basics card of unknown glasses, which has its own wording.
     */
    val mayDiffer: Boolean
        get() = hasGestures && !isUnknownGlasses && resolved.confidence != GuideConfidence.VERIFIED

    /** The server does not know these glasses (`match: none`): only the text-only basics card. */
    val isUnknownGlasses: Boolean
        get() = resolved.match == GuideMatch.NONE || UNKNOWN_GLASSES_WARNING in warnings

    /** Worth a walkthrough: a real control map with at least one gesture. */
    val isWalkthroughReady: Boolean get() = hasGestures && !isUnknownGlasses

    /** The gesture's own variant; the guide-wide one only for older answers that set it once. */
    fun variantOf(gesture: GuideGesture): GuideAssetVariant = gesture.assetVariant ?: assetVariant

    /** Gestures in display order (modes first, each gesture once). */
    fun orderedGestures(): List<GuideGesture> =
        modes.flatMap { it.gestureIds }.distinct().mapNotNull { gestures[it] }

    companion object {
        const val UNKNOWN_GLASSES_WARNING = "unknown_glasses"
    }
}

/** Parses a guide reply body; null when it is not a usable guide (not JSON, `ok` false, no `resolved`). */
fun parseGlassesControlsGuide(body: String): GlassesControlsGuide? {
    val json = runCatching { parseJsonObject(body) }.getOrNull() ?: return null
    if (json["ok"].toBooleanOrNull() == false) return null
    val resolvedJson = json.optJsonObject("resolved") ?: return null
    val resolved = GuideResolved(
        layout = resolvedJson.text("layout")?.let(GuideLayout::normalize),
        model = resolvedJson.text("model"),
        match = GuideMatch.fromWire(resolvedJson.text("match")),
        confidence = GuideConfidence.fromWire(resolvedJson.text("confidence")),
    )
    val controls = json.optJsonArray("controls").objects().mapNotNull { item ->
        val id = item.text("id") ?: return@mapNotNull null
        GuideControl(id = id, label = item.text("label").orEmpty(), where = item.text("where").orEmpty())
    }
    val gestures = LinkedHashMap<String, GuideGesture>()
    json.optJsonObject("gestures")?.forEach { (id, value) ->
        val item = value as? JsonObject ?: return@forEach
        parseGesture(id.trim(), item)?.let { gestures[it.id] = it }
    }
    val modes = json.optJsonArray("modes").objects().mapNotNull { item ->
        val id = item.text("id") ?: return@mapNotNull null
        val ids = item.optJsonArray("gestures").strings().filter { it in gestures }.distinct()
        if (ids.isEmpty()) null else GuideMode(id = id, label = item.text("label").orEmpty(), gestureIds = ids)
    }
    return GlassesControlsGuide(
        manifestVersion = json.text("manifest_version").orEmpty(),
        resolved = resolved,
        locale = json.text("locale").orEmpty(),
        assetVariant = GuideAssetVariant.fromWire(json.text("asset_variant")) ?: GuideAssetVariant.CAPTIONED,
        controls = controls,
        modes = modes,
        gestures = gestures,
        warnings = json.optJsonArray("warnings").strings(),
    )
}

private fun parseGesture(id: String, item: JsonObject): GuideGesture? {
    if (id.isEmpty()) return null
    val caption = item.text("caption").orEmpty()
    val gestureLabel = item.text("gesture_label").orEmpty()
    val spoken = item.text("spoken").orEmpty()
    // Nothing to read or show: drop the gesture rather than print an empty row.
    if (caption.isBlank() && gestureLabel.isBlank() && spoken.isBlank()) return null
    val assets = item.optJsonObject("assets")
    return GuideGesture(
        id = id,
        control = item.text("control").orEmpty(),
        gesture = item.text("gesture").orEmpty(),
        action = item.text("action").orEmpty(),
        caption = caption,
        gestureLabel = gestureLabel,
        spoken = spoken,
        practiceEvent = item["practice_event"].toIntOrNull()?.takeIf { it in PRACTICE_EVENT_IDS },
        assets = GuideAssets(
            mp4 = assets?.text("mp4"),
            webp = assets?.text("webp"),
            gif = assets?.text("gif"),
            still = assets?.text("still"),
        ),
        assetVariant = GuideAssetVariant.fromWire(item.text("asset_variant")),
    )
}

/** Touch-gesture ids the glasses report in practice mode. */
val PRACTICE_EVENT_IDS = 1..8

/** A trimmed, non-empty string value; null for missing, JSON null, objects and arrays. */
private fun JsonObject.text(key: String): String? {
    val value = this[key] as? JsonPrimitive ?: return null
    if (value is JsonNull) return null
    return optStringOrNull(key)?.trim()?.takeIf { it.isNotEmpty() }
}

private fun JsonArray?.objects(): List<JsonObject> = this?.mapNotNull { it as? JsonObject }.orEmpty()

private fun JsonArray?.strings(): List<String> =
    this?.mapNotNull { (it as? JsonPrimitive)?.takeUnless { p -> p is JsonNull }?.content?.trim()?.takeIf(String::isNotEmpty) }
        .orEmpty()
