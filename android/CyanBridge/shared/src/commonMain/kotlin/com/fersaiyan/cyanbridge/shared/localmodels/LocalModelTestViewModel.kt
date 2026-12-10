package com.fersaiyan.cyanbridge.shared.localmodels

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.fersaiyan.cyanbridge.localmodels.benchmark.LocalModelBenchmarkMeasurement
import com.fersaiyan.cyanbridge.localmodels.benchmark.LocalModelBenchmarkProgress
import com.fersaiyan.cyanbridge.shared.format.formatFixed
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import com.fersaiyan.cyanbridge.shared.generated.resources.*
import org.jetbrains.compose.resources.getString

data class LocalModelTestUiState(
    val modelName: String = "Local model",
    val runtime: String = "",
    val requestedBackend: String = "",
    val running: Boolean = false,
    val phase: String = "Starting",
    val mtpSupported: Boolean? = null,
    val mtpOff: LocalModelBenchmarkMeasurement? = null,
    val mtpOn: LocalModelBenchmarkMeasurement? = null,
    val recommendation: String = "",
    val speedDeltaPercent: Double? = null,
    val note: String = "",
    val error: String = "",
    /** Prompt processing rate of the baseline run (prompt tokens / time to first token); null when not measured. */
    val baselinePrefillTokensPerSecond: Double? = null,
    /** Generation rate after the first token; null when not measured. */
    val baselineDecodeTokensPerSecond: Double? = null,
    val baselineFirstTokenMs: Long? = null,
    val baselineElapsedMs: Long? = null,
    /** True once a baseline run finished, measured or not. */
    val baselineDone: Boolean = false,
)

/** The installed model a performance test runs on, with its saved runtime and backend labels. */
data class LocalModelTestTarget(
    val modelName: String,
    val runtime: String,
    val backend: String,
    /** LiteRT-LM packages get the MTP on/off comparison; other runtimes a baseline run. */
    val liteRt: Boolean,
)

/**
 * One baseline generation. [generatedTokens] is 0 when no generation ran (nothing to measure);
 * [firstTokenMs] is the time from the request to the first streamed token, null when none streamed.
 */
data class LocalModelBaseline(
    val generatedTokens: Int,
    val elapsedMs: Long,
    val fallbackReason: String?,
    val promptTokens: Int = 0,
    val firstTokenMs: Long? = null,
) {
    /** Prompt tokens per second up to the first token, or null when the run is too short to time. */
    val prefillTokensPerSecond: Double?
        get() {
            val ttft = firstTokenMs ?: return null
            if (promptTokens <= 0 || generatedTokens <= 0 || ttft < MIN_MEASURED_MS) return null
            return promptTokens * 1000.0 / ttft
        }

    /** Tokens per second after the first one, or null when fewer than two tokens or too short to time. */
    val decodeTokensPerSecond: Double?
        get() {
            val ttft = firstTokenMs ?: return null
            val decodeMs = elapsedMs - ttft
            if (generatedTokens < 2 || decodeMs < MIN_MEASURED_MS) return null
            return (generatedTokens - 1) * 1000.0 / decodeMs
        }

    companion object {
        /** Shorter spans are timer noise, not a rate (a 1 ms span once showed as "1000 tok/s"). */
        const val MIN_MEASURED_MS = 20L
    }
}

/** The device runtimes behind the model performance test. */
interface LocalModelTestRunner {
    /** The requested (or selected) installed model; null when it is not installed. */
    fun target(): LocalModelTestTarget?
    suspend fun releaseActiveModel()

    /** Runs the LiteRT MTP comparison; [onProgress] may be called from any thread. */
    suspend fun runComparison(onProgress: (LocalModelBenchmarkProgress) -> Unit)

    /** Loads the model on its runtime and runs one warm-up prompt. */
    suspend fun runBaseline(): LocalModelBaseline

    /** Remembers the outcome for the local models screen. */
    fun saveSummary(summary: String)
}

internal fun signedPercent(value: Double): String = formatFixed(value, 1, plusSign = true) + "%"

/** Measures the selected local model: MTP on/off for LiteRT-LM, a baseline for other runtimes. */
class LocalModelTestViewModel(private val runner: LocalModelTestRunner) : ViewModel() {
    private val _state = MutableStateFlow(LocalModelTestUiState())
    val state: StateFlow<LocalModelTestUiState> = _state.asStateFlow()
    private var started = false

    /** Applies benchmark progress in arrival order (some phase texts are loaded asynchronously). */
    private val progressMutex = Mutex()

