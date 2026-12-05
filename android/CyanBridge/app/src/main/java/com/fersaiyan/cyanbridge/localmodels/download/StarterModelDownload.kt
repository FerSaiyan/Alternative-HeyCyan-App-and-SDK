package com.fersaiyan.cyanbridge.localmodels.download

import android.content.Context
import android.widget.Toast
import com.fersaiyan.cyanbridge.agent.LocalAgentPrefs
import com.fersaiyan.cyanbridge.ai.router.AiProviderPrefs
import com.fersaiyan.cyanbridge.ai.router.AiProviderType
import com.fersaiyan.cyanbridge.localmodels.catalog.LocalModelCatalogEntry
import com.fersaiyan.cyanbridge.localmodels.catalog.LocalModelCatalogRepository
import com.fersaiyan.cyanbridge.localmodels.device.DeviceCapabilityService
import com.fersaiyan.cyanbridge.localmodels.settings.LocalModelSettingsRepository
import com.fersaiyan.cyanbridge.localmodels.storage.LocalModelStorageRepository
import com.fersaiyan.cyanbridge.shared.settings.AgentProviderType

/**
 * Downloads a starter model the way onboarding does: questions use Local Models, and the download runs in
 * [ModelDownloadForegroundService] (its notification shows the progress). Also the "Download recommended model" choice
 * of the "no local model downloaded" dialog (ui/main/LiveVoiceTipController).
 */
object StarterModelDownload {
    /** The starter onboarding recommends for this phone's RAM, or null (unknown RAM, or none fits). */
    fun recommended(context: Context): LocalModelCatalogEntry? =
        LocalModelCatalogRepository.recommendedStarterForRam(
            DeviceCapabilityService.totalRamGb(DeviceCapabilityService.snapshot(context).totalRamBytes),
        )

    /** Starts [entry]'s download, or selects it when installed; false (with a toast) when this phone can't take it. */
    fun start(context: Context, entry: LocalModelCatalogEntry): Boolean {
        val assessment = DeviceCapabilityService.assess(
            snapshot = DeviceCapabilityService.snapshot(context),
            entry = entry,
            requireDownloadHeadroom = true,
        )
        if (!assessment.supported) {
            Toast.makeText(context, assessment.blockers.joinToString("\n"), Toast.LENGTH_LONG).show()
            return false
        }
        LocalAgentPrefs.setProviderType(context, AgentProviderType.LOCAL_AGENT)
        AiProviderPrefs.setProvider(context, AiProviderType.LOCAL_MODELS)
        LocalModelSettingsRepository.saveForModel(context, entry.id, LocalModelSettingsRepository.getForModel(context, entry.id))

        val installed = LocalModelStorageRepository.findByCatalogId(context, entry.id)
        if (installed != null) {
            LocalModelStorageRepository.setSelectedModelId(context, installed.id)
            return true
        }
        if (ModelDownloadForegroundService.isDownloading && ModelDownloadForegroundService.downloadingModelId == entry.id) {
            return true
        }
        ModelDownloadForegroundService.startDownload(
            context = context,
            modelId = entry.id,
            hfToken = LocalModelSettingsRepository.getHuggingFaceToken(context),
        )
        return true
    }
}
