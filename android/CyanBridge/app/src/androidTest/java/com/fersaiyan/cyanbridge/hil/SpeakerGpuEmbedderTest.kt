package com.fersaiyan.cyanbridge.hil

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.fersaiyan.cyanbridge.ai.speaker.GpuSpeakerEmbedder
import com.fersaiyan.cyanbridge.ai.speaker.LiteRtSpeakerEmbedder
import com.fersaiyan.cyanbridge.ai.speaker.SpeakerModels
import org.json.JSONObject
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.Executors
import kotlin.math.sqrt

/**
 * The voice filter's GPU model (SpeakerModels.GPU: CPU filterbank front end + GPU body) on a real phone, against the
 * full WeSpeaker v3 graph on the CPU, on 2 s windows of the speech clips in the test assets. The embedder is created
 * on the test thread and used from another thread, as the app does (an OpenGL context is bound to its thread).
 * Not part of CI: skips unless sg_body, sg_frontend and sg_ref point at files.
 *
 * Arguments: sg_body (wespeaker_body_fbank198_fp16w.tflite), sg_frontend (wespeaker_frontend_2s_slim.tflite),
 * sg_ref (wespeaker_2s_fp32_v3.tflite), sg_out (JSONL, default <external files>/litert-eval/speaker_gpu.jsonl).
 * Prints SG lines; asserts cosine >= 0.99 against the reference on every window.
 */
@RunWith(AndroidJUnit4::class)
class SpeakerGpuEmbedderTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val args = InstrumentationRegistry.getArguments()
    private lateinit var out: File

    @Test fun gpuMatchesCpuReference() {
        val body = stage(args.getString("sg_body").orEmpty())
        val frontEnd = stage(args.getString("sg_frontend").orEmpty())
        val ref = stage(args.getString("sg_ref").orEmpty())
        assumeTrue("pass -e sg_body, sg_frontend and sg_ref", body.isFile && frontEnd.isFile && ref.isFile)
        out = File(args.getString("sg_out") ?: File(context.getExternalFilesDir(null), "litert-eval/speaker_gpu.jsonl").path)
        out.parentFile?.mkdirs()
        log("device", "model" to android.os.Build.MODEL, "soc" to if (android.os.Build.VERSION.SDK_INT >= 31) android.os.Build.SOC_MODEL else android.os.Build.HARDWARE)

        val windows = listOf("audio/meeting_pitch_25s.wav", "audio/translator_fr_en_8s.wav", "glasses_questions/en_weather_today__piper-lessac.wav")
            .flatMap { name -> windowsOf(name).map { name to it } }
        val t0 = System.nanoTime()
        val gpu = GpuSpeakerEmbedder(SpeakerModels.GPU, context, body, frontEnd)
        val openMs = (System.nanoTime() - t0) / 1e6
        val refSpec = SpeakerModels.GPU.copy(id = "wespeaker-v3-fp32-cpu", fileName = ref.name, gpu = false, frontEnd = null)
        val cpu = LiteRtSpeakerEmbedder(refSpec, ref)
        val other = Executors.newSingleThreadExecutor()
        try {
            log("open", "ms" to openMs)
            var minCos = 1.0
            val gpuMs = mutableListOf<Double>()
            val cpuMs = mutableListOf<Double>()
            for ((name, window) in windows) {
                val (g, gt) = other.submit<Pair<FloatArray, Double>> { timed { gpu.embed(window) } }.get()
                val (c, ct) = timed { cpu.embed(window) }
                val cos = cosine(g, c)
                minCos = minOf(minCos, cos)
                gpuMs += gt
                cpuMs += ct
                log("window", "clip" to name, "cos" to cos, "gpu_ms" to gt, "cpu_ref_ms" to ct)
            }
            // Steady-state timing on one window.
            val w = windows.first().second
            val loop = (0 until 10).map { other.submit<Double> { timed { gpu.embed(w) }.second }.get() }.sorted()
            log("summary", "windows" to windows.size, "min_cos" to minCos, "gpu_median_ms" to loop[loop.size / 2],
                "cpu_ref_median_ms" to cpuMs.sorted()[cpuMs.size / 2], "open_ms" to openMs)
            println("SG_SUMMARY min_cos=$minCos gpu_median_ms=${loop[loop.size / 2]} windows=${windows.size}")
            assertTrue("GPU embedding disagrees with the CPU reference (min cosine $minCos)", minCos >= 0.99)
        } finally {
            other.submit { gpu.close() }.get()
            other.shutdown()
            cpu.close()
        }
    }

    /** Non-overlapping 2 s windows (16 kHz mono PCM16 WAV in the test assets), the last one zero-padded. */
    private fun windowsOf(asset: String): List<FloatArray> {
        val bytes = instrumentation.context.assets.open(asset).use { it.readBytes() }
        var offset = 12
        var dataStart = -1
        var dataSize = 0
        while (offset + 8 <= bytes.size) {
            val id = String(bytes, offset, 4, Charsets.US_ASCII)
            val size = ByteBuffer.wrap(bytes, offset + 4, 4).order(ByteOrder.LITTLE_ENDIAN).int
            if (id == "data") { dataStart = offset + 8; dataSize = minOf(size, bytes.size - dataStart); break }
            offset += 8 + size + (size and 1)
        }
        check(dataStart > 0) { "$asset has no data chunk" }
        val pcm = ByteBuffer.wrap(bytes, dataStart, dataSize).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        val samples = FloatArray(pcm.remaining()) { pcm.get(it) / 32768f }
        return (0 until maxOf(1, samples.size / 32_000 + if (samples.size % 32_000 > 16_000) 1 else 0)).map { k ->
            FloatArray(32_000) { i -> samples.getOrElse(k * 32_000 + i) { 0f } }
        }
    }

    private fun <T> timed(block: () -> T): Pair<T, Double> {
        val t = System.nanoTime()
        val r = block()
        return r to (System.nanoTime() - t) / 1e6
    }

    private fun cosine(a: FloatArray, b: FloatArray): Double {
        var d = 0.0; var na = 0.0; var nb = 0.0
        for (i in a.indices) { d += a[i] * b[i].toDouble(); na += a[i] * a[i].toDouble(); nb += b[i] * b[i].toDouble() }
        return d / (sqrt(na) * sqrt(nb) + 1e-12)
    }

    private fun log(event: String, vararg fields: Pair<String, Any?>) {
        val json = JSONObject().put("event", event)
        fields.forEach { (k, v) -> json.put(k, v ?: JSONObject.NULL) }
        out.appendText(json.toString() + "\n")
        println("SG $json")
    }

    private fun stage(path: String): File {
        if (!path.startsWith("/data/local/tmp/")) return File(path)
        val dst = File(File(context.getExternalFilesDir(null), "speaker-gpu-in").apply { mkdirs() }, File(path).name)
        if (!dst.isFile) {
            instrumentation.uiAutomation.executeShellCommand("cp $path ${dst.absolutePath}").use { pfd ->
                android.os.ParcelFileDescriptor.AutoCloseInputStream(pfd).use { it.readBytes() }
            }
        }
        return dst
    }
}
