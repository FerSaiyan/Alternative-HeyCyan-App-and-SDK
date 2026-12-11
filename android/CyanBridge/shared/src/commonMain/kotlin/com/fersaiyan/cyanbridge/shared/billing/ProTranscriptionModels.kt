package com.fersaiyan.cyanbridge.shared.billing

import com.fersaiyan.cyanbridge.shared.json.optJsonArray
import com.fersaiyan.cyanbridge.shared.json.optJsonObject
import com.fersaiyan.cyanbridge.shared.json.optString
import com.fersaiyan.cyanbridge.shared.json.toBooleanOrNull
import com.fersaiyan.cyanbridge.shared.json.toIntOrNull
import com.fersaiyan.cyanbridge.shared.platform.PlatformPreferences
import com.fersaiyan.cyanbridge.shared.prefs.ProPrefs
import com.fersaiyan.cyanbridge.shared.prefs.get
import com.fersaiyan.cyanbridge.shared.prefs.set
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

/** One speech-to-text model of the Pro relay (`transcription_models` of /models). */
@Serializable
data class ProTranscriptionModel(
    val id: String,
    val label: String,
    @SerialName("quota_multiplier") val quotaMultiplier: Int,
    @SerialName("is_default") val isDefault: Boolean = false,
)

/**
 * The speech-to-text model of the plugins that hear speech on Pro (owner 2026-12-11): Hands-Free Translator, Live
 * Caption Relay and meeting notes send their audio to POST /api/pro/transcribe with this `model`. Gemini by default;
 * Parakeet is faster and costs less quota, but has no Chinese, Japanese or Korean (the relay then serves Gemini). One
 * choice for all three plugins, in ProPrefs.Ai so Android and iOS share it.
 */
object ProTranscriptionModels {
    const val GEMINI = "google/gemini-3.5-transcribe"
    const val PARAKEET = "nvidia/parakeet-tdt-0.6b-v3"

    /** What servers without `transcription_models` serve (older servers ignore `model` and use Gemini). */
    val BUILT_IN = listOf(
        ProTranscriptionModel(GEMINI, "Gemini", quotaMultiplier = 16, isDefault = true),
        ProTranscriptionModel(PARAKEET, "Parakeet", quotaMultiplier = 3),
    )

    /** Parakeet v3's 25 European languages leave these out (as on the phone, PluginSpeechMode). */
    private val NO_PARAKEET = setOf("zh", "ja", "ko")

    private val json = Json { ignoreUnknownKeys = true }
    private val listSerializer = ListSerializer(ProTranscriptionModel.serializer())

    /** `transcription_models` of a /models reply; empty when the server has none. */
    fun parse(payload: JsonObject): List<ProTranscriptionModel> {
        val array = payload.optJsonArray("transcription_models")
            ?: payload.optJsonObject("result")?.optJsonArray("transcription_models")
            ?: return emptyList()
        val out = linkedMapOf<String, ProTranscriptionModel>()
        array.forEach { element ->
            val item = element as? JsonObject ?: return@forEach
            val id = item.optString("id").trim()
            if (id.isEmpty() || out.containsKey(id.lowercase())) return@forEach
            val multiplier = item["quota_multiplier"].toIntOrNull() ?: return@forEach
            if (multiplier < 1) return@forEach
            out[id.lowercase()] = ProTranscriptionModel(
                id = id,
                label = item.optString("label").trim().ifBlank { id },
                quotaMultiplier = multiplier,
                isDefault = item["is_default"].toBooleanOrNull() ?: false,
            )
        }
        return out.values.toList()
    }

    fun encode(models: List<ProTranscriptionModel>): String = json.encodeToString(listSerializer, models)

    /** The stored list, or [BUILT_IN] when none was fetched (or it cannot be read). */
    fun decode(stored: String?): List<ProTranscriptionModel> =
        stored?.let { runCatching { json.decodeFromString(listSerializer, it) }.getOrNull() }?.takeIf { it.isNotEmpty() } ?: BUILT_IN

    /** The models offered; [store] is ProPrefs.Ai's file. */
    fun offered(store: PlatformPreferences): List<ProTranscriptionModel> = decode(store[ProPrefs.Ai.transcriptionModelsJson])

    /** Keeps the server's list (an empty one, from an older server, keeps what was there). */
    fun save(store: PlatformPreferences, models: List<ProTranscriptionModel>) {
        if (models.isNotEmpty()) store[ProPrefs.Ai.transcriptionModelsJson] = encode(models)
    }

    /** The chosen model id: the stored one when offered, else the default. */
    fun selected(store: PlatformPreferences): String = resolve(store[ProPrefs.Ai.transcriptionModel], offered(store))

    fun select(store: PlatformPreferences, id: String) {
        store[ProPrefs.Ai.transcriptionModel] = id
    }

    fun resolve(stored: String?, models: List<ProTranscriptionModel>): String {
        val wanted = stored?.trim().orEmpty()
        models.firstOrNull { it.id.equals(wanted, ignoreCase = true) }?.let { return it.id }
        return (models.firstOrNull { it.isDefault } ?: models.firstOrNull())?.id ?: GEMINI
    }

    fun isParakeet(id: String?): Boolean = id?.contains("parakeet", ignoreCase = true) == true

    /**
     * The model to ask for speech in [language] (null = auto-detect): Parakeet has no Chinese, Japanese or Korean, so
     * those go to the default model at once instead of the relay's fallback.
     */
    fun forLanguage(id: String, language: String?, models: List<ProTranscriptionModel> = BUILT_IN): String {
        val lang = language?.substringBefore('-')?.substringBefore('_')?.lowercase()
        if (!isParakeet(id) || lang !in NO_PARAKEET) return id
        return (models.firstOrNull { it.isDefault && !isParakeet(it.id) } ?: models.firstOrNull { !isParakeet(it.id) })?.id ?: GEMINI
    }

    /** The label of [id] ("Gemini"), for engine names. */
    fun label(id: String, models: List<ProTranscriptionModel> = BUILT_IN): String =
        models.firstOrNull { it.id.equals(id, ignoreCase = true) }?.label
            ?: BUILT_IN.firstOrNull { it.id.equals(id, ignoreCase = true) }?.label
            ?: if (isParakeet(id)) "Parakeet" else "Gemini"
}
