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
import com.fersaiyan.cyanbridge.localmodels.engine.NpuArtifactDownloader
import com.fersaiyan.cyanbridge.localmodels.engine.NpuArtifacts
import com.fersaiyan.cyanbridge.localmodels.engine.SessionTurn
import com.fersaiyan.cyanbridge.localmodels.engine.SessionUnavailableException
import com.fersaiyan.cyanbridge.localmodels.provider.LocalModelsProvider
import com.fersaiyan.cyanbridge.localmodels.session.LocalChatSessionManager
import com.fersaiyan.cyanbridge.localmodels.storage.InstalledLocalModel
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
import com.fersaiyan.cyanbridge.shared.assistant.SpokenQuestionSpeech
import com.fersaiyan.cyanbridge.shared.assistant.SpokenSessionTurn
import com.fersaiyan.cyanbridge.shared.assistant.SpokenSessionUnavailableException
import com.fersaiyan.cyanbridge.shared.assistant.WebSearchOutcome
import com.fersaiyan.cyanbridge.shared.audio.PcmEnergy
import com.fersaiyan.cyanbridge.shared.prefs.get
import com.fersaiyan.cyanbridge.shared.prefs.remove
import com.fersaiyan.cyanbridge.shared.prefs.set
import com.fersaiyan.cyanbridge.shared.settings.AgentProviderType
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn

/**
 * 2.5.1 vs 2.6.1 timeline comparison (owner request 2026-12-07). The SAME scenario harness lives on both branches
 * (bench/compare-251 at 820b44b9 and perf/model-residency); only the [V] adapter at the end differs. Each run is one
 * glasses question from the button press to the answer, on the app's shared SpokenQuestionFlow with the production
 * brain wiring (AndroidSpokenQuestionPorts' local calls: kept conversation, session turns, streamed answers), the
 * app's QuestionMicrophone capture loop over paced fixture audio (endpoint, voice check, early start), the press-time
 * model load of AiQuestionForegroundService and a simulated glasses photo source.
 *
 * Scenarios (cmp_scenarios): S1 voice / unloaded, S2 voice / ready, S3 voice routed to [camera] / unloaded, S4 same
 * ready, S5 photo button / unloaded, S6 same ready; each at a 2 s and a 3 s question (cmp_lengths). Photo 1.5 s after it
 * is requested (cmp_photo27=1 adds the 2.7 s SCO-overlap variant of S5/S6). Ready: 2.6.1 = loaded and primed at a
 * simulated glasses connect (GlassesLinkState TEST); 2.5.1 = loaded by a previous question. After every ready run the
 * kept conversation lapses at once (the engine's own lapse step, primeSpare(expired), as if 3 min had passed).
 *
 * One "run" line per question in cmp_results.jsonl: events in ms from the press (null = did not happen).
 * Arguments: cmp_dir (fixtures/, spk/), cmp_model, cmp_sha, cmp_out, cmp_reps (3), cmp_scenarios, cmp_lengths,
 * cmp_photo27 (1), cmp_budget_min (50), cmp_cool_cap_s (120).
 * 2.6.1 only: cmp_backend=GPU|CPU (an explicit model backend, e.g. full GPU on a 6 GB phone), cmp_hybrid=0|1,
 * cmp_first_part=primed|fresh (the photo question's first part on the prepared system turn, or the old fresh prefill),
 * cmp_first_part_modes=primed,fresh (with cmp_budgets: every photo pair in both modes, answers compared),
 * cmp_vision_probe=1 (memory before / after releasing the vision encoder, at the end of the ready block),
 * cmp_photo_at_end=1 (photo asked for at the end of speech, after a simulated 0.5 s route release; photos_taken per run),
 * cmp_budget=280|140|70 (visual tokens per photo instead of the RAM-tier default; recorded per run).
 * 4 GB bench (2026-12-07): cmp_catalog=<catalog id> (default gemma4-e2b-it-litert; qwen3.5-0.8b-litert = text-only Qwen
 * with vision), cmp_stt=parakeet|android (the spoken question goes through on-device speech-to-text first: Parakeet CPU/NPU
 * from cmp_dir/parakeet, or Android's on-device recognizer; the decision turn then reads the transcript with the spoken
 * decision routes), cmp_quality=1 (after the ready block: route clips cmp_route_clips as voice questions, the three public
 * photo/question pairs x cmp_pair_reps, the sign question over the socks photo x cmp_halluc_reps), cmp_probe_photo=1
 * (the preparation speed probe's photo step also on a CPU vision encoder), cmp_probe_models=<ids> (probe only: each
 * model's preparation step with its speed probe, no questions).
 * Every run also records memory (available min, threshold, low-memory flag, own PSS and graphics), the system's
 * am_kill / lmk events during the run and the model residency decisions during the run.
 */
