package com.fersaiyan.cyanbridge.localmodels.download

import android.content.Context
import android.util.Log
import com.fersaiyan.cyanbridge.localmodels.catalog.LocalModelCatalogRepository
import com.fersaiyan.cyanbridge.localmodels.download.ModelDownloadForegroundService.Companion.Phase
import com.fersaiyan.cyanbridge.localmodels.readiness.LocalModelReadinessMonitor
import com.fersaiyan.cyanbridge.localmodels.readiness.PhoneSpeedEstimates
import com.fersaiyan.cyanbridge.localmodels.storage.LocalModelStorageRepository
import com.fersaiyan.cyanbridge.shared.localmodels.ModelSetupOutcome
import com.fersaiyan.cyanbridge.shared.localmodels.ModelSetupPhase
import com.fersaiyan.cyanbridge.shared.localmodels.ModelSetupProgressHub
import com.fersaiyan.cyanbridge.shared.localmodels.ModelSetupSample
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

/**
 * Feeds the glasses dashboard's model strip (shared ModelSetupProgressHub) from [ModelDownloadForegroundService.state],
 * the state its notification shows: no download logic of its own. Retry starts the download again like the
 * notification's Retry (the saved Hugging Face token).
 */
object ModelSetupProgressFeed {
    private const val TAG = "ModelSetupProgressFeed"

    /**
     * An idle state is published after this long: a finished download goes idle for a moment before its preparation
     * (or the next model of a chain) starts, and that moment must not flash "Ready".
     */
    private const val IDLE_SETTLE_MS = 1_500L

    private var prepareEstimate: Pair<String, Double?>? = null
    private var firstPreparation: Pair<String, Boolean>? = null

    fun install(context: Context, scope: CoroutineScope) {
        val app = context.applicationContext
        ModelSetupProgressHub.retryHandler = { modelId ->
            runCatching { ModelDownloadForegroundService.startDownload(app, modelId, hfToken = null) }
                .onFailure { Log.w(TAG, "Retry of $modelId not started", it) }
        }
        scope.launch(Dispatchers.Main) {
            ModelDownloadForegroundService.state.collectLatest { state ->
                if (state.phase == Phase.IDLE) delay(IDLE_SETTLE_MS)
                runCatching { ModelSetupProgressHub.publish(sample(app, state)) }
                    .onFailure { Log.w(TAG, "Model strip update failed", it) }
            }
        }
    }

    private fun sample(context: Context, s: ModelDownloadForegroundService.Companion.State): ModelSetupSample {
        val id = s.modelId
        val phase = when (s.phase) {
            Phase.IDLE -> null
            Phase.DOWNLOADING -> ModelSetupPhase.DOWNLOADING
            Phase.VERIFYING -> ModelSetupPhase.VERIFYING
            Phase.PREPARING -> ModelSetupPhase.PREPARING
        }
        val result = s.lastResult
        val outcome = when {
            phase != null || result == null -> null
            result.success -> ModelSetupOutcome.SUCCESS
            result.error == "cancelled" -> ModelSetupOutcome.CANCELLED
            else -> ModelSetupOutcome.FAILED
        }
        val preparing = phase == ModelSetupPhase.PREPARING && id != null
        if (!preparing) {
            prepareEstimate = null
            firstPreparation = null
        }
        return ModelSetupSample(
            phase = phase,
            modelId = if (phase == null) result?.modelId ?: id else id,
            modelName = id?.let { displayName(context, it) },
            downloadedBytes = s.downloadedBytes.takeIf { phase == ModelSetupPhase.DOWNLOADING },
            totalBytes = s.totalBytes.takeIf { phase == ModelSetupPhase.DOWNLOADING },
            prepareEstimateSeconds = if (preparing) prepareSeconds(context, id!!) else null,
            firstPreparation = if (preparing) isFirstPreparation(context, id!!) else true,
            outcome = outcome,
            retryable = result?.retryable ?: true,
        )
    }

    private fun displayName(context: Context, id: String): String =
        LocalModelCatalogRepository.findById(id)?.displayName
            ?: runCatching { LocalModelStorageRepository.listInstalled(context).firstOrNull { it.id == id }?.displayName }.getOrNull()
            ?: id

    /** Read once per model and preparation (the bundled database and settings). */
    private fun prepareSeconds(context: Context, id: String): Double? {
        prepareEstimate?.takeIf { it.first == id }?.let { return it.second }
        val catalogId = runCatching {
            LocalModelStorageRepository.listInstalled(context).firstOrNull { it.id == id }?.catalogId
        }.getOrNull() ?: id
        return runCatching { PhoneSpeedEstimates.prepareSeconds(context, catalogId) }.getOrNull()
            .also { prepareEstimate = id to it }
    }

    /** Not yet prepared on any app version: the first, one-time preparation (else a refresh after an app update). */
    private fun isFirstPreparation(context: Context, id: String): Boolean {
        firstPreparation?.takeIf { it.first == id }?.let { return it.second }
        return (LocalModelReadinessMonitor.preparedVersion(context, id) == null).also { firstPreparation = id to it }
    }
}
