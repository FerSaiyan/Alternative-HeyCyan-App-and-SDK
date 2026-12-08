package com.fersaiyan.cyanbridge.hil

import android.content.Context
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.fersaiyan.cyanbridge.ai.questions.AssistantProviderQueries
import com.fersaiyan.cyanbridge.localagent.memory.RagProfile
import com.fersaiyan.cyanbridge.localmodels.catalog.LocalModelCatalogRepository
import com.fersaiyan.cyanbridge.localmodels.engine.LiteRtLocalInferenceEngine
import com.fersaiyan.cyanbridge.localmodels.provider.LocalModelsProvider
import com.fersaiyan.cyanbridge.localmodels.session.LocalChatSessionManager
import com.fersaiyan.cyanbridge.localmodels.settings.LocalComputeBackend
import com.fersaiyan.cyanbridge.localmodels.settings.LocalGenerationSettings
import com.fersaiyan.cyanbridge.localmodels.settings.LocalModelSettingsRepository
import com.fersaiyan.cyanbridge.localmodels.settings.LocalMtpMode
import com.fersaiyan.cyanbridge.localmodels.settings.LocalMtpSettingsRepository
import com.fersaiyan.cyanbridge.localmodels.storage.LocalModelStorageRepository
import com.fersaiyan.cyanbridge.shared.settings.AgentProviderType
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
 * Repro for the CPU + MTP failure "Cannot auto-resize tensor kv_cache_k_4: no dims_signature exists" (Device Run
 * 2026-12-06, Fold6, 4th spoken question on a CPU engine with MTP on and the system-prompt clone cache). Not CI: skips
 * without rp_model.
 *
 * Runs spoken (or text) glasses questions through the app path (AssistantProviderQueries -> LocalModelsProvider ->
 * LiteRtLocalInferenceEngine) on the CPU, per variant, and counts the questions that fail.
 * Variants (rp_variants, comma list): mtp|nomtp|auto + _clone|_fresh (clone = the app's primed-root clone cache, fresh =
 * cache off: a new conversation per question). Args: rp_model, rp_import (true: register as an imported file, emulator),
 * rp_n (questions per variant, 40), rp_input (audio | text), rp_clips (asset stems, cycled), rp_seed (default: the
 * app's -1), rp_threads (default: the app's), rp_out (results dir).
 */