@RunWith(AndroidJUnit4::class)
class CompareTimelineTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context: Context get() = instrumentation.targetContext
    private val args get() = InstrumentationRegistry.getArguments()
    private val sessionStart = SystemClock.elapsedRealtime()
    private lateinit var results: File
    private lateinit var outDir: File
    private lateinit var stageDir: File
    private val providers by lazy { AssistantProviderQueries(context = { context }, languageTag = { "en" }) }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var cueMs = 600L
    private var tier = 0.0
    private lateinit var model: InstalledLocalModel
    /** cmp_stt: parakeet | android | null (the recording goes to the model). */
    private val sttMode: String? get() = args.getString("cmp_stt")?.takeIf { it.isNotBlank() }
    private var sttSetup = JSONObject()
    @Volatile private var sttEngineName: String? = null

    @Test fun compareTimeline() = runBlocking<Unit> {
        val external = checkNotNull(context.getExternalFilesDir(null))
        outDir = File(args.getString("cmp_out") ?: File(external, "cmp-results").path).apply { mkdirs() }
        results = File(outDir, "cmp_results.jsonl")
        stageDir = File(external, "cmp-in").apply { mkdirs() }
        tier = V.ramTier(context)
        emit("device", "version" to V.VERSION, "version_name" to BuildConfig.VERSION_NAME, "model" to android.os.Build.MODEL,
            "device" to android.os.Build.DEVICE, "soc" to "${android.os.Build.SOC_MANUFACTURER}|${android.os.Build.SOC_MODEL}",
            "sdk" to android.os.Build.VERSION.SDK_INT, "ram_gb" to memTotalGb(), "ram_tier_gb" to tier, "thermal" to JSONObject(thermal()))
        runCatching { shell("logcat -G 16M") }
        shell("logcat -c")
        val dir = args.getString("cmp_dir") ?: "/data/local/tmp/es"
        val file = args.getString("cmp_model")?.let(::staged)?.let(::File)?.takeIf { it.isFile }
        assumeTrue("Requires cmp_model", file != null)
        val entry = LocalModelCatalogRepository.findById(args.getString("cmp_catalog") ?: "gemma4-e2b-it-litert")!!
        model = V.register(context, entry, file!!, args.getString("cmp_sha"))
        LocalModelStorageRepository.setSelectedModelId(context, model.id)
        com.fersaiyan.cyanbridge.agent.LocalAgentPrefs.setProviderType(context, AgentProviderType.LOCAL_AGENT)
        V.applySettings(context, tier)
        V.applyBackend(context, model, entry)
        setUpVoiceProfile(dir)
        if (args.getString("cmp_probe_models") != null) { probeOnly(dir); return@runBlocking }
        sttSetup = runCatching { setUpStt(dir) }.getOrElse { JSONObject(mapOf("error" to it.toString())) }
        emitJson(JSONObject(mapOf("event" to "stt_setup", "mode" to sttMode)).also { o -> sttSetup.keys().forEach { k -> o.put(k, sttSetup.get(k)) } })
        cueMs = measureCue()
        // The download's "Optimizing for this phone" step (cold first load: GPU programs, weight caches), then unloaded.
        com.fersaiyan.cyanbridge.localmodels.readiness.PhoneSpeed.forcePhotoStepForTest = args.getString("cmp_probe_photo") == "1"
        val prep = runCatching { V.prepareStep(context, model) }
        runCatching { LocalChatSessionManager.unload() }
        emit("setup", "settings" to V.settings(context, tier), "prepare" to prep.getOrNull(), "prepare_error" to prep.exceptionOrNull()?.toString(),
            "cue_ms" to cueMs, "beep_ms" to BEEP_MS, "voice_profile" to VoiceProfile.filterActive(context))
        saveLogcat("logcat_setup.txt")

        // Android on-device STT without its en-US pack: every question fails at once; one S2 run per length records it.
        val sttMissing = sttMode == "android" && sttSetup.optString("check_transcript").let { it.isBlank() || it == "null" }
        if (sttMissing) emit("stt_unavailable", "setup" to sttSetup)
        val scenarios = if (sttMissing) listOf("S2") else (args.getString("cmp_scenarios") ?: "S1,S2,S3,S4,S5,S6").split(',').map(String::trim)
        val lengths = (args.getString("cmp_lengths") ?: "2,3").split(',').map { it.trim().toInt() }
        val reps = if (sttMissing) 1 else args.getString("cmp_reps")?.toInt() ?: 3
        val photo27 = args.getString("cmp_photo27") != "0"
        fun cells(names: List<String>) = buildList {
            for (s in names.filter { it in scenarios }) for (len in lengths) {
                // cmp_clip_voice3=q3_sleep etc.: another fixture for a kind and length (q3_moon routes to [search]).
                val clip = args.getString("cmp_clip_${Cell(s, len, null).kind}$len")
                add(Cell(s, len, if (s in PHOTO_BUTTON) 1_500L else null, clip))
                if (s in PHOTO_BUTTON && photo27 && len == 2) add(Cell(s, len, 2_700L, clip))
            }
        }
        // Image-token experiment (cmp_budgets=0,140,70; 0 = default): photo-button questions per budget and photo pair.
        val budgets = args.getString("cmp_budgets")?.split(',')?.map { it.trim().toInt().takeIf { b -> b > 0 } }
        val pairs = (args.getString("cmp_budget_pairs") ?: "p2_socks:socks_yellow.jpg,p2_plant:plant_aloe.jpg,p3_sign:sign_no_parking.jpg")
            .split(',').map { it.substringBefore(':').trim() to it.substringAfter(':').trim() }
        val firstPartModes = args.getString("cmp_first_part_modes")?.split(',')?.map(String::trim) ?: listOf<String?>(null)
        fun budgetCells(s: String) = if (budgets == null || s !in scenarios) emptyList() else
            budgets.flatMap { b -> pairs.flatMap { (clip, photo) -> firstPartModes.map { mode ->
                Cell(s, if (clip.startsWith("p3")) 3 else 2, 1_500L, clip, photo, b, mode)
            } } }
        val unloadedCells = if (budgets != null) budgetCells("S5") else cells(listOf("S1", "S3", "S5"))
        val readyCells = if (budgets != null) budgetCells("S6") else cells(listOf("S2", "S4", "S6"))
        val budgetMin = args.getString("cmp_budget_min")?.toDouble() ?: 50.0
        fun overBudget() = (SystemClock.elapsedRealtime() - sessionStart) / 60_000.0 > budgetMin

        if (unloadedCells.isNotEmpty()) {
            cooldown("unloaded")
            for (rep in 0 until reps) for (cell in if (rep % 2 == 0) unloadedCells else unloadedCells.reversed()) {
                if (overBudget()) { emit("skipped", "cell" to cell.toString(), "rep" to rep, "reason" to "time budget"); continue }
                runSafely("$cell rep $rep") { emitJson(runOnce(cell, rep, ready = false)) }
            }
            saveLogcat("logcat_unloaded.txt")
        }
        if ((readyCells.isNotEmpty() || args.getString("cmp_quality") == "1") && !overBudget()) {
            runCatching { LocalChatSessionManager.unload() }
            cooldown("ready")
            val ready = runCatching { makeReady(dir) }
            emit("ready_setup", "how" to V.READY_HOW, "result" to ready.getOrNull(), "error" to ready.exceptionOrNull()?.toString())
            for (rep in 0 until reps) for (cell in if (rep % 2 == 0) readyCells else readyCells.reversed()) {
                if (overBudget()) { emit("skipped", "cell" to cell.toString(), "rep" to rep, "reason" to "time budget"); continue }
                runSafely("$cell rep $rep") { emitJson(runOnce(cell, rep, ready = true)) }
            }
            if (args.getString("cmp_quality") == "1" && !sttMissing) {
                for (cell in qualityCells()) {
                    if (overBudget()) { emit("skipped", "cell" to cell.toString(), "reason" to "time budget"); continue }
                    runSafely("$cell") { emitJson(runOnce(cell, cell.rep, ready = true)) }
                }
            }
            if (args.getString("cmp_vision_probe") == "1") runSafely("vision probe") { emitJson(V.visionReleaseProbe(context)) }
            V.endReady(context)
            saveLogcat("logcat_ready.txt")
        }
        emit("done", "thermal" to JSONObject(thermal()), "lmk" to lmkKills())
        runCatching { LocalChatSessionManager.unload() }
        scope.cancel()
    }

    private data class Cell(
        val scenario: String, val lengthS: Int, val photoMs: Long?, val clipOverride: String? = null,
        /** Test photo (androidTest assets glasses_questions/). */
        val photo: String = "socks_yellow.jpg",
        /** Gemma 4 visual token budget for the run (ExperimentalFlags.visualTokenBudget); null = the model's default. */
        val budget: Int? = null,
        /** 2.6.1: photo first part on the prepared system turn ("primed") or a fresh prefill ("fresh"); null = cmp_first_part. */
        val firstPart: String? = null,
        /** Quality cells (R route clip, Q photo pair, H sign question over the socks photo): their repetition. */
        val rep: Int = 0,
    ) {
        val kind get() = when (scenario) { "S1", "S2", "R" -> "voice"; "S3", "S4" -> "voicecam"; else -> "photo" }
        val clip get() = clipOverride ?: when (kind) { "voice" -> if (lengthS == 2) "q2_capital" else "q3_moon"; else -> if (lengthS == 2) "p2_socks" else "p3_sign" }
        override fun toString() = "$scenario/${lengthS}s" + (photoMs?.let { "/photo${it}ms" } ?: "") + (budget?.let { "/budget$it" } ?: "") +
            (if (photo != "socks_yellow.jpg") "/$photo" else "") + (firstPart?.let { "/$it" } ?: "")
    }

    // ---------------------------------------------------------------------------------------------- one run

    /** Timestamps (elapsedRealtime) of one run, by event name; the first one wins. */
    private class Marks {
        val at = ConcurrentHashMap<String, Long>()
        fun mark(name: String, t: Long = SystemClock.elapsedRealtime()) { at.putIfAbsent(name, t) }
    }

    private suspend fun runOnce(cell: Cell, rep: Int, ready: Boolean): JSONObject = withContext(Dispatchers.IO) {
        val notes = mutableListOf<String>()
        if (!ready) {
            runCatching { LocalChatSessionManager.unload() }
            System.gc()
            delay(2_500)
        } else {
            val wait = awaitCacheReady(30_000)
            if (!wait) notes += "prompt cache not ready before the press"
            delay(1_000)
        }
        val m = Marks()
        val hookEvents = Collections.synchronizedList(mutableListOf<Pair<String, String>>())
        GlassesQuestionTestHooks.events = { e, d ->
            val t = SystemClock.elapsedRealtime()
            hookEvents += e to d
            when (e) {
                "capture_started" -> m.mark("rec_start", t)
                "capture_complete" -> m.mark("endpoint", t)
                "speaker_verdict" -> m.mark("verdict", t)
                "tentative_end" -> m.mark("tentative_end", t)
                "early_start" -> if (d.startsWith("started")) m.mark("early_start", t)
            }
        }
        V.resetProbes()
        V.firstPart(cell.firstPart ?: args.getString("cmp_first_part"))
        @OptIn(com.google.ai.edge.litertlm.ExperimentalApi::class)
        com.google.ai.edge.litertlm.ExperimentalFlags.visualTokenBudget = cell.budget
        val killsBefore = killLines()
        val residency = V.watchResidency()
        val pcm = fixture(cell.clip)
        val (data, firstVoicedMs, eosMs) = question(pcm)
        val press = SystemClock.elapsedRealtime()
        m.mark("press", press)
        // Watches model, prompt cache and vision state every 20 ms, and available memory every 250 ms.
        val memory = MemorySampler(context)
        val watcher = scope.launch(Dispatchers.IO) {
            var loaded = modelLoaded()
            var cache = cacheReady()
            var vision = V.visionLoaded()
            var n = 0
            while (isActive) {
                val l = modelLoaded(); val c = cacheReady(); val v = V.visionLoaded()
                if (l && !loaded) m.mark("watch_loaded")
                if (!l && loaded) memory.unloads++
                if (c && !cache) m.mark("prime_end")
                if (v == true && vision != true) m.mark("vision_load_end")
                loaded = l; cache = c; vision = v
                if (n++ % 12 == 0) memory.sample()
                delay(20)
            }
        }
        // AiQuestionForegroundService.preloadSelectedLocalModelIfUseful: the press starts the load.
        val loadJob = if (!ready) scope.async(Dispatchers.IO) {
            m.mark("load_start")
            val details = runCatching { LocalModelsProvider().prepareSelectedModel(context) }
            m.mark("load_end")
            if (V.primeAfterLoad(context) && cell.kind != "photo") {
                // VoiceQuestionFlow.primeAfterLoad (voice questions; 2.6.1 latency features).
                m.mark("prime_start")
                runCatching { LocalModelsProvider().primeSpokenSystemTurn(context, decisionSystemTurn()) }
            }
            details.exceptionOrNull()?.toString()
        } else null

        val speech = BenchSpeech(m)
        val brain = BenchBrain(m)
        val mic = microphone()
        var photoPath: String? = null
        var photosTaken = 0
        val actions = object : SpokenQuestionActions {
            override suspend fun takePhoto(): String? {
                photosTaken++
                m.mark("photo_request")
                delay(CAMERA_PHOTO_MS)
                m.mark("photo_arrival")
                return copyPhoto(cell.photo).also { photoPath = it }
            }
            override fun deletePhoto(path: String) { File(path).takeIf { it.name.startsWith("cmp_") }?.delete() }
            override val webSearchEngine = "GOOGLE"
            override suspend fun searchWeb(query: String): WebSearchOutcome? = null
            override fun startPhoneTask(goal: String) = Unit
            override fun startLive(prompt: String, photo: LivePhoto?) = Unit
            override fun photoLikely(reason: String) { V.photoLikely(context, reason, m) }
        }
        val flow = V.flow(scope, mic, brain, actions, speech)
        SpokenConversation.reset()
        // Ask window: voice at the press; photo button per version (2.6.1 HeyCyan photo first; 2.5.1 and the 2.7 s
        // SCO variant: the parallel window 500 ms after the press while the photo transfers).
        val photo = CompletableDeferred<String?>()
        var photoJob: Job? = null
        var askAt = press
        if (cell.kind == "photo") {
            V.photoButton(context, m)
            m.mark("photo_request", press)
            photoJob = scope.launch(Dispatchers.IO) {
                delay((press + cell.photoMs!! - SystemClock.elapsedRealtime()).coerceAtLeast(0))
                m.mark("photo_arrival")
                val path = copyPhoto(cell.photo).also { photoPath = it }
                photo.complete(path)
                // ImageQuestionFlow prefillFirstPart: a photo in before the recording is prefilled while it records.
                m.mark("image_prefill_start")
                val prefilled = runCatching { providers.prepareLocalPhotoQuestion(path, null, decisionRoutes = true) }.getOrDefault(false)
                m.mark("image_prefill_end")
                if (!prefilled) notes += "photo prefill skipped (recording first or not eligible)"
            }
            val photoFirst = V.photoFirst && cell.photoMs == 1_500L
            if (photoFirst) { photo.await(); askAt = SystemClock.elapsedRealtime() } else askAt = press + 500
        }
        val cueStart = askAt + BEEP_MS
        val speechFrom = cueStart + cueMs
        m.mark("cue_start", cueStart)
        m.mark("cue_end", speechFrom)
        var served = false
        // Paced microphone: the app's capture loop reads the fixture in real time from the end of the (simulated) cue.
        GlassesQuestionTestHooks.pacedQuestionAudio = {
            if (served) null else {
                served = true
                val wait = speechFrom - SystemClock.elapsedRealtime()
                if (wait > 0) Thread.sleep(wait)
                data
            }
        }
        val error = runCatching {
            if (cell.kind == "photo") {
                val captured = mic.capture(timeoutMs = 3_300)
                val audio = checkNotNull(captured.audioPath) { "not heard: ${captured.error}" }
                flow.runWithPhoto(audio, photo)
            } else {
                flow.run()
            }
        }.exceptionOrNull()
        photoJob?.join()
        val loadError = loadJob?.await()
        delay(200)
        watcher.cancel()
        GlassesQuestionTestHooks.pacedQuestionAudio = null
        GlassesQuestionTestHooks.events = null
        @OptIn(com.google.ai.edge.litertlm.ExperimentalApi::class)
        com.google.ai.edge.litertlm.ExperimentalFlags.visualTokenBudget = null
        photoPath?.let { File(it).delete() }
        m.at["rec_start"]?.let { rs ->
            m.mark("speech_start", rs + firstVoicedMs)
            m.mark("speech_end", rs + eosMs)
        }
        // A primed cache that showed up before the load ended belongs to the load (a restored state), not a prime.
        if (m.at["prime_start"] == null) m.at.remove("prime_end")
        V.visionLoadStart(m, press)?.let { m.mark("vision_load_start", it) }
        if (m.at["vision_load_start"] == null) m.at.remove("vision_load_end")
        val route = SpokenDecisionParser.routeOf(brain.decisionRaw.toString())
        if (cell.kind != "photo" && cell.kind == "voicecam" && m.at["camera_tag"] == null) notes += "route mismatch: [camera] not taken"
        if (cell.kind == "voice" && route?.toString()?.contains("CAMERA", ignoreCase = true) == true) notes += "route mismatch: voice question routed to [camera]"
        val snapshot = runCatching { LocalChatSessionManager.snapshot() }.getOrNull()
        memory.sample()
        val memJson = memory.json().apply { put("own", JSONObject(ownMemory())) }
        val kills = JSONArray(killLines().filterNot { it in killsBefore }.map { it.takeLast(140) })
        val decisions = residency.stop()
        if (ready) lapse(notes)
        val events = JSONObject()
        for (name in EVENTS) events.put(name, m.at[name]?.let { it - press } ?: JSONObject.NULL)
        JSONObject(mapOf(
            "event" to "run", "version" to V.VERSION, "phone" to android.os.Build.DEVICE, "phone_model" to android.os.Build.MODEL,
            "ram_tier_gb" to tier, "scenario" to cell.scenario, "length_s" to cell.lengthS, "clip" to cell.clip,
            "photo_ms" to (cell.photoMs ?: if (cell.kind == "voicecam") CAMERA_PHOTO_MS else null),
            "state" to if (ready) V.READY_HOW else "unloaded_at_press", "rep" to rep,
            "ask_window" to if (cell.kind != "photo") "voice" else if (V.photoFirst && cell.photoMs == 1_500L) "photo_first" else "parallel_500ms",
            "route" to (route?.toString()), "backend" to snapshot?.activeBackend?.toString(), "vision" to V.visionBackend(),
            "settings" to V.settings(context, tier), "events" to events,
            "answer_first_token" to brain.answerFirstToken?.let { it - press },
            "decision" to brain.decisionRaw.toString().take(120), "answer" to speech.text.toString().take(200),
            "said" to JSONArray(speech.said.toList()), "hook_events" to JSONArray(hookEvents.map { "${it.first}:${it.second.take(80)}" }.take(30)),
            "error" to error?.toString(), "load_error" to loadError, "notes" to JSONArray(notes),
            "speech_s" to (eosMs - firstVoicedMs) / 1000.0, "cue_ms" to cueMs,
            "photo" to cell.photo,
            "visual_token_budget" to (cell.budget ?: com.fersaiyan.cyanbridge.localmodels.engine.LiteRtBenchProbe.visualTokenBudget ?: 280),
            // Glasses photos asked for by the flow (the photo button's own photo is not counted).
            "photos_taken" to photosTaken, "photo_at_speech_end" to V.photoAtSpeechEnd(),
            "memory" to memJson, "kills" to kills, "residency" to decisions,
            "model" to model.catalogId, "stt_mode" to sttMode, "stt" to brain.sttJson(),
            "quality" to when (cell.scenario) { "R" -> "route"; "Q" -> "pair"; "H" -> "hallucination"; else -> null },
        ) + V.extra() + thermal())
    }

    // ---------------------------------------------------------------------------------------------- ready state

    private suspend fun makeReady(dir: String): JSONObject {
        val t = SystemClock.elapsedRealtime()
        val how = V.makeReady(context)
        if (how == null) {
            // 2.5.1: a previous question loads the model (and its prompt cache), then its conversation lapses.
            val warm = runOnce(Cell("S1", 2, null).let { it.copy(scenario = "S1") }, -1, ready = false)
            warm.put("event", "ready_warmup")
            emitJson(warm)
            lapse(mutableListOf())
        }
        val primed = awaitCacheReady(120_000)
        return JSONObject(mapOf("ready" to primed, "connect_or_warmup_to_ready_s" to (SystemClock.elapsedRealtime() - t) / 1000.0,
            "backend" to runCatching { LocalChatSessionManager.snapshot().activeBackend?.toString() }.getOrNull()))
    }

    /**
     * The kept conversation lapses now instead of 3 min later: the engine's own step for that (GPU/NPU: primeSpare of
     * the expired session; CPU: the clone root stays primed).
     */
    private suspend fun lapse(notes: MutableList<String>) {
        SpokenConversation.reset()
        val engine = liteRtEngine() ?: return
        val cpu = runCatching { LocalChatSessionManager.snapshot().activeBackend?.toString() == "CPU" }.getOrDefault(false)
        if (cpu) return
        runCatching {
            (field(engine, "spareJob") as? Job)?.cancel()
            val active = field(engine, "activeConversation")
            val m = engine.javaClass.declaredMethods.first { it.name == "primeSpare" }.apply { isAccessible = true }
            suspendCoroutineUninterceptedOrReturn<Any?> { cont -> m.invoke(engine, active, cont) }
        }.onFailure { notes += "lapse failed: $it" }
    }

    private fun liteRtEngine(): Any? = runCatching { field(LocalChatSessionManager, "engine") }.getOrNull()

    private fun field(target: Any, name: String): Any? {
        var c: Class<*>? = target.javaClass
        while (c != null) {
            runCatching { return c.getDeclaredField(name).apply { isAccessible = true }.get(target) }
            c = c.superclass
        }
        error("no field $name")
    }

    private fun modelLoaded(): Boolean = runCatching {
        (liteRtEngine() as? com.fersaiyan.cyanbridge.localmodels.engine.LocalInferenceEngine)?.isModelLoaded() == true
    }.getOrDefault(false)

    /** The primed system turn the next question will use: the GPU/NPU spare or the CPU clone root. */
    private fun cacheReady(): Boolean = runCatching {
        val e = liteRtEngine() ?: return false
        // Qwen3.5/LFM2 (recurrent state): no spare and no clone root; every question prefills its system turn.
        field(e, "recurrentStateModel") == true || field(e, "spare") != null || field(e, "primedRoot") != null
    }.getOrDefault(false)

    private suspend fun awaitCacheReady(timeoutMs: Long): Boolean {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (SystemClock.elapsedRealtime() < deadline) {
            if (modelLoaded() && cacheReady()) return true
            delay(50)
        }
        return false
    }

    // ---------------------------------------------------------------------------------------------- brain + speech

    /** AndroidSpokenQuestionPorts' local-model calls, with timing marks. */
    private inner class BenchBrain(private val m: Marks) : SpokenQuestionBrain {
        val decisionRaw = StringBuilder()
        /** cmp_stt: transcripts by recording (an early-start turn transcribes the recording up to its tentative end). */
        private val transcripts = ConcurrentHashMap<String, String>()
        private val sttCalls = Collections.synchronizedList(mutableListOf<JSONObject>())
        @Volatile var lastTranscript: String? = null

        suspend fun transcribe(audioPath: String): String {
            transcripts[audioPath]?.let { return it }
            m.mark("stt_start")
            val t = SystemClock.elapsedRealtime()
            val out = try {
                sttTranscribe(File(audioPath))
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                sttCalls += JSONObject(mapOf("ms" to SystemClock.elapsedRealtime() - t, "error" to e.toString(), "engine" to sttEngineName))
                throw e
            }
            val ms = SystemClock.elapsedRealtime() - t
            m.at["stt_end"] = SystemClock.elapsedRealtime() // the last transcription (the adopted turn's) wins
            sttCalls += JSONObject(mapOf("ms" to ms, "open_ms" to out.second, "text" to out.first, "engine" to sttEngineName,
                "audio_ms" to (File(audioPath).length() - 44) / 32))
            lastTranscript = out.first
            // No transcript: the app hands the recording to the text model, which cannot hear it; no answer.
            checkNotNull(out.first?.takeIf { it.isNotBlank() }) { "on-device speech-to-text gave no transcript" }
            return out.first!!.also { transcripts[audioPath] = it }
        }

        fun sttJson(): JSONObject? = if (sttMode == null) null else JSONObject(mapOf(
            "engine" to sttEngineName, "transcript" to lastTranscript, "calls" to JSONArray(sttCalls.toList()),
        ))
        @Volatile var answerFirstToken: Long? = null
        override val name = "LOCAL_AGENT"
        override val keepsConversation = true
        override val prefillBeforeVerdict = true

        private fun decisionTokens(onToken: (String) -> Unit): (String) -> Unit = { delta ->
            if (delta.isNotEmpty()) {
                m.mark("first_token")
                synchronized(decisionRaw) { decisionRaw.append(delta) }
                if (SpokenDecisionParser.routeOf(decisionRaw.toString())?.toString()?.contains("CAMERA", ignoreCase = true) == true) m.mark("camera_tag")
            }
            onToken(delta)
        }

        private fun answerTokens(onToken: (String) -> Unit): (String) -> Unit = { delta ->
            if (delta.isNotEmpty() && answerFirstToken == null) answerFirstToken = SystemClock.elapsedRealtime()
            onToken(delta)
        }

        override suspend fun decide(audioPath: String, images: List<String>, session: SpokenSessionTurn?, routeOnly: Boolean, onToken: (String) -> Unit): String {
            synchronized(decisionRaw) { decisionRaw.setLength(0) }
            if (sttMode != null) {
                val text = transcribe(audioPath)
                return sessionCall {
                    LocalModelsProvider().streamChat(
                        context = context,
                        messages = listOfNotNull(
                            mapOf("role" to "System", "content" to decisionSystemTurn()),
                            mapOf("role" to com.fersaiyan.cyanbridge.localmodels.provider.TURN_CONTEXT_ROLE,
                                "content" to ImageQuestionDefaults.currentContextInstruction()),
                            mapOf("role" to com.fersaiyan.cyanbridge.localmodels.provider.PHOTO_NOTE_ROLE,
                                "content" to ImageQuestionDefaults.PHOTO_QUESTION_NOTE).takeIf { images.isNotEmpty() },
                            mapOf("role" to "User", "content" to text),
                        ),
                        onToken = decisionTokens(onToken), imagePaths = images, audioPath = null,
                        maxTokens = 32.takeIf { routeOnly },
                        session = session?.let { SessionTurn(it.key, it.continueConversation, it.note) },
                        cacheSystemTurn = true,
                        requestPriority = com.fersaiyan.cyanbridge.localmodels.provider.LocalModelRequestPriority.QUESTION,
                        owner = com.fersaiyan.cyanbridge.localmodels.provider.LocalGenerationOwner.QUESTION,
                    )
                }
            }
            return sessionCall {
                providers.query(
                    userPrompt = "", providerType = AgentProviderType.LOCAL_AGENT, ragProfile = RagProfile.NONE,
                    imagePaths = images, audioPath = audioPath, decisionRoutes = true,
                    session = session?.let { SessionTurn(it.key, it.continueConversation, it.note) }, onToken = decisionTokens(onToken),
                    photoNote = ImageQuestionDefaults.PHOTO_QUESTION_NOTE.takeIf { images.isNotEmpty() },
                    maxTokens = 32.takeIf { routeOnly },
                )
            }
        }

        override fun stopGeneration() { scope.launch(Dispatchers.IO) { LocalModelsProvider().cancelGeneration() } }

        override suspend fun answerRecording(audioPath: String, images: List<String>, extraInstruction: String?, onToken: (String) -> Unit): String {
            if (images.isNotEmpty()) m.mark("image_prefill_start")
            if (sttMode != null) {
                return providers.query(userPrompt = transcribe(audioPath), providerType = AgentProviderType.LOCAL_AGENT, ragProfile = RagProfile.NONE,
                    imagePaths = images, extraInstruction = extraInstruction, reportReply = false, onToken = answerTokens(onToken))
            }
            return providers.query(userPrompt = "", providerType = AgentProviderType.LOCAL_AGENT, ragProfile = RagProfile.NONE,
                imagePaths = images, audioPath = audioPath, extraInstruction = extraInstruction, reportReply = false, onToken = answerTokens(onToken))
        }

        override suspend fun answerInSession(text: String, images: List<String>, note: String?, onToken: (String) -> Unit): String {
            if (images.isNotEmpty()) m.mark("image_prefill_start")
            return sessionCall {
                providers.query(userPrompt = text, providerType = AgentProviderType.LOCAL_AGENT, ragProfile = RagProfile.NONE, imagePaths = images,
                    session = SessionTurn(SpokenConversation.SESSION_KEY, true, note), reportReply = false, onToken = answerTokens(onToken))
            }
        }

        override fun sessionTokens(): Int? = LocalChatSessionManager.lastSessionTokens

        private inline fun sessionCall(block: () -> String): String = try {
            block()
        } catch (gone: SessionUnavailableException) {
            throw SpokenSessionUnavailableException(gone.message)
        }
    }

    /** When the answer would start speaking: first speakable text, first TTS chunk (whole phrase), end. */
    private class BenchSpeech(private val m: Marks) : SpokenQuestionSpeech {
        val said = Collections.synchronizedList(mutableListOf<String>())
        val text = StringBuilder()
        override fun queueCue(cue: SpokenCue) { said += "cue $cue" }
        override fun say(text: String) { said += text.take(60) }
        override fun sayQuestionFailed() { said += "failed" }
        override suspend fun speakAnswer(text: String) {
            // Not streamed (spoken once complete): the first phrase is ready at once.
            said += "speak"
            this.text.append(text)
            m.mark("first_spoken_char"); m.mark("first_tts_chunk_ready"); m.mark("full_answer")
        }
        override fun answerStream(afterCue: Boolean): SpokenAnswerStream {
            val chunker = MultilingualSpeechChunker(onChunkReady = { _, _ -> m.mark("first_tts_chunk_ready") })
            chunker.startSession(1L)
            return object : SpokenAnswerStream {
                override fun append(text: String) {
                    if (text.isNotEmpty()) m.mark("first_spoken_char")
                    this@BenchSpeech.text.append(text)
                    chunker.append(text, 1L)
                }
                override suspend fun finish(answer: String) {
                    m.mark("full_answer")
                    chunker.finish(1L)
                    m.mark("first_tts_chunk_ready")
                }
                override fun cancel() { said += "stream cancelled" }
            }
        }
        override fun englishSpeaker() = true
        override fun webResultsInstruction(answer: String?, snippets: List<String>, infoBox: String?) = ""
        override fun webSearchEmpty() = ""
        override fun webSearchFailed(offline: Boolean) = ""
    }

    private fun microphone() = V.microphone(context, scope)

    /** 300 ms of silence, then the fixture; first voiced and end of speech (last voiced 20 ms frame) offsets in ms. */
    private fun question(pcm: ShortArray): Triple<ShortArray, Long, Long> {
        val data = ShortArray(4_800) + pcm
        var first = -1
        var last = -1
        for (f in 0 until data.size / 320) if (PcmEnergy.rms(data, f * 320, 320) >= 250.0) { if (first < 0) first = f; last = f }
        return Triple(data, first * 20L, (last + 1) * 20L)
    }

    // ---------------------------------------------------------------------------------------------- setup

    /**
     * The decision system turn: the spoken questions' one, or for a transcript (cmp_stt) the same routes with the first
     * sentence saying the message is their words as transcribed (the app's system turn for a recording says "a recording
     * of their voice").
     */
    private fun decisionSystemTurn(): String {
        val spoken = providers.spokenDecisionSystemTurn()
        if (sttMode == null) return spoken
        return spoken.replace("Their message is a recording of their voice, ", "Their message is what they said (speech-to-text, it may contain mistakes), ")
    }

    /** Quality cells (cmp_quality=1): route clips as voice questions, the three photo pairs, the sign question over socks. */
    private fun qualityCells(): List<Cell> = buildList {
        val routeClips = (args.getString("cmp_route_clips")
            ?: "q2_capital,q3_sleep,p2_socks,p3_sign,rt_spider,rt_romeo,rt_math,rt_label,rt_holding,rt_light,rt_money,rt_rain,rt_news,rt_pharmacy")
            .split(',').map(String::trim).filter(String::isNotEmpty)
        for (clip in routeClips) add(Cell("R", if (clip.startsWith("q3") || clip.startsWith("p3")) 3 else 2, null, clip))
        val pairReps = args.getString("cmp_pair_reps")?.toInt() ?: 2
        val pairs = listOf("p2_socks" to "socks_yellow.jpg", "p3_sign" to "sign_no_parking.jpg", "p2_plant" to "plant_aloe.jpg")
        for (rep in 0 until pairReps) for ((clip, photo) in pairs) add(Cell("Q", if (clip.startsWith("p3")) 3 else 2, 1_500L, clip, photo, rep = rep))
        val hallucReps = args.getString("cmp_halluc_reps")?.toInt() ?: 10
        for (rep in 0 until hallucReps) add(Cell("H", 3, 1_500L, "p3_sign", "socks_yellow.jpg", rep = rep))
    }

    /** cmp_probe_models=<catalog ids>: each model's preparation step (with the speed probe), unloaded after; no questions. */
    private suspend fun probeOnly(dir: String) {
        com.fersaiyan.cyanbridge.localmodels.readiness.PhoneSpeed.forcePhotoStepForTest = args.getString("cmp_probe_photo") == "1"
        V.applySettings(context, tier)
        val ids = args.getString("cmp_probe_models")!!.split(',').map(String::trim)
        for ((i, id) in ids.withIndex()) {
            val entry = LocalModelCatalogRepository.findById(id) ?: continue
            val path = args.getString("cmp_probe_file_$i") ?: continue
            val file = File(staged(path)).takeIf { it.isFile } ?: continue
            val m = V.register(context, entry, file, args.getString("cmp_probe_sha_$i"))
            LocalModelStorageRepository.setSelectedModelId(context, m.id)
            for (round in 0 until (args.getString("cmp_probe_rounds")?.toInt() ?: 2)) {
                // Round 0 is the first preparation (cold caches); later rounds probe again on a re-preparation.
                if (round > 0) com.fersaiyan.cyanbridge.shared.prefs.AgentPrefs.LocalModelRegistry.preparedFingerprint[m.id].remove(context)
                val prep = runCatching { V.prepareStep(context, m) }
                runCatching { LocalChatSessionManager.unload() }
                emit("probe", "model" to id, "round" to round, "prepare" to prep.getOrNull(), "error" to prep.exceptionOrNull()?.toString())
                saveLogcat("logcat_probe_${i}_$round.txt")
            }
            File(context.getExternalFilesDir(null), "cmp-in/${file.name}").delete()
        }
        emit("done", "thermal" to JSONObject(thermal()))
    }

    /** cmp_stt: Parakeet files from cmp_dir/parakeet (this phone's plan), or Android's on-device recognizer for en-US. */
    private suspend fun setUpStt(dir: String): JSONObject {
        val out = JSONObject()
        when (sttMode) {
            "parakeet" -> {
                val P = com.fersaiyan.cyanbridge.ai.transcription.parakeet.ParakeetModels
                P.clearFallback(context)
                val plan = P.plan(context)
                for (spec in listOf(plan.encoderFile, P.DECODER, P.CPU).distinct()) {
                    val target = P.file(context, spec)
                    if (target.isFile && target.length() == spec.bytes) continue
                    target.parentFile?.mkdirs()
                    // The shell cannot write into the app's files dir: staged in external storage, then copied by the app.
                    val src = File(staged("$dir/parakeet/${File(spec.path).name}")).takeIf { it.isFile } ?: continue
                    src.copyTo(target, overwrite = true)
                    src.delete()
                }
                out.put("encoder", plan.encoder.name).put("soc", plan.soc).put("installed", P.isInstalled(context, plan))
                sttEngineName = "parakeet_${plan.encoder.name.lowercase()}"
                // First open (XNNPACK weight packing) outside the timed runs, as after the app's download.
                val warm = SystemClock.elapsedRealtime()
                runCatching { sttTranscribe(File(staged("$dir/fixtures/q2_capital.wav"))) }.onFailure { out.put("warm_error", it.toString()) }
                out.put("warm_ms", SystemClock.elapsedRealtime() - warm)
            }
            "android" -> {
                val stt = com.fersaiyan.cyanbridge.ai.transcription.OfflineQuestionTranscriber(context)
                out.put("on_device_available", android.speech.SpeechRecognizer.isOnDeviceRecognitionAvailable(context))
                out.put("installed_before", stt.installedLocale("en-US") ?: "none")
                if (stt.installedLocale("en-US") == null && android.os.Build.VERSION.SDK_INT >= 33) {
                    val t = SystemClock.elapsedRealtime()
                    out.put("download", triggerEnUsDownload())
                    var locale: String? = stt.installedLocale("en-US")
                    while (locale == null && SystemClock.elapsedRealtime() - t < 180_000) { delay(5_000); locale = stt.installedLocale("en-US") }
                    out.put("installed_after", locale ?: "none").put("download_wait_ms", SystemClock.elapsedRealtime() - t)
                }
                sttEngineName = "android_on_device"
                val check = runCatching { stt.transcribe(File(staged("$dir/fixtures/q2_capital.wav")), "en-US") }
                out.put("check_transcript", check.getOrNull()).put("check_error", check.exceptionOrNull()?.toString())
            }
        }
        return out
    }

    /** Android 13+: asks the on-device recognizer to download its en-US model (SpeechRecognizer.triggerModelDownload). */
    private suspend fun triggerEnUsDownload(): String = withContext(Dispatchers.Main) {
        runCatching {
            val r = android.speech.SpeechRecognizer.createOnDeviceSpeechRecognizer(context)
            try {
                val intent = android.content.Intent(android.speech.RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                    .putExtra(android.speech.RecognizerIntent.EXTRA_LANGUAGE_MODEL, android.speech.RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                    .putExtra(android.speech.RecognizerIntent.EXTRA_LANGUAGE, "en-US")
                if (android.os.Build.VERSION.SDK_INT >= 34) {
                    // The listener variant says what happened (scheduled, progress, success or an error code).
                    val events = Collections.synchronizedList(mutableListOf<String>())
                    val done = CompletableDeferred<Unit>()
                    r.triggerModelDownload(intent, context.mainExecutor, object : android.speech.ModelDownloadListener {
                        override fun onProgress(completedPercent: Int) { if (events.size < 20) events += "progress $completedPercent" }
                        override fun onSuccess() { events += "success"; done.complete(Unit) }
                        override fun onScheduled() { events += "scheduled"; done.complete(Unit) }
                        override fun onError(error: Int) { events += "error $error"; done.complete(Unit) }
                    })
                    withTimeoutOrNull(170_000) { done.await() }
                    "listener: ${events.joinToString()}".ifBlank { "listener: no event" }
                } else {
                    r.triggerModelDownload(intent)
                    "requested"
                }
            } finally {
                delay(2_000)
                r.destroy()
            }
        }.getOrElse { "failed: $it" }
    }

    /** One transcription with the cmp_stt engine: (text or null, engine open ms or null). */
    private suspend fun sttTranscribe(wav: File): Pair<String?, Long?> = when (sttMode) {
        "parakeet" -> withContext(Dispatchers.Default) {
            val P = com.fersaiyan.cyanbridge.ai.transcription.parakeet.ParakeetModels
            val samples = com.fersaiyan.cyanbridge.ai.transcription.AudioPcmDecoder.decodeMonoFloat(wav, com.fersaiyan.cyanbridge.ai.transcription.parakeet.ParakeetMel.SAMPLE_RATE)
            val t = SystemClock.elapsedRealtime()
            // As ParakeetTranscriptionProvider: the engine is opened for the job and closed after it.
            com.fersaiyan.cyanbridge.ai.transcription.parakeet.ParakeetEngine.open(context, P.plan(context)).use { engine ->
                val opened = SystemClock.elapsedRealtime() - t
                engine.transcribe(samples).trim() to opened
            }
        }
        "android" -> com.fersaiyan.cyanbridge.ai.transcription.OfflineQuestionTranscriber(context).transcribe(wav, "en-US") to null
        else -> null to null
    }

    private suspend fun runSafely(label: String, block: suspend () -> Unit) {
        runCatching { block() }.onFailure {
            emit("failed", "what" to label, "error" to it.toString())
            it.printStackTrace()
        }
    }

    private suspend fun cooldown(label: String) {
        val cap = (args.getString("cmp_cool_cap_s")?.toLong() ?: 120L) * 1000
        val t = SystemClock.elapsedRealtime()
        var now = thermal()
        while (now["thermal_status"] != 0 && SystemClock.elapsedRealtime() - t < cap) {
            delay(10_000)
            now = thermal()
        }
        emit("cooldown", "block" to label, "wait_s" to (SystemClock.elapsedRealtime() - t) / 1000.0, "thermal" to JSONObject(now))
    }

    /** The CPU speaker model from cmp_dir/spk, this phone's NPU build when it downloads, Piper enrollment. */
    private suspend fun setUpVoiceProfile(dir: String) {
        for (spec in V.cpuSpeakerSpecs()) {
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
        ENROLL.forEachIndexed { i, name -> store.savePendingPhrase(i, fixture(name)) }
        store.complete(EnrollmentInfo("en-US", "test", ENROLL.size, consentAtMs = 1L, completedAtMs = 1L))
        VoiceProfile.setAnswerOnlyMyVoice(context, true)
        val spec = VoiceProfile.activeSpec(context)
        VoiceProfile.prewarm(context, spec)
        emit("voice_profile", "filter_active" to VoiceProfile.filterActive(context), "spec" to spec.id, "npu" to spec.npu, "npu_download" to npu)
    }

    /** The "Ask." cue on this phone's TTS (the app speaks it after the beep); median of 3, ms. */
    private suspend fun measureCue(): Long {
        val ready = CompletableDeferred<Boolean>()
        val tts = TextToSpeech(context) { ready.complete(it == TextToSpeech.SUCCESS) }
        val ok = withTimeoutOrNull(15_000) { ready.await() } == true
        val times = mutableListOf<Long>()
        if (ok) {
            tts.language = java.util.Locale.US
            repeat(3) { i ->
                val done = CompletableDeferred<Long>()
                tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(id: String?) = Unit
                    override fun onDone(id: String?) { done.complete(SystemClock.elapsedRealtime()) }
                    @Deprecated("Deprecated in Java") override fun onError(id: String?) { done.complete(-1) }
                })
                val t = SystemClock.elapsedRealtime()
                tts.speak(ImageQuestionDefaults.questionCueForLanguage("en"), TextToSpeech.QUEUE_FLUSH, null, "cue$i")
                val end = withTimeoutOrNull(10_000) { done.await() } ?: -1
                if (end > 0) times += end - t
                delay(300)
            }
        }
        tts.shutdown()
        val median = times.sorted().getOrNull(times.size / 2) ?: 600L
        emit("cue", "tts_ok" to ok, "times_ms" to JSONArray(times), "median_ms" to median)
        return median
    }

    private fun fixture(name: String): ShortArray {
        val dir = args.getString("cmp_dir") ?: "/data/local/tmp/es"
        return pcm(File(staged("$dir/fixtures/$name.wav")).readBytes())
    }

    private fun copyPhoto(name: String = "socks_yellow.jpg"): String {
        val src = File(stageDir, name)
        if (!src.isFile) instrumentation.context.assets.open("glasses_questions/$name").use { i -> src.outputStream().use { i.copyTo(it) } }
        return File(context.cacheDir, "cmp_${SystemClock.elapsedRealtime()}.jpg").also { src.copyTo(it, overwrite = true) }.absolutePath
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

    /** Available memory during one run (ActivityManager.MemoryInfo every 250 ms). */
    private class MemorySampler(context: Context) {
        private val am = context.getSystemService(android.app.ActivityManager::class.java)
        var availMinMb = Double.MAX_VALUE
        var availLastMb = 0.0
        var thresholdMb = 0.0
        var totalMb = 0.0
        var lowMemorySamples = 0
        var samples = 0
        /** The model went from loaded to unloaded during the run (the test's own unload before an unloaded run is not counted). */
        var unloads = 0

        fun sample() {
            val mem = android.app.ActivityManager.MemoryInfo().also { am?.getMemoryInfo(it) }
            val avail = mem.availMem / 1_048_576.0
            availMinMb = minOf(availMinMb, avail)
            availLastMb = avail
            thresholdMb = mem.threshold / 1_048_576.0
            totalMb = mem.totalMem / 1_048_576.0
            if (mem.lowMemory) lowMemorySamples++
            samples++
        }

        fun json() = JSONObject(mapOf(
            "avail_min_mb" to availMinMb.toInt(), "avail_end_mb" to availLastMb.toInt(), "threshold_mb" to thresholdMb.toInt(),
            "total_mb" to totalMb.toInt(), "low_memory_samples" to lowMemorySamples, "samples" to samples, "model_unloads" to unloads,
        ))
    }

    /** This process's PSS by category (Debug.MemoryInfo summary), MB. */
    private fun ownMemory(): Map<String, Any?> {
        val info = android.os.Debug.MemoryInfo().also { android.os.Debug.getMemoryInfo(it) }
        fun stat(name: String) = info.getMemoryStat(name)?.toLongOrNull()?.let { it / 1024 }
        return mapOf(
            "pss_mb" to info.totalPss / 1024, "graphics_mb" to stat("summary.graphics"), "native_mb" to stat("summary.native-heap"),
            "private_other_mb" to stat("summary.private-other"), "rss_mb" to stat("summary.total-rss"),
        )
    }

    /** The system's process kills so far (am_kill, lowmemorykiller in the events log). */
    private fun killLines(): Set<String> = runCatching {
        shell("logcat -d -b events").lineSequence()
            .filter { it.contains("am_kill") || it.contains("lowmemorykiller", ignoreCase = true) || it.contains("am_low_memory") }
            .map { it.trim() }.toSet()
    }.getOrDefault(emptySet())

    private fun lmkKills(): JSONArray = JSONArray(
        shell("logcat -d -b events").lineSequence().filter { it.contains("am_kill") || it.contains("lowmemorykiller", ignoreCase = true) }
            .map { it.trim().takeLast(160) }.toList().takeLast(20),
    )

    private fun staged(path: String): String {
        if (!path.startsWith("/data/local/tmp/")) return path
        val dst = File(stageDir, File(path).name)
        if (!dst.isFile) shell("cp $path ${dst.absolutePath}")
        return dst.absolutePath
    }

    private fun shell(cmd: String): String =
        instrumentation.uiAutomation.executeShellCommand(cmd).use { pfd ->
            android.os.ParcelFileDescriptor.AutoCloseInputStream(pfd).use { String(it.readBytes()) }
        }

    private fun emit(event: String, vararg fields: Pair<String, Any?>) = emitJson(JSONObject(mapOf("event" to event) + fields.toMap()))

    @Synchronized private fun emitJson(json: JSONObject) {
        json.put("t_session_s", (SystemClock.elapsedRealtime() - sessionStart) / 1000.0)
        results.appendText(json.toString() + "\n")
        println("CMP_EVENT ${json.toString().take(1500)}")
    }

    private fun thermal(): Map<String, Any?> {
        val pm = context.getSystemService(PowerManager::class.java)
        val battery = context.registerReceiver(null, android.content.IntentFilter(android.content.Intent.ACTION_BATTERY_CHANGED))
        return mapOf(
            "thermal_status" to pm?.currentThermalStatus,
            "battery_temp_c" to (battery?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, -1) ?: -1) / 10.0,
        )
    }

    private fun memTotalGb(): Double = runCatching {
        File("/proc/meminfo").readLines().first { it.startsWith("MemTotal") }.split(Regex("\\s+"))[1].toLong() / 1_048_576.0
    }.getOrDefault(0.0)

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

    private companion object {
        val ENROLL = listOf("enroll1", "enroll2", "enroll3")
        val PHOTO_BUTTON = setOf("S5", "S6")
        /** QuestionMicrophone.playTone: a 240 ms beep and 300 ms after it. */
        const val BEEP_MS = 540L
        /** The glasses photo for a [camera] route: 1.5 s after the app asks for it (HeyCyan photo-first BLE average). */
        const val CAMERA_PHOTO_MS = 1_500L
        val EVENTS = listOf(
            "press", "cue_start", "cue_end", "rec_start", "speech_start", "speech_end", "tentative_end", "early_start", "endpoint",
            "verdict", "load_start", "load_end", "prime_start", "prime_end", "vision_load_start", "vision_load_end",
            "camera_tag", "photo_request", "photo_arrival", "image_prefill_start", "image_prefill_end",
            "first_token", "first_spoken_char", "first_tts_chunk_ready", "full_answer", "stt_start", "stt_end",
        )
        val LOG_KEEP = Regex(
            "LiteRtLocalEngine|Spare|Primed|primed|ModelResidency|SpokenSystemTurn|LocalChatSession|LocalModelsProvider|AIHijack|SpokenQuestionFlow|" +
                "PhoneSpeed|ModelDownloadSvc|" +
                "SPEAKER_GATE|VoiceProfile|AudioQuestionRecorder|ImageQuestionAudio|LocalVision|GlassesConnection|" +
                "FATAL|AndroidRuntime|lowmemory",
        )
        val LOG_DROP = Regex("Failed to get buffer requirements|Replacing \\d+ out of|magic_number_utils|mel_filterbank")
    }

    // ---------------------------------------------------------------------------------------------- version adapter

    /** 2.6.1 candidate (perf/model-residency): the owner's settings for this comparison (not yet the defaults). */
    private object V {
        const val VERSION = "2.6.1"
        const val READY_HOW = "loaded_and_primed_at_glasses_connect"
        /** HeyCyan: the ask window opens once the photo is in (HeyCyanLinkTuning.photoFirst, default). */
        const val photoFirst = true

        fun ramTier(context: Context): Double = com.fersaiyan.cyanbridge.localmodels.device.DeviceCapabilityService.ramTierGb(context)

        fun register(context: Context, entry: LocalModelCatalogEntry, file: File, sha: String?) =
            LocalModelStorageRepository.registerCatalogModel(context, entry, file, sha)

        /** cmp_backend: an explicit backend for the model (the user's choice in the model settings), e.g. GPU on 6 GB. */
        fun applyBackend(context: Context, model: InstalledLocalModel, entry: LocalModelCatalogEntry) {
            val backend = InstrumentationRegistry.getArguments().getString("cmp_backend") ?: return
            val repo = com.fersaiyan.cyanbridge.localmodels.settings.LocalModelSettingsRepository
            repo.saveForModel(context, model.id, repo.getForModel(context, model.id).copy(
                computeBackend = com.fersaiyan.cyanbridge.localmodels.settings.LocalComputeBackend.valueOf(backend), computeBackendExplicit = true,
            ))
        }

        /** The photo question's first part on the prepared system turn ("primed", default) or a fresh prefill ("fresh"). */
        fun firstPart(mode: String?) {
            com.fersaiyan.cyanbridge.localmodels.engine.LiteRtLocalInferenceEngine.primedFirstPart = mode != "fresh"
        }

        /** Model residency decisions (other than None) during one run: "event->action (inputs)". */
        fun watchResidency(): ResidencyWatch {
            val seen = Collections.synchronizedList(mutableListOf<String>())
            com.fersaiyan.cyanbridge.localmodels.residency.ModelResidency.listener = { e, i, a ->
                if (a != com.fersaiyan.cyanbridge.localmodels.residency.ResidencyAction.None) {
                    seen += "$e->$a memLow=${i.memLow} critical=${i.memCritical} busy=${i.busy} sinceQuestionMs=${i.sinceQuestionMs} " +
                        "part=${i.questionPartHeld} glasses=${i.glassesConnected}"
                }
            }
            return ResidencyWatch(seen)
        }

        class ResidencyWatch(private val seen: MutableList<String>) {
            fun stop(): JSONArray {
                com.fersaiyan.cyanbridge.localmodels.residency.ModelResidency.listener = null
                return JSONArray(seen.toList())
            }
        }

        /**
         * Memory with the vision encoder loaded, after releasing it alone, and after loading it again (does a release free
         * memory on this GPU? Mali may keep the graphics memory).
         */
        suspend fun visionReleaseProbe(context: Context): JSONObject {
            val am = context.getSystemService(android.app.ActivityManager::class.java)
            fun snap(): JSONObject {
                val mem = android.app.ActivityManager.MemoryInfo().also { am?.getMemoryInfo(it) }
                val info = android.os.Debug.MemoryInfo().also { android.os.Debug.getMemoryInfo(it) }
                return JSONObject(mapOf(
                    "avail_mb" to mem.availMem / 1_048_576, "pss_mb" to info.totalPss / 1024,
                    "graphics_mb" to info.getMemoryStat("summary.graphics")?.toLongOrNull()?.let { it / 1024 },
                    "vision_loaded" to visionLoaded(),
                ))
            }
            LocalChatSessionManager.ensureVision()
            delay(2_000); System.gc()
            val loaded = snap()
            val released = LocalChatSessionManager.releaseVision()
            delay(3_000); System.gc(); delay(500)
            val after = snap()
            val t = SystemClock.elapsedRealtime()
            LocalChatSessionManager.ensureVision()
            val reloadMs = SystemClock.elapsedRealtime() - t
            delay(2_000)
            val again = snap()
            return JSONObject(mapOf("event" to "vision_release_probe", "backend" to runCatching { LocalChatSessionManager.snapshot().activeBackend?.toString() }.getOrNull(),
                "vision" to visionBackend(), "released" to released, "loaded" to loaded, "after_release" to after, "reloaded" to again,
                "reload_ms" to reloadMs))
        }

        fun applySettings(context: Context, tier: Double) {
            val q = com.fersaiyan.cyanbridge.shared.prefs.AssistantPrefs.QuestionRouting
            q.gpuMtp[context] = false
            q.adrenoWeightCache[context] = true
            // cmp_hybrid=0/1 forces it (image-token experiment on 4 GB); else the comparison setting (below 8 GB).
            q.hybridVision[context] = InstrumentationRegistry.getArguments().getString("cmp_hybrid")?.let { it == "1" } ?: (tier < 8.0)
            q.latencyExperiments.remove(context) // default on
            q.keepAiReady.remove(context) // residency default on
            LatencyExperiments.override = null
            com.fersaiyan.cyanbridge.localmodels.residency.ModelResidency.override = null
            com.fersaiyan.cyanbridge.localmodels.engine.LocalVision.override = null
            // cmp_budget=280|140|70: visual tokens per photo instead of the RAM-tier default (LocalVision.visualTokenBudget).
            com.fersaiyan.cyanbridge.localmodels.engine.LocalVision.budgetOverride =
                InstrumentationRegistry.getArguments().getString("cmp_budget")?.toInt()?.let { if (it == 280) 0 else it }
            com.fersaiyan.cyanbridge.localmodels.engine.LocalVision.preload =
                if (tier >= 6.0 && InstrumentationRegistry.getArguments().getString("cmp_hybrid") != "0") com.fersaiyan.cyanbridge.localmodels.engine.LocalVision.Preload.AT_QUESTION_START
                else com.fersaiyan.cyanbridge.localmodels.engine.LocalVision.Preload.ON_PHOTO_SIGNAL
            // The battery exemption lets GlassesConnectionService start from the background (as for a user who allowed it).
            runCatching {
                InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand("dumpsys deviceidle whitelist +${context.packageName}").close()
            }
        }

        fun settings(context: Context, tier: Double): JSONObject {
            val q = com.fersaiyan.cyanbridge.shared.prefs.AssistantPrefs.QuestionRouting
            return JSONObject(mapOf(
                "gpu_mtp" to q.gpuMtp[context], "adreno_weight_cache" to q.adrenoWeightCache[context],
                "hybrid_vision" to q.hybridVision[context],
                "vision_preload" to com.fersaiyan.cyanbridge.localmodels.engine.LocalVision.preload.toString(),
                "latency_features" to LatencyExperiments.enabled(context), "residency" to q.keepAiReady[context],
                "selected_backend" to LocalModelSettingsAccess.backend(context), "lazy_vision_runtime" to com.fersaiyan.cyanbridge.localmodels.engine.LiteRtLmPatches.LAZY_VISION,
                "litertlm" to BuildConfig.LITERT_LM_VERSION, "ram_tier_gb" to tier,
                "backend_explicit" to InstrumentationRegistry.getArguments().getString("cmp_backend"),
                "first_part" to (InstrumentationRegistry.getArguments().getString("cmp_first_part") ?: "primed"),
                "photo_at_speech_end" to photoAtSpeechEnd(),
                "visual_token_budget" to (com.fersaiyan.cyanbridge.localmodels.engine.LocalVision.visualTokenBudget(context) ?: 280),
            ))
        }

        /** ModelDownloadForegroundService's preparation step (as after the download), with empty caches. */
        suspend fun prepareStep(context: Context, model: InstalledLocalModel): JSONObject {
            val service = com.fersaiyan.cyanbridge.localmodels.download.ModelDownloadForegroundService
            val phase = com.fersaiyan.cyanbridge.localmodels.download.ModelDownloadForegroundService.Companion.Phase.IDLE
            val t = SystemClock.elapsedRealtime()
            service.startPreparation(context, model.id)
            while (service.state.value.phase == phase && SystemClock.elapsedRealtime() - t < 10_000) delay(50)
            while (service.state.value.phase != phase && SystemClock.elapsedRealtime() - t < 300_000) delay(100)
            delay(500)
            val probe = com.fersaiyan.cyanbridge.localmodels.readiness.PhoneSpeed.result(context, model.id)
            val verdict = probe?.let(com.fersaiyan.cyanbridge.localmodels.readiness.PhoneSpeedModel::verdict)
            return JSONObject(mapOf("prepare_s" to (SystemClock.elapsedRealtime() - t) / 1000.0,
                "fingerprint" to com.fersaiyan.cyanbridge.shared.prefs.AgentPrefs.LocalModelRegistry.preparedFingerprint[model.id][context],
                "speed_probe" to probe?.encode(), "speed_class" to verdict?.speedClass?.key, "predicted_voice_ms" to verdict?.voiceMs,
                "predicted_photo_ms" to verdict?.photoMs, "photo_measured" to verdict?.photoMeasured,
                "prefill_tok_s" to probe?.prefillTokPerS, "decode_tok_s" to probe?.decodeTokPerS))
        }

        fun cpuSpeakerSpecs() = listOf(SpeakerModels.WESPEAKER_INT8, SpeakerModels.GPU_FRONT_END, SpeakerModels.GPU)

        fun microphone(context: Context, scope: CoroutineScope) = QuestionMicrophone(
            context = context, speaker = AssistantSpeaker(context), scope = { scope }, languageTag = { "en" }, deviceAudio = { null },
            onQuestionRecorded = {}, audioGoesToModel = { true }, onCaptureStarted = {}, sdkMicrophone = { null },
        )

        /** cmp_photo_at_end=1: the photo-at-end-of-speech test flag (SpokenQuestionSettings.photoAtSpeechEnd). */
        fun photoAtSpeechEnd() = InstrumentationRegistry.getArguments().getString("cmp_photo_at_end") == "1"

        /** Leaving the headset (SCO) route after a recording (~0.5 s in the app); the paced test microphone has none. */
        const val ROUTE_RELEASE_MS = 500L

        fun flow(scope: CoroutineScope, mic: QuestionMicrophone, brain: SpokenQuestionBrain, actions: SpokenQuestionActions, speech: SpokenQuestionSpeech) =
            SpokenQuestionFlow(
                generationScope = scope, generationContext = Dispatchers.IO,
                microphone = object : com.fersaiyan.cyanbridge.shared.assistant.SpokenQuestionMicrophone by mic {
                    override suspend fun awaitRouteReleased() {
                        mic.awaitRouteReleased()
                        delay(ROUTE_RELEASE_MS)
                    }
                },
                brain = brain, actions = actions,
                speech = speech, events = GlassesQuestionTestHooks::emit,
                settings = com.fersaiyan.cyanbridge.shared.assistant.SpokenQuestionSettings(
                    earlyStart = LatencyExperiments.enabled(InstrumentationRegistry.getInstrumentation().targetContext),
                    photoAtSpeechEnd = photoAtSpeechEnd(),
                ),
            )

        fun primeAfterLoad(context: Context) = LatencyExperiments.enabled(context)

        fun resetProbes() {
            com.fersaiyan.cyanbridge.localmodels.engine.LiteRtBenchProbe.reset()
            com.fersaiyan.cyanbridge.localmodels.engine.LocalVision.signals.clear()
        }

        fun photoLikely(context: Context, reason: String, m: Marks) =
            com.fersaiyan.cyanbridge.localmodels.engine.LocalVision.photoLikely(context, reason)

        /** ImageQuestionCapture: the photo button loads the vision encoder ahead (LocalVision.PHOTO_BUTTON). */
        fun photoButton(context: Context, m: Marks) = com.fersaiyan.cyanbridge.localmodels.engine.LocalVision.photoLikely(
            context, com.fersaiyan.cyanbridge.localmodels.engine.LocalVision.PHOTO_BUTTON,
        )

        private fun engine() = runCatching {
            LocalChatSessionManager::class.java.getDeclaredField("engine").apply { isAccessible = true }.get(LocalChatSessionManager)
                as? com.fersaiyan.cyanbridge.localmodels.engine.LiteRtLocalInferenceEngine
        }.getOrNull()

        fun visionLoaded(): Boolean? = engine()?.visionLoaded()

        fun visionBackend(): String? = engine()?.let { if (it.visionOnGpu) "GPU" else "same as text" }

        /** The first vision signal while the encoder was not loaded yet (lazy vision). */
        fun visionLoadStart(m: Marks, press: Long): Long? {
            if (m.at["vision_load_end"] == null) return null
            return com.fersaiyan.cyanbridge.localmodels.engine.LocalVision.signals.toList().map { it.second }.filter { it >= press }.minOrNull()
                ?.coerceAtMost(m.at["vision_load_end"]!!)
        }

        fun extra(): Map<String, Any?> = mapOf(
            "first_part_source" to com.fersaiyan.cyanbridge.localmodels.engine.LiteRtBenchProbe.firstPartSource,
            "first_part_ms" to com.fersaiyan.cyanbridge.localmodels.engine.LiteRtBenchProbe.lastFirstPartMs,
            "first_part_ack" to com.fersaiyan.cyanbridge.localmodels.engine.LiteRtBenchProbe.firstPartAck,
            "first_part_mode" to if (com.fersaiyan.cyanbridge.localmodels.engine.LiteRtLocalInferenceEngine.primedFirstPart) "primed" else "fresh",
            "conversation_source" to com.fersaiyan.cyanbridge.localmodels.engine.LiteRtBenchProbe.conversationSource,
            "vision_load_ms" to com.fersaiyan.cyanbridge.localmodels.engine.LiteRtBenchProbe.lastVisionLoadMs,
            "vision_signals" to JSONArray(com.fersaiyan.cyanbridge.localmodels.engine.LocalVision.signals.toList().map { it.first }),
        )

        /** Simulated glasses connect: residency loads the model, warms the audio encoder and primes the system turn. */
        suspend fun makeReady(context: Context): String? {
            com.fersaiyan.cyanbridge.glasses.GlassesLinkState.report(com.fersaiyan.cyanbridge.glasses.GlassesLinkState.Source.TEST, true)
            return "connect"
        }

        fun endReady(context: Context) {
            com.fersaiyan.cyanbridge.glasses.GlassesLinkState.report(com.fersaiyan.cyanbridge.glasses.GlassesLinkState.Source.TEST, false)
        }
    }

    private object LocalModelSettingsAccess {
        fun backend(context: Context): String? = runCatching {
            val id = LocalModelStorageRepository.resolveSelectedModel(context)?.id ?: return null
            com.fersaiyan.cyanbridge.localmodels.settings.LocalModelSettingsRepository.getForModel(context, id).computeBackend.toString()
        }.getOrNull()
    }
}
