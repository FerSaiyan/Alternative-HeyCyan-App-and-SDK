package com.fersaiyan.cyanbridge.hil

import android.content.Context
import android.os.BatteryManager
import android.os.PowerManager
import android.os.SystemClock
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.fersaiyan.cyanbridge.BuildConfig
import com.fersaiyan.cyanbridge.ai.image.GlassesQuestionTestHooks
import com.fersaiyan.cyanbridge.ai.questions.AssistantProviderQueries
import com.fersaiyan.cyanbridge.ai.questions.AssistantSpeaker
import com.fersaiyan.cyanbridge.ai.questions.LatencyExperiments
import com.fersaiyan.cyanbridge.ai.questions.QuestionMicrophone
import com.fersaiyan.cyanbridge.ai.speaker.EnrollmentInfo
import com.fersaiyan.cyanbridge.ai.speaker.SpeakerModelStore
import com.fersaiyan.cyanbridge.ai.speaker.SpeakerModels
import com.fersaiyan.cyanbridge.ai.speaker.VoiceProfile
import com.fersaiyan.cyanbridge.ai.vision.ImageQuestionDefaults
import com.fersaiyan.cyanbridge.localagent.memory.RagProfile
import com.fersaiyan.cyanbridge.localmodels.catalog.LocalModelCatalogEntry
import com.fersaiyan.cyanbridge.localmodels.catalog.LocalModelCatalogRepository
import com.fersaiyan.cyanbridge.localmodels.engine.LiteRtBenchProbe
import com.fersaiyan.cyanbridge.localmodels.engine.NpuArtifactDownloader
import com.fersaiyan.cyanbridge.localmodels.engine.NpuArtifacts
import com.fersaiyan.cyanbridge.localmodels.provider.LocalModelsProvider
import com.fersaiyan.cyanbridge.localmodels.session.LocalChatSessionManager
import com.fersaiyan.cyanbridge.localmodels.storage.InstalledLocalModel
import com.fersaiyan.cyanbridge.localmodels.settings.LocalComputeBackend
import com.fersaiyan.cyanbridge.localmodels.settings.LocalGenerationSettings
import com.fersaiyan.cyanbridge.localmodels.settings.LocalModelSettingsRepository
import com.fersaiyan.cyanbridge.localmodels.settings.LocalMtpMode
import com.fersaiyan.cyanbridge.localmodels.settings.LocalMtpSettingsRepository
import com.fersaiyan.cyanbridge.localmodels.storage.LocalModelStorageRepository
import com.fersaiyan.cyanbridge.localmodels.tts.MultilingualSpeechChunker
import com.fersaiyan.cyanbridge.shared.assistant.LivePhoto
import com.fersaiyan.cyanbridge.shared.assistant.SpokenAnswerStream
import com.fersaiyan.cyanbridge.shared.assistant.SpokenConversation
import com.fersaiyan.cyanbridge.shared.assistant.SpokenCue
import com.fersaiyan.cyanbridge.shared.assistant.SpokenDecisionParser
import com.fersaiyan.cyanbridge.shared.assistant.SpokenQuestionActions
import com.fersaiyan.cyanbridge.shared.assistant.SpokenQuestionBrain
import com.fersaiyan.cyanbridge.shared.assistant.SpokenQuestionFlow
import com.fersaiyan.cyanbridge.shared.assistant.SpokenQuestionSettings
import com.fersaiyan.cyanbridge.shared.assistant.SpokenQuestionSpeech
import com.fersaiyan.cyanbridge.shared.assistant.SpokenSessionTurn
import com.fersaiyan.cyanbridge.shared.assistant.WebSearchOutcome
import com.fersaiyan.cyanbridge.shared.audio.PcmEnergy
import com.fersaiyan.cyanbridge.shared.settings.AgentProviderType
import com.fersaiyan.cyanbridge.shared.prefs.get
import com.fersaiyan.cyanbridge.shared.prefs.set
import com.fersaiyan.cyanbridge.shared.prefs.remove
import com.google.ai.edge.litertlm.ExperimentalApi
import com.google.ai.edge.litertlm.ExperimentalFlags
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Collections

/**
 * Branch perf/early-start (2026-12-07): latency of a spoken (and photo) glasses question on the local model, measured
 * on Device Run with public fixtures only (Piper lessac TTS from the bench's fixture set, test photos from the assets).
 *
 * Modes (es_modes, comma separated), per backend in es_backends (NPU, GPU, CPU = MTP off as on dev-2.6.1, CPU_MTP):
 * - breakdown: the baseline method of SpokenLatencyTest (query() with the finished, padded recording; system turn
 *   cached), plus wall-clock marks inside the engine and LiteRT-LM's benchmark marks, to split the time to the first
 *   spoken character into lock/scheduling, audio encoder, prefill and the route-tag decode.
 * - encoder: the same call on 1, 2, 3, 5 and 8 s of speech and a silent clip (audio_executor mark).
 * - flag: the app's question path from the microphone on: QuestionMicrophone's capture loop over the fixture fed in
 *   real time (endpoint, voice check), the shared SpokenQuestionFlow, AssistantProviderQueries.query as
 *   AndroidSpokenQuestionPorts.decide calls it; the LatencyExperiments flag off vs on.
 * - resume: as flag, with a question that pauses 0.6 s in the middle (an early start that is cancelled).
 * - e2e: button press -> beep + "Ask." -> question -> first TTS chunk ready, with the model loaded and primed or
 *   loading from the press; voice questions and photo questions (photo at 1.5 s, or 2.7 s during the recording).
 * - gpuload: GPU loads (empty cache, cached, cached without the vision encoder, MTP off) with phase marks, cache files
 *   and I/O counters; the filtered logcat is saved for the phase split on the host.
 *
 * Arguments: es_dir (pushed fixtures/ and spk/), es_model, es_npu_model, es_sha, es_npu_sha, es_backends, es_modes,
 * es_reps (3), es_e2e_reps (2), es_flag_clips, es_e2e (scenarios), es_tentative_ms (500), es_cool_cap_s (180),
 * es_budget_min (50), es_out.
 */
