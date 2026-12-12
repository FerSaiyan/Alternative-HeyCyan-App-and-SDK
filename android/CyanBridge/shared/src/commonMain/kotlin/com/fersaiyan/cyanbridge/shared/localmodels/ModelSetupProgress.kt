package com.fersaiyan.cyanbridge.shared.localmodels

import kotlin.math.exp
import kotlin.math.max
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.time.TimeSource

/** What the local-model strip under the glasses status card shows. */
enum class ModelSetupPhase { DOWNLOADING, VERIFYING, PREPARING, FAILED, READY }

/** How the platform's last download ended (Android: ModelDownloadForegroundService.State.lastResult). */
enum class ModelSetupOutcome { SUCCESS, FAILED, CANCELLED }

/**
 * One reading of the platform's model download service: Android feeds ModelDownloadForegroundService.state (the same
 * state its notification shows), iOS the IosLocalModels download. [phase] is null while the service is idle; then
 * [outcome] tells how the last download of [modelId] ended.
 */
data class ModelSetupSample(
    /** DOWNLOADING, VERIFYING or PREPARING; null = idle. */
    val phase: ModelSetupPhase?,
    val modelId: String?,
    val modelName: String? = null,
    val downloadedBytes: Long? = null,
    val totalBytes: Long? = null,
    /** Typical length of this phone's preparation step (phone_speed_db or a default), seconds. */
    val prepareEstimateSeconds: Double? = null,
    /** The model's first preparation (not a refresh after an app update). */
    val firstPreparation: Boolean = true,
    val outcome: ModelSetupOutcome? = null,
    /** Trying the failed download again can work (not a model missing from the catalog). */
    val retryable: Boolean = true,
)

/** The strip's state; null hides it. */
data class ModelSetupStripUiState(
    val phase: ModelSetupPhase,
    val modelId: String,
    val modelName: String,
    /** DOWNLOADING: 0-100, null until the size is known. */
    val percent: Int? = null,
    val downloadedBytes: Long? = null,
    val totalBytes: Long? = null,
    /** Smoothed download rate, bytes per second; null until two readings. */
    val bytesPerSecond: Double? = null,
    /** Time left at the smoothed rate; null until it has been stable for a few seconds. */
    val etaSeconds: Long? = null,
    /** PREPARING: "about N min". */
    val prepareMinutes: Int? = null,
    val firstPreparation: Boolean = true,
    /** FAILED: Retry is offered. */
    val canRetry: Boolean = false,
)

/**
 * Turns service readings into the strip: a smoothed download rate (exponential, [RATE_TIME_CONSTANT_MS]) and a time
 * left that appears once the download ran [MIN_ELAPSED_MS] and the estimate stayed within [STABLE_BAND] for
 * [STABLE_MS]; a failed download stays with Retry until dismissed; the end of a download or preparation that was shown
 * becomes Ready (the screen hides it after a few seconds). Not thread-safe: one caller at a time (the main thread).
 */
class ModelSetupTracker {
    private var lastActive: ModelSetupStripUiState? = null
    private var terminal: ModelSetupStripUiState? = null

    // Rate and time-left smoothing of the current download.
    private var rateModelId: String? = null
    private var firstAtMs = 0L
    private var lastAtMs = 0L
    private var lastBytes = 0L
    private var rate: Double? = null
    private var anchorEta: Double? = null
    private var anchorAtMs = 0L
    private var etaShown = false

    /** The last smoothed download rate (bytes/s), kept after the download for the next estimate. */
    var lastRateBytesPerSecond: Double? = null
        private set

    fun update(sample: ModelSetupSample, nowMs: Long): ModelSetupStripUiState? {
        val id = sample.modelId
        val phase = sample.phase
        if (phase != null && id != null) {
            terminal = null
            val name = sample.modelName ?: id
            val state = when (phase) {
                ModelSetupPhase.DOWNLOADING -> downloading(sample, id, name, nowMs)
                ModelSetupPhase.PREPARING -> ModelSetupStripUiState(
                    phase = phase,
                    modelId = id,
                    modelName = name,
                    prepareMinutes = prepareMinutes(sample.prepareEstimateSeconds),
                    firstPreparation = sample.firstPreparation,
                )
                else -> ModelSetupStripUiState(phase = phase, modelId = id, modelName = name, percent = 100)
            }
            lastActive = state
            return state
        }
        // Idle: what ended, if this tracker showed it.
        val ended = lastActive
        lastActive = null
        resetRate()
        if (ended != null) {
            terminal = when {
                sample.outcome == ModelSetupOutcome.CANCELLED && ended.phase != ModelSetupPhase.PREPARING -> null
                sample.outcome == ModelSetupOutcome.FAILED && ended.phase != ModelSetupPhase.PREPARING &&
                    (sample.modelId == null || sample.modelId == ended.modelId) ->
                    ModelSetupStripUiState(ModelSetupPhase.FAILED, ended.modelId, ended.modelName, canRetry = sample.retryable)
                else -> ModelSetupStripUiState(ModelSetupPhase.READY, ended.modelId, ended.modelName)
            }
        }
        return terminal
    }

