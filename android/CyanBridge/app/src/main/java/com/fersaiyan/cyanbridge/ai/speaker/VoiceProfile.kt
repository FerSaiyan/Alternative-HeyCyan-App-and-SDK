package com.fersaiyan.cyanbridge.ai.speaker

import android.content.Context
import android.util.Log
import com.fersaiyan.cyanbridge.shared.prefs.AssistantPrefs.QuestionRouting
import com.fersaiyan.cyanbridge.shared.prefs.get
import com.fersaiyan.cyanbridge.shared.prefs.set
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale

/**
 * Entry point for the wearer's voice profile. With "Answer only my voice" on (the default once
 * enrolled), [check] scores each spoken question against the template; a confident other voice is
 * not answered. Each scored question appends its numbers to a private calibration log, so the
 * thresholds ([SpeakerModelSpec.blockBelow]) can be refit on the real glasses microphone.
 */
object VoiceProfile {
    private const val TAG = "VoiceProfile"
    private const val OBSERVATION_LOG_LIMIT = 500

    private val embedderLock = Mutex()
    private var embedder: SpeakerEmbedder? = null

    fun store(context: Context) = VoiceEnrollmentStore(context.applicationContext)

    fun isEnrolled(context: Context) = store(context).isEnrolled()

    /** The user's "Answer only my voice" switch (meaningful only while enrolled). */
    fun answerOnlyMyVoice(context: Context): Boolean = QuestionRouting.answerOnlyMyVoice[context]

    fun setAnswerOnlyMyVoice(context: Context, enabled: Boolean) {
        QuestionRouting.answerOnlyMyVoice[context] = enabled
    }

    /** Questions are checked: a profile is enrolled and "Answer only my voice" is on. Reads disk. */
    fun filterActive(context: Context): Boolean = answerOnlyMyVoice(context) && isEnrolled(context)

    fun delete(context: Context) {
        store(context).deleteAll()
        Log.i(TAG, "Voice profile deleted")
    }

    /** Embeds each phrase's speech windows. Used for the template and the enrollment consistency check. */
    suspend fun embedPhrases(context: Context, phrases: List<ShortArray>, spec: SpeakerModelSpec): List<List<FloatArray>>? =
        withEmbedder(context, spec) { model ->
            phrases.map { pcm ->
                SpeakerMath.windows(SpeakerMath.trimToSpeech(pcm), spec.windowSamples).map(model::embed)
            }
        }

    /** Builds (or returns) the template for [spec] from the stored enrollment phrases. */
    suspend fun ensureTemplate(context: Context, spec: SpeakerModelSpec = activeSpec(context)): TemplateResult {
        val store = store(context)
        store.loadTemplate(spec.id)?.let { return TemplateResult.Ready(it) }
        val info = store.info() ?: return TemplateResult.NotEnrolled
        val phrases = store.loadPhrases(info.phraseCount) ?: return TemplateResult.NotEnrolled
        return try {
            val perPhrase = embedPhrases(context, phrases, spec) ?: return TemplateResult.ModelMissing(spec)
            saveTemplate(context, spec, perPhrase)
        } catch (error: Exception) {
            Log.w(TAG, "Template build failed: ${error.javaClass.simpleName}")
            TemplateResult.Failed(error.message ?: error.javaClass.simpleName)
        }
    }

    /** Saves the template for [spec] from per-phrase window embeddings of the committed enrollment. */
    fun saveTemplate(context: Context, spec: SpeakerModelSpec, perPhrase: List<List<FloatArray>>): TemplateResult {
        val all = perPhrase.flatten()
        if (all.isEmpty()) return TemplateResult.Failed("No usable speech in the enrollment phrases")
        val leaveOneOut = perPhrase.filter { it.isNotEmpty() }
            .takeIf { it.size >= 2 }?.let(SpeakerMath::leaveOneOutScores).orEmpty()
        val template = SpeakerTemplate(
            modelId = spec.id,
            vector = SpeakerMath.template(all),
            windows = all.size,
            minLeaveOneOut = leaveOneOut.minOrNull() ?: Float.NaN,
            createdAtMs = System.currentTimeMillis(),
        )
        store(context).saveTemplate(template)
        Log.i(TAG, "Template ready model=${spec.id} windows=${all.size} minLeaveOneOut=${fmt(template.minLeaveOneOut)}")
        return TemplateResult.Ready(template)
    }

