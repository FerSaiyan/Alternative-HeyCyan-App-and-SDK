package com.fersaiyan.cyanbridge.hil

import android.content.Context
import android.os.BatteryManager
import android.os.PowerManager
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.fersaiyan.cyanbridge.BuildConfig
import com.fersaiyan.cyanbridge.localmodels.engine.LiteRtModelProbe
import com.fersaiyan.cyanbridge.localmodels.engine.LiteRtNpuSupport
import com.fersaiyan.cyanbridge.localmodels.engine.QnnSkels
import com.fersaiyan.cyanbridge.localmodels.engine.applyNpuExecutorDefaults
import com.fersaiyan.cyanbridge.localmodels.settings.LocalGenerationSettings
import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.Content
import com.google.ai.edge.litertlm.Contents
import com.google.ai.edge.litertlm.ConversationConfig
import com.google.ai.edge.litertlm.Engine
import com.google.ai.edge.litertlm.EngineConfig
import com.google.ai.edge.litertlm.ExperimentalApi
import com.google.ai.edge.litertlm.ExperimentalFlags
import com.google.ai.edge.litertlm.Message
import com.google.ai.edge.litertlm.MessageCallback
import com.google.ai.edge.litertlm.SamplerConfig
import org.json.JSONObject
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * HOT prefill/decode throughput of one LiteRT-LM model per backend, with the EngineConfig the 2.6.0 app builds in
 * LiteRtLocalInferenceEngine (same backend / vision / audio backends, maxNumTokens, cacheDir, CPU threads, MTP flag,
 * NPU helper flags and dispatch directory). Per backend: load the engine once (cold init timed), run [hb_warmup]
 * discarded turns, then [hb_runs] timed turns, each in a fresh conversation on the same engine; close; re-init once
 * more (init with the cache from the first load) and close again before the next backend.
 *
 * Arguments: hb_npu_model, hb_model (CPU/GPU file), hb_backends (comma list of NPU, GPU, GPU_NOMTP, CPU, CPU_NOMTP;
 * *_NOMTP forces MTP off and is skipped when the model has no drafter), hb_warmup (2), hb_runs (5), hb_decode (128),
 * hb_context (4096), hb_pause_s (30, idle between backends), hb_out (results directory).
 * Files under /data/local/tmp are copied into the app's external files dir first (Device Run clears app storage).
 * Prints HB_* lines and writes hb_results.jsonl + one logcat excerpt per backend into hb_out.
 */
