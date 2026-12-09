package com.fersaiyan.cyanbridge.ai.speaker

import com.fersaiyan.cyanbridge.shared.diagnostics.DiagnosticEvents
import com.fersaiyan.cyanbridge.shared.diagnostics.DiagnosticSubsystem
import com.fersaiyan.cyanbridge.shared.format.formatFixed
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.time.TimeSource

/** One opened speaker model: exactly one [SpeakerModelSpec.windowSamples] window of PCM in [-1, 1] -> raw embedding. */
interface SpeakerWindowModel {
    val spec: SpeakerModelSpec

    fun embed(window: FloatArray): FloatArray

    fun close()
}

/** The platform side of [VoiceProfileEngine]: which model to use, whether it is installed, and how to open it. */
interface SpeakerModelHost {
    /** The model questions are checked with now (Android: VoiceProfile.activeSpec). May start a download. */
    fun activeSpec(): SpeakerModelSpec

    /** [spec] (and its front end) is downloaded and verified. */
    fun isInstalled(spec: SpeakerModelSpec): Boolean

    /** Opens [spec]; null when it is not installed. Throws when the runtime cannot load it. */
    fun open(spec: SpeakerModelSpec): SpeakerWindowModel?

    /**
     * A GPU or NPU model failed to load: remember it (for this app build) so [activeSpec] moves on to the next model,
     * and fetch that one if needed. Android: SpeakerModels.markGpuBroken / markNpuBroken.
     */
    fun onAcceleratedModelFailed(spec: SpeakerModelSpec, error: Throwable)
}

/**
 * "Answer only my voice" for platforms on the common code path (iOS). The same steps, thresholds, fail-open reasons
 * and log lines as Android's `VoiceProfile` object (app/.../ai/speaker/VoiceProfile.kt), over [VoiceprintStore] and a
 * [SpeakerModelHost]. The math is [SpeakerMath] and [SpeakerGatePolicy], shared with Android.
 */