    /**
     * Scores [pcm] against the enrolled template, or returns null when there is nothing to score.
     * At most [SpeakerGatePolicy.MAX_WINDOWS] windows are embedded.
     */
    suspend fun score(
        context: Context,
        pcm: ShortArray,
        spec: SpeakerModelSpec = activeSpec(context),
        /** Window scores already computed while recording ([StreamingSpeakerCheck]), by the window's first sample in [pcm]. */
        cached: Map<Int, Float> = emptyMap(),
    ): SpeakerScore? {
        val template = (ensureTemplate(context, spec) as? TemplateResult.Ready)?.template ?: return null
        val bounds = SpeakerMath.speechBounds(pcm) ?: return null
        val speech = pcm.copyOfRange(bounds.first, bounds.last + 1)
        // The same windows as SpeakerGatePolicy.scoringWindows, by start offset so scores made while recording count.
        val starts = SpeakerMath.windowStarts(speech.size, spec.windowSamples, minSamples = SpeakerGatePolicy.MIN_SCORED_SAMPLES)
        val picked: List<Int?> = if (starts == null) listOf(null) else SpeakerGatePolicy.spread(starts)
        if (picked.isEmpty()) return null
        val started = System.nanoTime()
        var reused = 0
        val scores = withEmbedder(context, spec) { model ->
            picked.map { start ->
                start?.let { cached[bounds.first + it] }?.also { reused++ } ?: SpeakerMath.cosine(
                    model.embed(if (start == null) SpeakerMath.windows(speech, spec.windowSamples, minSamples = SpeakerGatePolicy.MIN_SCORED_SAMPLES).single() else SpeakerMath.window(speech, start, spec.windowSamples)),
                    template.vector,
                )
            }
        } ?: return null
        if (cached.isNotEmpty()) Log.i(TAG, "SPEAKER_GATE_STREAM windows=${scores.size} reused=$reused")
        return SpeakerScore(
            modelId = spec.id,
            score = scores.average().toFloat(),
            maxWindow = scores.max(),
            windows = scores.size,
            speechMs = speech.size * 1000L / SpeakerMath.SAMPLE_RATE,
            elapsedMs = (System.nanoTime() - started) / 1_000_000,
        )
    }

    /**
     * "Answer only my voice" for one recorded question (16 kHz PCM16). Call only while
     * [filterActive]. Logs numbers only and appends them to the private calibration log.
     */
    suspend fun check(
        context: Context,
        pcm: ShortArray,
        flow: String,
        spec: SpeakerModelSpec = activeSpec(context),
        /** Window scores made while recording with [spec] ([StreamingSpeakerCheck]); the verdict rules are the same. */
        cached: Map<Int, Float> = emptyMap(),
    ): SpeakerCheck {
        val first = checkWith(context, pcm, flow, spec, cached)
        if (first.reason != "model_missing") return first
        // The preferred model could not run here (a GPU or NPU build that fails to load is marked broken while this
        // check runs): check with the model that replaces it now instead of letting the question through unchecked.
        // Without this the first question after such a failure, e.g. Walking Aid's goal answer, skipped the filter.
        val fallback = activeSpec(context)
        return if (fallback.id != spec.id || fallback.fileName != spec.fileName) checkWith(context, pcm, flow, fallback) else first
    }

