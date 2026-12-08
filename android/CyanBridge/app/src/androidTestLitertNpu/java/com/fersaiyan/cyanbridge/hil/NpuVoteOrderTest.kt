package com.fersaiyan.cyanbridge.hil

import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.fersaiyan.cyanbridge.localmodels.engine.LiteRtNpuModel
import com.fersaiyan.cyanbridge.localmodels.engine.LiteRtNpuModelFactory
import com.fersaiyan.cyanbridge.localmodels.engine.LiteRtNpuSupport
import com.fersaiyan.cyanbridge.localmodels.engine.NpuArtifacts
import com.fersaiyan.cyanbridge.localmodels.engine.NpuDType
import com.fersaiyan.cyanbridge.localmodels.engine.NpuFloatRunner
import com.fersaiyan.cyanbridge.localmodels.engine.NpuTensor
import com.fersaiyan.cyanbridge.localmodels.engine.NpuVote
import com.fersaiyan.cyanbridge.localmodels.engine.NpuVotePolicy
import com.fersaiyan.cyanbridge.localmodels.engine.QnnSkels
import com.fersaiyan.cyanbridge.localmodels.engine.applyNpuExecutorDefaults
import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.Content
import com.google.ai.edge.litertlm.Contents
import com.google.ai.edge.litertlm.ConversationConfig
import com.google.ai.edge.litertlm.Engine
import com.google.ai.edge.litertlm.EngineConfig
import com.google.ai.edge.litertlm.Message
import com.google.ai.edge.litertlm.SamplerConfig
import com.google.ai.edge.litertlm.ToolProvider
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import kotlin.random.Random

/**
 * Which Hexagon performance vote is in effect when several NPU models open in one process (2026-12-07). The LiteRT
 * runtime initializes the Qualcomm dispatch library once per process with the FIRST model's options; this test opens
 * the app's NPU models in a given order, through the app's own factories, and times each one after every step.
 * Not part of CI: it skips unless nvo_steps is given.
 *
 * Arguments:
 *   nvo_steps  comma-separated steps, run in order:
 *              spk:<vote>         open WeSpeaker (NpuFloatRunner); vote = def | hp | burst | app (NpuVotePolicy.APP)
 *              pk:<vote>          open the Parakeet encoder (LiteRtNpuModelFactory)
 *              gemma              open Gemma on the NPU (LiteRT-LM Backend.NPU, as LiteRtLocalInferenceEngine) and answer once
 *              measure            time every open model again
 *              close:spk|pk|gemma|all, sleep:<ms>
 *   nvo_spk, nvo_pk, nvo_gemma  /data/local/tmp paths of the files (copied into app storage first)
 *   nvo_tag    label for the results file
 * Prints NVO {json} lines and writes <external files>/nvo-results/nvo_<tag>.jsonl.
 */