@RunWith(AndroidJUnit4::class)
class EarlyStartLatencyTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context: Context get() = instrumentation.targetContext
    private val args get() = InstrumentationRegistry.getArguments()
    private val sessionStart = SystemClock.elapsedRealtime()
    private lateinit var results: File
    private lateinit var outDir: File
    private lateinit var stageDir: File
    private val providers by lazy { AssistantProviderQueries(context = { context }, languageTag = { "en" }) }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @OptIn(ExperimentalApi::class)
    @Test fun earlyStartLatency() = runBlocking<Unit> {
        val external = checkNotNull(context.getExternalFilesDir(null))
        outDir = File(args.getString("es_out") ?: File(external, "es-results").path).apply { mkdirs() }
        results = File(outDir, "es_results.jsonl")
        stageDir = File(external, "es-in").apply { mkdirs() }
        val start = thermal()
        emit("device", "model" to android.os.Build.MODEL, "soc" to "${android.os.Build.SOC_MANUFACTURER}|${android.os.Build.SOC_MODEL}",
            "sdk" to android.os.Build.VERSION.SDK_INT, "litertlm" to BuildConfig.LITERT_LM_VERSION, "version" to BuildConfig.VERSION_NAME,
            "ram_gb" to memTotalGb(), "ram_tier_gb" to com.fersaiyan.cyanbridge.localmodels.device.DeviceCapabilityService.ramTierGb(context),
            "advertised_mem_gb" to advertisedMemGb(), "cpus" to Runtime.getRuntime().availableProcessors(), "thermal" to JSONObject(start))
        runCatching { shell("logcat -G 16M") }
        shell("logcat -c")

        val dir = args.getString("es_dir") ?: "/data/local/tmp/es"
        val npuModel = args.getString("es_npu_model")?.let(::staged)?.let(::File)?.takeIf { it.isFile }
        val model = args.getString("es_model")?.let(::staged)?.let(::File)?.takeIf { it.isFile }
        assumeTrue("Requires es_model or es_npu_model", npuModel != null || model != null)
        ExperimentalFlags.enableBenchmark = true

        val npuEntry = LocalModelCatalogRepository.findById("gemma4-e2b-it-npu")!!
        val entry = LocalModelCatalogRepository.findById("gemma4-e2b-it-litert")!!
        val npuInstalled = npuModel?.let { LocalModelStorageRepository.registerCatalogModel(context, npuEntry, it, args.getString("es_npu_sha")) }
        val installed = model?.let { LocalModelStorageRepository.registerCatalogModel(context, entry, it, args.getString("es_sha")) }

        setUpVoiceProfile(dir)
        val cue = measureCue()

        val modes = (args.getString("es_modes") ?: "breakdown,encoder,flag,resume").split(',').map(String::trim)
        val backends = (args.getString("es_backends") ?: "NPU,GPU,CPU").split(',').map(String::trim)
        val budgetMin = args.getString("es_budget_min")?.toDouble() ?: 50.0
        val startTemp = start["battery_temp_c"] as Double
        if ("gpuload" in modes && installed != null) runSafely("gpuload") { gpuLoadProfile(installed, entry) }
        if ("loadphase" in modes && installed != null) runSafely("loadphase") { loadPhases(installed, entry) }
        if ("residency" in modes && installed != null) runSafely("residency") { residencyCost(installed, entry, npuInstalled, npuEntry) }
        if ("policy" in modes && installed != null) runSafely("policy") { residencyPolicy(installed, entry) }
        if ("cachesurvive" in modes && installed != null) runSafely("cachesurvive") { cacheSurvival(installed, entry) }
        if ("mtp" in modes && installed != null) runSafely("mtp") { mtpCompare(installed, entry) }
        if ("gpuweights" in modes && installed != null) runSafely("gpuweights") { gpuWeights(installed, entry) }
        if ("prepare" in modes && installed != null) runSafely("prepare") { prepareFlow(installed, entry) }
        if ("kvrestore" in modes && installed != null) runSafely("kvrestore") { kvRestore(installed, entry) }
        for ((index, name) in backends.withIndex()) {
            if ((SystemClock.elapsedRealtime() - sessionStart) / 60_000.0 > budgetMin) {
                emit("skipped", "backend" to name, "reason" to "time budget"); continue
            }
            val target = if (name == "NPU") npuInstalled else installed
            if (target == null) { emit("skipped", "backend" to name, "reason" to "no model"); continue }
            runSafely("backend $name") {
                cooldown(name, startTemp)
                prepareBackend(name, target, if (name == "NPU") npuEntry else entry)
                if ("breakdown" in modes) runSafely("breakdown $name") { breakdown(name, "as_is") }
                // A/B: the speaker model closed (no NPU vote of its own) vs open, as with "Answer only my voice" on.
                if ("breakdown_ab" in modes) {
                    runSafely("breakdown closed $name") { breakdown(name, "closed") }
                    runSafely("breakdown open $name") { breakdown(name, "open") }
                }
                if ("encoder" in modes) runSafely("encoder $name") { encoder(name) }
                if ("flag" in modes) runSafely("flag $name") { flagRuns(name, dir) }
                if ("resume" in modes) runSafely("resume $name") { resumeRuns(name, dir) }
                if ("e2e" in modes) runSafely("e2e $name") { e2e(name, dir, cue) }
            }
            emit("backend_end", "backend" to name, "mem" to memSnapshot("end_$name"), "lmk" to lmkKills())
            runCatching { LocalChatSessionManager.unload() }
            com.fersaiyan.cyanbridge.localmodels.engine.LocalVision.override = null
            saveLogcat("logcat_${index}_$name.txt")
        }
        emit("done", "thermal" to JSONObject(thermal()))
        scope.cancel()
    }

    // ---------------------------------------------------------------------------------------------- setup

    private suspend fun runSafely(label: String, block: suspend () -> Unit) {
        runCatching { block() }.onFailure {
            emit("failed", "what" to label, "error" to it.toString())
            it.printStackTrace()
        }
    }

    private suspend fun prepareBackend(name: String, model: InstalledLocalModel, entry: LocalModelCatalogEntry) {
        val backend = when (name.removeSuffix("_MTP")) {
            "NPU" -> LocalComputeBackend.NPU_EXPERIMENTAL
            "GPU" -> LocalComputeBackend.GPU
            else -> LocalComputeBackend.CPU
        }
        // CPU_HYBRID: CPU text model, GPU vision encoder (LocalVision test flag); CPU_HYBRID_QS also preloads at question start.
        com.fersaiyan.cyanbridge.localmodels.engine.LocalVision.override = name.startsWith("CPU_HYBRID")
        com.fersaiyan.cyanbridge.localmodels.engine.LocalVision.preload =
            if (name == "CPU_HYBRID_QS") com.fersaiyan.cyanbridge.localmodels.engine.LocalVision.Preload.AT_QUESTION_START
            else com.fersaiyan.cyanbridge.localmodels.engine.LocalVision.Preload.ON_PHOTO_SIGNAL
        LocalModelStorageRepository.setSelectedModelId(context, model.id)
        val settings = LocalGenerationSettings.defaultsFor(entry).copy(computeBackend = backend, computeBackendExplicit = true)
        LocalModelSettingsRepository.saveForModel(context, model.id, settings)
        // CPU: MTP always off (dev-2.6.1 447f8512, LiteRT-LM #4641); CPU_MTP keeps the 2.6.0 default.
        LocalMtpSettingsRepository.setMode(context, model.id, if (name == "CPU") LocalMtpMode.OFF else LocalMtpMode.AUTO)
        LiteRtBenchProbe.reset()
        val t = SystemClock.elapsedRealtime()
        val details = LocalModelsProvider().prepareSelectedModel(context)
        emit("load", "backend" to name, "load_s" to (SystemClock.elapsedRealtime() - t) / 1000.0, "details" to details?.toString(),
            "initialize_ms" to LiteRtBenchProbe.lastInitializeMs, "vision_on_gpu" to visionOnGpu())
        waitAudioWarm(name)
        prime(name)
        emit("resident", "backend" to name, "vision_on_gpu" to visionOnGpu(), "mem" to memSnapshot("resident_$name"), "lmk" to lmkKills())
    }

    private suspend fun waitAudioWarm(name: String) {
        val t = SystemClock.elapsedRealtime()
        while (!LiteRtBenchProbe.audioWarmDone && SystemClock.elapsedRealtime() - t < 90_000) delay(50)
        emit("audio_warm", "backend" to name, "done" to LiteRtBenchProbe.audioWarmDone, "wait_s" to (SystemClock.elapsedRealtime() - t) / 1000.0,
            "warm_ms" to LiteRtBenchProbe.lastAudioWarmMs)
    }

    private suspend fun prime(name: String) {
        val t = SystemClock.elapsedRealtime()
        LocalModelsProvider().primeSpokenSystemTurn(context, providers.spokenDecisionSystemTurn())
        val ready = waitCache(name, 60_000)
        emit("primed", "backend" to name, "ready" to ready, "wall_s" to (SystemClock.elapsedRealtime() - t) / 1000.0, "prime_ms" to LiteRtBenchProbe.lastPrimeMs)
    }

    private suspend fun waitCache(name: String, timeoutMs: Long): Boolean {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (SystemClock.elapsedRealtime() < deadline) {
            if (if (name.startsWith("CPU")) LiteRtBenchProbe.rootPrimed else LiteRtBenchProbe.spareReady) return true
            delay(25)
        }
        return false
    }

    /** Before each question: the cache the next question finds after the previous answer was spoken. */
    private suspend fun readyForQuestion(name: String): Double {
        val t = SystemClock.elapsedRealtime()
        if (!waitCache(name, 25_000)) {
            LocalModelsProvider().primeSpokenSystemTurn(context, providers.spokenDecisionSystemTurn())
            waitCache(name, 25_000)
        }
        delay(300)
        return (SystemClock.elapsedRealtime() - t) / 1000.0
    }

    private suspend fun cooldown(name: String, startTemp: Double) {
        val cap = (args.getString("es_cool_cap_s")?.toLong() ?: 180L) * 1000
        val t = SystemClock.elapsedRealtime()
        var now = thermal()
        while (!(now["thermal_status"] == 0 && (now["battery_temp_c"] as Double) <= startTemp + 1.0) && SystemClock.elapsedRealtime() - t < cap) {
            delay(15_000)
            now = thermal()
        }
        emit("cooldown", "backend" to name, "wait_s" to (SystemClock.elapsedRealtime() - t) / 1000.0, "thermal" to JSONObject(now))
    }

    /** Speaker models from es_dir/spk (the app's staging install), this phone's NPU build when it downloads, Piper enrollment. */
    private suspend fun setUpVoiceProfile(dir: String) {
        for (spec in listOf(SpeakerModels.WESPEAKER_INT8, SpeakerModels.GPU_FRONT_END, SpeakerModels.GPU)) {
            if (SpeakerModelStore.isInstalled(context, spec)) continue
            val staged = checkNotNull(SpeakerModelStore.stagedFile(context, spec))
            staged.parentFile?.mkdirs()
            shell("cp $dir/spk/${spec.fileName} ${staged.absolutePath}")
        }
        val npuSpec = SpeakerModels.npuFor(context)
        val artifact = NpuArtifacts.forDevice(context, NpuArtifacts.Model.WESPEAKER)
        val npu = if (npuSpec != null && artifact != null && !SpeakerModelStore.isInstalled(context, npuSpec)) {
            withTimeoutOrNull(120_000) {
                runCatching { NpuArtifactDownloader.install(context, artifact, SpeakerModelStore.installedFile(context, npuSpec)) }.isSuccess
            }
        } else null
        VoiceProfile.delete(context)
        val store = VoiceProfile.store(context)
        ENROLL.forEachIndexed { i, name -> store.savePendingPhrase(i, pcm(File(staged("$dir/fixtures/$name.wav")).readBytes())) }
        store.complete(EnrollmentInfo("en-US", "test", ENROLL.size, consentAtMs = 1L, completedAtMs = 1L))
        VoiceProfile.setAnswerOnlyMyVoice(context, true)
        val spec = VoiceProfile.activeSpec(context)
        VoiceProfile.prewarm(context, spec)
        emit("voice_profile", "filter_active" to VoiceProfile.filterActive(context), "spec" to spec.id, "file" to spec.fileName,
            "npu" to spec.npu, "gpu" to spec.gpu, "npu_download" to npu)
    }

    /** The "Ask." cue on this phone's TTS (the app speaks it after the beep); median of 3, seconds. */
    private suspend fun measureCue(): Double {
        val ready = CompletableDeferred<Boolean>()
        val tts = TextToSpeech(context) { ready.complete(it == TextToSpeech.SUCCESS) }
        val ok = withTimeoutOrNull(15_000) { ready.await() } == true
        val times = mutableListOf<Double>()
        if (ok) {
            tts.language = java.util.Locale.US
            repeat(3) { i ->
                val done = CompletableDeferred<Long>()
                var started = 0L
                tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(id: String?) { started = SystemClock.elapsedRealtime() }
                    override fun onDone(id: String?) { done.complete(SystemClock.elapsedRealtime()) }
                    @Deprecated("Deprecated in Java") override fun onError(id: String?) { done.complete(-1) }
                })
                val t = SystemClock.elapsedRealtime()
                tts.speak(ImageQuestionDefaults.questionCueForLanguage("en"), TextToSpeech.QUEUE_FLUSH, null, "cue$i")
                val end = withTimeoutOrNull(10_000) { done.await() } ?: -1
                if (end > 0) times += (end - t) / 1000.0
                emit("cue", "i" to i, "total_s" to if (end > 0) (end - t) / 1000.0 else null, "start_s" to if (started > 0) (started - t) / 1000.0 else null)
                delay(300)
            }
        }
        tts.shutdown()
        val median = times.sorted().getOrNull(times.size / 2) ?: 0.6
        emit("cue_summary", "tts_ok" to ok, "median_s" to median, "beep_s" to BEEP_S)
        return median
    }

    // ---------------------------------------------------------------------------------------------- task 1

    /** The baseline's padded clip: 0.5 s lead, the clip, 1.0 s of endpoint silence. */
    private fun paddedFile(pcm: ShortArray, name: String): File {
        val data = ShortArray(8_000) + pcm + ShortArray(16_000)
        return writeWav(File(context.cacheDir, "es_pad_$name.wav"), data)
    }

    private fun assetClip(stem: String): Pair<String, ShortArray> {
        val assets = instrumentation.context.assets
        val name = assets.list("glasses_questions").orEmpty().first { it.startsWith("en_") && it.substringAfter('_').substringBefore("__") == stem }
        return name to pcm(assets.open("glasses_questions/$name").use { it.readBytes() })
    }

    private fun fixture(dir: String, name: String): ShortArray = pcm(File(staged("$dir/fixtures/$name.wav")).readBytes())

    /** One query() exactly like SpokenLatencyTest, with engine marks. */
    private suspend fun timedQuery(name: String, label: String, wav: File, maxTokens: Int? = null): JSONObject {
        val raw = StringBuilder()
        var fed = 0
        var firstMsgNs = -1L
        var answerNs = -1L
        var ttsNs = -1L
        val chunker = MultilingualSpeechChunker(onChunkReady = { _, _ -> if (ttsNs < 0) ttsNs = SystemClock.elapsedRealtimeNanos() })
        chunker.startSession(1L)
        val t0Real = SystemClock.elapsedRealtimeNanos()
        val t0 = System.nanoTime()
        var answerNano = -1L
        val reply = runCatching {
            providers.query(
                userPrompt = "", providerType = AgentProviderType.LOCAL_AGENT, ragProfile = RagProfile.NONE,
                audioPath = wav.path, decisionRoutes = true, maxTokens = maxTokens,
                onToken = { delta ->
                    val ts = SystemClock.elapsedRealtimeNanos()
                    if (delta.isNotEmpty() && firstMsgNs < 0) firstMsgNs = ts
                    raw.append(delta)
                    val speakable = SpokenDecisionParser.speakablePrefix(raw.toString())
                    if (speakable.length > fed) {
                        if (answerNs < 0) { answerNs = ts; answerNano = System.nanoTime() }
                        chunker.append(speakable.substring(fed), 1L)
                        fed = speakable.length
                    }
                },
            )
        }
        val tEnd = SystemClock.elapsedRealtimeNanos()
        chunker.finish(1L)
        if (ttsNs < 0) ttsNs = SystemClock.elapsedRealtimeNanos()
        val text = reply.getOrNull().orEmpty()
        val b = LiteRtBenchProbe.lastBenchmark
        fun s(ns: Long) = if (ns < 0) null else (ns - t0Real) / 1e9
        fun n(ns: Long) = if (ns <= 0) null else (ns - t0) / 1e9
        val messages = LiteRtBenchProbe.messageNs.toList()
        return JSONObject(mapOf(
            "backend" to name, "clip" to label, "route" to SpokenDecisionParser.routeOf(text)?.tag, "source" to LiteRtBenchProbe.conversationSource,
            "first_msg_s" to s(firstMsgNs), "first_spoken_s" to s(answerNs), "tts_chunk_s" to s(ttsNs), "full_s" to (tEnd - t0Real) / 1e9,
            "generate_called_s" to n(LiteRtBenchProbe.tGenerateCalledNs), "locked_s" to n(LiteRtBenchProbe.tLockedNs),
            "conversation_ready_s" to n(LiteRtBenchProbe.tConversationReadyNs), "send_s" to n(LiteRtBenchProbe.tSendNs),
            "messages_s" to JSONArray(messages.take(40).map { (it - t0) / 1e9 }),
            "messages_before_spoken" to if (answerNano > 0) messages.count { it <= answerNano } else null,
            "prefill_tokens" to b?.lastPrefillTokenCount, "prefill_tps" to b?.lastPrefillTokensPerSecond,
            "decode_tokens" to b?.lastDecodeTokenCount, "decode_tps" to b?.lastDecodeTokensPerSecond,
            "bench_ttft_s" to b?.timeToFirstTokenInSecond, "marks" to JSONObject(b?.markDurationsInSecond.orEmpty()),
            "chars" to text.length, "reply" to text.take(160), "error" to reply.exceptionOrNull()?.toString(),
        ) + thermal())
    }

    private suspend fun breakdown(name: String, speaker: String) {
        when (speaker) {
            "closed" -> VoiceProfile.release()
            "open" -> VoiceProfile.prewarm(context, VoiceProfile.activeSpec(context))
        }
        val clips = (args.getString("es_breakdown_clips") ?: "capital_city,next_holiday,tell_joke,memory_allergy,memory_dentist")
            .split(',').map(String::trim)
        val warm = listOf("memory_dog", "memory_wife")
        for ((i, stem) in (warm + clips + clips).withIndex()) {
            val (file, pcm) = assetClip(stem)
            val wav = paddedFile(pcm, file)
            val cacheWait = readyForQuestion(name)
            val run = timedQuery(name, stem, wav)
            run.put("event", if (i < warm.size) "breakdown_warmup" else "breakdown").put("i", i).put("cache_wait_s", cacheWait).put("speaker", speaker)
            emitJson(run)
        }
    }

    private suspend fun encoder(name: String) {
        val dir = args.getString("es_dir") ?: "/data/local/tmp/es"
        for (rep in 0 until 2) for (clip in listOf("len1", "len2", "len3", "len5", "len8", "silent")) {
            val wav = paddedFile(fixture(dir, clip), clip)
            readyForQuestion(name)
            val run = timedQuery(name, clip, wav, maxTokens = 8)
            emitJson(run.put("event", "encoder").put("rep", rep))
        }
    }

    // ---------------------------------------------------------------------------------------------- task 2 + 4

    /** The decision brain of a local spoken question, as AndroidSpokenQuestionPorts.decide calls the provider. */
    private inner class BenchBrain : SpokenQuestionBrain {
        override val name = "LOCAL_AGENT"
        // As SpokenLatencyTest: no follow-up session, so the spare / root for the next question is primed right after the
        // answer (the app keeps the conversation 3 min for follow-ups and primes when it lapses). The turn is the same.
        override val keepsConversation = false
        override val prefillBeforeVerdict = true
        override suspend fun decide(audioPath: String, images: List<String>, session: SpokenSessionTurn?, routeOnly: Boolean, onToken: (String) -> Unit): String =
            providers.query(
                userPrompt = "", providerType = AgentProviderType.LOCAL_AGENT, ragProfile = RagProfile.NONE,
                imagePaths = images, audioPath = audioPath, decisionRoutes = true, onToken = onToken,
                photoNote = ImageQuestionDefaults.PHOTO_QUESTION_NOTE.takeIf { images.isNotEmpty() },
                maxTokens = 32.takeIf { routeOnly },
            )
        override fun stopGeneration() { scope.launch { LocalModelsProvider().cancelGeneration() } }
        override suspend fun answerRecording(audioPath: String, images: List<String>, extraInstruction: String?, onToken: (String) -> Unit) =
            providers.query(userPrompt = "", providerType = AgentProviderType.LOCAL_AGENT, ragProfile = RagProfile.NONE, imagePaths = images,
                audioPath = audioPath, decisionRoutes = true, onToken = onToken, extraInstruction = extraInstruction)
        override suspend fun answerInSession(text: String, images: List<String>, note: String?, onToken: (String) -> Unit) = ""
        override fun sessionTokens(): Int? = null
    }

    private val noActions = object : SpokenQuestionActions {
        override suspend fun takePhoto(): String? = null
        override fun deletePhoto(path: String) = Unit
        override val webSearchEngine = "GOOGLE"
        override suspend fun searchWeb(query: String): WebSearchOutcome? = null
        override fun startPhoneTask(goal: String) = Unit
        override fun startLive(prompt: String, photo: LivePhoto?) = Unit
    }

    /** Records when the answer would start speaking: first speakable text, first TTS chunk (whole phrase), end. */
    private class BenchSpeech : SpokenQuestionSpeech {
        @Volatile var firstSpokenMs = -1L
        @Volatile var ttsChunkMs = -1L
        @Volatile var finishedMs = -1L
        val said = Collections.synchronizedList(mutableListOf<String>())
        val text = StringBuilder()
        override fun queueCue(cue: SpokenCue) { said += "cue $cue" }
        override fun say(text: String) { said += text }
        override fun sayQuestionFailed() { said += "failed" }
        override suspend fun speakAnswer(text: String) { said += "speak"; if (firstSpokenMs < 0) firstSpokenMs = SystemClock.elapsedRealtime() }
        override fun answerStream(afterCue: Boolean): SpokenAnswerStream {
            val chunker = MultilingualSpeechChunker(onChunkReady = { _, _ -> if (ttsChunkMs < 0) ttsChunkMs = SystemClock.elapsedRealtime() })
            chunker.startSession(1L)
            return object : SpokenAnswerStream {
                override fun append(text: String) {
                    if (firstSpokenMs < 0) firstSpokenMs = SystemClock.elapsedRealtime()
                    this@BenchSpeech.text.append(text)
                    chunker.append(text, 1L)
                }
                override suspend fun finish(answer: String) {
                    finishedMs = SystemClock.elapsedRealtime()
                    chunker.finish(1L)
                    if (ttsChunkMs < 0) ttsChunkMs = finishedMs
                }
                override fun cancel() { said += "stream cancelled" }
            }
        }
        override fun englishSpeaker() = true
        override fun webResultsInstruction(answer: String?, snippets: List<String>, infoBox: String?) = ""
        override fun webSearchEmpty() = ""
        override fun webSearchFailed(offline: Boolean) = ""
    }

    /** The paced question: 300 ms of silence, then the fixture; end of speech = end of its last voiced 20 ms frame. */
    private fun question(pcm: ShortArray): Pair<ShortArray, Long> {
        val data = ShortArray(4_800) + pcm
        var last = -1
        for (f in 0 until data.size / 320) if (PcmEnergy.rms(data, f * 320, 320) >= 250.0) last = f
        return data to (last + 1) * 20L
    }

    private class Events {
        val list = Collections.synchronizedList(mutableListOf<Triple<String, String, Long>>())
        fun first(name: String, contains: String = ""): Long? =
            list.toList().firstOrNull { it.first == name && it.second.contains(contains) }?.third
        fun all(name: String) = list.toList().filter { it.first == name }
    }

    private fun microphone() = QuestionMicrophone(
        context = context, speaker = AssistantSpeaker(context), scope = { scope }, languageTag = { "en" }, deviceAudio = { null },
        onQuestionRecorded = {}, audioGoesToModel = { true }, onCaptureStarted = {}, sdkMicrophone = { null },
    )

    /**
     * One question through the app's path. [pressAt]: elapsedRealtime of the button press (e2e), else the capture start.
     * [beforeSpeech]: what happens between the press and the first fed sample (beep + cue), [photoAtMs]: a photo question
     * whose photo arrives this long after the press.
     */
    private suspend fun flowQuestion(
        name: String, label: String, pcm: ShortArray, flag: Boolean, event: String,
        extra: Map<String, Any?> = emptyMap(), pressAt: Long? = null, beforeSpeechMs: Long = 0,
        photoAtMs: Long? = null, photoFirst: Boolean = false, loadJob: kotlinx.coroutines.Deferred<Double?>? = null,
        cameraPhotoMs: Long? = null,
    ): JSONObject {
        LatencyExperiments.override = flag
        LatencyExperiments.tentativeSilenceMs = args.getString("es_tentative_ms")?.toLong() ?: 500L
        val events = Events()
        GlassesQuestionTestHooks.events = { e, d -> events.list += Triple(e, d, SystemClock.elapsedRealtime()) }
        val (data, eosOffsetMs) = question(pcm)
        var served = false
        GlassesQuestionTestHooks.pacedQuestionAudio = { if (!served) { served = true; data } else null }
        val speech = BenchSpeech()
        val brain = BenchBrain()
        val mic = microphone()
        // voicecam: the decision asks for the camera; the glasses photo comes [cameraPhotoMs] after the request.
        var takePhotoAt = -1L
        var photoPrefillDone = -1L
        var photoArrived = -1L
        var visionAtPhoto: Boolean? = null
        val vision = com.fersaiyan.cyanbridge.localmodels.engine.LocalVision
        vision.signals.clear()
        val actions = object : SpokenQuestionActions by noActions {
            override suspend fun takePhoto(): String? {
                takePhotoAt = SystemClock.elapsedRealtime()
                val ms = cameraPhotoMs ?: return null
                delay(ms)
                photoArrived = SystemClock.elapsedRealtime()
                visionAtPhoto = visionLoadedNow()
                return File(staged(PHOTO)).let { src -> File(context.cacheDir, "cam_${SystemClock.elapsedRealtime()}.jpg").also { src.copyTo(it) } }.absolutePath
            }
            override fun deletePhoto(path: String) { File(path).takeIf { it.name.startsWith("cam_") }?.delete() }
            override fun photoLikely(reason: String) = vision.photoLikely(context, reason)
        }
        val flow = SpokenQuestionFlow(
            generationScope = scope, generationContext = Dispatchers.IO, microphone = mic, brain = brain, actions = actions,
            speech = speech, events = GlassesQuestionTestHooks::emit, settings = SpokenQuestionSettings(earlyStart = flag),
        )
        SpokenConversation.reset()
        val press = pressAt ?: SystemClock.elapsedRealtime()
        val photoFile = photoAtMs?.let { File(staged(PHOTO)) }
        val photo = CompletableDeferred<String?>()
        val photoJob = photoAtMs?.let { at ->
            scope.launch {
                delay((press + at - SystemClock.elapsedRealtime()).coerceAtLeast(0))
                photoArrived = SystemClock.elapsedRealtime()
                visionAtPhoto = visionLoadedNow()
                photo.complete(photoFile!!.absolutePath)
                // ImageQuestionFlow.onImageReadyForQuestion: the photo is prefilled while the question is recorded.
                runCatching { providers.prepareLocalPhotoQuestion(photoFile.absolutePath, null, decisionRoutes = true) }
                photoPrefillDone = SystemClock.elapsedRealtime()
            }
        }
        if (photoFirst) photo.await()
        val waitBefore = (press + beforeSpeechMs + (if (photoFirst) photoArrived - press else 0) - SystemClock.elapsedRealtime()).coerceAtLeast(0)
        delay(waitBefore)
        val error = runCatching {
            if (photoAtMs == null) {
                flow.run()
            } else {
                val captured = mic.capture(timeoutMs = 3_300)
                val audio = checkNotNull(captured.audioPath) { "not heard: ${captured.error}" }
                // ImageQuestionFlow.runDecisionPhotoQuestion (photo in before the recording ended: attached).
                flow.runWithPhoto(audio, photo)
            }
        }.exceptionOrNull()
        photoJob?.join()
        GlassesQuestionTestHooks.pacedQuestionAudio = null
        GlassesQuestionTestHooks.events = null
        LatencyExperiments.override = null
        val captureStart = events.first("capture_started") ?: -1
        val eos = if (captureStart > 0) captureStart + eosOffsetMs else -1
        fun rel(t: Long?, from: Long) = if (t == null || t < 0 || from < 0) null else (t - from) / 1000.0
        val load = loadJob?.let { if (it.isCompleted) it.await() else null }
        return JSONObject(mapOf(
            "event" to event, "backend" to name, "clip" to label, "flag" to flag, "eos_offset_s" to eosOffsetMs / 1000.0,
            "eos_from_press_s" to rel(eos, press),
            "endpoint_s" to rel(events.first("capture_complete"), eos), "verdict_s" to rel(events.first("speaker_verdict"), eos),
            "verdict" to events.all("speaker_verdict").firstOrNull()?.second,
            "first_spoken_s" to rel(speech.firstSpokenMs, eos), "tts_chunk_s" to rel(speech.ttsChunkMs, eos), "full_s" to rel(speech.finishedMs, eos),
            "tts_chunk_from_press_s" to rel(speech.ttsChunkMs, press), "first_spoken_from_press_s" to rel(speech.firstSpokenMs, press),
            "tentative_ends" to events.all("tentative_end").size, "resumed" to events.all("speech_resumed").size,
            "early" to JSONArray(events.all("early_start").map { "${it.second}@${(it.third - eos) / 1000.0}" }),
            "photo_arrived_from_press_s" to rel(photoArrived, press), "photo_prefill_done_from_press_s" to rel(photoPrefillDone, press),
            "route" to SpokenDecisionParser.routeOf(speech.text.toString())?.tag, "answer" to speech.text.toString().take(160),
            "said" to JSONArray(speech.said.toList()), "error" to error?.toString(), "source" to LiteRtBenchProbe.conversationSource,
            "lock_wait_s" to if (LiteRtBenchProbe.tLockedNs > 0) (LiteRtBenchProbe.tLockedNs - LiteRtBenchProbe.tGenerateCalledNs) / 1e9 else null,
            "load_done_from_press_s" to load,
            "camera_route_from_press_s" to rel(events.first("camera_route"), press), "camera_route_from_eos_s" to rel(events.first("camera_route"), eos),
            "take_photo_from_press_s" to rel(takePhotoAt, press),
            "vision_signals" to JSONArray(vision.signals.toList().map { "${it.first}@${rel(it.second, press)}" }),
            "vision_on_gpu" to visionOnGpu(), "vision_loaded_when_photo_arrived" to visionAtPhoto,
            "vision_load_ms" to LiteRtBenchProbe.lastVisionLoadMs, "vision_loaded_after" to visionLoadedNow(),
        ) + extra + thermal())
    }

    private suspend fun flagRuns(name: String, dir: String) {
        val clips = (args.getString("es_flag_clips") ?: "q2_capital,q2_octopus,q3_moon,q3_sleep").split(',').map(String::trim)
        val reps = args.getString("es_reps")?.toInt() ?: 3
        // One warm-up through the flow path (first capture, first speaker embedding).
        readyForQuestion(name)
        emitJson(flowQuestion(name, "q2_boil", fixture(dir, "q2_boil"), flag = true, event = "flag_warmup"))
        for (rep in 0 until reps) for (clip in clips) {
            val order = if ((rep + clips.indexOf(clip)) % 2 == 0) listOf(false, true) else listOf(true, false)
            for (flag in order) {
                val wait = readyForQuestion(name)
                emitJson(flowQuestion(name, clip, fixture(dir, clip), flag, "flag", mapOf("rep" to rep, "cache_wait_s" to wait)))
            }
        }
    }

    private suspend fun resumeRuns(name: String, dir: String) {
        val reps = args.getString("es_resume_reps")?.toInt() ?: 3
        for (rep in 0 until reps) for (flag in if (rep % 2 == 0) listOf(true, false) else listOf(false, true)) {
            val wait = readyForQuestion(name)
            val t = SystemClock.elapsedRealtime()
            val primesBefore = LiteRtBenchProbe.primeCount
            val run = flowQuestion(name, "c_resume", fixture(dir, "c_resume"), flag, "resume", mapOf("rep" to rep, "cache_wait_s" to wait))
            emitJson(run.put("primes_during", LiteRtBenchProbe.primeCount - primesBefore).put("wall_s", (SystemClock.elapsedRealtime() - t) / 1000.0))
        }
    }

    /**
     * Button press -> answer. Loaded: the model is loaded and its system turn primed before the press. Not loaded: the
     * model is unloaded and the press starts its load (AiQuestionForegroundService's preload), then, with the flag, the
     * system-turn prime after it.
     */
    private suspend fun e2e(name: String, dir: String, cueS: Double) {
        val scenarios = (args.getString("es_e2e") ?: "voice:q2_capital,voice:q3_moon,photo15:p2_socks,photo27:p3_sign").split(',').map(String::trim)
        val reps = args.getString("es_e2e_reps")?.toInt() ?: 2
        val states = (args.getString("es_e2e_states") ?: "loaded,unloaded").split(',').map(String::trim)
        val beforeSpeechMs = ((BEEP_S + cueS) * 1000).toLong()
        for (state in states) for (rep in 0 until reps) for (scenario in scenarios) for (flag in if (rep % 2 == 0) listOf(false, true) else listOf(true, false)) {
            val (kind, clip) = scenario.split(':')
            var loadJob: kotlinx.coroutines.Deferred<Double?>? = null
            if (state == "unloaded") {
                LocalChatSessionManager.unload()
                LiteRtBenchProbe.reset()
                delay(1_500)
            } else {
                readyForQuestion(name)
            }
            val press = SystemClock.elapsedRealtime()
            if (state == "unloaded") {
                loadJob = scope.async(Dispatchers.IO) {
                    // AiQuestionForegroundService.preloadSelectedLocalModelIfUseful (+ the flag's prime after it).
                    runCatching { LocalModelsProvider().prepareSelectedModel(context) }.getOrNull()
                    val loaded = (SystemClock.elapsedRealtime() - press) / 1000.0
                    // VoiceQuestionFlow.primeAfterLoad (voice questions only).
                    if (flag && kind == "voice") runCatching { LocalModelsProvider().primeSpokenSystemTurn(context, providers.spokenDecisionSystemTurn()) }
                    loaded
                }
            }
            val pcm = fixture(dir, clip)
            val extra = mapOf("state" to state, "scenario" to scenario, "rep" to rep, "cue_s" to cueS, "beep_s" to BEEP_S)
            val run = when (kind) {
                "voice" -> flowQuestion(name, clip, pcm, flag, "e2e", extra, pressAt = press, beforeSpeechMs = beforeSpeechMs, loadJob = loadJob)
                // A voice question about what the glasses see: [camera], then the photo 1.5 s after it is asked for.
                "voicecam" -> flowQuestion(name, clip, pcm, flag, "e2e", extra, pressAt = press, beforeSpeechMs = beforeSpeechMs, loadJob = loadJob,
                    cameraPhotoMs = args.getString("es_cam_photo_ms")?.toLong() ?: 1_500L)
                // Photo first (HeyCyan default): the ask window opens when the photo is in (no settle), then beep + cue.
                "photo15" -> flowQuestion(name, clip, pcm, flag, "e2e", extra, pressAt = press, beforeSpeechMs = beforeSpeechMs,
                    photoAtMs = 1_500, photoFirst = true, loadJob = loadJob)
                // With SCO audio overlapping: the ask window opens at the press (500 ms settle), the photo comes during it.
                else -> flowQuestion(name, clip, pcm, flag, "e2e", extra, pressAt = press, beforeSpeechMs = 500 + beforeSpeechMs,
                    photoAtMs = 2_700, loadJob = loadJob)
            }
            loadJob?.let { run.put("load_done_from_press_s", it.await()) }
            run.put("load_s", LiteRtBenchProbe.lastInitializeMs / 1000.0).put("audio_warm_ms", LiteRtBenchProbe.lastAudioWarmMs)
            emitJson(run)
        }
    }

    // ---------------------------------------------------------------------------------------------- task 3

    private suspend fun gpuLoadProfile(model: InstalledLocalModel, entry: LocalModelCatalogEntry) {
        val variants = (args.getString("es_gpu_variants") ?: "cold,warm,warm,novision,nomtp,cpu").split(',').map(String::trim)
        for ((i, variant) in variants.withIndex()) {
            runCatching { LocalChatSessionManager.unload() }
            if (variant == "cold") {
                // Empty cache: the first load after an install, or after Android cleared the app's cache.
                com.fersaiyan.cyanbridge.localmodels.engine.LiteRtCacheFiles.deleteFor(context, File(model.absolutePath).name)
            }
            delay(3_000)
            LiteRtBenchProbe.reset()
            LiteRtBenchProbe.noVision = variant == "novision"
            val backend = if (variant == "cpu") LocalComputeBackend.CPU else LocalComputeBackend.GPU
            LocalModelStorageRepository.setSelectedModelId(context, model.id)
            LocalModelSettingsRepository.saveForModel(context, model.id, LocalGenerationSettings.defaultsFor(entry).copy(computeBackend = backend, computeBackendExplicit = true))
            LocalMtpSettingsRepository.setMode(context, model.id, if (variant == "nomtp" || variant == "cpu") LocalMtpMode.OFF else LocalMtpMode.AUTO)
            shell("logcat -c")
            val io0 = procIo()
            val mem0 = meminfo()
            val t = SystemClock.elapsedRealtime()
            val details = runCatching { LocalModelsProvider().prepareSelectedModel(context) }
            val loadS = (SystemClock.elapsedRealtime() - t) / 1000.0
            val io1 = procIo()
            val tw = SystemClock.elapsedRealtime()
            while (!LiteRtBenchProbe.audioWarmDone && SystemClock.elapsedRealtime() - tw < 120_000) delay(50)
            val warmS = (SystemClock.elapsedRealtime() - tw) / 1000.0
            val tp = SystemClock.elapsedRealtime()
            runCatching { LocalModelsProvider().primeSpokenSystemTurn(context, providers.spokenDecisionSystemTurn()) }
            val primed = waitCache(if (variant == "cpu") "CPU" else "GPU", 60_000)
            val primeS = (SystemClock.elapsedRealtime() - tp) / 1000.0
            val (clipFile, clipPcm) = assetClip("capital_city")
            val q = timedQuery(if (variant == "cpu") "CPU" else "GPU", "capital_city", paddedFile(clipPcm, clipFile))
            val io2 = procIo()
            val mem1 = meminfo()
            val files = com.fersaiyan.cyanbridge.localmodels.engine.LiteRtCacheFiles.dir(context).listFiles().orEmpty().filter { it.isFile && it.length() > 1_000_000 }
                .map { JSONObject(mapOf("name" to it.name, "mb" to it.length() / 1_048_576.0, "modified_s_ago" to (System.currentTimeMillis() - it.lastModified()) / 1000.0)) }
            emit("gpuload", "variant" to variant, "i" to i, "ok" to details.isSuccess, "error" to details.exceptionOrNull()?.toString(),
                "details" to details.getOrNull()?.toString(), "load_s" to loadS, "initialize_ms" to LiteRtBenchProbe.lastInitializeMs,
                "audio_warm_wait_s" to warmS, "audio_warm_ms" to LiteRtBenchProbe.lastAudioWarmMs, "prime_s" to primeS, "primed" to primed,
                "prime_ms" to LiteRtBenchProbe.lastPrimeMs, "first_question" to q,
                "read_mb_load" to ((io1["read_bytes"] ?: 0) - (io0["read_bytes"] ?: 0)) / 1_048_576.0,
                "rchar_mb_load" to ((io1["rchar"] ?: 0) - (io0["rchar"] ?: 0)) / 1_048_576.0,
                "write_mb_load" to ((io1["write_bytes"] ?: 0) - (io0["write_bytes"] ?: 0)) / 1_048_576.0,
                "read_mb_after" to ((io2["read_bytes"] ?: 0) - (io1["read_bytes"] ?: 0)) / 1_048_576.0,
                "mem_avail_mb_before" to (mem0["MemAvailable"] ?: 0) / 1024, "mem_avail_mb_after" to (mem1["MemAvailable"] ?: 0) / 1024,
                "cached_mb_before" to (mem0["Cached"] ?: 0) / 1024, "cache_files" to JSONArray(files), "thermal" to JSONObject(thermal()))
            saveLogcat("gpuload_${i}_$variant.txt")
        }
        LiteRtBenchProbe.noVision = false
        runCatching { LocalChatSessionManager.unload() }
    }

    // ---------------------------------------------------------------------------------------------- perf/model-residency

    /** /proc/self/stat: utime+stime (clock ticks), minflt, majflt. */
    private fun procStat(path: String = "/proc/self/stat"): LongArray? = runCatching {
        val s = File(path).readText()
        val f = s.substring(s.lastIndexOf(')') + 2).split(' ')
        // f[0] = state (field 3); minflt = field 10, majflt = 12, utime = 14, stime = 15
        longArrayOf(f[11].toLong() + f[12].toLong(), f[7].toLong(), f[9].toLong())
    }.getOrNull()

    private val clkTck: Long by lazy { runCatching { android.system.Os.sysconf(android.system.OsConstants._SC_CLK_TCK) }.getOrDefault(100L) }

    /** Per-thread CPU ticks and names. */
    private fun threadTicks(): Map<String, Pair<String, Long>> =
        File("/proc/self/task").listFiles().orEmpty().mapNotNull { t ->
            val st = procStat("${t.path}/stat") ?: return@mapNotNull null
            val name = runCatching { File(t, "comm").readText().trim() }.getOrDefault("?")
            t.name to (name to st[0])
        }.toMap()

    private val gpuBusyPaths = listOf(
        "/sys/class/kgsl/kgsl-3d0/gpu_busy_percentage", "/sys/kernel/gpu/gpu_busy",
        "/sys/class/misc/mali0/device/utilization", "/sys/devices/platform/mali.0/utilization",
    )

    /** First GPU utilization file readable by the app (true) or the shell (false). */
    private val gpuBusySource: Pair<String, Boolean>? by lazy {
        gpuBusyPaths.firstNotNullOfOrNull { p -> runCatching { File(p).readText() }.getOrNull()?.takeIf { it.isNotBlank() }?.let { p to true } }
            ?: gpuBusyPaths.firstNotNullOfOrNull { p -> shell("cat $p").takeIf { it.isNotBlank() && !it.startsWith("cat:") && it.any(Char::isDigit) }?.let { p to false } }
    }

    private fun gpuBusy(): Double? {
        val (p, direct) = gpuBusySource ?: return null
        val txt = if (direct) runCatching { File(p).readText() }.getOrNull() else shell("cat $p")
        return txt?.let { Regex("(\\d+(?:\\.\\d+)?)").find(it)?.groupValues?.get(1)?.toDoubleOrNull() }
    }

    /** Samples process CPU (cores busy) and GPU busy % every [periodMs] until stopped. */
    private inner class Sampler(private val periodMs: Long) {
        val t = mutableListOf<Double>(); val cpu = mutableListOf<Double>(); val gpu = mutableListOf<Double?>()
        private val start = SystemClock.elapsedRealtime()
        private val job = scope.launch(Dispatchers.IO) {
            var last = procStat()?.get(0) ?: 0L
            var lastT = SystemClock.elapsedRealtime()
            while (true) {
                delay(periodMs)
                val now = SystemClock.elapsedRealtime()
                val ticks = procStat()?.get(0) ?: last
                synchronized(this@Sampler) {
                    t += (now - start) / 1000.0
                    cpu += (ticks - last) * 1000.0 / clkTck / (now - lastT).coerceAtLeast(1)
                    gpu += gpuBusy()
                }
                last = ticks; lastT = now
            }
        }
        fun stop(): JSONObject { job.cancel(); return synchronized(this) {
            JSONObject(mapOf("t" to JSONArray(t.map { "%.2f".format(it).toDouble() }), "cpu_cores" to JSONArray(cpu.map { "%.2f".format(it).toDouble() }),
                "gpu_busy" to JSONArray(gpu.map { it ?: JSONObject.NULL }), "gpu_source" to gpuBusySource?.first))
        } }
    }

    private fun setBackend(model: InstalledLocalModel, entry: LocalModelCatalogEntry, backend: LocalComputeBackend, mtp: LocalMtpMode) {
        LocalModelStorageRepository.setSelectedModelId(context, model.id)
        LocalModelSettingsRepository.saveForModel(context, model.id, LocalGenerationSettings.defaultsFor(entry).copy(computeBackend = backend, computeBackendExplicit = true))
        LocalMtpSettingsRepository.setMode(context, model.id, mtp)
    }

    /**
     * loadphase: where a cached GPU load spends its time. Per variant (es_lp_variants; default prep,bench,nobench,
     * perf,nobench): process and per-thread CPU time, page faults and I/O over Engine.initialize, a 50 ms timeline of
     * process CPU cores busy and GPU busy %, then the audio warm-up and the system-turn prime (ready to answer).
     * "bench" = ExperimentalFlags.enableBenchmark on (the old gpuload numbers: LiteRT-LM then waits for the GPU weight
     * conversion inside initialize and uses active waits), "nobench" = the app's production setting. "perf" = bench
     * plus `simpleperf record --app` over the load (report by dso and thread saved as text).
     */
    @OptIn(ExperimentalApi::class)
    private suspend fun loadPhases(model: InstalledLocalModel, entry: LocalModelCatalogEntry) {
        val variants = (args.getString("es_lp_variants") ?: "prep,bench,nobench,perf,nobench").split(',').map(String::trim)
        val backend = if (args.getString("es_lp_backend") == "CPU") LocalComputeBackend.CPU else LocalComputeBackend.GPU
        for ((i, variant) in variants.withIndex()) {
            runCatching { LocalChatSessionManager.unload() }
            delay(3_000)
            LiteRtBenchProbe.reset()
            ExperimentalFlags.enableBenchmark = variant != "nobench"
            setBackend(model, entry, backend, if (backend == LocalComputeBackend.CPU) LocalMtpMode.OFF else LocalMtpMode.AUTO)
            shell("logcat -c")
            var perf: android.os.ParcelFileDescriptor? = null
            if (variant == "perf") {
                shell("rm -f /data/local/tmp/mr_perf.data")
                perf = instrumentation.uiAutomation.executeShellCommand(
                    "simpleperf record --app ${context.packageName} -e cpu-clock -f 1000 --call-graph fp --duration 40 -o /data/local/tmp/mr_perf.data")
                delay(1_500)
            }
            val io0 = procIo(); val st0 = procStat(); val th0 = threadTicks()
            val sampler = Sampler(50)
            val t = SystemClock.elapsedRealtime()
            val details = runCatching { LocalModelsProvider().prepareSelectedModel(context) }
            val loadS = (SystemClock.elapsedRealtime() - t) / 1000.0
            val io1 = procIo(); val st1 = procStat(); val th1 = threadTicks()
            // perf: the profile covers Engine.initialize only (SIGINT ends the recording; the warm-up is not in it).
            if (perf != null) shell("pidof simpleperf").trim().split(Regex("\\s+")).filter { it.isNotEmpty() }.forEach { shell("kill -INT $it") }
            val tw = SystemClock.elapsedRealtime()
            while (!LiteRtBenchProbe.audioWarmDone && SystemClock.elapsedRealtime() - tw < 120_000) delay(20)
            val warmS = (SystemClock.elapsedRealtime() - tw) / 1000.0
            val st2 = procStat()
            val tp = SystemClock.elapsedRealtime()
            runCatching { LocalModelsProvider().primeSpokenSystemTurn(context, providers.spokenDecisionSystemTurn()) }
            val primed = waitCache(if (backend == LocalComputeBackend.CPU) "CPU" else "GPU", 60_000)
            val primeS = (SystemClock.elapsedRealtime() - tp) / 1000.0
            val timeline = sampler.stop()
            val st3 = procStat()
            val perfOut = perf?.let { pfd ->
                val rec = android.os.ParcelFileDescriptor.AutoCloseInputStream(pfd).use { String(it.readBytes()) }
                val r = "simpleperf report -i /data/local/tmp/mr_perf.data"
                val byDso = shell("$r --sort dso --percent-limit 0.3")
                val byThread = shell("$r --sort comm --percent-limit 0.5")
                val byThreadDso = shell("$r --sort comm,dso --percent-limit 0.5")
                val children = shell("$r --children --sort dso --percent-limit 1")
                val bySym = shell("$r --sort dso,symbol --percent-limit 0.5")
                val loaderTree = shell("$r --comms DefaultDispatch --children --sort dso,symbol --percent-limit 2 -g caller --max-stack 8")
                File(outDir, "simpleperf_$i.txt").writeText("== record\n$rec\n== dso\n$byDso\n== thread\n$byThread\n== thread,dso\n$byThreadDso\n" +
                    "== children by dso\n$children\n== dso,symbol\n$bySym\n== loader threads, call graph\n${loaderTree.take(60_000)}\n")
                rec.takeLast(300)
            }
            val threads = th1.mapNotNull { (tid, v) ->
                val d = v.second - (th0[tid]?.second ?: 0L)
                if (d * 1000 / clkTck < 50) null else JSONObject(mapOf("tid" to tid, "name" to v.first, "cpu_s" to d.toDouble() / clkTck))
            }.sortedByDescending { it.getDouble("cpu_s") }.take(10)
            fun cpuS(a: LongArray?, b: LongArray?) = if (a == null || b == null) null else (b[0] - a[0]).toDouble() / clkTck
            emit("loadphase", "variant" to variant, "i" to i, "backend" to backend.name, "benchmark" to (variant != "nobench"),
                "ok" to details.isSuccess, "error" to details.exceptionOrNull()?.toString(),
                "load_s" to loadS, "initialize_ms" to LiteRtBenchProbe.lastInitializeMs, "audio_warm_wait_s" to warmS,
                "audio_warm_ms" to LiteRtBenchProbe.lastAudioWarmMs, "prime_s" to primeS, "primed" to primed, "prime_ms" to LiteRtBenchProbe.lastPrimeMs,
                "ready_s" to loadS + warmS + primeS,
                "cpu_s_init" to cpuS(st0, st1), "cpu_s_warm" to cpuS(st1, st2), "cpu_s_prime" to cpuS(st2, st3),
                "minflt_init" to if (st0 != null && st1 != null) st1[1] - st0[1] else null,
                "majflt_init" to if (st0 != null && st1 != null) st1[2] - st0[2] else null,
                "read_mb_init" to ((io1["read_bytes"] ?: 0) - (io0["read_bytes"] ?: 0)) / 1_048_576.0,
                "rchar_mb_init" to ((io1["rchar"] ?: 0) - (io0["rchar"] ?: 0)) / 1_048_576.0,
                "write_mb_init" to ((io1["write_bytes"] ?: 0) - (io0["write_bytes"] ?: 0)) / 1_048_576.0,
                "threads_init" to JSONArray(threads), "timeline" to timeline, "simpleperf" to perfOut, "thermal" to JSONObject(thermal()))
            saveLogcat("loadphase_${i}_$variant.txt")
        }
        ExperimentalFlags.enableBenchmark = true
        runCatching { LocalChatSessionManager.unload() }
    }

    /** dumpsys meminfo of this process (raw text saved) plus the numbers the report needs. */
    private fun memSnapshot(label: String): JSONObject {
        val txt = shell("dumpsys meminfo ${android.os.Process.myPid()}")
        File(outDir, "meminfo_$label.txt").writeText(txt)
        fun grab(re: String) = Regex(re).find(txt)?.groupValues?.get(1)?.toLongOrNull()?.let { it / 1024.0 }
        val status = kv(File("/proc/self/status"))
        val am = context.getSystemService(android.app.ActivityManager::class.java)
        val mi = android.app.ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }
        val me = android.app.ActivityManager.RunningAppProcessInfo().also { android.app.ActivityManager.getMyMemoryState(it) }
        return JSONObject(mapOf(
            "pss_mb" to grab("TOTAL PSS:\\s+(\\d+)"), "rss_mb" to grab("TOTAL RSS:\\s+(\\d+)"),
            "graphics_mb" to grab("Graphics:\\s+(\\d+)"), "native_heap_mb" to grab("Native Heap:\\s+(\\d+)"),
            "private_other_mb" to grab("Private Other:\\s+(\\d+)"), "code_mb" to grab("Code:\\s+(\\d+)"),
            "gl_mtrack_mb" to grab("\\n\\s*GL mtrack\\s+(\\d+)"), "egl_mtrack_mb" to grab("\\n\\s*EGL mtrack\\s+(\\d+)"),
            "other_mmap_mb" to grab("\\n\\s*Other mmap\\s+(\\d+)"), "unknown_mb" to grab("\\n\\s*Unknown\\s+(\\d+)"),
            "rss_anon_mb" to (status["RssAnon"] ?: 0) / 1024.0, "rss_file_mb" to (status["RssFile"] ?: 0) / 1024.0,
            "swap_mb" to (status["VmSwap"] ?: 0) / 1024.0,
            "mem_avail_mb" to (meminfo()["MemAvailable"] ?: 0) / 1024, "low_memory" to mi.lowMemory, "threshold_mb" to mi.threshold / 1_048_576,
            "importance" to me.importance, "last_trim" to me.lastTrimLevel,
        ))
    }

    /**
     * residency: what staying loaded costs. Per variant (es_res_variants; default GPU,GPU_novision,CPU; NPU with es_npu_model): memory before
     * the load, loaded + warmed + primed, after [es_res_idle_s] (60) idle seconds (CPU time spent idle), after the
     * prompt caches are released, and after unload.
     */
    @OptIn(ExperimentalApi::class)
    private suspend fun residencyCost(
        cpuGpuModel: InstalledLocalModel,
        cpuGpuEntry: LocalModelCatalogEntry,
        npuModel: InstalledLocalModel? = null,
        npuEntry: LocalModelCatalogEntry? = null,
    ) {
        val variants = (args.getString("es_res_variants") ?: "GPU,GPU_novision,CPU").split(',').map(String::trim)
        val idleS = args.getString("es_res_idle_s")?.toLong() ?: 60L
        ExperimentalFlags.enableBenchmark = false
        for ((i, variant) in variants.withIndex()) {
            runCatching { LocalChatSessionManager.unload() }
            System.gc(); delay(4_000)
            val npu = variant == "NPU"
            if (npu && (npuModel == null || npuEntry == null)) { emit("skipped", "what" to "residency NPU", "reason" to "no NPU model"); continue }
            val model = if (npu) npuModel!! else cpuGpuModel
            val entry = if (npu) npuEntry!! else cpuGpuEntry
            val backend = when {
                npu -> LocalComputeBackend.NPU_EXPERIMENTAL
                variant.startsWith("CPU") -> LocalComputeBackend.CPU
                else -> LocalComputeBackend.GPU
            }
            LiteRtBenchProbe.reset()
            LiteRtBenchProbe.noVision = variant.endsWith("_novision")
            setBackend(model, entry, backend, if (backend == LocalComputeBackend.CPU) LocalMtpMode.OFF else LocalMtpMode.AUTO)
            val m0 = memSnapshot("${i}_${variant}_0_unloaded")
            val t = SystemClock.elapsedRealtime()
            val details = runCatching { LocalModelsProvider().prepareSelectedModel(context) }
            while (!LiteRtBenchProbe.audioWarmDone && SystemClock.elapsedRealtime() - t < 120_000) delay(20)
            runCatching { LocalModelsProvider().primeSpokenSystemTurn(context, providers.spokenDecisionSystemTurn()) }
            val primed = waitCache(if (backend == LocalComputeBackend.CPU) "CPU" else "GPU", 60_000)
            val readyS = (SystemClock.elapsedRealtime() - t) / 1000.0
            delay(2_000)
            val m1 = memSnapshot("${i}_${variant}_1_resident")
            val c0 = procStat(); val tIdle = SystemClock.elapsedRealtime(); val th0 = threadTicks()
            delay(idleS * 1000)
            val c1 = procStat(); val th1 = threadTicks()
            val idleThreads = th1.mapNotNull { (tid, v) ->
                val d = v.second - (th0[tid]?.second ?: 0L)
                if (d * 1000 / clkTck < 20) null else JSONObject(mapOf("tid" to tid, "name" to v.first, "cpu_s" to d.toDouble() / clkTck))
            }.sortedByDescending { it.getDouble("cpu_s") }.take(8)
            val idleCpuS = if (c0 != null && c1 != null) (c1[0] - c0[0]).toDouble() / clkTck else null
            val m2 = memSnapshot("${i}_${variant}_2_idle")
            val released = LocalChatSessionManager.releasePromptCaches()
            delay(2_000)
            val m3 = memSnapshot("${i}_${variant}_3_caches_released")
            LocalChatSessionManager.unload()
            System.gc(); delay(4_000)
            val m4 = memSnapshot("${i}_${variant}_4_unloaded")
            emit("residency", "variant" to variant, "i" to i, "ok" to details.isSuccess, "error" to details.exceptionOrNull()?.toString(),
                "details" to details.getOrNull()?.toString(), "ready_s" to readyS, "primed" to primed,
                "idle_s" to (SystemClock.elapsedRealtime() - tIdle) / 1000.0, "idle_cpu_s" to idleCpuS, "idle_threads" to JSONArray(idleThreads), "released" to released,
                "unloaded" to m0, "resident" to m1, "idle" to m2, "caches_released" to m3, "after_unload" to m4, "thermal" to JSONObject(thermal()))
            saveLogcat("residency_${i}_$variant.txt")
        }
        LiteRtBenchProbe.noVision = false
        ExperimentalFlags.enableBenchmark = true
    }

    /** Backend for the residency modes: es_pol_backend CPU / GPU, or AUTO (default) = the app's default for this RAM tier. */
    private fun residencyBackend(arg: String?, entry: LocalModelCatalogEntry): LocalComputeBackend = when (arg) {
        "CPU" -> LocalComputeBackend.CPU
        "GPU" -> LocalComputeBackend.GPU
        else -> LocalGenerationSettings.defaultsFor(entry, ramGb = com.fersaiyan.cyanbridge.localmodels.device.DeviceCapabilityService.ramTierGb(context)).computeBackend
    }

    private fun glassesNotificationShown(): Boolean = runCatching {
        context.getSystemService(android.app.NotificationManager::class.java).activeNotifications.any { it.notification.channelId == "glasses_connection" || it.id == 7045 }
    }.getOrDefault(false)

    private suspend fun waitFor(timeoutMs: Long, check: () -> Boolean): Boolean {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (SystemClock.elapsedRealtime() < deadline) { if (check()) return true; delay(100) }
        return check()
    }

    /**
     * policy: model residency with the shipped defaults (ModelResidencyPolicy(), timeouts in ResidencyTimeouts), driven
     * by a simulated glasses link (GlassesLinkState.Source.TEST, as every family reports it):
     * - the glasses foreground service refused without an exemption (no visible activity, battery optimization on),
     *   then started with the app exempted (dumpsys deviceidle whitelist) and stopped on disconnect;
     * - connect -> load (the backend the settings resolve to) + warm-up + prime, a question on the resident model,
     *   [es_pol_idle_s] (40) idle seconds connected (no idle timeout: stays loaded), trim UI_HIDDEN (keep),
     *   RUNNING_LOW (release caches), a question after the release, BACKGROUND (unload), app foreground (warm again);
     * - disconnect: still loaded [es_pol_idle_s] later (15 min timeout), then the idle unload with a 10 s timeout.
     * Real glasses are not involved: the link events are the app's own GlassesLinkState reports.
     */
    @OptIn(ExperimentalApi::class)
    private suspend fun residencyPolicy(model: InstalledLocalModel, entry: LocalModelCatalogEntry) {
        val backend = residencyBackend(args.getString("es_pol_backend"), entry)
        val cache = if (backend == LocalComputeBackend.CPU) "CPU" else "GPU"
        val idleS = args.getString("es_pol_idle_s")?.toLong() ?: 40L
        ExperimentalFlags.enableBenchmark = false
        val provider0 = com.fersaiyan.cyanbridge.agent.LocalAgentPrefs.getProviderType(context)
        setBackend(model, entry, backend, if (backend == LocalComputeBackend.CPU) LocalMtpMode.OFF else LocalMtpMode.AUTO)
        val residency = com.fersaiyan.cyanbridge.localmodels.residency.ModelResidency
        val links = com.fersaiyan.cyanbridge.glasses.GlassesLinkState
        val service = com.fersaiyan.cyanbridge.glasses.GlassesConnectionService
        val events = Collections.synchronizedList(mutableListOf<JSONObject>())
        val pkg = context.packageName
        val whitelisted0 = shell("dumpsys deviceidle whitelist").lineSequence().any { it.contains(",$pkg,") || it.trim().endsWith(pkg) }
        residency.override = null // the shipped setting (default on)
        residency.tickMs = 2_000
        residency.policy = com.fersaiyan.cyanbridge.localmodels.residency.ModelResidencyPolicy()
        residency.listener = { e, s, a -> events += JSONObject(mapOf("event" to e.toString(), "action" to a.toString(), "inputs" to s.toString(),
            "t_s" to (SystemClock.elapsedRealtime() - sessionStart) / 1000.0)) }
        try {
            runCatching { LocalChatSessionManager.unload() }
            delay(3_000)
            val settingDefault = residency.settingOn(context)

            // 1. Foreground service refused: no visible activity, not exempt. A cloud provider keeps the model out of it.
            if (whitelisted0) shell("dumpsys deviceidle whitelist -$pkg")
            com.fersaiyan.cyanbridge.agent.LocalAgentPrefs.setProviderType(context, AgentProviderType.PRO_SUBSCRIPTION)
            links.report(com.fersaiyan.cyanbridge.glasses.GlassesLinkState.Source.TEST, true)
            delay(2_000)
            val refusedFgs = service.foreground
            val refusal = service.lastRefusal
            links.report(com.fersaiyan.cyanbridge.glasses.GlassesLinkState.Source.TEST, false)
            delay(1_000)
            com.fersaiyan.cyanbridge.agent.LocalAgentPrefs.setProviderType(context, AgentProviderType.LOCAL_AGENT)

            // 2. Exempt from battery optimization: Android allows the start from the background.
            shell("dumpsys deviceidle whitelist +$pkg")
            LiteRtBenchProbe.reset()
            val m0 = memSnapshot("pol_0_unloaded")
            val t = SystemClock.elapsedRealtime()
            links.report(com.fersaiyan.cyanbridge.glasses.GlassesLinkState.Source.TEST, true)
            val fgsUp = waitFor(5_000) { service.foreground }
            val fgsUpS = (SystemClock.elapsedRealtime() - t) / 1000.0
            val notified = waitFor(2_000) { glassesNotificationShown() }
            val ready = waitCache(cache, 120_000)
            val readyS = (SystemClock.elapsedRealtime() - t) / 1000.0
            delay(500)
            val m1 = memSnapshot("pol_1_resident")
            val (clipFile, clipPcm) = assetClip("capital_city")
            val q = timedQuery(cache, "capital_city", paddedFile(clipPcm, clipFile))
            readyForQuestion(cache)
            delay(idleS * 1000)
            val loadedAfterIdleConnected = LocalChatSessionManager.hasLoadedModel()
            val mIdle = memSnapshot("pol_1b_idle_connected")
            val hidden = residency.handleNow(com.fersaiyan.cyanbridge.localmodels.residency.ResidencyEvent.TrimMemory(20))
            val low = residency.handleNow(com.fersaiyan.cyanbridge.localmodels.residency.ResidencyEvent.TrimMemory(10))
            delay(1_000)
            val m2 = memSnapshot("pol_2_caches_released")
            val q2 = timedQuery(cache, "capital_city", paddedFile(clipPcm, clipFile)) // no primed cache: system turn prefilled
            val bg = residency.handleNow(com.fersaiyan.cyanbridge.localmodels.residency.ResidencyEvent.TrimMemory(40))
            delay(3_000)
            val m3 = memSnapshot("pol_3_background_unloaded")
            val unloadedAfterBg = !LocalChatSessionManager.hasLoadedModel()
            LiteRtBenchProbe.reset()
            val t2 = SystemClock.elapsedRealtime()
            residency.handleNow(com.fersaiyan.cyanbridge.localmodels.residency.ResidencyEvent.AppForeground)
            val ready2 = waitCache(cache, 120_000)
            val ready2S = (SystemClock.elapsedRealtime() - t2) / 1000.0

            // 3. Disconnect: the service stops; the model stays for the 15 min timeout; the idle unload itself.
            links.report(com.fersaiyan.cyanbridge.glasses.GlassesLinkState.Source.TEST, false)
            val fgsDown = waitFor(5_000) { !service.foreground }
            val notificationGone = waitFor(3_000) { !glassesNotificationShown() }
            delay(idleS * 1000)
            val loadedAfterIdleDisconnected = LocalChatSessionManager.hasLoadedModel()
            residency.policy = com.fersaiyan.cyanbridge.localmodels.residency.ModelResidencyPolicy(idleUnloadMs = 10_000)
            val t3 = SystemClock.elapsedRealtime()
            while (LocalChatSessionManager.hasLoadedModel() && SystemClock.elapsedRealtime() - t3 < 60_000) delay(250)
            val idleUnloadS = (SystemClock.elapsedRealtime() - t3) / 1000.0
            emit("policy", "backend" to backend.name, "ram_tier_gb" to com.fersaiyan.cyanbridge.localmodels.device.DeviceCapabilityService.ramTierGb(context),
                "setting_default_on" to settingDefault,
                "fgs_without_exemption" to refusedFgs, "fgs_refusal" to refusal,
                "fgs_started" to fgsUp, "fgs_start_s" to fgsUpS, "fgs_notification" to notified,
                "ready_after_connect" to ready, "ready_after_connect_s" to readyS,
                "question_resident" to q, "loaded_after_idle_connected" to loadedAfterIdleConnected, "idle_s" to idleS,
                "trim_ui_hidden" to hidden.toString(), "trim_running_low" to low.toString(),
                "question_after_release" to q2, "trim_background" to bg.toString(), "unloaded_after_background" to unloadedAfterBg,
                "ready_after_foreground" to ready2, "ready_after_foreground_s" to ready2S,
                "fgs_stopped_on_disconnect" to fgsDown, "notification_gone" to notificationGone,
                "loaded_after_idle_disconnected" to loadedAfterIdleDisconnected,
                "unloaded_after_idle" to !LocalChatSessionManager.hasLoadedModel(), "idle_unload_after_s" to idleUnloadS,
                "mem_unloaded" to m0, "mem_resident" to m1, "mem_idle_connected" to mIdle, "mem_caches_released" to m2, "mem_after_background" to m3,
                "decisions" to JSONArray(events.toList()))
        } finally {
            residency.listener = null
            residency.override = null
            residency.policy = com.fersaiyan.cyanbridge.localmodels.residency.ModelResidencyPolicy()
            links.report(com.fersaiyan.cyanbridge.glasses.GlassesLinkState.Source.TEST, false)
            if (!whitelisted0) shell("dumpsys deviceidle whitelist -$pkg")
            com.fersaiyan.cyanbridge.agent.LocalAgentPrefs.setProviderType(context, provider0)
            ExperimentalFlags.enableBenchmark = true
            saveLogcat("policy_$cache.txt")
        }
    }

    /**
     * cachesurvive: the LiteRT-LM caches now live in no_backup/ (LiteRtCacheFiles). Load once (the first load of the
     * run writes them: Device Run clears the app's data), then `pm trim-caches` (what Android does under storage
     * pressure) and an emptied cacheDir; after each, a load must stay a cached load (no 10-41 s cold GPU load).
     */
    @OptIn(ExperimentalApi::class)
    private suspend fun cacheSurvival(model: InstalledLocalModel, entry: LocalModelCatalogEntry) {
        val backend = residencyBackend(args.getString("es_cs_backend") ?: "GPU", entry)
        val cacheFiles = com.fersaiyan.cyanbridge.localmodels.engine.LiteRtCacheFiles
        ExperimentalFlags.enableBenchmark = false
        setBackend(model, entry, backend, if (backend == LocalComputeBackend.CPU) LocalMtpMode.OFF else LocalMtpMode.AUTO)
        fun listing(dir: File) = dir.listFiles().orEmpty().filter { it.isFile }.map { JSONObject(mapOf("name" to it.name, "mb" to it.length() / 1_048_576.0)) }
        suspend fun load(label: String): JSONObject {
            runCatching { LocalChatSessionManager.unload() }
            delay(2_000)
            LiteRtBenchProbe.reset()
            val io0 = procIo()
            val t = SystemClock.elapsedRealtime()
            val details = runCatching { LocalModelsProvider().prepareSelectedModel(context) }
            val loadS = (SystemClock.elapsedRealtime() - t) / 1000.0
            val io1 = procIo()
            return JSONObject(mapOf("label" to label, "ok" to details.isSuccess, "error" to details.exceptionOrNull()?.toString(),
                "active" to details.getOrNull()?.activeBackend?.name, "load_s" to loadS, "initialize_ms" to LiteRtBenchProbe.lastInitializeMs,
                "write_mb" to ((io1["write_bytes"] ?: 0) - (io0["write_bytes"] ?: 0)) / 1_048_576.0,
                "read_mb" to ((io1["read_bytes"] ?: 0) - (io0["read_bytes"] ?: 0)) / 1_048_576.0,
                "cache_dir" to JSONArray(listing(cacheFiles.dir(context))),
                "old_cache_dir_litert" to JSONArray(listing(context.cacheDir).filter { cacheFiles.isCacheFile(it.getString("name")) })))
        }
        // An old build's copy in cache/ is deleted on first use: plant one and forget that the move already ran
        // (an earlier mode of this run may have used the cache directory).
        File(cacheFiles.dir(context), cacheFiles.MOVED_MARKER).delete()
        val planted = File(context.cacheDir, File(model.absolutePath).name + "_1_2.xnnpack_cache").apply { writeText("old") }
        val first = load("first")
        val plantedGone = !planted.exists()
        val second = load("second")
        val trim = shell("pm trim-caches 999G")
        val afterTrim = load("after_pm_trim_caches")
        context.cacheDir.listFiles().orEmpty().forEach { it.deleteRecursively() }
        val afterClear = load("after_cache_dir_cleared")
        runCatching { LocalChatSessionManager.unload() }
        emit("cachesurvive", "backend" to backend.name, "old_copy_deleted" to plantedGone, "trim_output" to trim.trim(),
            "loads" to JSONArray(listOf(first, second, afterTrim, afterClear)), "thermal" to JSONObject(thermal()))
        ExperimentalFlags.enableBenchmark = true
        saveLogcat("cachesurvive_${backend.name}.txt")
    }

    private fun liteRtEngine(): com.fersaiyan.cyanbridge.localmodels.engine.LiteRtLocalInferenceEngine? = runCatching {
        val f = LocalChatSessionManager::class.java.getDeclaredField("engine").apply { isAccessible = true }
        f.get(LocalChatSessionManager) as? com.fersaiyan.cyanbridge.localmodels.engine.LiteRtLocalInferenceEngine
    }.getOrNull()

    /** Patched runtime: the vision encoder is loaded now (null on the stock runtime). */
    private fun visionLoadedNow(): Boolean? = liteRtEngine()?.visionLoaded()

    private fun visionOnGpu(): Boolean = runCatching {
        val f = LocalChatSessionManager::class.java.getDeclaredField("engine").apply { isAccessible = true }
        (f.get(LocalChatSessionManager) as? com.fersaiyan.cyanbridge.localmodels.engine.LiteRtLocalInferenceEngine)?.visionOnGpu == true
    }.getOrDefault(false)

    /** Low-memory kills seen in the events log since the last logcat clear (any process). */
    private fun lmkKills(): JSONArray = JSONArray(
        shell("logcat -d -b events").lineSequence().filter { it.contains("am_kill") || it.contains("lowmemorykiller", ignoreCase = true) }
            .map { it.trim().takeLast(160) }.toList().takeLast(20),
    )

    /** Streamed deltas per second between the first and the last delta (benchmark mode off). */
    private fun deltaRate(messagesS: JSONArray?): Double? {
        if (messagesS == null || messagesS.length() < 3) return null
        val first = messagesS.getDouble(0); val last = messagesS.getDouble(messagesS.length() - 1)
        return if (last > first) (messagesS.length() - 1) / (last - first) else null
    }

    /**
     * mtp: GPU engine with MTP on vs off (owner question 2026-12-07), release-like (production prime, benchmark mode
     * off). Per variant (es_mtp_variants; default ON,OFF,ON,OFF: the first pair may include cold caches): load
     * (Engine.initialize) and ready (load + audio warm-up + prime), memory resident, spoken questions with short
     * (q2_capital, q3_moon) and long answers (q3_sleep, q3_spain; es_mtp_clips) x es_mtp_reps (2), and an on-screen chat
     * reply of about 100 words.
     */
    @OptIn(ExperimentalApi::class)
    private suspend fun mtpCompare(model: InstalledLocalModel, entry: LocalModelCatalogEntry) {
        val variants = (args.getString("es_mtp_variants") ?: "ON,OFF,ON,OFF").split(',').map(String::trim)
        val clips = (args.getString("es_mtp_clips") ?: "q2_capital,q3_moon,q3_sleep,q3_spain").split(',').map(String::trim)
        val reps = args.getString("es_mtp_reps")?.toInt() ?: 2
        val dir = args.getString("es_dir") ?: "/data/local/tmp/es"
        ExperimentalFlags.enableBenchmark = false
        for ((i, v) in variants.withIndex()) {
            runCatching { LocalChatSessionManager.unload() }
            System.gc(); delay(3_000)
            LiteRtBenchProbe.reset()
            setBackend(model, entry, LocalComputeBackend.GPU, if (v == "ON") LocalMtpMode.ON else LocalMtpMode.OFF)
            val t = SystemClock.elapsedRealtime()
            val details = runCatching { LocalModelsProvider().prepareSelectedModel(context) }
            val loadS = (SystemClock.elapsedRealtime() - t) / 1000.0
            while (!LiteRtBenchProbe.audioWarmDone && SystemClock.elapsedRealtime() - t < 120_000) delay(20)
            runCatching { LocalModelsProvider().primeSpokenSystemTurn(context, providers.spokenDecisionSystemTurn()) }
            val primed = waitCache("GPU", 60_000)
            val readyS = (SystemClock.elapsedRealtime() - t) / 1000.0
            delay(1_000)
            val mem = memSnapshot("mtp_${i}_$v")
            val questions = mutableListOf<JSONObject>()
            for (rep in 0 until reps) for (clip in clips) {
                readyForQuestion("GPU")
                val q = timedQuery("GPU", clip, paddedFile(fixture(dir, clip), clip))
                q.put("rep", rep).put("delta_rate", deltaRate(q.optJSONArray("messages_s")))
                questions += q
            }
            // On-screen chat: a longer reply; streamed deltas per second.
            val stamps = mutableListOf<Long>()
            val tc = SystemClock.elapsedRealtime()
            val chat = runCatching {
                LocalModelsProvider().streamChat(
                    context, listOf(mapOf("role" to "user", "content" to "Explain in about 100 words why the sky is blue.")),
                    onToken = { if (it.isNotEmpty()) stamps += SystemClock.elapsedRealtime() }, maxTokens = 200,
                )
            }
            val chatEnd = SystemClock.elapsedRealtime()
            val chatRate = if (stamps.size > 2) (stamps.size - 1) * 1000.0 / (stamps.last() - stamps.first()).coerceAtLeast(1) else null
            emit("mtp", "variant" to v, "i" to i, "ok" to details.isSuccess, "error" to details.exceptionOrNull()?.toString(),
                "details" to details.getOrNull()?.toString(), "load_s" to loadS, "initialize_ms" to LiteRtBenchProbe.lastInitializeMs,
                "ready_s" to readyS, "primed" to primed, "mem" to mem, "questions" to JSONArray(questions),
                "chat_first_s" to stamps.firstOrNull()?.let { (it - tc) / 1000.0 }, "chat_full_s" to (chatEnd - tc) / 1000.0,
                "chat_deltas" to stamps.size, "chat_delta_rate" to chatRate, "chat_chars" to chat.getOrNull()?.length,
                "chat_error" to chat.exceptionOrNull()?.toString(), "thermal" to JSONObject(thermal()))
            saveLogcat("mtp_${i}_$v.txt")
        }
        runCatching { LocalChatSessionManager.unload() }
        ExperimentalFlags.enableBenchmark = true
    }

    /**
     * gpuweights (patched runtime): GPU loads with the runtime's default weight conversion vs convertWeightsOnGpu=false
     * (GpuWeightCache, Adreno). Per variant (es_gw_variants; default default_cold,default_warm,default_warm,cache_cold,
     * cache_warm,cache_warm): cold = the model's caches deleted first. Engine.initialize, ready (warm-up + prime), a
     * spoken question (TTFT), memory resident, the cache directory.
     */
    @OptIn(ExperimentalApi::class)
    private suspend fun gpuWeights(model: InstalledLocalModel, entry: LocalModelCatalogEntry) {
        val variants = (args.getString("es_gw_variants") ?: "default_cold,default_warm,default_warm,cache_cold,cache_warm,cache_warm").split(',').map(String::trim)
        val dir = args.getString("es_dir") ?: "/data/local/tmp/es"
        val cacheFiles = com.fersaiyan.cyanbridge.localmodels.engine.LiteRtCacheFiles
        ExperimentalFlags.enableBenchmark = false
        setBackend(model, entry, LocalComputeBackend.GPU, LocalMtpMode.AUTO)
        for ((i, v) in variants.withIndex()) {
            runCatching { LocalChatSessionManager.unload() }
            System.gc(); delay(3_000)
            com.fersaiyan.cyanbridge.localmodels.engine.GpuWeightCache.override = v.startsWith("cache")
            if (v.endsWith("cold")) cacheFiles.deleteFor(context, File(model.absolutePath).name)
            LiteRtBenchProbe.reset()
            val t = SystemClock.elapsedRealtime()
            val details = runCatching { LocalModelsProvider().prepareSelectedModel(context) }
            val loadS = (SystemClock.elapsedRealtime() - t) / 1000.0
            while (!LiteRtBenchProbe.audioWarmDone && SystemClock.elapsedRealtime() - t < 180_000) delay(20)
            runCatching { LocalModelsProvider().primeSpokenSystemTurn(context, providers.spokenDecisionSystemTurn()) }
            val primed = waitCache("GPU", 60_000)
            val readyS = (SystemClock.elapsedRealtime() - t) / 1000.0
            delay(1_000)
            val mem = memSnapshot("gw_${i}_$v")
            val qs = (0 until 2).map { readyForQuestion("GPU"); timedQuery("GPU", "q2_capital", paddedFile(fixture(dir, "q2_capital"), "q2_capital")) }
            val files = cacheFiles.dir(context).listFiles().orEmpty().filter { it.isFile && it.length() > 1_000_000 }
                .map { JSONObject(mapOf("name" to it.name, "mb" to it.length() / 1_048_576.0)) }
            emit("gpuweights", "variant" to v, "i" to i, "adreno" to com.fersaiyan.cyanbridge.localmodels.engine.GpuWeightCache.isAdreno,
                "convert_off" to com.fersaiyan.cyanbridge.localmodels.engine.GpuWeightCache.adrenoCacheOn(context),
                "ok" to details.isSuccess, "error" to details.exceptionOrNull()?.toString(), "load_s" to loadS,
                "initialize_ms" to LiteRtBenchProbe.lastInitializeMs, "ready_s" to readyS, "primed" to primed, "mem" to mem,
                "questions" to JSONArray(qs), "cache_files" to JSONArray(files), "thermal" to JSONObject(thermal()))
            saveLogcat("gw_${i}_$v.txt")
        }
        com.fersaiyan.cyanbridge.localmodels.engine.GpuWeightCache.override = null
        runCatching { LocalChatSessionManager.unload() }
        ExperimentalFlags.enableBenchmark = true
    }

    /**
     * prepare: the slow first load happens in the preparation step, never at the first question. With empty caches:
     * the preparation service (ModelDownloadForegroundService ACTION_PREPARE, as after a download), then a first
     * question from an unloaded model; a simulated app update (stored fingerprint of the previous version) and the
     * background re-preparation, then a first question; `pm trim-caches`, then a first question.
     * es_prep_backend (AUTO), es_prep_awc=1: the Adreno weight-cache setting on (patched runtime).
     */
    @OptIn(ExperimentalApi::class)
    private suspend fun prepareFlow(model: InstalledLocalModel, entry: LocalModelCatalogEntry) {
        val backend = residencyBackend(args.getString("es_prep_backend"), entry)
        val cache = if (backend == LocalComputeBackend.CPU) "CPU" else "GPU"
        val dir = args.getString("es_dir") ?: "/data/local/tmp/es"
        val readiness = com.fersaiyan.cyanbridge.localmodels.readiness.LocalModelReadinessMonitor
        val service = com.fersaiyan.cyanbridge.localmodels.download.ModelDownloadForegroundService
        val fingerprints = com.fersaiyan.cyanbridge.shared.prefs.AgentPrefs.LocalModelRegistry.preparedFingerprint
        ExperimentalFlags.enableBenchmark = false
        com.fersaiyan.cyanbridge.localmodels.engine.GpuWeightCache.override = args.getString("es_prep_awc") == "1"
        setBackend(model, entry, backend, if (backend == LocalComputeBackend.CPU) LocalMtpMode.OFF else LocalMtpMode.AUTO)
        suspend fun waitPrepared(timeoutMs: Long): Double {
            val t = SystemClock.elapsedRealtime()
            // Started (PREPARING) and back to IDLE.
            while (service.state.value.phase != com.fersaiyan.cyanbridge.localmodels.download.ModelDownloadForegroundService.Companion.Phase.PREPARING && SystemClock.elapsedRealtime() - t < 10_000) delay(50)
            while (service.state.value.phase != com.fersaiyan.cyanbridge.localmodels.download.ModelDownloadForegroundService.Companion.Phase.IDLE && SystemClock.elapsedRealtime() - t < timeoutMs) delay(100)
            delay(500)
            return (SystemClock.elapsedRealtime() - t) / 1000.0
        }
        suspend fun firstQuestion(label: String): JSONObject {
            runCatching { LocalChatSessionManager.unload() }
            System.gc(); delay(2_000)
            LiteRtBenchProbe.reset()
            val t = SystemClock.elapsedRealtime()
            runCatching { LocalModelsProvider().prepareSelectedModel(context) }
            val loadS = (SystemClock.elapsedRealtime() - t) / 1000.0
            val q = timedQuery(cache, "q2_capital", paddedFile(fixture(dir, "q2_capital"), "q2_capital"))
            return JSONObject(mapOf("label" to label, "load_s" to loadS, "initialize_ms" to LiteRtBenchProbe.lastInitializeMs,
                "question" to q, "from_press_to_tts_chunk_s" to loadS + (q.optDouble("tts_chunk_s", 0.0)),
                "fingerprint" to fingerprints[model.id][context], "caches_mb" to com.fersaiyan.cyanbridge.localmodels.engine.LiteRtCacheFiles.dir(context)
                    .listFiles().orEmpty().filter { it.name.startsWith(File(model.absolutePath).name) }.sumOf { it.length() } / 1_048_576.0))
        }
        try {
            runCatching { LocalChatSessionManager.unload() }
            com.fersaiyan.cyanbridge.localmodels.engine.LiteRtCacheFiles.deleteFor(context, File(model.absolutePath).name)
            fingerprints[model.id].remove(context)
            delay(1_000)
            val t = SystemClock.elapsedRealtime()
            service.startPreparation(context, model.id)
            val prepS = waitPrepared(300_000)
            val fp0 = fingerprints[model.id][context]
            val first = firstQuestion("after_prepare")
            // Simulated app update: the stored fingerprint is the previous version's.
            val current = readiness.fingerprint(context, model)
            fingerprints[model.id][context] = current.copy(appVersion = current.appVersion - 1).encode()
            runCatching { LocalChatSessionManager.unload() }
            delay(1_000)
            val started = readiness.prepareInBackgroundIfNeeded(context, model, "bench: app update")
            val reprepS = if (started) waitPrepared(300_000) else null
            val afterUpdate = firstQuestion("after_app_update")
            shell("pm trim-caches 999G")
            val afterTrim = firstQuestion("after_pm_trim_caches")
            emit("prepare", "backend" to backend.name, "adreno_weight_cache" to com.fersaiyan.cyanbridge.localmodels.engine.GpuWeightCache.adrenoCacheOn(context),
                "prepare_s" to prepS, "prepare_wall_s" to (SystemClock.elapsedRealtime() - t) / 1000.0, "fingerprint_after_prepare" to fp0,
                "reprepare_started" to started, "reprepare_s" to reprepS,
                "loads" to JSONArray(listOf(first, afterUpdate, afterTrim)), "thermal" to JSONObject(thermal()))
        } finally {
            com.fersaiyan.cyanbridge.localmodels.engine.GpuWeightCache.override = null
            runCatching { LocalChatSessionManager.unload() }
            ExperimentalFlags.enableBenchmark = true
            saveLogcat("prepare_${backend.name}.txt")
        }
    }

    /**
     * kvrestore (patched runtime, patch D): a fresh CPU engine (as after a cold process start) primes the spoken system
     * turn by restoring the saved state (PromptStateFiles) vs prefilling it. Variants (es_kv_variants; default
     * save,restore,prefill,restore,prefill): load + audio warm-up + prime (ready), then a spoken question.
     */
    @OptIn(ExperimentalApi::class)
    private suspend fun kvRestore(model: InstalledLocalModel, entry: LocalModelCatalogEntry) {
        val variants = (args.getString("es_kv_variants") ?: "save,restore,prefill,restore,prefill").split(',').map(String::trim)
        val dir = args.getString("es_dir") ?: "/data/local/tmp/es"
        val states = com.fersaiyan.cyanbridge.localmodels.engine.PromptStateFiles
        // es_kv_backend=GPU: the per-phone GPU decision (first prime: prefill, save, time a restore), then restores.
        val gpu = args.getString("es_kv_backend") == "GPU"
        val cache = if (gpu) "GPU" else "CPU"
        ExperimentalFlags.enableBenchmark = false
        setBackend(model, entry, if (gpu) LocalComputeBackend.GPU else LocalComputeBackend.CPU, if (gpu) LocalMtpMode.AUTO else LocalMtpMode.OFF)
        if (gpu) com.fersaiyan.cyanbridge.shared.prefs.AgentPrefs.LocalModelRegistry.gpuStateRestore[context] = null
        com.fersaiyan.cyanbridge.localmodels.engine.LiteRtCacheFiles.dir(context).listFiles().orEmpty()
            .filter { it.name.endsWith(states.SUFFIX) }.forEach { it.delete() }
        try {
            for ((i, v) in variants.withIndex()) {
                runCatching { LocalChatSessionManager.unload() }
                System.gc(); delay(3_000)
                states.override = if (v == "prefill") false else null
                LiteRtBenchProbe.reset()
                LiteRtBenchProbe.lastPrimeRestored = false
                LiteRtBenchProbe.lastGpuStateDecision = null
                val t = SystemClock.elapsedRealtime()
                runCatching { LocalModelsProvider().prepareSelectedModel(context) }
                val loadS = (SystemClock.elapsedRealtime() - t) / 1000.0
                while (!LiteRtBenchProbe.audioWarmDone && SystemClock.elapsedRealtime() - t < 120_000) delay(20)
                val tp = SystemClock.elapsedRealtime()
                runCatching { LocalModelsProvider().primeSpokenSystemTurn(context, providers.spokenDecisionSystemTurn()) }
                val primed = waitCache(cache, 60_000)
                val primeS = (SystemClock.elapsedRealtime() - tp) / 1000.0
                val decision = LiteRtBenchProbe.lastGpuStateDecision
                val readyS = (SystemClock.elapsedRealtime() - t) / 1000.0
                val restored = LiteRtBenchProbe.lastPrimeRestored
                val files = com.fersaiyan.cyanbridge.localmodels.engine.LiteRtCacheFiles.dir(context).listFiles().orEmpty()
                    .filter { it.name.endsWith(states.SUFFIX) }.map { JSONObject(mapOf("name" to it.name.takeLast(60), "kb" to it.length() / 1024)) }
                val q = timedQuery(cache, "q2_capital", paddedFile(fixture(dir, "q2_capital"), "q2_capital"))
                val q2 = run { readyForQuestion(cache); timedQuery(cache, "q3_moon", paddedFile(fixture(dir, "q3_moon"), "q3_moon")) }
                emit("kvrestore", "backend" to cache, "variant" to v, "i" to i, "gpu_decision" to decision, "load_s" to loadS, "initialize_ms" to LiteRtBenchProbe.lastInitializeMs,
                    "prime_s" to primeS, "prime_ms" to LiteRtBenchProbe.lastPrimeMs, "primed" to primed, "restored" to restored,
                    "ready_s" to readyS, "state_files" to JSONArray(files), "first_question" to q, "second_question" to q2,
                    "mem" to memSnapshot("kv_${i}_$v"), "thermal" to JSONObject(thermal()))
                saveLogcat("kv_${i}_$v.txt")
            }
        } finally {
            states.override = null
            runCatching { LocalChatSessionManager.unload() }
            ExperimentalFlags.enableBenchmark = true
        }
    }

    // ---------------------------------------------------------------------------------------------- helpers

    private fun saveLogcat(name: String) {
        val pid = android.os.Process.myPid().toString()
        File(outDir, name).writeText(
            shell("logcat -d -v threadtime").lineSequence()
                .filter { line -> line.split(Regex("\\s+")).getOrNull(2) == pid && LOG_KEEP.containsMatchIn(line) && !LOG_DROP.containsMatchIn(line) }
                .joinToString("\n"),
        )
        shell("logcat -c")
    }

    private fun staged(path: String): String {
        if (!path.startsWith("/data/local/tmp/")) return path
        val dst = File(stageDir, File(path).name)
        if (!dst.isFile) shell("cp $path ${dst.absolutePath}")
        return dst.absolutePath
    }

    private val PHOTO: String get() {
        val f = File(stageDir, "socks_yellow.jpg")
        if (!f.isFile) instrumentation.context.assets.open("glasses_questions/socks_yellow.jpg").use { i -> f.outputStream().use { i.copyTo(it) } }
        return f.absolutePath
    }

    private fun shell(cmd: String): String =
        instrumentation.uiAutomation.executeShellCommand(cmd).use { pfd ->
            android.os.ParcelFileDescriptor.AutoCloseInputStream(pfd).use { String(it.readBytes()) }
        }

    private fun emit(event: String, vararg fields: Pair<String, Any?>) = emitJson(JSONObject(mapOf("event" to event) + fields.toMap()))

    private fun emitJson(json: JSONObject) {
        json.put("t_session_s", (SystemClock.elapsedRealtime() - sessionStart) / 1000.0)
        val keys = json.keys().asSequence().toList()
        for (k in keys) { val v = json.opt(k); if (v is Double && !v.isFinite()) json.put(k, JSONObject.NULL) }
        results.appendText(json.toString() + "\n")
        println("ES_EVENT ${json.toString().take(1500)}")
    }

    private fun thermal(): Map<String, Any?> {
        val pm = context.getSystemService(PowerManager::class.java)
        val battery = context.registerReceiver(null, android.content.IntentFilter(android.content.Intent.ACTION_BATTERY_CHANGED))
        return mapOf(
            "thermal_status" to pm?.currentThermalStatus,
            "battery_temp_c" to (battery?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, -1) ?: -1) / 10.0,
        )
    }

    private fun memTotalGb(): Double = (meminfo()["MemTotal"] ?: 0) / 1_048_576.0

    private fun advertisedMemGb(): Double? = if (android.os.Build.VERSION.SDK_INT >= 34) {
        val mi = android.app.ActivityManager.MemoryInfo().also { context.getSystemService(android.app.ActivityManager::class.java).getMemoryInfo(it) }
        mi.advertisedMem.takeIf { it > 0 }?.let { it / 1e9 }
    } else null

    private fun meminfo(): Map<String, Long> = kv(File("/proc/meminfo"))
    private fun procIo(): Map<String, Long> = kv(File("/proc/self/io"))
    private fun kv(file: File): Map<String, Long> = runCatching {
        file.readLines().mapNotNull { line ->
            val parts = line.split(':', limit = 2)
            if (parts.size != 2) null else parts[0].trim() to (parts[1].trim().split(' ').first().toLongOrNull() ?: return@mapNotNull null)
        }.toMap()
    }.getOrDefault(emptyMap())

    private fun pcm(bytes: ByteArray): ShortArray {
        var offset = 12
        while (offset + 8 <= bytes.size) {
            val id = String(bytes, offset, 4, Charsets.US_ASCII)
            val size = ByteBuffer.wrap(bytes, offset + 4, 4).order(ByteOrder.LITTLE_ENDIAN).int
            if (id == "data") {
                val start = offset + 8
                val buffer = ByteBuffer.wrap(bytes, start, minOf(size, bytes.size - start)).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
                return ShortArray(buffer.remaining()).also { buffer.get(it) }
            }
            offset += 8 + size + (size and 1)
        }
        error("no data chunk")
    }

    private fun writeWav(file: File, pcm: ShortArray): File {
        RandomAccessFile(file, "rw").use { out ->
            out.setLength(0)
            val bytes = ByteBuffer.allocate(44 + pcm.size * 2).order(ByteOrder.LITTLE_ENDIAN)
            bytes.put("RIFF".toByteArray()).putInt(36 + pcm.size * 2).put("WAVEfmt ".toByteArray()).putInt(16)
                .putShort(1).putShort(1).putInt(16_000).putInt(32_000).putShort(2).putShort(16)
                .put("data".toByteArray()).putInt(pcm.size * 2)
            pcm.forEach { bytes.putShort(it) }
            out.write(bytes.array())
        }
        return file
    }

    private companion object {
        val ENROLL = listOf("enroll1", "enroll2", "enroll3")
        /** QuestionMicrophone.playTone: a 240 ms beep and 300 ms after it. */
        const val BEEP_S = 0.54
        val LOG_KEEP = Regex(
            "LiteRtLocalEngine|BENCH|Spare|Primed|primed|ModelResidency|SpokenSystemTurn|LocalChatSession|LocalModelsProvider|AIHijack|SpokenQuestionFlow|" +
                "EARLY_START|SPEAKER_GATE|StreamingSpeakerCheck|VoiceProfile|AudioQuestionRecorder|ImageQuestionAudio|QuestionLatency|" +
                "litert|LiteRt|tflite|native|OpenCL|delegate|Qnn|QNN|dispatch|prefill|decode|FATAL|AndroidRuntime|lowmemory",
        )
        val LOG_DROP = Regex("Failed to get buffer requirements|Replacing \\d+ out of|magic_number_utils|mel_filterbank")
    }
}
