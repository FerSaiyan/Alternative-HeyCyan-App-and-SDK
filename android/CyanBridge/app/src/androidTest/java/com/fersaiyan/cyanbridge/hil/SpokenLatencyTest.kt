package com.fersaiyan.cyanbridge.hil

import android.content.Context
import android.os.BatteryManager
import android.os.PowerManager
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.fersaiyan.cyanbridge.BuildConfig
import com.fersaiyan.cyanbridge.ai.questions.AssistantProviderQueries
import com.fersaiyan.cyanbridge.localagent.memory.RagProfile
import com.fersaiyan.cyanbridge.localmodels.catalog.LocalModelCatalogRepository
import com.fersaiyan.cyanbridge.localmodels.engine.LiteRtBenchProbe
import com.fersaiyan.cyanbridge.localmodels.provider.LocalModelsProvider
import com.fersaiyan.cyanbridge.localmodels.session.LocalChatSessionManager
import com.fersaiyan.cyanbridge.localmodels.settings.LocalComputeBackend
import com.fersaiyan.cyanbridge.localmodels.settings.LocalGenerationSettings
import com.fersaiyan.cyanbridge.localmodels.settings.LocalModelSettingsRepository
import com.fersaiyan.cyanbridge.localmodels.settings.LocalMtpMode
import com.fersaiyan.cyanbridge.localmodels.settings.LocalMtpSettingsRepository
import com.fersaiyan.cyanbridge.localmodels.storage.LocalModelStorageRepository
import com.fersaiyan.cyanbridge.localmodels.tts.MultilingualSpeechChunker
import com.fersaiyan.cyanbridge.shared.assistant.SpokenDecisionParser
import com.fersaiyan.cyanbridge.shared.settings.AgentProviderType
import com.google.ai.edge.litertlm.ExperimentalApi
import com.google.ai.edge.litertlm.ExperimentalFlags
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * What the user waits for after a spoken glasses question on the local model, through the 2.6.0 app's own path:
 * AssistantProviderQueries.query (the spoken-decision system turn, the time in the user turn, the recording sent to
 * the model as audio) -> LocalModelsProvider -> LocalChatSessionManager -> LiteRtLocalInferenceEngine with its
 * system-prompt cache (GPU/NPU "spare" primed after each question, CPU primed root + clone), at the app's settings for
 * the catalog model (backend, sampler, MTP AUTO, CPU threads, context).
 *
 * t0 = the moment query() is called with the finished recording on disk (the clip padded with the 0.5 s lead and the
 * 1.0 s endpoint silence a real recording carries). The endpoint wait itself (1.0 s of silence before the app decides
 * the question ended) happens before t0 and is not included.
 *
 * Per backend: cool down (thermal status 0 and battery within sl_cool_delta_c of the session start, polled every
 * sl_cool_poll_s, capped at sl_cool_cap_s), load (timed), prime the system turn the app's way
 * (LocalModelsProvider.primeSpokenSystemTurn), then sl_warmup discarded and the timed questions, each one only after
 * the cache for it is ready again (as when a new question comes after the previous answer was spoken).
 *
 * Questions run without a follow-up session (session = null): the app keeps a spoken question's conversation open for
 * 3 minutes for follow-ups and primes the spare when that window lapses; without the session the spare is primed right
 * after the answer, which is the same state the next new question finds, minus the 3-minute wait. The turn itself is
 * the same.
 *
 * Arguments: sl_npu_model, sl_model, sl_npu_sha, sl_sha, sl_backends (GPU,NPU,CPU,CPU_NOMTP,GPU_NOMTP),
 * sl_warm_clips, sl_clips (asset stems under glasses_questions), sl_cool_cap_s (240), sl_cool_poll_s (15),
 * sl_cool_delta_c (1.0), sl_start_budget_min (45: no new backend after this), sl_out (results dir).
 */
