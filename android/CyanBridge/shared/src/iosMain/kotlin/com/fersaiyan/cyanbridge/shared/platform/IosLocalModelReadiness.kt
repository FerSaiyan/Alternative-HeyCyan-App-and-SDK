package com.fersaiyan.cyanbridge.shared.platform

import com.fersaiyan.cyanbridge.localmodels.catalog.LocalModelCatalogRepository
import com.fersaiyan.cyanbridge.localmodels.residency.ResidencyEvent
import com.fersaiyan.cyanbridge.shared.localmodels.LocalModelReadiness
import com.fersaiyan.cyanbridge.shared.localmodels.LocalModelReadinessInputs
import com.fersaiyan.cyanbridge.shared.localmodels.ModelServicePhase
import com.fersaiyan.cyanbridge.shared.localmodels.ModelSetupOutcome
import com.fersaiyan.cyanbridge.shared.localmodels.ModelSetupPhase
import com.fersaiyan.cyanbridge.shared.localmodels.ModelSetupProgressHub
import com.fersaiyan.cyanbridge.shared.localmodels.ModelSetupSample
import com.fersaiyan.cyanbridge.shared.prefs.AppPrefs

/**
 * The shared [LocalModelReadiness] on iOS (Android: LocalModelReadinessMonitor over ModelDownloadForegroundService):
 * the download [IosLocalModels] runs (downloading, then the size/format/checksum check), its last failure, a download
 * the app was killed during, the installed selected model, and whether this iPhone can run a catalog model.
 *
 * iOS has no blocking preparation step: the LiteRT-LM GPU programs are compiled by the Google warm-up the first time
 * the model loads (a few seconds, once), so an installed model counts as prepared.
 */
internal object IosLocalModelReadiness {
    private const val TAG = "LocalModelReadiness"

    private var phase: ModelServicePhase = ModelServicePhase.Idle
    private var lastFailure: LocalModelReadiness.Failed? = null

    fun current(): LocalModelReadiness = LocalModelReadiness.resolve(inputs())

    fun inputs(): LocalModelReadinessInputs {
        val selected = IosLocalModels.selectedModelName?.takeIf { IosLocalModels.isActive }
        return LocalModelReadinessInputs(
            remoteBackend = IosRemoteModelSettings.isActive,
            selectedModelId = selected,
            selectedPrepared = true,
            service = phase,
            lastFailure = lastFailure,
            interruptedDownload = selected == null && phase == ModelServicePhase.Idle && IosLocalModels.hasInterruptedDownload,
            deviceSupported = selected != null || canRunAnyCatalogModel(IosDeviceCapability.ramGb),
        )
    }

    fun downloadStarted(modelId: String) {
        phase = ModelServicePhase.Downloading(modelId, percent = null)
        lastFailure = null
        strip(ModelSetupPhase.DOWNLOADING, modelId)
    }

    fun progress(modelId: String, percent: Int?, received: Long? = null, expected: Long? = null) {
        if (phase is ModelServicePhase.Downloading) phase = ModelServicePhase.Downloading(modelId, percent)
        strip(ModelSetupPhase.DOWNLOADING, modelId, received, expected?.takeIf { it > 0 })
    }

    fun verifying(modelId: String) {
        phase = ModelServicePhase.Verifying(modelId)
        strip(ModelSetupPhase.VERIFYING, modelId)
    }

    /** The glasses dashboard's model strip (shared ModelSetupProgressHub, as on Android). iOS has no preparation step. */
    private fun strip(
        stripPhase: ModelSetupPhase?,
        modelId: String,
        received: Long? = null,
        expected: Long? = null,
        outcome: ModelSetupOutcome? = null,
        retryable: Boolean = true,
    ) {
        ModelSetupProgressHub.publish(
            ModelSetupSample(
                phase = stripPhase,
                modelId = modelId,
                modelName = LocalModelCatalogRepository.findById(modelId)?.displayName ?: modelId,
                downloadedBytes = received,
                totalBytes = expected,
                outcome = outcome,
                retryable = retryable,
            ),
        )
    }

    /** iOS stopped the download (app closed from the app switcher): no failure to show, it restarts when the app opens. */
    fun downloadInterrupted(modelId: String) {
        phase = ModelServicePhase.Idle
        lastFailure = null
        strip(null, modelId, outcome = ModelSetupOutcome.CANCELLED)
        PlatformLogger.i(TAG, "Download of $modelId interrupted -> ${current()}")
    }

    /** The download ended: installed when [failure] is null, else failed ([retryable] unless the server refused it). */
    fun downloadFinished(modelId: String, failure: String?, retryable: Boolean = true) {
        phase = ModelServicePhase.Idle
        lastFailure = failure?.let { LocalModelReadiness.Failed(it, retryable) }
        strip(null, modelId, outcome = if (failure == null) ModelSetupOutcome.SUCCESS else ModelSetupOutcome.FAILED, retryable = retryable)
        PlatformLogger.i(TAG, "Download of $modelId ${if (failure == null) "installed" else "failed: $failure"} -> ${current()}")
        if (failure == null) modelInstalled()
    }

    /** A model is installed: the "no local model" dialog may show again if every model is deleted later (Android). */
    fun modelInstalled() {
        AppPrefs.Main.noLocalModelDialogShown.set(false)
        // iOS has no preparation step: an installed model is prepared, so Keep AI ready loads and primes it now when
        // glasses are connected or the app is in front (Android: ResidencyEvent.PreparationFinished).
        IosModelResidency.post(ResidencyEvent.PreparationFinished)
    }

    /**
     * Some catalog model fits this iPhone's RAM (free storage can change, so it does not count). Unknown RAM (0) counts
     * as enough, as on Android: never tell a user their phone can't run models on a bad reading.
     */
    internal fun canRunAnyCatalogModel(ramGb: Double): Boolean {
        if (ramGb <= 0.0) return true
        return LocalModelCatalogRepository.availableModels.any { entry ->
            entry.enabled && !entry.comingSoon && !entry.npuOnly && !entry.sourceUrl.isNullOrBlank() && ramGb >= entry.minRamGb
        }
    }
}
