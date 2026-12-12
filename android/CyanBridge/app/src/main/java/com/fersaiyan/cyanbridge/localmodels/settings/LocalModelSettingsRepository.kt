package com.fersaiyan.cyanbridge.localmodels.settings

import android.content.Context
import com.fersaiyan.cyanbridge.localmodels.catalog.LocalModelCatalogRepository
import com.fersaiyan.cyanbridge.localmodels.device.DeviceCapabilityService
import com.fersaiyan.cyanbridge.shared.prefs.AgentPrefs
import com.fersaiyan.cyanbridge.shared.prefs.AgentPrefs.LocalModelSettings
import com.fersaiyan.cyanbridge.shared.prefs.get
import com.fersaiyan.cyanbridge.shared.prefs.set
import org.json.JSONObject

object LocalModelSettingsRepository {
    fun getHuggingFaceToken(context: Context): String = LocalModelSettings.huggingFaceToken[context].trim()

    fun setHuggingFaceToken(context: Context, token: String) {
        LocalModelSettings.huggingFaceToken[context] = token.trim()
    }

    fun getForModel(context: Context, modelId: String): LocalGenerationSettings {
        val all = readAllSettings(context)
        val existing = all.optJSONObject(modelId)
        val entry = LocalModelCatalogRepository.findById(modelId)

        val profile = runCatching {
            LocalModelPerformanceProfile.valueOf(existing?.optString("profile").orEmpty())
        }.getOrElse { LocalGenerationSettings.recommendedProfileFor(entry) }

        val defaults = LocalGenerationSettings.defaultsFor(entry, profile, ramTier(context))
        if (existing == null) return defaults
        val explicitBackend = existing.optBoolean("compute_backend_explicit", false)

        return LocalGenerationSettings(
            profile = profile,
            temperature = existing.optDouble("temperature", defaults.temperature)
                .coerceIn(0.0, 2.0),
            topP = existing.optDouble("top_p", defaults.topP)
                .coerceIn(0.0, 1.0),
            topK = existing.optInt("top_k", defaults.topK)
                .coerceIn(0, 200),
            maxTokens = existing.optInt("max_tokens", defaults.maxTokens)
                .coerceIn(LocalGenerationSettings.MIN_MAX_TOKENS, LocalGenerationSettings.MAX_MAX_TOKENS),
            repetitionPenalty = existing.optDouble("repetition_penalty", defaults.repetitionPenalty)
                .coerceIn(0.8, 2.0),
            contextSize = existing.optInt("context_size", defaults.contextSize)
                .coerceIn(LocalGenerationSettings.MIN_CONTEXT_SIZE, LocalGenerationSettings.MAX_CONTEXT_SIZE),
            seed = existing.optInt("seed", defaults.seed),
            systemPromptOverride = LocalGenerationSettings.migrateDefaultSystemPrompt(
                existing.optString("system_prompt_override", defaults.systemPromptOverride),
            ),
            templateOverrideId = existing.optString("template_override", "").ifBlank { null },
            experimentalStructuredJson = existing.optBoolean(
                "experimental_structured_json",
                defaults.experimentalStructuredJson,
            ),
            computeBackend = if (defaults.modelRuntime == LocalModelRuntime.LITERT && entry?.npuOnly != true) {
                // LiteRT-LM: a backend the user picked stays; anything else follows today's default (CPU below 8 GB).
                LocalBackendDefaults.resolve(storedBackend(existing), explicitBackend, defaults.computeBackend)
            } else {
                storedBackend(existing)
                    ?: if (AgentPrefs.LocalModels.useGpu[context]) LocalComputeBackend.GPU else defaults.computeBackend
            },
            computeBackendExplicit = explicitBackend,
            cpuThreads = existing.optInt("cpu_threads", defaults.cpuThreads)
                .coerceIn(1, 16),
            gpuLayers = existing.optInt("gpu_layers", defaults.gpuLayers)
                .coerceIn(-1, 999),
            modelRuntime = runCatching {
                LocalModelRuntime.valueOf(existing.optString("model_runtime", defaults.modelRuntime.name))
            }.getOrElse { defaults.modelRuntime },
        )
    }

    /** The backend model [catalogId] (an installed id resolves the same way) starts on when the user has not picked one (by this phone's RAM tier). */
    fun defaultBackend(context: Context, catalogId: String?): LocalComputeBackend =
        LocalGenerationSettings.defaultsFor(catalogId?.let(LocalModelCatalogRepository::findById), ramGb = ramTier(context)).computeBackend

    fun saveForModel(context: Context, modelId: String, settings: LocalGenerationSettings) {
        val all = readAllSettings(context)
        all.put(
            modelId,
            JSONObject()
                .put("profile", settings.profile.name)
                .put("temperature", settings.temperature)
                .put("top_p", settings.topP)
                .put("top_k", settings.topK)
                .put("max_tokens", settings.maxTokens)
                .put("repetition_penalty", settings.repetitionPenalty)
                .put("context_size", settings.contextSize)
                .put("seed", settings.seed)
                .put("system_prompt_override", settings.systemPromptOverride)
                .put("template_override", settings.templateOverrideId.orEmpty())
                .put("experimental_structured_json", settings.experimentalStructuredJson)
                .put("compute_backend", settings.computeBackend.name)
                .put("compute_backend_explicit", settings.computeBackendExplicit)
                .put("cpu_threads", settings.cpuThreads)
                .put("gpu_layers", settings.gpuLayers)
                .put("model_runtime", settings.modelRuntime.name),
        )
        LocalModelSettings.settingsByModel[context] = all.toString()
        // An imported file switched to LiteRT: its audio input is probed now, on IO, not at its first question.
        if (settings.modelRuntime == LocalModelRuntime.LITERT && LocalModelCatalogRepository.findById(modelId) == null) {
            runCatching {
                com.fersaiyan.cyanbridge.localmodels.storage.LocalModelStorageRepository.listInstalled(context)
                    .firstOrNull { it.id == modelId }
                    ?.let { com.fersaiyan.cyanbridge.localmodels.engine.LiteRtMediaSupportCache.prefetch(context, it) }
            }
        }
    }

    fun clearForModel(context: Context, modelId: String) {
        val all = readAllSettings(context)
        all.remove(modelId)
        LocalModelSettings.settingsByModel[context] = all.toString()
    }

    private fun storedBackend(existing: JSONObject): LocalComputeBackend? = runCatching {
        when (val raw = existing.optString("compute_backend", "")) {
            "GPU_EXPERIMENTAL", "GPU" -> LocalComputeBackend.GPU
            "NPU_EXPERIMENTAL" -> LocalComputeBackend.NPU_EXPERIMENTAL
            "CPU" -> LocalComputeBackend.CPU
            else -> LocalComputeBackend.valueOf(raw)
        }
    }.getOrNull()

    /** The phone's RAM tier, as onboarding and the model list show it. */
    private fun ramTier(context: Context): Double = runCatching {
        DeviceCapabilityService.ramTierGb(context)
    }.getOrDefault(0.0)

    private fun readAllSettings(context: Context): JSONObject {
        val raw = LocalModelSettings.settingsByModel[context]
        return runCatching { JSONObject(raw) }.getOrDefault(JSONObject())
    }
}