@RunWith(AndroidJUnit4::class)
class NpuVoteOrderTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val args = InstrumentationRegistry.getArguments()
    private val tag = args.getString("nvo_tag") ?: "nvo"
    private val out by lazy {
        File(context.getExternalFilesDir(null), "nvo-results").apply { mkdirs() }.let { File(it, "nvo_$tag.jsonl") }
    }

    private val speakers = mutableListOf<Pair<String, NpuFloatRunner>>()
    private val encoders = mutableListOf<Pair<String, LiteRtNpuModel>>()
    private var gemma: Engine? = null

    @Test
    fun voteInEffectPerOpenOrder() = runBlocking<Unit> {
        val steps = args.getString("nvo_steps").orEmpty().split(',').map(String::trim).filter(String::isNotEmpty)
        assumeTrue("pass -e nvo_steps", steps.isNotEmpty())
        var status = LiteRtNpuSupport.status(context)
        val hexagon = status.hexagon
        if (!status.available && hexagon != null) {
            QnnSkels.ensure(context, hexagon)
            status = LiteRtNpuSupport.status(context)
        }
        log("start", "soc" to status.socModel, "vendor" to status.vendor?.name, "available" to status.available, "steps" to steps.joinToString(","))
        val spkFile = stage(args.getString("nvo_spk"), "spk")
        val pkFile = stage(args.getString("nvo_pk"), "pk")
        val gemmaFile = stage(args.getString("nvo_gemma"), "gemma")
        val spkArtifact = NpuArtifacts.find(NpuArtifacts.Model.WESPEAKER, status.vendor, status.socModel)
        try {
            for ((index, step) in steps.withIndex()) {
                val (verb, arg) = step.split(':', limit = 2).let { it[0] to it.getOrNull(1) }
                val t0 = SystemClock.elapsedRealtime()
                when (verb) {
                    "spk" -> {
                        val file = checkNotNull(spkFile) { "nvo_spk missing" }
                        val artifact = checkNotNull(spkArtifact) { "no WeSpeaker artifact for ${status.socModel}" }
                        val runner = NpuFloatRunner.open(context, artifact, file.path, vote(arg))
                        val name = "spk${speakers.size}_$arg"
                        speakers += name to runner
                        log("open", "step" to index, "model" to name, "open_ms" to SystemClock.elapsedRealtime() - t0)
                        timeSpeaker(index, name, runner)
                    }
                    "pk" -> {
                        val file = checkNotNull(pkFile) { "nvo_pk missing" }
                        val model = LiteRtNpuModelFactory.open(context, file.path, vote(arg))
                        val name = "pk${encoders.size}_$arg"
                        encoders += name to model
                        log("open", "step" to index, "model" to name, "open_ms" to SystemClock.elapsedRealtime() - t0)
                        timeEncoder(index, name, model)
                    }
                    "gemma" -> {
                        val file = checkNotNull(gemmaFile) { "nvo_gemma missing" }
                        applyNpuExecutorDefaults()
                        val engine = Engine(
                            EngineConfig(
                                modelPath = file.path,
                                backend = Backend.NPU(LiteRtNpuSupport.dispatchDir(context, status)),
                                maxNumTokens = 4096,
                                cacheDir = context.cacheDir.path,
                            ),
                        ).also { it.initialize() }
                        gemma = engine
                        log("open", "step" to index, "model" to "gemma", "open_ms" to SystemClock.elapsedRealtime() - t0)
                        timeGemma(index, engine)
                    }
                    "measure" -> {
                        speakers.forEach { (name, runner) -> timeSpeaker(index, name, runner) }
                        encoders.forEach { (name, model) -> timeEncoder(index, name, model) }
                        gemma?.let { timeGemma(index, it) }
                    }
                    "close" -> {
                        if (arg == "spk" || arg == "all") { speakers.forEach { it.second.close() }; speakers.clear() }
                        if (arg == "pk" || arg == "all") { encoders.forEach { it.second.close() }; encoders.clear() }
                        if (arg == "gemma" || arg == "all") { gemma?.close(); gemma = null }
                        log("close", "step" to index, "what" to arg)
                    }
                    "sleep" -> Thread.sleep(arg?.toLong() ?: 1000L)
                    else -> error("unknown step $step")
                }
            }
        } finally {
            speakers.forEach { runCatching { it.second.close() } }
            encoders.forEach { runCatching { it.second.close() } }
            runCatching { gemma?.close() }
        }
    }

    private fun vote(arg: String?): NpuVote = when (arg) {
        "def" -> NpuVote.DEFAULT
        "hp" -> NpuVote.HIGH_PERFORMANCE
        "burst" -> NpuVote.BURST
        "app" -> NpuVotePolicy.APP
        else -> error("unknown vote $arg")
    }

    private fun timeSpeaker(step: Int, name: String, runner: NpuFloatRunner) {
        val rnd = Random(7)
        val input = FloatArray(32_000) { (rnd.nextFloat() - 0.5f) * 0.2f }
        runner.run(input)
        val ms = (0 until 12).map { val t = System.nanoTime(); runner.run(input); (System.nanoTime() - t) / 1e6 }
        log("time", "step" to step, "model" to name, "p50_ms" to ms.sorted()[ms.size / 2], "min_ms" to ms.min(), "max_ms" to ms.max())
    }

    private fun timeEncoder(step: Int, name: String, model: LiteRtNpuModel) {
        val rnd = Random(11)
        val mel = FloatArray(128 * 500) { rnd.nextFloat() - 0.5f }
        fun once() = model.runTensors(listOf(NpuTensor.Floats(mel)), listOf(NpuDType.FLOAT32))
        once()
        val ms = (0 until 6).map { val t = System.nanoTime(); once(); (System.nanoTime() - t) / 1e6 }
        log("time", "step" to step, "model" to name, "p50_ms" to ms.sorted()[ms.size / 2], "min_ms" to ms.min(), "max_ms" to ms.max())
    }

    private suspend fun timeGemma(step: Int, engine: Engine) {
        engine.createConversation(
            ConversationConfig(
                systemInstruction = Contents.of(""),
                initialMessages = emptyList<Message>(),
                tools = emptyList<ToolProvider>(),
                samplerConfig = SamplerConfig(topK = 1, topP = 1.0, temperature = 0.0, seed = 0),
                automaticToolCalling = false,
            ),
        ).use { conversation ->
            val prompt = "List the planets of the solar system in order from the Sun, one per line, with one fact about each."
            val start = SystemClock.elapsedRealtime()
            var first = -1L
            var chunks = 0
            conversation.sendMessageAsync(Contents.of(Content.Text(prompt)), emptyMap<String, Any>()).take(48).collect { message ->
                if (message.contents.contents.filterIsInstance<Content.Text>().any { it.text.isNotEmpty() }) {
                    if (first < 0) first = SystemClock.elapsedRealtime() - start
                    chunks++
                }
            }
            val total = SystemClock.elapsedRealtime() - start
            val decodeMsPerChunk = if (chunks > 1) (total - first).toDouble() / (chunks - 1) else -1.0
            log("time", "step" to step, "model" to "gemma", "ttft_ms" to first, "total_ms" to total, "chunks" to chunks,
                "decode_ms_per_chunk" to decodeMsPerChunk)
        }
    }

    /** Device Run pushes to /data/local/tmp, which the app cannot read: the shell streams the file into app storage. */
    private fun stage(path: String?, name: String): File? {
        if (path.isNullOrBlank()) return null
        val dst = File(File(context.filesDir, "nvo"), File(path).name)
        dst.parentFile?.mkdirs()
        if (!dst.isFile || dst.length() == 0L) {
            android.os.ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand("cat $path")).use { input ->
                dst.outputStream().use { input.copyTo(it, 1 shl 20) }
            }
        }
        check(dst.length() > 0L) { "could not stage $path" }
        log("staged", "what" to name, "file" to dst.name, "bytes" to dst.length())
        return dst
    }

    private fun log(event: String, vararg fields: Pair<String, Any?>) {
        val json = JSONObject().put("event", event).put("tag", tag).put("t_ms", SystemClock.elapsedRealtime())
        fields.forEach { (k, v) -> json.put(k, v ?: JSONObject.NULL) }
        println("NVO $json")
        out.appendText("$json\n")
    }
}