@RunWith(AndroidJUnit4::class)
class CpuMtpCloneReproTest {
    @Test fun cpuMtpClone() = runBlocking<Unit> {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val args = InstrumentationRegistry.getArguments()
        val externalDir = checkNotNull(context.getExternalFilesDir(null))
        val out = File(args.getString("rp_out") ?: File(externalDir, "rp-results").path).apply { mkdirs() }
        val results = File(out, "rp_results.jsonl")
        val start = SystemClock.elapsedRealtime()
        fun emit(map: Map<String, Any?>) {
            val line = JSONObject(map + ("t_s" to (SystemClock.elapsedRealtime() - start) / 1000.0)).toString()
            results.appendText(line + "\n")
            println("RP_EVENT $line")
        }
        val model = File(args.getString("rp_model").orEmpty())
        assumeTrue("Requires rp_model", model.isFile)
        val entry = LocalModelCatalogRepository.findById("gemma4-e2b-it-litert")!!
        val installed = if (args.getString("rp_import") == "true") {
            LocalModelStorageRepository.registerImportedModel(context, entry.displayName, model)
        } else {
            LocalModelStorageRepository.registerCatalogModel(context, entry, model, args.getString("rp_sha"))
        }
        LocalModelStorageRepository.setSelectedModelId(context, installed.id)
        val n = args.getString("rp_n")?.toInt() ?: 40
        val input = args.getString("rp_input") ?: "audio"
        val assets = instrumentation.context.assets
        val all = assets.list("glasses_questions").orEmpty().filter { it.startsWith("en_") && it.endsWith(".wav") }
        val stems = (args.getString("rp_clips") ?: "capital_city,next_holiday,tell_joke,memory_allergy,memory_dentist,memory_dog,memory_wife")
            .split(',').map(String::trim)
        val clips = stems.map { stem ->
            val name = all.first { it.substringAfter('_').substringBefore("__") == stem }
            name to padded(context, assets.open("glasses_questions/$name").use { it.readBytes() }, name)
        }
        val texts = listOf(
            "What is the capital of Australia?", "When is the next public holiday?", "Tell me a joke.",
            "Am I allergic to anything?", "When is my dentist appointment?", "What is my dog's name?", "What is my wife's name?",
        )
        val providers = AssistantProviderQueries(context = { context }, languageTag = { "en" })
        emit(mapOf("event" to "start", "device" to android.os.Build.MODEL, "model" to model.name, "id" to installed.id, "n" to n, "input" to input))

        for (variant in (args.getString("rp_variants") ?: "mtp_clone,nomtp_clone").split(',').map(String::trim)) {
            // mtp_ = MTP On, nomtp_ = Off, auto_ = the app default (Automatic).
            val mode = when {
                variant.startsWith("mtp") -> LocalMtpMode.ON
                variant.startsWith("nomtp") -> LocalMtpMode.OFF
                else -> LocalMtpMode.AUTO
            }
            val clone = variant.endsWith("_clone")
            runCatching { LocalChatSessionManager.unload() }
            var settings = LocalGenerationSettings.defaultsFor(entry).copy(computeBackend = LocalComputeBackend.CPU)
            args.getString("rp_seed")?.toInt()?.let { settings = settings.copy(seed = it) }
            args.getString("rp_threads")?.toInt()?.let { settings = settings.copy(cpuThreads = it) }
            LocalModelSettingsRepository.saveForModel(context, installed.id, settings)
            LocalMtpSettingsRepository.setMode(context, installed.id, mode)
            LiteRtLocalInferenceEngine.promptCacheEnabled = clone
            val tLoad = SystemClock.elapsedRealtime()
            val details = LocalModelsProvider().prepareSelectedModel(context)
            emit(mapOf("event" to "load", "variant" to variant, "s" to (SystemClock.elapsedRealtime() - tLoad) / 1000.0,
                "details" to details?.toString(), "seed" to settings.seed, "threads" to settings.cpuThreads))
            val system = providers.spokenDecisionSystemTurn()
            if (clone) LocalModelsProvider().primeSpokenSystemTurn(context, system)
            var failures = 0
            val failedAt = mutableListOf<Int>()
            for (i in 0 until n) {
                val t0 = SystemClock.elapsedRealtime()
                val reply = runCatching {
                    if (input == "audio") {
                        val (_, wav) = clips[i % clips.size]
                        providers.query(userPrompt = "", providerType = AgentProviderType.LOCAL_AGENT, ragProfile = RagProfile.NONE,
                            audioPath = wav.path, decisionRoutes = true, onToken = {})
                    } else {
                        LocalModelsProvider().streamChat(context, listOf(
                            mapOf("role" to "System", "content" to system),
                            mapOf("role" to "User", "content" to texts[i % texts.size]),
                        ))
                    }
                }
                val text = reply.getOrNull().orEmpty()
                val failed = reply.isFailure || text.startsWith("Local Models error")
                if (failed) { failures++; failedAt += i }
                emit(mapOf("event" to "q", "variant" to variant, "i" to i,
                    "clip" to if (input == "audio") clips[i % clips.size].first else texts[i % texts.size],
                    "failed" to failed, "s" to (SystemClock.elapsedRealtime() - t0) / 1000.0, "chars" to text.length,
                    // Native heap after the turn (LiteRT-LM #4641: MTP + clone leaked ~30 MB per request).
                    "native_heap_mb" to android.os.Debug.getNativeHeapAllocatedSize() / 1e6,
                    "reply" to text.take(160), "error" to reply.exceptionOrNull()?.toString()))
            }
            emit(mapOf("event" to "summary", "variant" to variant, "failures" to failures, "n" to n, "failed_at" to failedAt.joinToString(",")))
        }
        LiteRtLocalInferenceEngine.promptCacheEnabled = true
        runCatching { LocalChatSessionManager.unload() }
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
        val pcm = ByteArray(500 * 32) + bytes.copyOfRange(data, bytes.size) + ByteArray(1_000 * 32)
        val file = File(context.cacheDir, "rp_$name")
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
}