@RunWith(AndroidJUnit4::class)
class SpokenLatencyTest {
    @OptIn(ExperimentalApi::class)
    @Test fun spokenLatency() = runBlocking<Unit> {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val args = InstrumentationRegistry.getArguments()
        val sessionStart = SystemClock.elapsedRealtime()
        fun shell(cmd: String): String =
            instrumentation.uiAutomation.executeShellCommand(cmd).use { pfd ->
                android.os.ParcelFileDescriptor.AutoCloseInputStream(pfd).use { String(it.readBytes()) }
            }
        // getExternalFilesDir creates the app's external folder (absent after Device Run clears app storage); an
        // explicit sl_out inside it can only be created after that.
        val externalDir = checkNotNull(context.getExternalFilesDir(null)) { "no external files dir" }
        val out = File(args.getString("sl_out") ?: File(externalDir, "sl-results").path).apply { mkdirs() }
        check(out.isDirectory) { "cannot create $out" }
        val results = File(out, "sl_results.jsonl")
        fun emit(map: Map<String, Any?>) {
            // getThermalHeadroom returns NaN when polled within ~1 s; JSONObject.toString() gives null on NaN.
            val clean = map.mapValues { (_, v) -> if ((v is Double && !v.isFinite()) || (v is Float && !v.isFinite())) null else v }
            val line = JSONObject(clean + ("t_session_s" to (SystemClock.elapsedRealtime() - sessionStart) / 1000.0)).toString()
            results.appendText(line + "\n")
            println("SL_EVENT $line")
        }
        val stageDir = File(context.getExternalFilesDir(null), "sl-in").apply { mkdirs() }
        fun staged(path: String): String {
            if (!path.startsWith("/data/local/tmp/")) return path
            val dst = File(stageDir, File(path).name)
            if (!dst.isFile) {
                val t = SystemClock.elapsedRealtime()
                shell("cp $path ${dst.absolutePath}")
                emit(mapOf("event" to "stage", "file" to dst.name, "bytes" to dst.length(), "s" to (SystemClock.elapsedRealtime() - t) / 1000.0))
            }
            return dst.absolutePath
        }
        val start = thermal(context)
        val startTemp = start["battery_temp_c"] as Double
        val soc = "${android.os.Build.SOC_MANUFACTURER}|${android.os.Build.SOC_MODEL}"
        emit(mapOf("event" to "device", "model" to android.os.Build.MODEL, "soc" to soc, "sdk" to android.os.Build.VERSION.SDK_INT,
            "litertlm" to BuildConfig.LITERT_LM_VERSION, "version" to BuildConfig.VERSION_NAME, "build_type" to BuildConfig.BUILD_TYPE,
            "cpus" to Runtime.getRuntime().availableProcessors()) + start)
        runCatching { shell("logcat -G 16M") }
        shell("logcat -c")

        val npuModel = args.getString("sl_npu_model")?.let(::staged)?.let(::File)?.takeIf { it.isFile }
        val model = args.getString("sl_model")?.let(::staged)?.let(::File)?.takeIf { it.isFile }
        assumeTrue("Requires sl_model or sl_npu_model", npuModel != null || model != null)

        // Benchmark mode makes LiteRT-LM record prefill/decode statistics per turn (read through LiteRtBenchProbe).
        ExperimentalFlags.enableBenchmark = true

        // The recordings: Piper TTS clips from the test assets, padded like a real recording.
        val assets = instrumentation.context.assets
        val all = assets.list("glasses_questions").orEmpty().filter { it.startsWith("en_") && it.endsWith(".wav") }
        fun clip(stem: String): Pair<String, File> {
            val name = all.first { it.substringAfter('_').substringBefore("__") == stem }
            val raw = assets.open("glasses_questions/$name").use { it.readBytes() }
            return name to padded(context, raw, name)
        }
        val warmClips = (args.getString("sl_warm_clips") ?: "memory_dog,memory_wife").split(',').map { clip(it.trim()) }
        val clips = (args.getString("sl_clips") ?: "capital_city,next_holiday,tell_joke,memory_allergy,memory_dentist")
            .split(',').map { clip(it.trim()) }
        emit(mapOf("event" to "clips", "warmup" to warmClips.joinToString { it.first }, "timed" to clips.joinToString { it.first },
            "seconds" to (warmClips + clips).joinToString { "%.2f".format((it.second.length() - 44) / 32000.0) }))

        // Register the files the way a catalog download does.
        val npuEntry = LocalModelCatalogRepository.findById("gemma4-e2b-it-npu")!!
        val gpuEntry = LocalModelCatalogRepository.findById("gemma4-e2b-it-litert")!!
        // sl_import=true (emulator smoke only): register as an imported file, which skips the catalog's free-storage check.
        val asImport = args.getString("sl_import") == "true"
        fun register(entry: com.fersaiyan.cyanbridge.localmodels.catalog.LocalModelCatalogEntry, file: File, sha: String?) =
            if (asImport) LocalModelStorageRepository.registerImportedModel(context, entry.displayName, file)
            else LocalModelStorageRepository.registerCatalogModel(context, entry, file, sha)
        val npuInstalled = npuModel?.let { register(npuEntry, it, args.getString("sl_npu_sha")) }
        val installed = model?.let { register(gpuEntry, it, args.getString("sl_sha")) }
        emit(mapOf("event" to "registered", "as_import" to asImport, "npu_id" to npuInstalled?.id, "id" to installed?.id))

        val providers = AssistantProviderQueries(context = { context }, languageTag = { "en" })
        val backends = (args.getString("sl_backends") ?: "GPU,NPU,CPU,CPU_NOMTP,GPU_NOMTP").split(',').map(String::trim)
        val coolCapS = args.getString("sl_cool_cap_s")?.toLong() ?: 240L
        val coolPollS = args.getString("sl_cool_poll_s")?.toLong() ?: 15L
        val coolDelta = args.getString("sl_cool_delta_c")?.toDouble() ?: 1.0
        val budgetMin = args.getString("sl_start_budget_min")?.toDouble() ?: 45.0

        for ((index, name) in backends.withIndex()) {
            if ((SystemClock.elapsedRealtime() - sessionStart) / 60_000.0 > budgetMin) {
                emit(mapOf("event" to "skipped", "backend" to name, "reason" to "session time budget"))
                continue
            }
            val target = if (name == "NPU") npuInstalled else installed
            if (target == null) { emit(mapOf("event" to "skipped", "backend" to name, "reason" to "no model")); continue }
            val result = runCatching {
                runBackend(context, providers, ::emit, name, target, if (name == "NPU") npuEntry else gpuEntry, warmClips, clips,
                    startTemp, coolCapS, coolPollS, coolDelta)
            }
            result.onFailure {
                emit(mapOf("event" to "backend_failed", "backend" to name, "error" to it.toString()))
                it.printStackTrace()
            }
            runCatching { LocalChatSessionManager.unload() }
            File(out, "logcat_${index}_$name.txt").writeText(
                shell("logcat -d -v threadtime").lineSequence().filter { LOG_KEEP.containsMatchIn(it) }.joinToString("\n"),
            )
            shell("logcat -c")
        }
        emit(mapOf("event" to "done") + thermal(context))
    }

