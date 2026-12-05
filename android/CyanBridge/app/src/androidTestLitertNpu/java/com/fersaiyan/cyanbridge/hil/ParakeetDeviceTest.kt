package com.fersaiyan.cyanbridge.hil

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.fersaiyan.cyanbridge.ai.transcription.AudioPcmDecoder
import com.fersaiyan.cyanbridge.ai.transcription.TranscriptionProvider
import com.fersaiyan.cyanbridge.ai.transcription.parakeet.ParakeetEngine
import com.fersaiyan.cyanbridge.ai.transcription.parakeet.ParakeetMel
import com.fersaiyan.cyanbridge.ai.transcription.parakeet.ParakeetModels
import com.fersaiyan.cyanbridge.ai.transcription.parakeet.ParakeetTranscriptionProvider
import com.fersaiyan.cyanbridge.localmodels.engine.LiteRtNpuSupport
import com.fersaiyan.cyanbridge.localmodels.engine.QnnSkels
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * The app's Parakeet transcription on a real phone (Device Run). Not part of CI: it skips unless pk_files is given.
 * Arguments: pk_files ("|"-joined model files under /data/local/tmp: the published encoder builds and the decoder, with
 * their published names), pk_wavs ("|"-joined 16 kHz WAVs), pk_encoders (default "NPU|CPU"; each runs when its
 * file is staged; NPU only with this phone's build). Writes <external files>/parakeet-eval/results.jsonl and prints
 * PK_RESULT lines (encoder, wav, seconds of audio, ms, RTF, text). pk_download=1 instead installs this phone's files with the app's
 * own downloader first (pinned HF revision, sha256 checks; needs an unmetered network).
 */
@RunWith(AndroidJUnit4::class)
class ParakeetDeviceTest {
    @Test fun transcribeOnDevice() = runBlocking<Unit> {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val args = InstrumentationRegistry.getArguments()
        val files = args.getString("pk_files").orEmpty().split('|').map(String::trim).filter(String::isNotEmpty)
        val wavs = args.getString("pk_wavs").orEmpty().split('|').map(String::trim).filter(String::isNotEmpty)
        val download = args.getString("pk_download") == "1"
        assumeTrue("pass -e pk_wavs and -e pk_files (or -e pk_download 1)", wavs.isNotEmpty() && (files.isNotEmpty() || download))
        // Device Run pushes to /data/local/tmp, which the app cannot read: the shell streams each file into app storage.
        fun shell(command: String): java.io.InputStream =
            android.os.ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand(command))
        fun copyIn(path: String, dst: File): File {
            if (!path.startsWith("/data/local/tmp/")) return File(path)
            dst.parentFile?.mkdirs()
            if (!dst.isFile || dst.length() == 0L) shell("cat $path").use { input -> dst.outputStream().use { input.copyTo(it, 1 shl 20) } }
            if (dst.length() == 0L) {
                val listing = shell("ls -l ${File(path).parent}").use { it.readBytes().decodeToString() }
                error("could not stage $path (empty); ${File(path).parent}: $listing")
            }
            println("PK_STAGED $path -> $dst (${dst.length()} B)")
            return dst
        }
        // Model files go where the app keeps them (ParakeetModels.file).
        for (path in files) copyIn(path, File(File(context.filesDir, "parakeet"), File(path).name))
        val wavFiles = wavs.map { copyIn(it, File(File(context.cacheDir, "parakeet-wavs"), File(it).name)) }
        if (download) {
            // The app's own download: this phone's plan, pinned URLs, size + SHA-256 checks, unmetered network only.
            ParakeetModels.clearFallback(context)
            File(context.filesDir, "parakeet").listFiles()?.forEach { it.delete() }
            val t0 = System.nanoTime()
            check(ParakeetModels.ensureDownloadStarted(context)) { "download did not start (metered network or no room?)" }
            while (!ParakeetModels.isInstalled(context) && System.nanoTime() - t0 < 15L * 60 * 1_000_000_000) kotlinx.coroutines.delay(1000)
            val s = (System.nanoTime() - t0) / 1e9
            val installed = ParakeetModels.isInstalled(context)
            println("PK_DOWNLOAD installed=$installed plan=${ParakeetModels.plan(context).encoder} seconds=$s")
            File(context.getExternalFilesDir(null), "parakeet-eval").apply { mkdirs() }.resolve("results.jsonl").appendText(
                JSONObject().put("kind", "download").put("installed", installed).put("plan", ParakeetModels.plan(context).encoder.name)
                    .put("seconds", s).toString() + "\n")
            check(installed) { "Parakeet files were not installed within 15 minutes" }
        }
        val npu = LiteRtNpuSupport.status(context)
        if (!npu.available && npu.skelDownloadable) npu.hexagon?.let { runCatching { QnnSkels.ensure(context, it) } }
        val out = File(context.getExternalFilesDir(null), "parakeet-eval").apply { mkdirs() }.resolve("results.jsonl")
        val soc = if (android.os.Build.VERSION.SDK_INT >= 31) "${android.os.Build.SOC_MANUFACTURER}|${android.os.Build.SOC_MODEL}" else android.os.Build.HARDWARE
        out.appendText(JSONObject().put("kind", "device").put("model", android.os.Build.MODEL).put("soc", soc)
            .put("npu", "${npu.available} ${npu.reason}").toString() + "\n")

        var transcribed = 0
        val kinds = (args.getString("pk_encoders") ?: "NPU|CPU").split('|').map { ParakeetModels.Encoder.valueOf(it.trim()) }
        for (kind in kinds) {
            ParakeetModels.clearFallback(context)
            val plan = when (kind) {
                ParakeetModels.Encoder.NPU -> ParakeetModels.plan(context).takeIf { it.encoder == ParakeetModels.Encoder.NPU }
                ParakeetModels.Encoder.CPU -> ParakeetModels.Plan(kind, ParakeetModels.CPU, null, "ANY")
            }
            if (plan == null || !ParakeetModels.file(context, plan.encoderFile).isFile) {
                println("PK_SKIP $kind (no build for this phone or file not staged)")
                continue
            }
            val t0 = System.nanoTime()
            val engine = runCatching { ParakeetEngine.open(context, plan) }.getOrElse { e ->
                println("PK_FAIL $kind open: ${e.message}")
                out.appendText(JSONObject().put("kind", "fail").put("encoder", kind.name).put("error", e.message.orEmpty()).toString() + "\n")
                null
            } ?: continue
            val openMs = (System.nanoTime() - t0) / 1_000_000
            engine.use {
                for (wav in wavFiles) {
                    val samples = AudioPcmDecoder.decodeMonoFloat(wav, ParakeetMel.SAMPLE_RATE)
                    val t1 = System.nanoTime()
                    val e0 = engine.encoderNanos; val d0 = engine.decoderNanos
                    val text = engine.transcribe(samples)
                    val ms = (System.nanoTime() - t1) / 1_000_000
                    val encMs = (engine.encoderNanos - e0) / 1_000_000; val decMs = (engine.decoderNanos - d0) / 1_000_000
                    val sec = samples.size / 16000.0
                    val rec = JSONObject().put("kind", "result").put("encoder", kind.name).put("wav", wav.name)
                        .put("audio_s", sec).put("ms", ms).put("rtf", ms / (sec * 1000)).put("open_ms", openMs).put("encoder_ms", encMs).put("decoder_ms", decMs).put("text", text)
                    out.appendText(rec.toString() + "\n")
                    transcribed++
                    println("PK_RESULT $rec")
                }
            }
        }

        // The provider path the app uses: Parakeet must answer without falling back.
        var fellBack = false
        val fallback = object : TranscriptionProvider {
            override val name = "test_fallback"
            override suspend fun transcribe(audioFile: File, mimeType: String, language: String?): String { fellBack = true; return "" }
        }
        ParakeetModels.clearFallback(context)
        val providerText = ParakeetTranscriptionProvider(context, fallback).transcribe(wavFiles.first(), "audio/wav", "en")
        out.appendText(JSONObject().put("kind", "provider").put("plan", ParakeetModels.plan(context).encoder.name)
            .put("fell_back", fellBack).put("text", providerText).toString() + "\n")
        println("PK_PROVIDER fell_back=$fellBack text=$providerText")
        check(transcribed > 0) { "no encoder transcribed anything" }
        check(!fellBack && providerText.isNotBlank()) { "the provider fell back to the other transcriber" }
    }
}