    private suspend fun checkWith(
        context: Context,
        pcm: ShortArray,
        flow: String,
        spec: SpeakerModelSpec,
        cached: Map<Int, Float> = emptyMap(),
    ): SpeakerCheck {
        val result = try {
            when {
                withContext(Dispatchers.IO) { SpeakerModelStore.resolve(context, spec) } == null ->
                    SpeakerCheck(true, "model_missing")
                SpeakerMath.voicedMs(pcm) < SpeakerGatePolicy.MIN_SPEECH_MS -> SpeakerCheck(true, "too_short")
                else -> when (val template = ensureTemplate(context, spec)) {
                    is TemplateResult.Ready -> {
                        val score = score(context, pcm, spec, cached)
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
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Log.w(TAG, "Speaker check failed: ${error.javaClass.simpleName}")
            SpeakerCheck(true, "error")
        }
        val s = result.score
        Log.i(
            TAG,
            "SPEAKER_GATE flow=$flow model=${spec.id} answer=${result.answer} reason=${result.reason} " +
                "score=${s?.let { fmt(it.score) }} max=${s?.let { fmt(it.maxWindow) }} windows=${s?.windows} " +
                "speechMs=${s?.speechMs ?: SpeakerMath.voicedMs(pcm)} elapsedMs=${s?.elapsedMs} " +
                "blockBelow=${fmt(spec.blockBelow)} wearerAt=${fmt(spec.wearerAt)}",
        )
        com.fersaiyan.cyanbridge.shared.diagnostics.DiagnosticEvents.info(
            com.fersaiyan.cyanbridge.shared.diagnostics.DiagnosticSubsystem.QUESTION, "speaker check",
            buildMap {
                put("flow", flow)
                put("answer", result.answer.toString())
                put("reason", result.reason)
                s?.let { put("score", fmt(it.score)); put("windows", it.windows.toString()); put("ms", it.elapsedMs.toString()) }
            },
        )
        if (s != null) withContext(Dispatchers.IO) { appendObservation(store(context).observationLog(), flow, s, result.reason) }
        return result
    }

    /** Cosine of one window against [spec]'s template, or null without a template or model (scoring while recording). */
    suspend fun windowScore(context: Context, spec: SpeakerModelSpec, window: FloatArray): Float? {
        val template = (ensureTemplate(context, spec) as? TemplateResult.Ready)?.template ?: return null
        return withEmbedder(context, spec) { model -> SpeakerMath.cosine(model.embed(window), template.vector) }
    }

    /** Loads the model and template ahead of a question, so the check after it only embeds. */
    suspend fun prewarm(context: Context, spec: SpeakerModelSpec = activeSpec(context)) {
        runCatching {
            if (ensureTemplate(context, spec) is TemplateResult.Ready) withEmbedder(context, spec) { }
        }.onFailure { Log.w(TAG, "Speaker prewarm failed: ${it.javaClass.simpleName}") }
    }

    /**
     * The model questions are checked with: this phone's preferred model ([SpeakerModels.preferred], the NPU build
     * where there is one) once it is installed; until then the CPU model, while the preferred one downloads.
     */
    fun activeSpec(context: Context): SpeakerModelSpec {
        val preferred = SpeakerModels.preferred(context)
        if (preferred.id == SpeakerModels.DEFAULT.id || SpeakerModelStore.isInstalled(context, preferred)) return preferred
        SpeakerModelDownloads.start(context, preferred)
        return SpeakerModels.DEFAULT
    }

    /** Releases the cached interpreter (for example on low memory). */
    suspend fun release() = embedderLock.withLock {
        embedder?.close()
        embedder = null
    }

    private suspend fun <T> withEmbedder(context: Context, spec: SpeakerModelSpec, block: (SpeakerEmbedder) -> T): T? =
        withContext(Dispatchers.Default) {
            embedderLock.withLock {
                val current = embedder?.takeIf { it.spec.id == spec.id } ?: run {
                    embedder?.close()
                    embedder = null
                    val file = SpeakerModelStore.resolve(context, spec) ?: return@withLock null
                    if (spec.npu) {
                        try {
                            val artifact = checkNotNull(
                                com.fersaiyan.cyanbridge.localmodels.engine.NpuArtifacts.forDevice(
                                    context, com.fersaiyan.cyanbridge.localmodels.engine.NpuArtifacts.Model.WESPEAKER,
                                ),
                            ) { "No NPU build of ${spec.id} for this phone" }
                            NpuSpeakerEmbedder(spec, context, artifact, file)
                        } catch (error: Throwable) {
                            // Skip the NPU from now on (this app build): the GPU model next (same template), else the
                            // CPU model; fetch it if needed.
                            SpeakerModels.markNpuBroken(context)
                            val next = SpeakerModels.preferred(context)
                            Log.w(TAG, "NPU speaker model failed to load; using ${next.displayName}: ${error.message}")
                            SpeakerModelDownloads.start(context, next)
                            return@withLock null
                        }.also { embedder = it }
                    } else if (spec.gpu) {
                        try {
                            val frontEnd = checkNotNull(spec.frontEnd?.let { SpeakerModelStore.resolve(context, it) }) {
                                "${spec.id} front end is not installed"
                            }
                            GpuSpeakerEmbedder(spec, context, file, frontEnd)
                        } catch (error: Throwable) {
                            // Stay on the CPU model from now on (this app build); fetch it if needed.
                            Log.w(TAG, "GPU speaker model failed to load; using ${SpeakerModels.DEFAULT.id}: ${error.message}")
                            SpeakerModels.markGpuBroken(context)
                            SpeakerModelDownloads.start(context, SpeakerModels.DEFAULT)
                            return@withLock null
                        }.also { embedder = it }
                    } else {
                        LiteRtSpeakerEmbedder(spec, file).also { embedder = it }
                    }
                }
                block(current)
            }
        }

    private fun appendObservation(log: File, flow: String, score: SpeakerScore, verdict: String) {
        runCatching {
            log.parentFile?.mkdirs()
            val header = "timeMs,flow,model,score,max,windows,speechMs,verdict"
            val lines = if (log.isFile) log.readLines().filter { !it.startsWith("timeMs,") }.takeLast(OBSERVATION_LOG_LIMIT - 1) else emptyList()
            val row = listOf(
                System.currentTimeMillis(), flow, score.modelId, fmt(score.score), fmt(score.maxWindow),
                score.windows, score.speechMs, verdict,
            ).joinToString(",")
            log.writeText((listOf(header) + lines + row).joinToString("\n", postfix = "\n"))
        }
    }

    private fun fmt(value: Float) = String.format(Locale.US, "%.4f", value)
}
