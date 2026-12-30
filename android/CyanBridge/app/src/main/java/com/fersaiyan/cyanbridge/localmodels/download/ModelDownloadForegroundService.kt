package com.fersaiyan.cyanbridge.localmodels.download

import com.fersaiyan.cyanbridge.shared.analytics.UsageAnalytics
import com.fersaiyan.cyanbridge.shared.analytics.UsageFeature
import com.fersaiyan.cyanbridge.ui.nav.AppRoute
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import com.fersaiyan.cyanbridge.localmodels.catalog.LocalModelCatalogRepository
import com.fersaiyan.cyanbridge.localmodels.engine.LiteRtNpuSupport
import com.fersaiyan.cyanbridge.localmodels.catalog.LocalModelCatalogEntry
import com.fersaiyan.cyanbridge.localmodels.engine.NpuCatalogVariants
import com.fersaiyan.cyanbridge.localmodels.engine.NpuRuntimePrefetch
import com.fersaiyan.cyanbridge.localmodels.engine.QnnSkels
import com.fersaiyan.cyanbridge.localmodels.readiness.BackgroundThreadPriority
import com.fersaiyan.cyanbridge.localmodels.readiness.LocalModelReadinessMonitor
import com.fersaiyan.cyanbridge.localmodels.readiness.PreparationDeathGuard
import com.fersaiyan.cyanbridge.localmodels.readiness.PreparationPlan
import com.fersaiyan.cyanbridge.localmodels.session.LocalChatSessionManager
import com.fersaiyan.cyanbridge.localmodels.settings.LocalModelSettingsRepository
import com.fersaiyan.cyanbridge.localmodels.storage.InstalledLocalModel
import com.fersaiyan.cyanbridge.localmodels.storage.LocalModelStorageRepository
import com.fersaiyan.cyanbridge.shared.localmodels.ModelServicePhase
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean
import java.io.File
import com.fersaiyan.cyanbridge.localmodels.engine.LiteRtCacheFiles

class ModelDownloadForegroundService : Service() {