    fun start() {
        if (started) return
        started = true
        val target = runner.target()
        if (target == null) {
            _state.update {
                it.copy(running = false, phase = "Unable to start", error = "Select an installed model before running the test.")
            }
            return
        }
        _state.value = LocalModelTestUiState(
            modelName = target.modelName,
            runtime = target.runtime,
            requestedBackend = target.backend,
            running = true,
            phase = "Preparing test",
        )
        viewModelScope.launch {
            runCatching {
                if (target.liteRt) runLiteRtTest() else runBaselineTest(target)
            }.onFailure { error ->
                val failed = getString(Res.string.i18n_modeltest_phase_failed)
                _state.update {
                    it.copy(running = false, phase = failed, error = error.message ?: error::class.simpleName.orEmpty())
                }
            }
        }
    }

    private suspend fun runLiteRtTest() {
        _state.update { it.copy(phase = "Releasing active model resources") }
        runner.releaseActiveModel()
        runner.runComparison { progress ->
            viewModelScope.launch { progressMutex.withLock { _state.value = _state.value.apply(progress) } }
        }
    }

    private suspend fun LocalModelTestUiState.apply(progress: LocalModelBenchmarkProgress): LocalModelTestUiState = when (progress) {
        LocalModelBenchmarkProgress.InspectingModel -> copy(phase = getString(Res.string.i18n_modeltest_phase_inspecting))
        is LocalModelBenchmarkProgress.CapabilityReady -> copy(
            mtpSupported = progress.mtpSupported,
            phase = if (progress.mtpSupported) "MTP supported — preparing comparison" else "MTP not supported — measuring baseline",
        )
        is LocalModelBenchmarkProgress.WarmingUp ->
            copy(phase = getString(Res.string.i18n_modeltest_phase_warming_up, progress.mtpEnabled.onOff()))
        is LocalModelBenchmarkProgress.Measuring ->
            copy(phase = getString(Res.string.i18n_modeltest_phase_measuring, progress.mtpEnabled.onOff()))
        is LocalModelBenchmarkProgress.MeasurementReady ->
            if (progress.mtpEnabled) copy(mtpOn = progress.measurement) else copy(mtpOff = progress.measurement)
        is LocalModelBenchmarkProgress.Finished -> {
            val result = progress.result
            val summary = buildString {
                append("MTP ")
                append(if (result.mtpSkippedReason != null) "not used" else if (result.recommendMtp) "recommended" else "not recommended")
                if (result.mtpOnTimedOut) append(" (MTP on timed out)")
                result.decodeSpeedChangePercent?.let { append(" (${signedPercent(it)} decode speed)") }
            }
            runner.saveSummary(summary.trim())
            copy(
                running = false,
                phase = "Test complete",
                mtpSupported = result.mtpSupported,
                mtpOff = result.mtpOff,
                mtpOn = result.mtpOn,
                recommendation = when {
                    result.mtpSkippedReason != null -> result.mtpSkippedReason
                    !result.mtpSupported ->
                        "This model package does not contain MTP/speculative decoding support. Automatic mode will keep MTP off."
                    result.mtpOnTimedOut ->
                        "The MTP-on test did not finish within 120 seconds. Automatic will keep MTP off for this model and backend on this device."
                    result.mtpOnFailure != null ->
                        "The MTP-on test could not finish. Automatic will keep MTP off for this model and backend on this device."
                    result.recommendMtp -> "Automatic will enable MTP for this model and backend on this device."
                    else -> "Automatic will keep MTP off for this model and backend on this device."
                },
                speedDeltaPercent = result.decodeSpeedChangePercent,
                note = result.mtpOnFailure.orEmpty(),
            )
        }
    }

    private suspend fun runBaselineTest(target: LocalModelTestTarget) {
        val loading = getString(Res.string.i18n_modeltest_phase_loading, target.runtime)
        val comparisonNote = getString(Res.string.i18n_modeltest_note_comparison_litert_only)
        _state.update {
            it.copy(
                mtpSupported = false,
                phase = loading,
                note = comparisonNote,
            )
        }
        val result = runner.runBaseline()
        val prefill = result.prefillTokensPerSecond
        val decode = result.decodeTokensPerSecond
        val unmeasured = if (prefill == null && decode == null) getString(Res.string.i18n_modeltest_note_not_measured) else null
        val complete = getString(Res.string.i18n_modeltest_phase_complete)
        val timingNote = getString(Res.string.i18n_modeltest_note_timing)
        _state.update {
            it.copy(
                running = false,
                phase = complete,
                note = listOfNotNull(result.fallbackReason, unmeasured).joinToString(" ").ifBlank { timingNote },
                baselinePrefillTokensPerSecond = prefill,
                baselineDecodeTokensPerSecond = decode,
                baselineFirstTokenMs = result.firstTokenMs?.takeIf { result.generatedTokens > 0 },
                baselineElapsedMs = result.elapsedMs.takeIf { result.generatedTokens > 0 },
                baselineDone = true,
            )
        }
    }

    private suspend fun Boolean.onOff() =
        if (this) getString(Res.string.i18n_modeltest_on) else getString(Res.string.i18n_modeltest_off)
}
