package com.fersaiyan.cyanbridge.localmodels.readiness

import android.content.Context
import android.util.Log
import com.fersaiyan.cyanbridge.localmodels.catalog.LocalModelCatalogRepository
import com.fersaiyan.cyanbridge.localmodels.device.DeviceCapabilityService
import com.fersaiyan.cyanbridge.localmodels.device.DeviceSnapshot
import com.fersaiyan.cyanbridge.localmodels.download.ModelDownloadForegroundService
import com.fersaiyan.cyanbridge.BuildConfig
import com.fersaiyan.cyanbridge.localmodels.device.ModelLoadStorage
import com.fersaiyan.cyanbridge.localmodels.engine.GpuWeightCache
import com.fersaiyan.cyanbridge.localmodels.engine.LiteRtCacheFiles
import com.fersaiyan.cyanbridge.localmodels.engine.LiteRtMediaSupportCache
import com.fersaiyan.cyanbridge.localmodels.engine.LiteRtNpuSupport
import com.fersaiyan.cyanbridge.localmodels.engine.LocalVision
import com.fersaiyan.cyanbridge.localmodels.remote.RemoteOpenAiPrefs
import com.fersaiyan.cyanbridge.localmodels.session.LocalChatSessionManager
import com.fersaiyan.cyanbridge.localmodels.settings.LocalComputeBackend
import com.fersaiyan.cyanbridge.localmodels.settings.LocalMtpSettingsRepository
import com.fersaiyan.cyanbridge.shared.prefs.AssistantPrefs.QuestionRouting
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
        // Question routing on the main thread reads media support from this cache only (filled on IO).
        runCatching { LocalModelStorageRepository.listInstalled(context).forEach { LiteRtMediaSupportCache.prefetch(context, it) } }
        // A preparation that died with the last process counts before deciding whether to prepare again.
        runCatching { LocalModelStorageRepository.listInstalled(context).forEach { PreparationDeathGuard.checkAfterRestart(context, it) } }
            .onFailure { Log.w(TAG, "Interrupted-preparation check failed", it) }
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
        prepareInBackgroundIfNeeded(context, selected, "app opened")
    }

    /**
     * What a load of [model] would use now (LocalChatSessionManager.effectiveSettings, the MTP mode, the GPU MTP and
     * Adreno weight-cache settings, hybrid vision, the runtime build): the caches the preparation wrote are the ones
     * questions read only while this is unchanged.
     */
    fun fingerprint(context: Context, model: InstalledLocalModel): PreparationFingerprint {
        val settings = LocalChatSessionManager.effectiveSettings(context, model, LocalModelSettingsRepository.getForModel(context, model.id))
        val backend = if (LiteRtNpuSupport.compiledFor(model.absolutePath) != null) LocalComputeBackend.NPU_EXPERIMENTAL else settings.computeBackend
        return PreparationFingerprint(
            appVersion = appVersionCode(context),
            runtime = BuildConfig.LITERT_LM_VERSION + if (BuildConfig.LITERT_LM_LOCAL_AAR) "+patched" else "",
            backend = backend.name,
            mtp = LocalMtpSettingsRepository.getMode(context, model.id).name + if (backend == LocalComputeBackend.GPU) "/gpu_auto=${QuestionRouting.gpuMtp[context]}" else "",
            adrenoWeightCache = backend == LocalComputeBackend.GPU && GpuWeightCache.adrenoCacheOn(context),
            hybridVision = backend == LocalComputeBackend.CPU && LocalVision.hybridEnabled(context),
        )
    }

    /** The model's caches (non-empty files) are in the cache directory, the GPU weight cache too when its load writes one. */
    fun cachesPresent(context: Context, model: InstalledLocalModel, fingerprint: PreparationFingerprint): Boolean {
        val names = LiteRtCacheFiles.dir(context).listFiles().orEmpty().filter { it.isFile && it.length() > 0 }.map { it.name }
        val gpuWeights = fingerprint.backend == LocalComputeBackend.GPU.name && GpuWeightCache.writesWeightCache(context)
        return ModelLoadStorage.cachePresent(names, java.io.File(model.absolutePath).name, gpuWeights)
    }

    /**
     * The preparation finished ([ok]) or failed with [fingerprint]; skipped/deferred ones record nothing. Only the
     * preparation step records it (PreparationPlan): a load by anything else skips the speed probe.
     */
    fun recordPreparation(context: Context, model: InstalledLocalModel, fingerprint: PreparationFingerprint, ok: Boolean) {
        LocalModelRegistry.preparedFingerprint[model.id][context] = (if (ok) "" else PreparationFingerprint.FAILED_PREFIX) + fingerprint.encode()
    }

    /** One background preparation per fingerprint and process (a failing one is not retried in a loop). */
    private val attempted = java.util.Collections.synchronizedSet(mutableSetOf<String>())

    /** A preparation is requested or running: model residency does not warm meanwhile (PreparationPlan). */
    val activity = PreparationActivity { android.os.SystemClock.elapsedRealtime() }

    /**
     * Starts the preparation in the background when [model]'s caches are missing or were written with other inputs
     * (app update, runtime, backend, MTP or Adreno weight-cache setting, a cleared cache directory, a deferred or
     * skipped preparation, a model first loaded by something else). Questions do not wait for it. Not while another
     * model is loaded or a download runs; with [model] itself loaded it runs its remaining steps (the speed probe
     * among them) on it (PreparationPlan.Start.ON_LOADED_MODEL).
     */
    fun prepareInBackgroundIfNeeded(context: Context, model: InstalledLocalModel, why: String): Boolean {
        if (!needsPreparation(context, model)) return false
        val serviceIdle = ModelDownloadForegroundService.state.value.phase == ModelDownloadForegroundService.Companion.Phase.IDLE
        if (!serviceIdle) return false
        val loadedPath = LocalChatSessionManager.loadedModelPathNow()
        if (PreparationPlan.start(loadedPath, model.absolutePath) == PreparationPlan.Start.DEFER) return false
        // Free cloud chosen (weak-phone screen or Settings): no background load until today's free questions are used up
        // (FreeCloudLoadDeferral); it runs at a later app open or model unload once they are.
        val loadDeferred = com.fersaiyan.cyanbridge.ai.router.FreeCloudRoute.loadDeferred(context)
        val current = fingerprint(context, model)
        val stored = LocalModelRegistry.preparedFingerprint[model.id][context]
        val key = model.id + "|" + current.encode()
        val starts = PreparationPlan.startsInBackground(
            serviceIdle = serviceIdle,
            loadDeferred = loadDeferred,
            loadedModelPath = loadedPath,
            modelPath = model.absolutePath,
            stored = stored,
            current = current,
            cachesPresent = cachesPresent(context, model, current),
            alreadyAttempted = key in attempted,
        )
        if (!starts || !attempted.add(key)) return false
        Log.i(TAG, "Preparing ${model.id} in the background ($why): stored=$stored current=${current.encode()} loaded=${loadedPath != null}")
        activity.requested()
        try {
            ModelDownloadForegroundService.startPreparation(context, model.id)
        } catch (err: Throwable) {
            activity.declined()
            throw err
        }
        return true
    }

    /** After a model was unloaded (the other model that deferred a preparation, a backend switch): only while visible. */
    fun onModelUnloaded(context: Context) {
        if (!com.fersaiyan.cyanbridge.localmodels.residency.ModelResidency.appVisible) return
        val selected = LocalModelStorageRepository.resolveSelectedModel(context) ?: return
        if (RemoteOpenAiPrefs.isActive(context)) return
        runCatching { prepareInBackgroundIfNeeded(context, selected, "model unloaded") }
            .onFailure { Log.w(TAG, "Deferred preparation check failed", it) }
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
        if (snapshot.totalRamBytes <= 0L && snapshot.advertisedRamBytes <= 0L) return true
        val ramGb = snapshot.ramTierGb
        return LocalModelCatalogRepository.availableModels.any { entry ->
            entry.enabled && !entry.comingSoon && !entry.sourceUrl.isNullOrBlank() && ramGb >= entry.minRamGb
        }
    }

    @Suppress("DEPRECATION") // the flags overload is API 33+; minSdk is 28
    private fun appVersionCode(context: Context): Long =
        runCatching { context.packageManager.getPackageInfo(context.packageName, 0).longVersionCode }.getOrDefault(0L)
}