    companion object {
        const val TAG = "ModelDownloadSvc"
        const val CHANNEL_ID = "model_download_progress"
        const val NOTIFICATION_ID = 1001

        const val ACTION_DOWNLOAD = "com.fersaiyan.cyanbridge.action.DOWNLOAD_MODEL"
        const val ACTION_CANCEL = "com.fersaiyan.cyanbridge.action.CANCEL_DOWNLOAD"
        /** Prepares an installed model for this phone (its first preparation never finished, or an app update). */
        const val ACTION_PREPARE = "com.fersaiyan.cyanbridge.action.PREPARE_MODEL"
        const val EXTRA_MODEL_ID = "model_id"
        const val EXTRA_HF_TOKEN = "hf_token"
        /** Catalog ids to download after [EXTRA_MODEL_ID], in order (an NPU build after its GPU backup). */
        const val EXTRA_THEN_MODEL_IDS = "then_model_ids"

        const val BROADCAST_DOWNLOAD_FINISHED = "com.fersaiyan.cyanbridge.DOWNLOAD_FINISHED"
        const val BROADCAST_PROGRESS = "com.fersaiyan.cyanbridge.DOWNLOAD_PROGRESS"
        const val EXTRA_SUCCESS = "success"
        const val EXTRA_ERROR = "error"
        const val EXTRA_PERCENT = "percent"
        const val EXTRA_DOWNLOADED_BYTES = "downloaded_bytes"
        const val EXTRA_TOTAL_BYTES = "total_bytes"

        data class DownloadResult(
            val success: Boolean,
            val modelId: String,
            val error: String?,
            /** False when trying again cannot help (the model is not in the catalog, or has no build for this phone). */
            val retryable: Boolean = true,
        )

        enum class Phase { IDLE, DOWNLOADING, VERIFYING, PREPARING }

        /** What the service is doing, as one flow (LocalModelReadinessMonitor turns it into the shared readiness). */
        data class State(
            val phase: Phase = Phase.IDLE,
            /** The model being downloaded, verified or prepared. */
            val modelId: String? = null,
            val percent: Int? = null,
            val downloadedBytes: Long? = null,
            val totalBytes: Long? = null,
            val statusMessage: String? = null,
            val lastResult: DownloadResult? = null,
        ) {
            val servicePhase: ModelServicePhase
                get() {
                    val id = modelId ?: return ModelServicePhase.Idle
                    return when (phase) {
                        Phase.IDLE -> ModelServicePhase.Idle
                        Phase.DOWNLOADING -> ModelServicePhase.Downloading(id, percent)
                        Phase.VERIFYING -> ModelServicePhase.Verifying(id)
                        Phase.PREPARING -> ModelServicePhase.Preparing(id)
                    }
                }
        }

        private val _state = MutableStateFlow(State())
        val state: StateFlow<State> = _state.asStateFlow()

        val lastResult: DownloadResult? get() = _state.value.lastResult

        /** Downloading or verifying a model (not preparing one). */
        val isDownloading: Boolean
            get() = _state.value.phase.let { it == Phase.DOWNLOADING || it == Phase.VERIFYING }

        val downloadingModelId: String?
            get() = _state.value.takeIf { it.phase == Phase.DOWNLOADING || it.phase == Phase.VERIFYING }?.modelId

        val lastPercent: Int? get() = _state.value.percent
        val lastDownloadedBytes: Long? get() = _state.value.downloadedBytes
        val lastTotalBytes: Long? get() = _state.value.totalBytes
        val lastStatusMessage: String? get() = _state.value.statusMessage

        /** True while a finished download is being prepared for this phone (see [prepareForThisPhone]). */
        val isPreparing: Boolean get() = _state.value.phase == Phase.PREPARING

        fun startDownload(context: Context, modelId: String, hfToken: String?, then: List<String> = emptyList()) {
            val intent = Intent(context, ModelDownloadForegroundService::class.java).apply {
                action = ACTION_DOWNLOAD
                putExtra(EXTRA_MODEL_ID, modelId)
                putExtra(EXTRA_HF_TOKEN, hfToken)
                if (then.isNotEmpty()) putExtra(EXTRA_THEN_MODEL_IDS, then.toTypedArray())
            }
            context.startForegroundService(intent)
        }

        /** Prepares the installed model [modelId] in the background (LocalModelReadinessMonitor.onAppOpened). */
        fun startPreparation(context: Context, modelId: String) {
            val intent = Intent(context, ModelDownloadForegroundService::class.java).apply {
                action = ACTION_PREPARE
                putExtra(EXTRA_MODEL_ID, modelId)
            }
            context.startForegroundService(intent)
        }

        fun cancelDownload(context: Context) {
            val intent = Intent(context, ModelDownloadForegroundService::class.java).apply {
                action = ACTION_CANCEL
            }
            context.startService(intent)
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val cancelled = AtomicBoolean(false)
    private var downloadJob: Job? = null
    private val downloadManager = LocalModelDownloadManager()
    private var currentModelId: String? = null
    private var lastProgressUpdateMs = 0L

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_CANCEL -> {
                Log.i(TAG, "Cancelling download via notification action")
                cancelDownload(error = "cancelled")
            }
            ACTION_PREPARE -> startPreparing(intent.getStringExtra(EXTRA_MODEL_ID))
            else -> {
                val modelId = intent?.getStringExtra(EXTRA_MODEL_ID) ?: run {
                    stopSelf()
                    return START_NOT_STICKY
                }
                // A new download replaces the previous model's preparation (its finally block still unloads it).
                if (isPreparing) downloadJob?.cancel()
                beginModel(modelId)
                cancelled.set(false)

                try {
                    val notification = buildNotification("Starting download...", 0, true)
                    startForeground(NOTIFICATION_ID, notification)
                } catch (e: Exception) {
                    Log.e(TAG, "Failed to start foreground service", e)
                }

                val then = intent.getStringArrayExtra(EXTRA_THEN_MODEL_IDS)?.toList().orEmpty()
                // The notification's Retry carries no token: use the saved one.
                val token = intent.getStringExtra(EXTRA_HF_TOKEN)
                    ?: LocalModelSettingsRepository.getHuggingFaceToken(this).ifBlank { null }
                downloadJob = scope.launch {
                    performDownload(modelId, token, then)
                }
            }
        }
        return START_NOT_STICKY
    }