    private suspend fun runBackend(
        context: Context, providers: AssistantProviderQueries, emit: (Map<String, Any?>) -> Unit, name: String,
        model: com.fersaiyan.cyanbridge.localmodels.storage.InstalledLocalModel,
        entry: com.fersaiyan.cyanbridge.localmodels.catalog.LocalModelCatalogEntry,
        warmClips: List<Pair<String, File>>, clips: List<Pair<String, File>>,
        startTemp: Double, coolCapS: Long, coolPollS: Long, coolDelta: Double,
    ) {
        // Cool-down before the load.
        val coolStart = SystemClock.elapsedRealtime()
        val before = thermal(context)
        var now = before
        while (true) {
            val ok = now["thermal_status"] == 0 && (now["battery_temp_c"] as Double) <= startTemp + coolDelta
            if (ok || SystemClock.elapsedRealtime() - coolStart >= coolCapS * 1000) break
            delay(coolPollS * 1000)
            now = thermal(context)
        }
        val cooled = now["thermal_status"] == 0 && (now["battery_temp_c"] as Double) <= startTemp + coolDelta
        emit(mapOf("event" to "cooldown", "backend" to name, "wait_s" to (SystemClock.elapsedRealtime() - coolStart) / 1000.0,
            "reached" to cooled, "start_status" to before["thermal_status"], "start_temp_c" to before["battery_temp_c"],
            "end_status" to now["thermal_status"], "end_temp_c" to now["battery_temp_c"], "end_headroom" to now["thermal_headroom_10s"],
            "session_start_temp_c" to startTemp))

        // The app's settings for the catalog model, with this backend; MTP AUTO (app default) or OFF.
        val base = name.removeSuffix("_NOMTP")
        val backend = when (base) {
            "NPU" -> LocalComputeBackend.NPU_EXPERIMENTAL
            "GPU" -> LocalComputeBackend.GPU
            else -> LocalComputeBackend.CPU
        }
        LocalModelStorageRepository.setSelectedModelId(context, model.id)
        val settings = LocalGenerationSettings.defaultsFor(entry).copy(computeBackend = backend)
        LocalModelSettingsRepository.saveForModel(context, model.id, settings)
        LocalMtpSettingsRepository.setMode(context, model.id, if (name.endsWith("_NOMTP")) LocalMtpMode.OFF else LocalMtpMode.AUTO)
        LiteRtBenchProbe.reset()

        val tLoad = SystemClock.elapsedRealtime()
        val details = LocalModelsProvider().prepareSelectedModel(context)
        val loadS = (SystemClock.elapsedRealtime() - tLoad) / 1000.0
        emit(mapOf("event" to "load", "backend" to name, "model" to File(model.absolutePath).name, "load_s" to loadS,
            "details" to details?.toString(), "temperature" to settings.temperature, "top_k" to settings.topK, "top_p" to settings.topP,
            "seed" to settings.seed, "max_tokens" to settings.maxTokens, "cpu_threads" to settings.cpuThreads,
            "context" to settings.contextSize) + thermal(context))

        // The engine warms the audio encoder right after a load (and closes any spare doing so): let it finish first.
        val tAudio = SystemClock.elapsedRealtime()
        while (!LiteRtBenchProbe.audioWarmDone && SystemClock.elapsedRealtime() - tAudio < 60_000) delay(100)
        emit(mapOf("event" to "audio_warm", "backend" to name, "done" to LiteRtBenchProbe.audioWarmDone,
            "wait_s" to (SystemClock.elapsedRealtime() - tAudio) / 1000.0))

        // The app's priming of the spoken-question system turn (GlassesQuestions.primeSpokenSystemTurn's call).
        val system = providers.spokenDecisionSystemTurn()
        val tPrime = SystemClock.elapsedRealtime()
        LocalModelsProvider().primeSpokenSystemTurn(context, system)
        val primedNow = waitCache(base, 60_000)
        emit(mapOf("event" to "primed", "backend" to name, "system_chars" to system.length, "ready" to primedNow,
            "wall_s" to (SystemClock.elapsedRealtime() - tPrime) / 1000.0, "prime_ms" to LiteRtBenchProbe.lastPrimeMs,
            "primes" to LiteRtBenchProbe.primeCount))

        for ((i, item) in (warmClips + clips).withIndex()) {
            val (clipName, wav) = item
            val timed = i >= warmClips.size
            val tWait = SystemClock.elapsedRealtime()
            var cacheReady = waitCache(base, 25_000)
            var reprimed = false
            if (!cacheReady) {
                // Not re-primed by the engine on its own: ask again the app's way once (logged as reprimed).
                reprimed = true
                LocalModelsProvider().primeSpokenSystemTurn(context, system)
                cacheReady = waitCache(base, 25_000)
            }
            val cacheWaitS = (SystemClock.elapsedRealtime() - tWait) / 1000.0
            val th = thermal(context)
            val raw = StringBuilder()
            var fed = 0
            var firstTokenNs = -1L
            var answerNs = -1L
            var sentenceNs = -1L
            var ttsNs = -1L
            val chunker = MultilingualSpeechChunker(onChunkReady = { _, _ -> if (ttsNs < 0) ttsNs = SystemClock.elapsedRealtimeNanos() })
            chunker.startSession(1L)
            val primesBefore = LiteRtBenchProbe.primeCount
            // t0: the finished recording is handed to the model.
            val t0 = SystemClock.elapsedRealtimeNanos()
            val reply = runCatching {
                providers.query(
                    userPrompt = "", providerType = AgentProviderType.LOCAL_AGENT, ragProfile = RagProfile.NONE,
                    audioPath = wav.path, decisionRoutes = true,
                    onToken = { delta ->
                        val ts = SystemClock.elapsedRealtimeNanos()
                        if (delta.isNotEmpty() && firstTokenNs < 0) firstTokenNs = ts
                        raw.append(delta)
                        val speakable = SpokenDecisionParser.speakablePrefix(raw.toString())
                        if (speakable.length > fed) {
                            if (answerNs < 0) answerNs = ts
                            chunker.append(speakable.substring(fed), 1L)
                            fed = speakable.length
                        }
                        if (sentenceNs < 0 && SENTENCE_END.containsMatchIn(speakable)) sentenceNs = ts
                    },
                )
            }
            val tEnd = SystemClock.elapsedRealtimeNanos()
            chunker.finish(1L)
            val ttsAtEnd = ttsNs < 0
            if (ttsNs < 0) ttsNs = SystemClock.elapsedRealtimeNanos()
            val text = reply.getOrNull().orEmpty()
            if (sentenceNs < 0 && SpokenDecisionParser.speakablePrefix(text, complete = true).isNotBlank()) sentenceNs = tEnd
            val b = LiteRtBenchProbe.lastBenchmark
            fun s(ns: Long) = if (ns < 0) null else (ns - t0) / 1e9
            emit(
                mapOf(
                    "event" to if (timed) "run" else "warmup", "backend" to name, "i" to i, "clip" to clipName,
                    "route" to SpokenDecisionParser.routeOf(text)?.tag, "source" to LiteRtBenchProbe.conversationSource,
                    "cache_ready_before" to cacheReady, "cache_wait_s" to cacheWaitS, "reprimed" to reprimed, "primes_during" to LiteRtBenchProbe.primeCount - primesBefore,
                    "first_token_s" to s(firstTokenNs), "answer_start_s" to s(answerNs), "first_sentence_s" to s(sentenceNs),
                    "tts_first_chunk_s" to s(ttsNs), "tts_chunk_only_at_end" to ttsAtEnd, "full_s" to (tEnd - t0) / 1e9,
                    "prefill_tokens" to b?.lastPrefillTokenCount, "prefill_tps" to b?.lastPrefillTokensPerSecond,
                    "decode_tokens" to b?.lastDecodeTokenCount, "decode_tps" to b?.lastDecodeTokensPerSecond,
                    "bench_ttft_s" to b?.timeToFirstTokenInSecond, "chars" to text.length,
                    "error" to reply.exceptionOrNull()?.toString(), "reply" to text.take(200),
                ) + th,
            )
            // The answer would be spoken now; the engine primes its spare meanwhile (waitCache before the next one).
        }
        emit(mapOf("event" to "backend_end", "backend" to name) + thermal(context))
    }

