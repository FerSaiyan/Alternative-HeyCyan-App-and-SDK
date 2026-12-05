package com.fersaiyan.cyanbridge.localmodels.readiness

import android.content.Context
import android.util.Log
import com.fersaiyan.cyanbridge.localmodels.catalog.LocalModelCatalogRepository
import com.fersaiyan.cyanbridge.localmodels.device.DeviceCapabilityService
import com.fersaiyan.cyanbridge.localmodels.device.DeviceSnapshot
import com.fersaiyan.cyanbridge.localmodels.download.ModelDownloadForegroundService
import com.fersaiyan.cyanbridge.localmodels.remote.RemoteOpenAiPrefs
import com.fersaiyan.cyanbridge.localmodels.settings.LocalModelRuntime
import com.fersaiyan.cyanbridge.localmodels.settings.LocalModelSettingsRepository
import com.fersaiyan.cyanbridge.localmodels.storage.InstalledLocalModel
import com.fersaiyan.cyanbridge.localmodels.storage.LocalModelStorageRepository
import com.fersaiyan.cyanbridge.shared.localmodels.LocalModelReadiness
import com.fersaiyan.cyanbridge.shared.localmodels.LocalModelReadinessInputs
import com.fersaiyan.cyanbridge.shared.prefs.AgentPrefs.LocalModelRegistry
import com.fersaiyan.cyanbridge.shared.prefs.AppPrefs
import com.fersaiyan.cyanbridge.shared.prefs.get
import com.fersaiyan.cyanbridge.shared.prefs.set

/**
 * The shared [LocalModelReadiness] on Android: the download service's state flow
 * ([ModelDownloadForegroundService.state]), the installed models and their `prepared_<model id>` markers, a partial
 * download left by a killed app, and whether this phone can run a catalog model. Read when a question starts
 * (AssistantTestReadiness), so it costs a few preference reads and a directory listing.
 */
object LocalModelReadinessMonitor {
    private const val TAG = "LocalModelReadiness"

    fun current(context: Context): LocalModelReadiness = LocalModelReadiness.resolve(inputs(context))

    fun inputs(context: Context): LocalModelReadinessInputs {
        val service = ModelDownloadForegroundService.state.value
        val selected = LocalModelStorageRepository.resolveSelectedModel(context)
        val failure = service.lastResult?.takeIf { !it.success }
        return LocalModelReadinessInputs(
            remoteBackend = RemoteOpenAiPrefs.isActive(context),
            selectedModelId = selected?.id,
            selectedPrepared = selected != null &&
                (!needsPreparation(context, selected) || preparedVersion(context, selected.id) != null),
            service = service.servicePhase,
            lastFailure = failure?.let { LocalModelReadiness.Failed(it.error ?: "failed", it.retryable) },
            interruptedDownload = selected == null &&
                service.phase == ModelDownloadForegroundService.Companion.Phase.IDLE &&
                hasPartialDownload(context),
            deviceSupported = selected != null || canRunAnyCatalogModel(DeviceCapabilityService.snapshot(context)),
        )
    }

    /** Only LiteRT models are prepared ahead (llama.cpp loads fast and keeps no compiled cache). */
    fun needsPreparation(context: Context, model: InstalledLocalModel): Boolean =
        LocalModelSettingsRepository.getForModel(context, model.id).modelRuntime == LocalModelRuntime.LITERT

    fun preparedVersion(context: Context, modelId: String): Long? = LocalModelRegistry.preparedVersion[modelId][context]

    /** The model's preparation ended (done, skipped or failed) on this app version: questions never wait for it again. */
    fun markPrepared(context: Context, modelId: String) {
        LocalModelRegistry.preparedVersion[modelId][context] = appVersionCode(context)
    }

    /**
     * The app came to the front (the glasses screen): restarts the onboarding model's download after the app was
     * killed during it, prepares a model whose first preparation never ended, and refreshes the preparation after an
     * app update (the GPU program cache is per app version, LiteRtGpu.cacheDir). The refresh runs in the background
     * and questions don't wait for it: the model was prepared before.
     */
    fun onAppOpened(context: Context) {
        runCatching { resumeOrPrepare(context) }.onFailure { Log.w(TAG, "Start-up model check failed", it) }
    }

    private fun resumeOrPrepare(context: Context) {
        if (ModelDownloadForegroundService.state.value.phase != ModelDownloadForegroundService.Companion.Phase.IDLE) return
        if (RemoteOpenAiPrefs.isActive(context)) return
        val selected = LocalModelStorageRepository.resolveSelectedModel(context)
        if (selected == null) {
            resumeInterruptedDownload(context)
            return
        }
        if (!needsPreparation(context, selected)) return
        val prepared = preparedVersion(context, selected.id)
        if (prepared == appVersionCode(context)) return
        Log.i(TAG, "Preparing ${selected.id} (last prepared on version $prepared)")
        ModelDownloadForegroundService.startPreparation(context, selected.id)
    }

    private fun resumeInterruptedDownload(context: Context) {
        if (!hasPartialDownload(context)) return
        val modelId = AppPrefs.Main.onboardingModelId[context]
        val entry = LocalModelCatalogRepository.findById(modelId)
        if (entry == null) {
            // Downloads always start over, so the partial file is only taking space (often gigabytes).
            Log.i(TAG, "Deleting a partial download: no onboarding model to resume ($modelId)")
            LocalModelStorageRepository.tempDir(context).listFiles()
                ?.filter { it.isFile && it.name.endsWith(".part") }
                ?.forEach { it.delete() }
            return
        }
        Log.i(TAG, "Restarting the interrupted download of ${entry.id}")
        ModelDownloadForegroundService.startDownload(
            context = context,
            modelId = entry.id,
            hfToken = LocalModelSettingsRepository.getHuggingFaceToken(context).ifBlank { null },
        )
    }

    /**
     * 2.6.0 upgrade (LocalFirstMigration): models installed before the markers existed were prepared or used on an
     * older version. Marking them with version 0 makes the next app open refresh them in the background instead of
     * holding questions back as for a first preparation.
     */
    fun markInstalledModelsAsPreparedBefore(context: Context) {
        LocalModelStorageRepository.listInstalled(context).forEach { model ->
            if (preparedVersion(context, model.id) == null) LocalModelRegistry.preparedVersion[model.id][context] = 0L
        }
    }

    /** A `.part` file without a running download: the app was killed while downloading (a failed one is deleted). */
    private fun hasPartialDownload(context: Context): Boolean =
        LocalModelStorageRepository.tempDir(context).listFiles()?.any { it.isFile && it.name.endsWith(".part") } == true

    /**
     * Some catalog model fits this phone's RAM and CPU (free storage can change, so it does not count). Unknown RAM
     * (0) counts as enough: never tell a user their phone can't run models on a bad reading.
     */
    internal fun canRunAnyCatalogModel(snapshot: DeviceSnapshot): Boolean {
        if (snapshot.supportedAbis.none { it == "arm64-v8a" || it == "x86_64" }) return false
        if (snapshot.totalRamBytes <= 0L) return true
        val ramGb = DeviceCapabilityService.totalRamGb(snapshot.totalRamBytes)
        return LocalModelCatalogRepository.availableModels.any { entry ->
            entry.enabled && !entry.comingSoon && !entry.sourceUrl.isNullOrBlank() && ramGb >= entry.minRamGb
        }
    }

    @Suppress("DEPRECATION") // the flags overload is API 33+; minSdk is 28
    private fun appVersionCode(context: Context): Long =
        runCatching { context.packageManager.getPackageInfo(context.packageName, 0).longVersionCode }.getOrDefault(0L)
}
