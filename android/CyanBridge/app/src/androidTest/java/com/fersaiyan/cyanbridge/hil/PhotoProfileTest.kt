package com.fersaiyan.cyanbridge.hil

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.BatteryManager
import android.os.PowerManager
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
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
 * Where a local photo turn's time goes (2026-12-07, photo latency on 4-6 GB phones). One engine per configuration
 * (text backend / vision backend), created directly with the LiteRT-LM API and ExperimentalFlags.enableBenchmark, then
 * photo turns that write one token, per visual token budget and photo size:
 * - wall: sendMessage to the end of the 1-token reply;
 * - vision_s: the runtime's "vision_executor" mark (vision encoder + adapter, Encode() only);
 * - prefill tokens / tokens per second of the text model (image tokens + the turn's text), and TTFT;
 * - the rest (wall - vision - prefill): JPEG decode, resize and patchify on the CPU, buffer copies, one decode step.
 * A text-only turn of about the same length gives the text model's prefill rate alone. Answer turns (24 tokens) per
 * budget and photo pair show whether the answer holds up at fewer tokens.
 *
 * Arguments: pp_model (model file; /data/local/tmp paths are copied into app storage), pp_configs (CPU/GPU,CPU/CPU,
 * GPU/GPU), pp_budgets (280,140,70), pp_sizes (asset,native,12mp), pp_reps (2), pp_threads (CPU threads, default the
 * app's: cores, 2..8), pp_answers (1), pp_sequence (0; 1: sign photo, then socks photo, same question), pp_out.
 */
@RunWith(AndroidJUnit4::class)
class PhotoProfileTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context: Context get() = instrumentation.targetContext
    private val args get() = InstrumentationRegistry.getArguments()
    private val sessionStart = SystemClock.elapsedRealtime()
    private lateinit var results: File

    @OptIn(ExperimentalApi::class)
    @Test fun photoProfile() {
        val external = checkNotNull(context.getExternalFilesDir(null))
        val outDir = File(args.getString("pp_out") ?: File(external, "pp-results").path).apply { mkdirs() }
        results = File(outDir, "pp_results.jsonl")
        val modelArg = args.getString("pp_model")
        assumeTrue("Requires pp_model", modelArg != null)
        val model = staged(modelArg!!, File(external, "pp-in").apply { mkdirs() })
        assumeTrue("Model file missing: $model", File(model).isFile)
        val threads = args.getString("pp_threads")?.toInt() ?: Runtime.getRuntime().availableProcessors().coerceIn(2, 8)
        val configs = (args.getString("pp_configs") ?: "CPU/GPU,CPU/CPU").split(',').map(String::trim)
        val budgets = (args.getString("pp_budgets") ?: "280,140,70").split(',').map { it.trim().toInt() }
        val sizes = (args.getString("pp_sizes") ?: "asset,native,12mp").split(',').map(String::trim)
        val reps = args.getString("pp_reps")?.toInt() ?: 2
        val answers = args.getString("pp_answers") != "0"
        emit("device", "model" to android.os.Build.MODEL, "device" to android.os.Build.DEVICE,
            "soc" to "${android.os.Build.SOC_MANUFACTURER}|${android.os.Build.SOC_MODEL}", "threads" to threads,
            "ram_gb" to memTotalGb(), "thermal" to JSONObject(thermal()))

        val photos = File(context.cacheDir, "pp-photos").apply { mkdirs() }
        val assets = listOf("socks_yellow.jpg", "sign_no_parking.jpg", "plant_aloe.jpg").associateWith { name ->
            File(photos, name).also { f ->
                if (!f.isFile) instrumentation.context.assets.open("glasses_questions/$name").use { i -> f.outputStream().use { i.copyTo(it) } }
            }
        }
        // A 12 MP photo (the public asset scaled up, JPEG 90), as a full-resolution glasses photo would arrive.
        fun big(src: File): File = File(photos, "12mp_" + src.name).also { f ->
            if (f.isFile) return@also
            val bmp = BitmapFactory.decodeFile(src.path)
            val (w, h) = if (bmp.width >= bmp.height) 4032 to 3024 else 3024 to 4032
            val scaled = Bitmap.createScaledBitmap(bmp, w, h, true)
            f.outputStream().use { scaled.compress(Bitmap.CompressFormat.JPEG, 90, it) }
            bmp.recycle(); scaled.recycle()
        }
        fun photoFor(name: String, size: String, budget: Int): Pair<File, Map<String, Any?>> {
            val src = assets.getValue(name)
            val input = if (size == "12mp") big(src) else src
            if (size != "native") return input to mapOf("bytes" to input.length(), "dims" to dims(input))
            val t = SystemClock.elapsedRealtime()
            val prepared = LocalPhotoInput.forModel(input.path, budget, File(context.cacheDir, "pp-native"))
            val ms = SystemClock.elapsedRealtime() - t
            return File(prepared) to mapOf("bytes" to File(prepared).length(), "dims" to dims(File(prepared)), "app_resize_ms" to ms,
                "from_dims" to dims(input))
        }

        for (config in configs) {
            val (textName, visionName) = config.split('/').let { parts -> parts[0] to parts.getOrElse(1) { parts[0] } }
            fun backend(name: String) = when (name) { "GPU" -> Backend.GPU(); else -> Backend.CPU(threads) }
            val cacheDir = File(context.noBackupFilesDir, "pp_litertlm_cache").apply { mkdirs() }
            ExperimentalFlags.enableBenchmark = true
            ExperimentalFlags.visualTokenBudget = null
            val t0 = SystemClock.elapsedRealtime()
            val engine = runCatching {
                Engine(EngineConfig(modelPath = model, backend = backend(textName), visionBackend = backend(visionName),
                    audioBackend = null, maxNumTokens = 4096, cacheDir = cacheDir.path)).also { it.initialize() }
            }.onFailure { emit("load_failed", "config" to config, "error" to it.toString()) }.getOrNull() ?: continue
            emit("load", "config" to config, "init_s" to (SystemClock.elapsedRealtime() - t0) / 1000.0, "avail_mb" to availMb(), "thermal" to JSONObject(thermal()))
            try {
                // Warm-up: first photo of the engine (vision buffers, GPU programs), then first of each budget.
                turn(engine, config, "warmup", photoFor("socks_yellow.jpg", "asset", 280).first, null, "asset", 1, "Reply only: OK.")
                for (b in budgets) turn(engine, config, "warmup_budget", photoFor("socks_yellow.jpg", "asset", b).first, b, "asset", 1, "Reply only: OK.")
                // Text-only prefill rate (about 300 tokens).
                for (r in 0 until reps) textTurn(engine, config, r)
                for (r in 0 until reps) for (b in budgets) for (size in sizes) {
                    val (file, info) = photoFor("socks_yellow.jpg", size, b)
                    turn(engine, config, "profile", file, b, size, 1, "Reply only: OK.", r, info)
                }
                // pp_sequence=1: the sign photo, then the socks photo with the sign question (fresh conversations), per
                // budget: an answer that reads the earlier sign would mean state carried over between photo turns.
                if (args.getString("pp_sequence") == "1") for (r in 0 until reps) for (b in budgets) {
                    val sign = photoFor("sign_no_parking.jpg", "asset", b).first
                    val socks = photoFor("socks_yellow.jpg", "asset", b).first
                    turn(engine, config, "sequence_sign", sign, b, "asset", 40, SIGN_QUESTION, r)
                    turn(engine, config, "sequence_socks_after_sign", socks, b, "asset", 40, SIGN_QUESTION, r)
                    turn(engine, config, "sequence_socks_after_socks", socks, b, "asset", 40, SIGN_QUESTION, r)
                }
                if (answers) for (b in budgets) for ((name, q) in QUESTIONS) {
                    val (file, info) = photoFor(name, "native", b)
                    turn(engine, config, "answer", file, b, "native", 40, q, 0, info + ("photo" to name))
                }
            } finally {
                engine.close()
                ExperimentalFlags.visualTokenBudget = null
                ExperimentalFlags.enableBenchmark = false
            }
            System.gc()
            Thread.sleep(3_000)
        }
        emit("done", "thermal" to JSONObject(thermal()))
    }

    @OptIn(ExperimentalApi::class)
    private fun turn(
        engine: Engine, config: String, kind: String, photo: File, budget: Int?, size: String, maxTokens: Int, text: String,
        rep: Int = 0, info: Map<String, Any?> = emptyMap(),
    ) {
        ExperimentalFlags.visualTokenBudget = budget
        val sampler = SamplerConfig(topK = 1, topP = 1.0, temperature = 0.0, seed = 0)
        engine.createConversation(ConversationConfig(systemInstruction = Contents.of(SYSTEM), samplerConfig = sampler)).use { conversation ->
            val start = System.nanoTime()
            var first = -1.0
            val out = StringBuilder()
            var failure: Throwable? = null
            val done = CountDownLatch(1)
            conversation.sendMessageAsync(
                Contents.of(listOf(Content.ImageFile(photo.absolutePath), Content.Text(text))),
                object : MessageCallback {
                    override fun onMessage(message: Message) {
                        if (first < 0) first = (System.nanoTime() - start) / 1e9
                        message.contents.contents.filterIsInstance<Content.Text>().forEach { out.append(it.text) }
                    }
                    override fun onDone() = done.countDown()
                    override fun onError(throwable: Throwable) { failure = throwable; done.countDown() }
                },
                emptyMap<String, Any>(),
                maxOutputToken = maxTokens,
            )
            check(done.await(900, TimeUnit.SECONDS)) { "photo turn did not finish in 900 s" }
            val wall = (System.nanoTime() - start) / 1e9
            val b = runCatching { conversation.getBenchmarkInfo() }.getOrNull()
            val vision = b?.markDurationsInSecond?.get("vision_executor")
            val prefillS = b?.let { if (it.lastPrefillTokensPerSecond > 0) it.lastPrefillTokenCount / it.lastPrefillTokensPerSecond else null }
            emit(kind, *(listOf(
                "config" to config, "budget" to budget, "size" to size, "photo_file" to photo.name, "rep" to rep, "max_tokens" to maxTokens,
                "wall_s" to wall, "wall_first_s" to first, "vision_s" to vision,
                "prefill_tokens" to b?.lastPrefillTokenCount, "prefill_tps" to b?.lastPrefillTokensPerSecond, "prefill_s" to prefillS,
                "ttft_s" to b?.timeToFirstTokenInSecond, "decode_tps" to b?.lastDecodeTokensPerSecond,
                "rest_s" to if (vision != null && prefillS != null) wall - vision - prefillS else null,
                "marks" to b?.markDurationsInSecond?.let { JSONObject(it as Map<*, *>) },
                "reply" to out.toString().take(200), "error" to failure?.toString(), "avail_mb" to availMb(),
            ) + info.toList()).toTypedArray())
        }
    }

    @OptIn(ExperimentalApi::class)
    private fun textTurn(engine: Engine, config: String, rep: Int) {
        val sampler = SamplerConfig(topK = 1, topP = 1.0, temperature = 0.0, seed = 0)
        engine.createConversation(ConversationConfig(systemInstruction = Contents.of(SYSTEM), samplerConfig = sampler)).use { conversation ->
            val start = System.nanoTime()
            val done = CountDownLatch(1)
            var failure: Throwable? = null
            conversation.sendMessageAsync(
                Contents.of(LONG_TEXT),
                object : MessageCallback {
                    override fun onMessage(message: Message) = Unit
                    override fun onDone() = done.countDown()
                    override fun onError(throwable: Throwable) { failure = throwable; done.countDown() }
                },
                emptyMap<String, Any>(),
                maxOutputToken = 1,
            )
            check(done.await(600, TimeUnit.SECONDS))
            val b = runCatching { conversation.getBenchmarkInfo() }.getOrNull()
            emit("text_prefill", "config" to config, "rep" to rep, "wall_s" to (System.nanoTime() - start) / 1e9,
                "prefill_tokens" to b?.lastPrefillTokenCount, "prefill_tps" to b?.lastPrefillTokensPerSecond, "error" to failure?.toString())
        }
    }

    private fun dims(f: File): String = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        .also { BitmapFactory.decodeFile(f.path, it) }.let { "${it.outWidth}x${it.outHeight}" }

    private fun staged(path: String, dir: File): String {
        if (!path.startsWith("/data/local/tmp/")) return path
        val dst = File(dir, File(path).name)
        if (!dst.isFile) shell("cp $path ${dst.absolutePath}")
        return dst.absolutePath
    }

    private fun shell(cmd: String): String =
        instrumentation.uiAutomation.executeShellCommand(cmd).use { pfd ->
            android.os.ParcelFileDescriptor.AutoCloseInputStream(pfd).use { String(it.readBytes()) }
        }

    private fun emit(event: String, vararg fields: Pair<String, Any?>) {
        val json = JSONObject(mapOf("event" to event) + fields.toMap())
        json.put("t_session_s", (SystemClock.elapsedRealtime() - sessionStart) / 1000.0)
        synchronized(this) { results.appendText(json.toString() + "\n") }
        println("PP_EVENT ${json.toString().take(1500)}")
    }

    private fun availMb(): Long {
        val am = context.getSystemService(android.app.ActivityManager::class.java)
        return android.app.ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }.availMem / 1_048_576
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

    private companion object {
        const val SYSTEM = "You are a helpful assistant on smart glasses. Answer in one short sentence."
        const val SIGN_QUESTION = "Can you read this sign for me, and tell me what it means?"
        val QUESTIONS = listOf(
            "socks_yellow.jpg" to "What color are the socks I'm looking at?",
            "sign_no_parking.jpg" to "Can you read this sign for me, and tell me what it means?",
            "plant_aloe.jpg" to "What plant is this?",
        )
        // About 300 tokens of plain text: the text model's prefill rate without an image.
        val LONG_TEXT = (1..12).joinToString(" ") {
            "Item $it: the glasses camera took a photo of the street, with a bus stop sign, a bench, two trees and a red car parked near the corner."
        } + " Reply only: OK."
    }
}