    /** Waits until the system-turn cache for the next question is ready: GPU/NPU spare, CPU primed root. */
    private suspend fun waitCache(base: String, timeoutMs: Long): Boolean {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (SystemClock.elapsedRealtime() < deadline) {
            val ready = if (base == "CPU") LiteRtBenchProbe.rootPrimed else LiteRtBenchProbe.spareReady
            if (ready) return true
            delay(100)
        }
        return false
    }

    private fun thermal(context: Context): Map<String, Any?> {
        val pm = context.getSystemService(PowerManager::class.java)
        val battery = context.registerReceiver(null, android.content.IntentFilter(android.content.Intent.ACTION_BATTERY_CHANGED))
        return mapOf(
            "thermal_status" to pm?.currentThermalStatus,
            "thermal_headroom_10s" to runCatching { pm?.getThermalHeadroom(10)?.toDouble() }.getOrNull(),
            "battery_temp_c" to (battery?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, -1) ?: -1) / 10.0,
        )
    }

    /** 16 kHz mono PCM16 fixture with 0.5 s of lead silence and the app's 1.0 s endpoint silence. */
    private fun padded(context: Context, bytes: ByteArray, name: String): File {
        var offset = 12
        var data = -1
        while (offset + 8 <= bytes.size) {
            val id = String(bytes, offset, 4)
            val size = ByteBuffer.wrap(bytes, offset + 4, 4).order(ByteOrder.LITTLE_ENDIAN).int
            if (id == "data") { data = offset + 8; break }
            offset += 8 + size + (size and 1)
        }
        check(data > 0) { "no data chunk in $name" }
        val pcm = ByteArray(LEAD_MS * 32) + bytes.copyOfRange(data, bytes.size) + ByteArray(ENDPOINT_MS * 32)
        val file = File(context.cacheDir, "sl_$name")
        RandomAccessFile(file, "rw").use { out ->
            out.setLength(0)
            val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
            header.put("RIFF".toByteArray()).putInt(36 + pcm.size).put("WAVEfmt ".toByteArray()).putInt(16)
                .putShort(1).putShort(1).putInt(16_000).putInt(32_000).putShort(2).putShort(16)
                .put("data".toByteArray()).putInt(pcm.size)
            out.write(header.array())
            out.write(pcm)
        }
        return file
    }

    private companion object {
        const val LEAD_MS = 500
        const val ENDPOINT_MS = 1_000
        val SENTENCE_END = Regex("""[.!?…](\s|["')\]]|$)""")
        val LOG_KEEP = Regex(
            "LiteRtLocalEngine|BENCH|Spare|Primed|primed|SpokenSystemTurn|LocalChatSession|LocalModelsProvider|AIHijack|" +
                "GraphPriority|HtpPerformanceMode|HtpPerfCtrlMode|litert|LiteRt|tflite|OpenCL|Qnn|QNN|dispatch|Dispatch|" +
                "prefill|decode|FATAL|crash|lowmemory|lmkd|thermal|AndroidRuntime",
        )
    }
}