    private fun beginModel(modelId: String) {
        currentModelId = modelId
        _state.update {
            it.copy(
                phase = Phase.DOWNLOADING,
                modelId = modelId,
                percent = null,
                downloadedBytes = null,
                totalBytes = null,
                statusMessage = "Starting download...",
            )
        }
        Log.i(TAG, "Starting download for model: $modelId")
        UsageAnalytics.recorder?.started(UsageFeature.MODEL_DOWNLOAD, modelId)
    }

    /** The download of [modelId] ended (unless a newer download or preparation already took over the state). */
    private fun endDownload(modelId: String, result: DownloadResult?) {
        val usage = UsageAnalytics.recorder
        when {
            result?.success == true -> usage?.succeeded(UsageFeature.MODEL_DOWNLOAD)
            result == null || result.error == "cancelled" -> usage?.ended(UsageFeature.MODEL_DOWNLOAD, "cancelled")
            else -> usage?.failed(UsageFeature.MODEL_DOWNLOAD, if (result.retryable) "download_error" else "not_available")
        }
        _state.update {
            val ours = it.modelId == modelId && (it.phase == Phase.DOWNLOADING || it.phase == Phase.VERIFYING)
            when {
                ours -> it.copy(phase = Phase.IDLE, statusMessage = null, lastResult = result ?: it.lastResult)
                result != null -> it.copy(lastResult = result)
                else -> it
            }
        }
    }

    /**
     * Starts the next model of a chained download (also after a failed one: the GPU backup failing must not cost the
     * NPU build). Not after a cancel. Returns true when it ran, so the caller leaves the service to it.
     */
    private suspend fun continueWith(then: List<String>, hfToken: String?): Boolean {
        if (then.isEmpty() || cancelled.get() || !currentCoroutineContext().isActive) return false
        beginModel(then.first())
        performDownload(then.first(), hfToken, then.drop(1))
        return true
    }