@RunWith(AndroidJUnit4::class)
class HotLlmThroughputTest {
    @OptIn(ExperimentalApi::class)
    @Test fun hotThroughput() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val args = InstrumentationRegistry.getArguments()
        val stageDir = File(context.getExternalFilesDir(null), "hb-in").apply { mkdirs() }
        fun shell(cmd: String): String =
            instrumentation.uiAutomation.executeShellCommand(cmd).use { pfd ->
                android.os.ParcelFileDescriptor.AutoCloseInputStream(pfd).use { String(it.readBytes()) }
            }
        fun staged(path: String): String {
            if (!path.startsWith("/data/local/tmp/")) return path
            val dst = File(stageDir, File(path).name)
            if (!dst.isFile) {
                val t = System.nanoTime()
                shell("cp $path ${dst.absolutePath}")
                println("HB_STAGE $path bytes=${dst.length()} s=${"%.1f".format((System.nanoTime() - t) / 1e9)}")
            }
            return dst.absolutePath
        }
        val out = File(args.getString("hb_out") ?: File(context.getExternalFilesDir(null), "hb-results").path).apply { mkdirs() }
        val results = File(out, "hb_results.jsonl")
        fun emit(map: Map<String, Any?>) {
            val line = JSONObject(map).toString()
            results.appendText(line + "\n")
            println("HB_EVENT $line")
        }
        val soc = if (android.os.Build.VERSION.SDK_INT >= 31) "${android.os.Build.SOC_MANUFACTURER}|${android.os.Build.SOC_MODEL}" else android.os.Build.HARDWARE
        emit(
            mapOf(
                "event" to "device", "model" to android.os.Build.MODEL, "device" to android.os.Build.DEVICE, "soc" to soc,
                "sdk" to android.os.Build.VERSION.SDK_INT, "fingerprint" to android.os.Build.FINGERPRINT,
                "cpus" to Runtime.getRuntime().availableProcessors(), "litertlm" to BuildConfig.LITERT_LM_VERSION,
                "npu_runtime" to BuildConfig.LITERT_NPU_RUNTIME, "version" to BuildConfig.VERSION_NAME,
                "version_code" to BuildConfig.VERSION_CODE, "build_type" to BuildConfig.BUILD_TYPE,
            ),
        )
        val npuModel = args.getString("hb_npu_model")?.let(::staged)
        val model = args.getString("hb_model")?.let(::staged)
        assumeTrue("Requires hb_model or hb_npu_model", (model != null && File(model).isFile) || (npuModel != null && File(npuModel).isFile))
        val backends = (args.getString("hb_backends") ?: "NPU,GPU,GPU_NOMTP,CPU,CPU_NOMTP").split(',').map(String::trim)
        val warmup = args.getString("hb_warmup")?.toInt() ?: 2
        val runs = args.getString("hb_runs")?.toInt() ?: 5
        val decode = args.getString("hb_decode")?.toInt() ?: 128
        val maxTokens = args.getString("hb_context")?.toInt() ?: 4096
        val pauseS = args.getString("hb_pause_s")?.toLong() ?: 30L
        // The app's default CPU thread count (LocalGenerationSettings.defaultCpuThreads).
        val cpuThreads = LocalGenerationSettings.defaultCpuThreads()
        shell("logcat -c")
        for ((index, name) in backends.withIndex()) {
            val path = (if (name == "NPU") npuModel else model)?.takeIf { File(it).isFile }
            if (path == null) { emit(mapOf("event" to "skipped", "backend" to name, "reason" to "no model file")); continue }
            // App rule (resolveAutomaticMtp + LocalMtpResolver): AUTO with no stored benchmark = MTP on when the
            // bundle has a drafter.
            val mtpSupported = runCatching { LiteRtModelProbe.supportsSpeculativeDecoding(path) }.getOrDefault(false)
            val noMtp = name.endsWith("_NOMTP")
            if (noMtp && !mtpSupported) { emit(mapOf("event" to "skipped", "backend" to name, "reason" to "model has no MTP drafter")); continue }
            val mtp = if (noMtp) false else mtpSupported
            if (index > 0 && pauseS > 0) Thread.sleep(pauseS * 1000)
            runCatching { runBackend(context, ::shell, ::emit, out, name, path, mtp, cpuThreads, warmup, runs, decode, maxTokens) }
                .onFailure {
                    emit(mapOf("event" to "backend_failed", "backend" to name, "error" to it.toString()))
                    it.printStackTrace()
                }
            File(out, "logcat_${index}_$name.txt").writeText(
                shell("logcat -d -v threadtime").lineSequence().filter { LOG_KEEP.containsMatchIn(it) }.joinToString("\n"),
            )
            shell("logcat -c")
        }
        emit(mapOf("event" to "done"))
    }

    @OptIn(ExperimentalApi::class)
    private fun runBackend(
        context: Context, shell: (String) -> String, emit: (Map<String, Any?>) -> Unit, out: File,
        name: String, modelPath: String, mtp: Boolean, cpuThreads: Int, warmup: Int, runs: Int, decode: Int, maxTokens: Int,
    ) {
        val base = name.removeSuffix("_NOMTP")
        val media = runCatching { LiteRtModelProbe.mediaSupport(modelPath) }.getOrNull()
        // Same backends as LiteRtLocalInferenceEngine: CPU = CPU/CPU/CPU; GPU = GPU, vision GPU, audio CPU;
        // NPU = NPU (per-vendor dispatch dir, NPU helper flags on), vision GPU, audio CPU.
        fun buildConfig(): EngineConfig {
            val (backend, vision, audio) = when (base) {
                "CPU" -> Triple(Backend.CPU(cpuThreads), Backend.CPU(cpuThreads), Backend.CPU(cpuThreads))
                "GPU" -> Triple(Backend.GPU(), Backend.GPU(), Backend.CPU(cpuThreads))
                "NPU" -> {
                    var status = LiteRtNpuSupport.status(context)
                    val hexagon = status.hexagon
                    if (!status.available && status.skelDownloadable && hexagon != null) {
                        val t = System.nanoTime()
                        val skel = QnnSkels.ensure(context, hexagon)
                        emit(mapOf("event" to "skel", "file" to skel.name, "bytes" to skel.length(), "s" to (System.nanoTime() - t) / 1e9))
                        status = LiteRtNpuSupport.status(context)
                    }
                    emit(mapOf("event" to "npu_status", "available" to status.available, "soc" to status.socModel, "hexagon" to status.hexagon, "reason" to status.reason))
                    check(status.available) { "NPU not available: ${status.reason}" }
                    applyNpuExecutorDefaults()
                    Triple(Backend.NPU(nativeLibraryDir = LiteRtNpuSupport.dispatchDir(context, status)), Backend.GPU(), Backend.CPU(cpuThreads))
                }
                else -> error("Unsupported backend $name")
            }
            return EngineConfig(
                modelPath = modelPath,
                backend = backend,
                visionBackend = vision.takeIf { media?.vision != false },
                audioBackend = audio.takeIf { media?.audio != false },
                maxNumTokens = maxTokens.coerceAtLeast(1024),
                cacheDir = context.cacheDir.path,
            )
        }
        fun createEngine(): Pair<Engine, Double> {
            val config = buildConfig()
            val previousMtp = ExperimentalFlags.enableSpeculativeDecoding
            ExperimentalFlags.enableBenchmark = true
            ExperimentalFlags.enableSpeculativeDecoding = mtp
            try {
                val t0 = System.nanoTime()
                val engine = Engine(config).also { it.initialize() }
                return engine to (System.nanoTime() - t0) / 1e9
            } finally {
                ExperimentalFlags.enableSpeculativeDecoding = previousMtp
            }
        }
        val cacheBefore = context.cacheDir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
        emit(mapOf("event" to "load_start", "backend" to name, "model" to File(modelPath).name, "bytes" to File(modelPath).length(),
            "mtp" to mtp, "cpu_threads" to cpuThreads, "max_tokens" to maxTokens, "vision" to (media?.vision), "audio" to (media?.audio),
            "cache_bytes_before" to cacheBefore) + thermal(context))
        val (engine, coldInitS) = createEngine()
        val cacheAfter = context.cacheDir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
        emit(mapOf("event" to "cold_init", "backend" to name, "init_wall_s" to coldInitS, "cache_bytes_after" to cacheAfter))
        try {
            // App sampler defaults (LocalGenerationSettings: topK 40, topP 0.92, temperature 0.7), fixed seed.
            val sampler = SamplerConfig(topK = 40, topP = 0.92, temperature = 0.7, seed = 0)
            for (i in 0 until warmup + runs) {
                val timed = i >= warmup
                val start = System.nanoTime()
                var firstTokenS = -1.0
                val text = StringBuilder()
                var info: com.google.ai.edge.litertlm.BenchmarkInfo? = null
                var failure: Throwable? = null
                var messages = 0
                engine.createConversation(
                    ConversationConfig(systemInstruction = Contents.of(SYSTEM), samplerConfig = sampler),
                ).use { conversation ->
                    val done = CountDownLatch(1)
                    conversation.sendMessageAsync(
                        Contents.of(USER_PROMPT),
                        object : MessageCallback {
                            override fun onMessage(message: Message) {
                                val chunk = message.contents.contents.filterIsInstance<Content.Text>().joinToString("") { it.text }
                                // First streamed message of any kind (text or another channel) = wall time to first token.
                                if (firstTokenS < 0) firstTokenS = (System.nanoTime() - start) / 1e9
                                messages++
                                synchronized(text) {
                                    val prev = text.toString()
                                    text.append(
                                        when {
                                            prev.isEmpty() -> chunk
                                            chunk.startsWith(prev) -> chunk.substring(prev.length)
                                            prev.startsWith(chunk) -> ""
                                            else -> chunk
                                        },
                                    )
                                }
                            }
                            override fun onDone() = done.countDown()
                            override fun onError(throwable: Throwable) { failure = throwable; done.countDown() }
                        },
                        emptyMap<String, Any>(),
                        maxOutputToken = decode,
                    )
                    check(done.await(900, TimeUnit.SECONDS)) { "turn did not finish in 900 s" }
                    info = runCatching { conversation.getBenchmarkInfo() }.getOrNull()
                }
                val totalS = (System.nanoTime() - start) / 1e9
                val b = info
                emit(
                    mapOf(
                        "event" to if (timed) "run" else "warmup", "backend" to name, "i" to i, "mtp" to mtp,
                        "prefill_tokens" to b?.lastPrefillTokenCount, "prefill_tps" to b?.lastPrefillTokensPerSecond,
                        "decode_tokens" to b?.lastDecodeTokenCount, "decode_tps" to b?.lastDecodeTokensPerSecond,
                        "ttft_s" to b?.timeToFirstTokenInSecond, "bench_init_s" to b?.initTimeInSecond,
                        "marks" to b?.markDurationsInSecond?.let { JSONObject(it as Map<*, *>) },
                        "wall_ttft_s" to firstTokenS, "wall_total_s" to totalS, "messages" to messages, "chars" to text.length,
                        "error" to failure?.toString(), "text_head" to text.toString().take(160),
                    ) + thermal(context),
                )
            }
        } finally {
            engine.close()
        }
        // Second load of the same file, with whatever the first load left in cacheDir (GPU program cache etc.).
        System.gc()
        val (again, warmInitS) = createEngine()
        again.close()
        emit(mapOf("event" to "reload_init", "backend" to name, "init_wall_s" to warmInitS))
    }

    private fun thermal(context: Context): Map<String, Any?> {
        val pm = context.getSystemService(PowerManager::class.java)
        val battery = context.registerReceiver(null, android.content.IntentFilter(android.content.Intent.ACTION_BATTERY_CHANGED))
        return mapOf(
            "thermal_status" to pm?.currentThermalStatus,
            "thermal_headroom_10s" to runCatching { pm?.getThermalHeadroom(10) }.getOrNull(),
            "battery_temp_c" to battery?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, -1)?.let { it / 10.0 },
        )
    }

    private companion object {
        val LOG_KEEP = Regex(
            "litert|LiteRt|LiteRT|tflite|TfLite|OpenCL|OpenGL|opencl|EGL|Qnn|QNN|qnn|htp|Htp|HTP|npu|NPU|gpu|GPU|" +
                "accelerat|delegate|dispatch|Dispatch|PREFILL|DECODE|prefill|decode|latency|token|benchmark|Benchmark|" +
                "mtp|MTP|specul|FATAL|crash|lowmemory|lmkd|thermal",
        )
        const val SYSTEM = "You are a helpful assistant. Answer in English."

        // ~800 English words of neutral text, so prefill covers several 128-token NPU chunks and the GPU/CPU
        // prefill rate is not dominated by per-turn overhead. The question asks for a long answer so decode reaches
        // the hb_decode cap.
        const val USER_PROMPT = """Read the following text carefully.

Lighthouses have guided sailors for more than two thousand years. The most famous early example stood on the island of Pharos, near the harbour of Alexandria in Egypt. Built in the third century before the common era, it was a tall stone tower with a fire burning at the top, and travellers wrote that its light could be seen from far out at sea. For centuries it was counted among the wonders of the ancient world, until a series of earthquakes left it in ruins. Its name survived, however, and in several languages the word for lighthouse still comes from Pharos.

The Romans built many lighthouses along the coasts of their empire, from the shores of the Black Sea to the English Channel. Some of these towers were simple platforms for a wood fire, while others were solid masonry structures several storeys high. After the fall of the western empire, many of them were abandoned, and for a long time sailors relied on local knowledge, church towers, and fires lit by coastal communities. During the Middle Ages, trading cities such as Genoa and Venice again invested in towers to protect their ships, because a lost cargo was a serious loss for the whole city.

For most of history the light itself was the weak point. Wood, coal, and candles produced smoke and soot, and the flame was dim and unsteady. Keepers had to climb the tower many times each night to feed the fire or trim the wicks. In the eighteenth century, oil lamps with hollow wicks and glass chimneys gave a brighter and cleaner flame. Engineers then added polished metal reflectors behind the lamps, which gathered the light and sent it out toward the sea in a narrower and stronger beam.

The greatest change came in the nineteenth century, when the French physicist Augustin Fresnel designed a new kind of lens. Instead of one thick and heavy piece of glass, his lens used many thin rings of glass arranged around a central bulb, each ring bending the light so that it left the lens as a single concentrated beam. A Fresnel lens could be seen many kilometres further than a lamp with mirrors, and it used less fuel. Within a few decades these lenses were installed in lighthouses around the world, and many of them are still in place today.

Each lighthouse needed a way to be recognised at night, so that a navigator could tell one light from another. Engineers gave every station its own pattern, called its characteristic. Some lights shine steadily, some flash at fixed intervals, and others turn on and off in groups of flashes. Rotating lenses driven by clockwork produced these patterns, and the keeper had to wind the clockwork by hand during the night. Charts printed for sailors listed the characteristic of every light, together with its height and the distance from which it could be seen.

Life at a lighthouse was demanding. Many stations stood on remote rocks or small islands, and keepers lived there with their families or in small teams for weeks at a time. They cleaned the lens every day, polished the brass, kept records of the weather, and watched for ships in trouble. In storms, waves sometimes reached the lantern room itself. Supply boats could be delayed for days, so keepers stored food, water, and fuel. Despite the isolation, many keepers took great pride in their work and served at the same station for decades.

In the twentieth century, electricity replaced oil lamps, and later automatic systems replaced the keepers. Sensors switched the lights on at dusk and off at dawn, and backup batteries kept them running if the main power failed. Radio beacons and, later, satellite navigation gave ships new ways to find their position, and many people predicted that lighthouses would disappear. Yet most coastal authorities kept them running, because a visible light is simple, reliable, and does not depend on any electronic receiver on board the ship.

Today many old lighthouses have also become museums, guest houses, and places for visitors to learn about the history of the sea. Volunteers restore the towers, repair the lenses, and collect the stories of former keepers and their families. Modern lights often use small electric lamps or light emitting diodes, powered by solar panels, which need very little maintenance. The towers remain an important part of maritime safety, and they continue to remind people of the long effort to make the sea a safer place to travel.

Now write a detailed, long answer in several paragraphs: summarise the history described above, explain how lighthouse lights improved over time and why, describe the daily work of the keepers, and discuss why lighthouses are still useful today."""
    }
}