    /** The user closed a Failed or Ready strip (or Ready timed out). */
    fun dismiss() {
        terminal = null
    }

    private fun downloading(sample: ModelSetupSample, id: String, name: String, nowMs: Long): ModelSetupStripUiState {
        val bytes = sample.downloadedBytes
        val total = sample.totalBytes?.takeIf { it > 0 }
        if (rateModelId != id || bytes == null || bytes < lastBytes) resetRate()
        var eta: Long? = null
        if (bytes != null) {
            if (rateModelId == null) {
                rateModelId = id
                firstAtMs = nowMs
                lastAtMs = nowMs
                lastBytes = bytes
            } else {
                val dt = nowMs - lastAtMs
                if (dt >= MIN_SAMPLE_GAP_MS) {
                    val instant = (bytes - lastBytes) * 1000.0 / dt
                    val previous = rate
                    rate = if (previous == null) instant else {
                        val alpha = 1.0 - exp(-dt.toDouble() / RATE_TIME_CONSTANT_MS)
                        previous + alpha * (instant - previous)
                    }
                    lastAtMs = nowMs
                    lastBytes = bytes
                    lastRateBytesPerSecond = rate
                }
            }
            val r = rate
            if (total != null && r != null && r > 0.0) {
                val raw = max(0.0, (total - bytes) / r)
                val anchor = anchorEta
                if (anchor == null || kotlin.math.abs(raw - anchor) > STABLE_BAND * anchor + STABLE_SLACK_S) {
                    anchorEta = raw
                    anchorAtMs = nowMs
                }
                if (!etaShown && nowMs - firstAtMs >= MIN_ELAPSED_MS && nowMs - anchorAtMs >= STABLE_MS) etaShown = true
                if (etaShown) eta = kotlin.math.ceil(raw).toLong()
            }
        }
        val percent = when {
            bytes != null && total != null -> (bytes * 100 / total).toInt().coerceIn(0, 100)
            else -> null
        }
        return ModelSetupStripUiState(
            phase = ModelSetupPhase.DOWNLOADING,
            modelId = id,
            modelName = name,
            percent = percent,
            downloadedBytes = bytes,
            totalBytes = total,
            bytesPerSecond = rate,
            etaSeconds = eta,
        )
    }

    private fun resetRate() {
        rateModelId = null
        rate = null
        anchorEta = null
        anchorAtMs = 0L
        lastBytes = 0L
        etaShown = false
    }

    companion object {
        /** Readings closer than this are merged (the service reports about every 500 ms). */
        const val MIN_SAMPLE_GAP_MS = 400L
        const val RATE_TIME_CONSTANT_MS = 8_000.0
        /** No time left during the first seconds (TCP ramp-up, the NPU runtime before the model). */
        const val MIN_ELAPSED_MS = 5_000L
        /** The estimate stayed within this fraction (plus [STABLE_SLACK_S]) of its anchor for [STABLE_MS]. */
        const val STABLE_BAND = 0.25
        const val STABLE_SLACK_S = 5.0
        const val STABLE_MS = 3_000L
        /** No measurement for this phone: a typical preparation (Fold6 GPU 43 s, A35 CPU 29-43 s, moto g05 48 s). */
        const val DEFAULT_PREPARE_SECONDS = 60.0

        /** "About N min" for a preparation of [seconds] (at least 1). */
        fun prepareMinutes(seconds: Double?): Int =
            max(1, kotlin.math.ceil((seconds ?: DEFAULT_PREPARE_SECONDS) / 60.0).toInt())
    }
}

/**
 * The model download/preparation strip's single state for the shared UI (glasses dashboard). Platforms [publish] their
 * download service's readings and set [retryHandler]; call from the main thread.
 */
object ModelSetupProgressHub {
    private val tracker = ModelSetupTracker()
    private val clock = TimeSource.Monotonic.markNow()
    private val _state = MutableStateFlow<ModelSetupStripUiState?>(null)
    val state: StateFlow<ModelSetupStripUiState?> = _state.asStateFlow()

    /** Starts the download of a model again (Android: ModelDownloadForegroundService.startDownload); null: no Retry. */
    var retryHandler: ((modelId: String) -> Unit)? = null

    /** The last measured download rate in this process (bytes/s), for the download-time estimate before the next one. */
    val lastRateBytesPerSecond: Double? get() = tracker.lastRateBytesPerSecond

    fun publish(sample: ModelSetupSample) {
        val next = tracker.update(sample, clock.elapsedNow().inWholeMilliseconds)
        _state.value = next?.let { if (it.phase == ModelSetupPhase.FAILED && retryHandler == null) it.copy(canRetry = false) else it }
    }

    fun dismiss() {
        tracker.dismiss()
        _state.value = null
    }

    fun retry() {
        val current = _state.value ?: return
        dismiss()
        retryHandler?.invoke(current.modelId)
    }
}