    private suspend fun performDownload(modelId: String, hfToken: String?, then: List<String> = emptyList()) {
        val catalogEntry = LocalModelCatalogRepository.findById(modelId)
        // Per-SoC NPU builds resolve to this phone's file (or fail with the reason).
        val resolution = catalogEntry?.let { NpuCatalogVariants.forDevice(this, it) }
        val entry = resolution?.entry ?: run {
            val reason = resolution?.reason ?: "Model not found in catalog"
            Log.w(TAG, "Model $modelId cannot be downloaded: $reason")
            endDownload(modelId, DownloadResult(false, modelId, reason, retryable = false))
            sendFinishedBroadcast(success = false, error = reason)
            if (continueWith(then, hfToken)) return
            delay(2000)
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return
        }

        // Failed (not cancelled): the notification stays, with Retry.
        var keepNotification = false
        try {
            prefetchNpuRuntime(entry)
            val model = downloadManager.downloadCatalogModel(
                context = this@ModelDownloadForegroundService,
                entry = entry,
                authToken = hfToken,
                cancelled = cancelled,
                onProgress = { progress ->
                    val now = System.currentTimeMillis()
                    if (now - lastProgressUpdateMs >= 500L || progress.percent >= 100) {
                        lastProgressUpdateMs = now
                        try {
                            val notification = buildNotification(
                                text = "Downloading ${entry.displayName}: ${progress.percent}%",
                                progress = progress.percent,
                                ongoing = true,
                            )
                            val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
                            nm.notify(NOTIFICATION_ID, notification)
                        } catch (_: Exception) { }

                        sendProgressBroadcast(
                            modelId = entry.id,
                            percent = progress.percent,
                            downloadedBytes = progress.downloadedBytes,
                            totalBytes = progress.totalBytes,
                        )
                    }
                },
                onVerifying = {
                    val text = "Verifying ${entry.displayName}..."
                    _state.update {
                        if (it.modelId == modelId) it.copy(phase = Phase.VERIFYING, statusMessage = text) else it
                    }
                    runCatching {
                        (getSystemService(NOTIFICATION_SERVICE) as NotificationManager)
                            .notify(NOTIFICATION_ID, buildNotification(text, 0, ongoing = true))
                    }
                },
            )

            Log.i(TAG, "Download complete: ${model.displayName}")
            com.fersaiyan.cyanbridge.localmodels.engine.LiteRtMediaSupportCache.prefetch(this@ModelDownloadForegroundService, model)
            endDownload(modelId, DownloadResult(success = true, modelId = modelId, error = null))
            sendFinishedBroadcast(success = true, error = null)
            // No-op unless the NPU runtime download above failed: then retry in the background when online.
            NpuRuntimePrefetch.schedule(this@ModelDownloadForegroundService, "after downloading ${model.fileName}")
            // A backup downloaded ahead of its NPU build is not the model chat will use: don't load it now (that would
            // also let the notification's Skip cancel the rest of the chain).
            if (then.isEmpty()) prepareForThisPhone(model)
            // Replaced by a newer download (or skipped): leave the notification and state to it.
            if (!currentCoroutineContext().isActive) return
            if (then.isEmpty()) {
                notifyFinal("${model.displayName} is ready")
                keepNotification = true
            }
        } catch (err: Throwable) {
            if (err is CancellationException || cancelled.get()) {
                Log.i(TAG, "Download cancelled")
                endDownload(modelId, DownloadResult(success = false, modelId = modelId, error = "cancelled"))
            } else {
                Log.e(TAG, "Download failed: ${err.message}", err)
                endDownload(modelId, DownloadResult(success = false, modelId = modelId, error = err.message))
                notifyFinal("Download failed: ${err.message}", retryModelId = modelId)
                keepNotification = true
                sendFinishedBroadcast(success = false, error = err.message)
            }
        }

        endDownload(modelId, result = null)
        if (continueWith(then, hfToken)) return

        delay(3000)
        // Ready and Failed (with Retry) stay in the shade; Android only drops them from the service.
        stopForeground(if (keepNotification) STOP_FOREGROUND_DETACH else STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    /** ACTION_PREPARE: prepares an installed model unless a download or preparation runs already. */
    private fun startPreparing(modelId: String?) {
        val current = state.value
        val busy = current.phase != Phase.IDLE
        val model = modelId?.let { id -> LocalModelStorageRepository.listInstalled(this).firstOrNull { it.id == id } }
        // startForegroundService needs startForeground every time, also when nothing is prepared.
        val text = if (busy) current.statusMessage ?: "Downloading..." else "Optimizing ${model?.displayName ?: "the model"} for this phone..."
        try {
            startForeground(
                NOTIFICATION_ID,
                buildNotification(
                    text,
                    current.percent ?: 0,
                    ongoing = true,
                    actionLabel = if (busy && current.phase != Phase.PREPARING) "Cancel" else "Skip",
                ),
            )
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start foreground service for preparation", e)
            if (!busy) {
                LocalModelReadinessMonitor.activity.declined()
                stopSelf()
            }
            return
        }
        if (busy || model == null) {
            Log.i(TAG, "Not preparing $modelId (busy=$busy installed=${model != null})")
            // A download or preparation that is running keeps residency waiting by itself (it calls prepareForThisPhone).
            LocalModelReadinessMonitor.activity.declined()
            if (!busy) {
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
            return
        }
        // A model prepared on an older app version only refreshes its cache: no Ready notice afterwards.
        val firstPreparation = LocalModelReadinessMonitor.preparedVersion(this, model.id) == null
        cancelled.set(false)
        currentModelId = model.id
        downloadJob = scope.launch {
            prepareForThisPhone(model)
            if (!isActive) return@launch
            if (firstPreparation) notifyFinal("${model.displayName} is ready")
            delay(3000)
            stopForeground(if (firstPreparation) STOP_FOREGROUND_DETACH else STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    /**
     * Snapdragon NPU models need this phone's Hexagon skel; release builds download it (13-15 MB, sha256-pinned)
     * before the model, so a finished download is ready to run. A failure does not stop the model download:
     * [NpuRuntimePrefetch] retries in the background once the model is installed.
     */
    private fun prefetchNpuRuntime(entry: LocalModelCatalogEntry) {
        if (LiteRtNpuSupport.compiledTarget(entry.expectedFilename)?.vendor != LiteRtNpuSupport.Vendor.QUALCOMM) return
        val npu = LiteRtNpuSupport.status(this)
        if (npu.available || !npu.skelDownloadable) return
        val hexagon = npu.hexagon ?: return
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        var lastUpdate = 0L
        _state.update { it.copy(statusMessage = "Downloading the NPU runtime...") }
        try {
            QnnSkels.ensure(this, hexagon, cancelled = { cancelled.get() }) { done, total ->
                val now = System.currentTimeMillis()
                if (now - lastUpdate >= 500L) {
                    lastUpdate = now
                    val percent = if (total > 0) (done * 100 / total).toInt() else 0
                    _state.update { it.copy(statusMessage = "Downloading the NPU runtime: $percent%") }
                    runCatching {
                        nm.notify(NOTIFICATION_ID, buildNotification("Downloading the NPU runtime: $percent%", percent, ongoing = true))
                    }
                }
            }
        } catch (err: java.util.concurrent.CancellationException) {
            throw err
        } catch (err: Exception) {
            if (cancelled.get()) throw err
            Log.w(TAG, "NPU runtime download failed; downloading the model anyway and retrying later", err)
        }
    }

    /**
     * Loads the downloaded LiteRT model once with the settings chat will use, then unloads it. The first load of a
     * model compiles its GPU kernels (and converts the GPU/CPU weight layout) into the engine cache directory, which
     * otherwise happens the first time the user asks something; NPU models get their GPU vision encoder prepared and
     * the NPU load checked. Deferred when another model is loaded, so two models never sit in memory together. When
     * this model is loaded already (a residency warm or a question got there first), the steps after the load (audio
     * warm-up, primed system turn, speed probe) run on it and it stays loaded (PreparationPlan). The model is also
     * left loaded when model residency would keep it (glasses connected or the app in front); residency then primes it.
     *
     * Every outcome records the `prepared_<model id>` marker ([LocalModelReadinessMonitor.markPrepared]): questions
     * wait only during a model's first preparation, never for a skipped or failed one (it loads on first use).
     * Returns true when the model was prepared.
     */
    private suspend fun prepareForThisPhone(model: InstalledLocalModel): Boolean {
        // Model residency waits while this runs (ResidencyInputs.preparing), so it does not load the model first.
        LocalModelReadinessMonitor.activity.started()
        var kept = false
        try {
            return prepareStarted(model) { kept = it }
        } finally {
            LocalModelReadinessMonitor.activity.finished()
            // Left loaded for residency: it primes the system turn if the preparation did not (GPU/NPU spare, no
            // patched CPU restore) and starts its idle and memory checks.
            if (kept) com.fersaiyan.cyanbridge.localmodels.residency.ModelResidency.post(
                com.fersaiyan.cyanbridge.localmodels.residency.ResidencyEvent.PreparationFinished,
            )
        }
    }

    private suspend fun prepareStarted(model: InstalledLocalModel, onKept: (Boolean) -> Unit): Boolean {
        if (!LocalModelReadinessMonitor.needsPreparation(this, model)) {
            LocalModelReadinessMonitor.markPrepared(this, model.id)
            return false
        }
        // Waits for a load that is running (a residency warm that started first): then this model is loaded and the
        // preparation goes on with it instead of deferring (bug A, moto g05 2026-12-08: the warm's load had recorded
        // the fingerprint and the speed probe never ran).
        val loaded = runCatching { LocalChatSessionManager.snapshot() }.getOrNull()
        val start = PreparationPlan.start(loaded?.loadedModelPath, model.absolutePath)
        if (start == PreparationPlan.Start.DEFER) {
            // Deferred, not skipped: no fingerprint is recorded, so it runs in the background once that model is
            // unloaded or at the next app open (LocalModelReadinessMonitor.prepareInBackgroundIfNeeded). Questions
            // don't wait for it.
            Log.i(TAG, "Deferring preparation of ${model.displayName}: ${loaded?.loadedModelPath} is loaded")
            LocalModelReadinessMonitor.markPrepared(this, model.id)
            return false
        }
        if (start == PreparationPlan.Start.ON_LOADED_MODEL) {
            Log.i(TAG, "Preparing ${model.displayName} on the loaded model (loaded before the preparation)")
        }
        // Caches of models that are no longer installed (an old download, a replaced version) and an Adreno weight
        // cache this setup no longer uses: deleted before the new ones are written, so they don't pile up.
        runCatching { LiteRtCacheFiles.removeObsolete(this, LocalModelStorageRepository.listInstalled(this).map { File(it.absolutePath).name }) }
        // A preparation of this model that died with its process: counted, and after two the GPU gives way to the CPU
        // (before the fingerprint, which then has the new backend).
        runCatching { PreparationDeathGuard.checkAfterRestart(this, model) }
        val fingerprint = LocalModelReadinessMonitor.fingerprint(this, model)
        var outcome: Boolean? = null
        // The same inputs as a question's load (LocalModelsProvider.prepareSelectedModel), so the caches written here
        // are the ones questions read (PreparationFingerprint).
        val (catalogEntry, settings) = LocalChatSessionManager.loadInputs(this, model)
        val text = "Optimizing ${model.displayName} for this phone..."
        _state.update { it.copy(phase = Phase.PREPARING, modelId = model.id, percent = null, statusMessage = text) }
        runCatching {
            (getSystemService(NOTIFICATION_SERVICE) as NotificationManager)
                .notify(NOTIFICATION_ID, buildNotification(text, 0, ongoing = true, actionLabel = "Skip"))
        }
        val started = System.currentTimeMillis()
        val requestsBefore = LocalChatSessionManager.loadRequestCount()
        runCatching { PreparationDeathGuard.begin(this, model, fingerprint) }
        return try {
            // The compile (and the audio warm-up) at background priority so the UI keeps the CPU on slow phones; it
            // still starts right away. The speed probe below keeps normal priority so its timings stay honest.
            val details = withContext(BackgroundThreadPriority()) {
                LocalChatSessionManager.ensureModelLoaded(this@ModelDownloadForegroundService, model, catalogEntry, settings)
                    .also {
                        // The audio path's one-time start-up (~3 s on the first spoken question otherwise).
                        LocalChatSessionManager.warmUpAudio()
                    }
            }
            // CPU + patched runtime: prime the spoken system turn once so its state is saved to disk
            // (PromptStateFiles); later loads restore it instead of prefilling.
            if (details.activeBackend == com.fersaiyan.cyanbridge.localmodels.settings.LocalComputeBackend.CPU &&
                com.fersaiyan.cyanbridge.localmodels.engine.PromptStateFiles.enabled(backendIsCpu = true)
            ) {
                com.fersaiyan.cyanbridge.ai.questions.GlassesQuestions.get(applicationContext).primeSpokenSystemTurnNow()
            }
            // Speed check (readiness/PhoneSpeed): a few seconds of bounded timings on the loaded model, stored with this
            // fingerprint; never during a question. A failure only leaves the phone unclassified.
            runCatching { com.fersaiyan.cyanbridge.localmodels.readiness.PhoneSpeed.probeAndStore(this, model, fingerprint.encode()) }
                .onFailure { if (it is CancellationException) throw it else Log.w(TAG, "Speed probe failed: ${it.message}") }
                .getOrNull()
                // Too slow for this model: the weak-phone screen (free cloud questions or the on-phone AI anyway).
                ?.let {
                    com.fersaiyan.cyanbridge.localmodels.readiness.WeakPhoneNotice.afterSpeedProbe(this, model.id) {
                        runCatching { com.fersaiyan.cyanbridge.ai.questions.GlassesQuestions.get(applicationContext).host?.activity }.getOrNull()
                    }
                }
            Log.i(
                TAG,
                "Prepared ${model.displayName} on ${details.activeBackend} in ${System.currentTimeMillis() - started} ms" +
                    (details.fallbackReason?.let { " (fallback: $it)" } ?: ""),
            )
            outcome = true
            true
        } catch (err: CancellationException) {
            // Skip: deferred to the next app open (no fingerprint recorded).
            Log.i(TAG, "Preparation of ${model.displayName} skipped by the user; it runs again in the background later")
            false
        } catch (err: Throwable) {
            Log.w(TAG, "Preparing ${model.displayName} failed; it will load on first use", err)
            outcome = false
            false
        } finally {
            PreparationDeathGuard.end(this, model)
            outcome?.let { LocalModelReadinessMonitor.recordPreparation(this, model, fingerprint, ok = it) }
            // Free the memory unless someone else asked for a model meanwhile, the model was loaded before the
            // preparation, or model residency keeps it; the compiled cache stays on disk.
            withContext(NonCancellable) {
                val snapshot = runCatching { LocalChatSessionManager.snapshot() }.getOrNull()
                val onlyOurs = LocalChatSessionManager.loadRequestCount() == requestsBefore + 1
                val residencyKeeps = runCatching {
                    com.fersaiyan.cyanbridge.localmodels.residency.ModelResidency.keepsPreparedModel(applicationContext)
                }.getOrDefault(false)
                val unload = PreparationPlan.unloadAfter(
                    start = start,
                    onlyOurs = onlyOurs,
                    loadedModelPath = snapshot?.loadedModelPath,
                    modelPath = model.absolutePath,
                    requestRunning = snapshot?.activeRequestId != null,
                    residencyKeeps = residencyKeeps,
                )
                if (unload) runCatching { LocalChatSessionManager.unload() }
                onKept(!unload && snapshot?.loadedModelPath == model.absolutePath)
            }
            LocalModelReadinessMonitor.markPrepared(this, model.id)
            _state.update {
                if (it.phase == Phase.PREPARING && it.modelId == model.id) it.copy(phase = Phase.IDLE, statusMessage = null) else it
            }
        }
    }

    /** A final, dismissable notice (Ready or Failed); [retryModelId] adds Retry. */
    private fun notifyFinal(text: String, retryModelId: String? = null) {
        runCatching {
            (getSystemService(NOTIFICATION_SERVICE) as NotificationManager)
                .notify(NOTIFICATION_ID, buildNotification(text, 100, ongoing = false, retryModelId = retryModelId))
        }
    }

    private fun buildNotification(
        text: String,
        progress: Int,
        ongoing: Boolean,
        actionLabel: String = "Cancel",
        retryModelId: String? = null,
    ): android.app.Notification {
        val tapIntent = PendingIntent.getActivity(
            this,
            0,
            AppRoute.LOCAL_MODELS.intent(this).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

        val cancelIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, ModelDownloadForegroundService::class.java).apply {
                action = ACTION_CANCEL
            },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("Model Download")
            .setContentText(text)
            .setOngoing(ongoing)
            .setAutoCancel(!ongoing)
            .setOnlyAlertOnce(true)
            .setProgress(if (ongoing) 100 else 0, progress, progress == 0 && ongoing)
            .setContentIntent(tapIntent)
            .apply { if (ongoing) addAction(android.R.drawable.ic_menu_close_clear_cancel, actionLabel, cancelIntent) }
            .apply {
                if (!ongoing && retryModelId != null) {
                    // A notification action may start a foreground service; the token comes from the saved settings.
                    val retryIntent = PendingIntent.getForegroundService(
                        this@ModelDownloadForegroundService,
                        2,
                        Intent(this@ModelDownloadForegroundService, ModelDownloadForegroundService::class.java).apply {
                            action = ACTION_DOWNLOAD
                            putExtra(EXTRA_MODEL_ID, retryModelId)
                        },
                        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                    )
                    addAction(android.R.drawable.stat_sys_download, "Retry", retryIntent)
                }
            }
            .build()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Model Downloads",
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = "Shows model download progress"
                setShowBadge(false)
            }
            val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
            nm.createNotificationChannel(channel)
        }
    }

    private fun sendProgressBroadcast(modelId: String, percent: Int, downloadedBytes: Long, totalBytes: Long) {
        val entryName = LocalModelCatalogRepository.findById(modelId)?.displayName ?: modelId
        _state.update {
            if (it.phase != Phase.DOWNLOADING || it.modelId != modelId) {
                it
            } else {
                it.copy(
                    percent = percent,
                    downloadedBytes = downloadedBytes,
                    totalBytes = totalBytes,
                    statusMessage = "Downloading $entryName: $percent%",
                )
            }
        }

        val intent = Intent(BROADCAST_PROGRESS).apply {
            `package` = packageName
            putExtra(EXTRA_MODEL_ID, modelId)
            putExtra(EXTRA_PERCENT, percent)
            putExtra(EXTRA_DOWNLOADED_BYTES, downloadedBytes)
            putExtra(EXTRA_TOTAL_BYTES, totalBytes)
        }
        sendBroadcast(intent)
    }

    private fun sendFinishedBroadcast(success: Boolean, error: String?) {
        val intent = Intent(BROADCAST_DOWNLOAD_FINISHED).apply {
            `package` = packageName
            putExtra(EXTRA_SUCCESS, success)
            currentModelId?.let { putExtra(EXTRA_MODEL_ID, it) }
            error?.let { putExtra(EXTRA_ERROR, it) }
        }
        sendBroadcast(intent)
    }

    private fun cancelDownload(error: String) {
        cancelled.set(true)
        downloadJob?.cancel()
        if (isPreparing) {
            // The model is installed; skipping its preparation is not a failed download.
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return
        }
        val modelId = currentModelId
        _state.update {
            it.copy(
                phase = Phase.IDLE,
                percent = null,
                downloadedBytes = null,
                totalBytes = null,
                statusMessage = null,
                lastResult = modelId?.let { id -> DownloadResult(success = false, modelId = id, error = error) } ?: it.lastResult,
            )
        }
        if (modelId != null) sendFinishedBroadcast(success = false, error = error)
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    /**
     * Android 15+ limits dataSync foreground services to 6 h per 24 h. When the limit is
     * reached the service must stop within seconds, or the app crashes with
     * ForegroundServiceDidNotStopInTimeException (Play vitals, 2.3.0).
     */
    override fun onTimeout(startId: Int, fgsType: Int) {
        Log.w(TAG, "Foreground-service time limit reached (type=$fgsType); stopping")
        cancelDownload(error = "fgs_time_limit")
    }

    override fun onDestroy() {
        cancelled.set(true)
        downloadJob?.cancel()
        _state.update {
            if (it.phase == Phase.DOWNLOADING || it.phase == Phase.VERIFYING) it.copy(phase = Phase.IDLE, statusMessage = null) else it
        }
        scope.cancel()
        super.onDestroy()
    }
}