class VoiceProfileEngine(
    val store: VoiceprintStore,
    private val host: SpeakerModelHost,
    private val now: () -> Long,
    private val log: (String) -> Unit = {},
    private val worker: CoroutineDispatcher = Dispatchers.Default,
) {
    private val modelLock = Mutex()
    private var model: SpeakerWindowModel? = null

    fun isEnrolled(): Boolean = store.isEnrolled()

    fun activeSpec(): SpeakerModelSpec = host.activeSpec()

    fun isInstalled(spec: SpeakerModelSpec): Boolean = host.isInstalled(spec)

    /** Embeds each phrase's speech windows. Used for the template and the enrollment consistency check. */
    suspend fun embedPhrases(phrases: List<ShortArray>, spec: SpeakerModelSpec): List<List<FloatArray>>? =
        withModel(spec) { m ->
            phrases.map { pcm -> SpeakerMath.windows(SpeakerMath.trimToSpeech(pcm), spec.windowSamples).map(m::embed) }
        }

    /** Builds (or returns) the template for [spec] from the stored enrollment phrases. */
    suspend fun ensureTemplate(spec: SpeakerModelSpec = activeSpec()): TemplateResult {
        store.loadTemplate(spec.id)?.let { return TemplateResult.Ready(it) }
        val info = store.info() ?: return TemplateResult.NotEnrolled
        val phrases = store.loadPhrases(info.phraseCount) ?: return TemplateResult.NotEnrolled
        return try {
            val perPhrase = embedPhrases(phrases, spec) ?: return TemplateResult.ModelMissing(spec)
            saveTemplate(spec, perPhrase)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            log("Template build failed: ${error::class.simpleName}")
            TemplateResult.Failed(error.message ?: error::class.simpleName ?: "error")
        }
    }

    /** Saves the template for [spec] from per-phrase window embeddings of the committed enrollment. */
    fun saveTemplate(spec: SpeakerModelSpec, perPhrase: List<List<FloatArray>>): TemplateResult {
        val template = buildTemplate(spec, perPhrase, now()) ?: return TemplateResult.Failed("No usable speech in the enrollment phrases")
        store.saveTemplate(template)
        log("Template ready model=${spec.id} windows=${template.windows} minLeaveOneOut=${fmt(template.minLeaveOneOut)}")
        return TemplateResult.Ready(template)
    }

    /**
     * Scores [pcm] against the enrolled template, or returns null when there is nothing to score.
     * At most [SpeakerGatePolicy.MAX_WINDOWS] windows are embedded. [cached]: window scores made while the question was
     * recorded ([StreamingSpeakerScorer]), by first sample in [pcm]; those windows are not embedded again (Android
     * VoiceProfile.score with its cache).
     */
    suspend fun score(
        pcm: ShortArray,
        spec: SpeakerModelSpec = activeSpec(),
        cached: Map<Int, Float> = emptyMap(),
    ): SpeakerScore? {
        val template = (ensureTemplate(spec) as? TemplateResult.Ready)?.template ?: return null
        val bounds = SpeakerMath.speechBounds(pcm) ?: return null
        val speech = pcm.copyOfRange(bounds.first, bounds.last + 1)
        // The same windows as SpeakerGatePolicy.scoringWindows, by start offset so scores made while recording count;
        // null is the single tiled window of speech shorter than one window.
        val starts = SpeakerMath.windowStarts(speech.size, spec.windowSamples, minSamples = SpeakerGatePolicy.MIN_SCORED_SAMPLES)
        val picked: List<Int?> = if (starts == null) listOf(null) else SpeakerGatePolicy.spread(starts)
        if (picked.isEmpty()) return null
        val started = TimeSource.Monotonic.markNow()
        var reused = 0
        val scores = withModel(spec) { m ->
            picked.map { start ->
                start?.let { cached[bounds.first + it] }?.also { reused++ } ?: SpeakerMath.cosine(
                    m.embed(
                        if (start == null) {
                            SpeakerMath.windows(speech, spec.windowSamples, minSamples = SpeakerGatePolicy.MIN_SCORED_SAMPLES).single()
                        } else {
                            SpeakerMath.window(speech, start, spec.windowSamples)
                        },
                    ),
                    template.vector,
                )
            }
        } ?: return null
        if (cached.isNotEmpty()) log("SPEAKER_GATE_STREAM windows=${scores.size} reused=$reused")
        return SpeakerScore(
            modelId = spec.id,
            score = scores.average().toFloat(),
            maxWindow = scores.max(),
            windows = scores.size,
            speechMs = speech.size * 1000L / SpeakerMath.SAMPLE_RATE,
            elapsedMs = started.elapsedNow().inWholeMilliseconds,
        )
    }

    /**
     * "Answer only my voice" for one recorded question (16 kHz PCM16). Call only while the filter is active (enrolled
     * and switched on). Logs numbers only and appends them to the private calibration log.
     */
    suspend fun check(
        pcm: ShortArray,
        flow: String,
        spec: SpeakerModelSpec = activeSpec(),
        /** Window scores made while recording with [spec] ([StreamingSpeakerScorer]); the verdict rules are the same. */
        cached: Map<Int, Float> = emptyMap(),
    ): SpeakerCheck {
        val first = checkWith(pcm, flow, spec, cached)
        if (first.reason != "model_missing") return first
        // The preferred model could not run here (a GPU build that fails to load is marked broken while this check
        // runs): check with the model that replaces it now instead of letting the question through unchecked.
        val fallback = activeSpec()
        return if (fallback.id != spec.id || fallback.fileName != spec.fileName) checkWith(pcm, flow, fallback) else first
    }

    private suspend fun checkWith(
        pcm: ShortArray,
        flow: String,
        spec: SpeakerModelSpec,
        cached: Map<Int, Float> = emptyMap(),
    ): SpeakerCheck {
        val result = try {
            when {
                !host.isInstalled(spec) -> SpeakerCheck(true, "model_missing")
                SpeakerMath.voicedMs(pcm) < SpeakerGatePolicy.MIN_SPEECH_MS -> SpeakerCheck(true, "too_short")
                else -> when (val template = ensureTemplate(spec)) {
                    is TemplateResult.Ready -> {
                        val score = score(pcm, spec, cached)
                        if (score == null) {
                            SpeakerCheck(true, "too_short")
                        } else {
                            val verdict = SpeakerGatePolicy.verdict(spec, score.score)
                            SpeakerCheck(verdict != SpeakerVerdict.NOT_WEARER, verdict.name.lowercase(), score)
                        }
                    }
                    is TemplateResult.ModelMissing -> SpeakerCheck(true, "model_missing")
                    TemplateResult.NotEnrolled -> SpeakerCheck(true, "not_enrolled")
                    is TemplateResult.Failed -> SpeakerCheck(true, "template_failed")
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            log("Speaker check failed: ${error::class.simpleName}")
            SpeakerCheck(true, "error")
        }
        val s = result.score
        log(
            "SPEAKER_GATE flow=$flow model=${spec.id} answer=${result.answer} reason=${result.reason} " +
                "score=${s?.let { fmt(it.score) }} max=${s?.let { fmt(it.maxWindow) }} windows=${s?.windows} " +
                "speechMs=${s?.speechMs ?: SpeakerMath.voicedMs(pcm)} elapsedMs=${s?.elapsedMs} " +
                "blockBelow=${fmt(spec.blockBelow)} wearerAt=${fmt(spec.wearerAt)}",
        )
        DiagnosticEvents.info(
            DiagnosticSubsystem.QUESTION, "speaker check",
            buildMap {
                put("flow", flow)
                put("answer", result.answer.toString())
                put("reason", result.reason)
                s?.let { put("score", fmt(it.score)); put("windows", it.windows.toString()); put("ms", it.elapsedMs.toString()) }
            },
        )
        if (s != null) {
            store.appendObservation(
                listOf(now(), flow, s.modelId, fmt(s.score), fmt(s.maxWindow), s.windows, s.speechMs, result.reason).joinToString(","),
            )
        }
        return result
    }

    /** Cosine of one window against [spec]'s template, or null without a template or model (scoring while recording). */
    suspend fun windowScore(spec: SpeakerModelSpec, window: FloatArray): Float? {
        val template = (ensureTemplate(spec) as? TemplateResult.Ready)?.template ?: return null
        return withModel(spec) { model -> SpeakerMath.cosine(model.embed(window), template.vector) }
    }

    /** Loads the model and template ahead of a question, so the check after it only embeds. */
    suspend fun prewarm(spec: SpeakerModelSpec = activeSpec()) {
        try {
            if (ensureTemplate(spec) is TemplateResult.Ready) withModel(spec) { }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            log("Speaker prewarm failed: ${error::class.simpleName}")
        }
    }

    /** Releases the cached model (for example on low memory or after the profile is deleted). */
    suspend fun release() = modelLock.withLock {
        model?.close()
        model = null
    }

    private suspend fun <T> withModel(spec: SpeakerModelSpec, block: (SpeakerWindowModel) -> T): T? =
        withContext(worker) {
            modelLock.withLock {
                val current = model?.takeIf { it.spec.id == spec.id && it.spec.fileName == spec.fileName } ?: run {
                    model?.close()
                    model = null
                    if (!host.isInstalled(spec)) return@withLock null
                    val opened = if (spec.gpu || spec.npu) {
                        try {
                            host.open(spec)
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (error: Throwable) {
                            // Skip this model from now on (this app build) and use the next one; same as Android.
                            log("${spec.displayName} failed to load: ${error.message}")
                            host.onAcceleratedModelFailed(spec, error)
                            return@withLock null
                        }
                    } else {
                        host.open(spec)
                    } ?: return@withLock null
                    opened.also { model = it }
                }
                block(current)
            }
        }

    companion object {
        /**
         * The template from per-phrase window embeddings: mean of L2-normalised embeddings, with the leave-one-out
         * minimum when at least two phrases have speech. Null when no window has speech.
         */
        fun buildTemplate(spec: SpeakerModelSpec, perPhrase: List<List<FloatArray>>, createdAtMs: Long): SpeakerTemplate? {
            val all = perPhrase.flatten()
            if (all.isEmpty()) return null
            val leaveOneOut = perPhrase.filter { it.isNotEmpty() }
                .takeIf { it.size >= 2 }?.let(SpeakerMath::leaveOneOutScores).orEmpty()
            return SpeakerTemplate(
                modelId = spec.id,
                vector = SpeakerMath.template(all),
                windows = all.size,
                minLeaveOneOut = leaveOneOut.minOrNull() ?: Float.NaN,
                createdAtMs = createdAtMs,
            )
        }

        internal fun fmt(value: Float): String = if (value.isNaN()) "NaN" else formatFixed(value.toDouble(), 4)
    }
}
