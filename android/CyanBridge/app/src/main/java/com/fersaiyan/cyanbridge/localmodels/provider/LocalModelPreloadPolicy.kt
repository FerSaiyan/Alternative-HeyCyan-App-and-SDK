package com.fersaiyan.cyanbridge.localmodels.provider

import com.fersaiyan.cyanbridge.shared.glasses.GlassesAssistantMode
import com.fersaiyan.cyanbridge.shared.settings.AgentProviderType

/** Pure policy for deciding whether an AI-question session should wake the local model early. */
object LocalModelPreloadPolicy {
    /**
     * [loadDeferred]: free cloud questions chosen (weak-phone screen or Settings) and today's not used up (shared
     * FreeCloudLoadDeferral, owner 2026-12-08); false for every other user, whose preload is unchanged.
     */
    fun shouldPreload(
        assistantMode: GlassesAssistantMode,
        providerType: AgentProviderType,
        remoteOpenAiActive: Boolean,
        hasSelectedModel: Boolean,
        loadDeferred: Boolean = false,
    ): Boolean {
        return assistantMode == GlassesAssistantMode.CUSTOM_AI_PROVIDER &&
            providerType == AgentProviderType.LOCAL_AGENT &&
            !remoteOpenAiActive &&
            hasSelectedModel &&
            !loadDeferred
    }
}
