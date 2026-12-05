package com.fersaiyan.cyanbridge.ai.transcription.parakeet

import android.content.Context
import android.net.ConnectivityManager
import android.os.StatFs
import android.util.Log
import com.fersaiyan.cyanbridge.localmodels.engine.LiteRtNpuModelFactory
import com.fersaiyan.cyanbridge.localmodels.engine.LiteRtNpuSupport
import com.fersaiyan.cyanbridge.localmodels.engine.NpuArtifactDownloader
import com.fersaiyan.cyanbridge.localmodels.engine.NpuArtifacts
import com.fersaiyan.cyanbridge.shared.prefs.AgentPrefs.ParakeetTranscription
import com.fersaiyan.cyanbridge.shared.prefs.edit
import com.fersaiyan.cyanbridge.shared.prefs.get
import com.fersaiyan.cyanbridge.shared.prefs.set
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.io.File
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Parakeet-TDT-0.6B-v3 (NVIDIA, CC-BY-4.0) files for on-device transcription, from the public HF repo
 * Fertroll10/cyanbridge-npu-models pinned at [REVISION] (manifest entries parakeet-tdt-0.6b-v3-*). The encoder takes a
 * 5 s window ([ParakeetMel]) and comes in two builds; the TDT decoder (split, [ParakeetEngine]) always runs on the CPU.
 *
 * - NPU: w8a16 builds, device-verified (Device Run 2026-12-01, WER = fp32): Snapdragon SM8550/SM8650/SM8750/SM8850
 *   38-59 ms per 5 s window at HIGH_PERFORMANCE (LiteRtNpuModelFactory sets it), MediaTek MT6989 75 ms.
 * - CPU: int8 weights (XNNPACK), every other phone: RTF 0.06-0.2 (S24 Ultra to Nord CE 3 Lite, Device Run 2026-12-01).
 *   No GPU build: the published fp16 GPU file (1.2 GB) got the app killed by the low-memory killer while LiteRT compiled
 *   it on 8 GB phones (Galaxy S22, S24 Exynos, A35, Nord CE 3 Lite), and it was only ~10 % faster than the CPU on the
 *   S24 Ultra once the decoder was split.
 * Languages: 25 European ([LANGUAGES]); others (zh, ko, ja, ...) stay on the Gemma transcription.
 */
internal object ParakeetModels {
    private const val TAG = "ParakeetModels"
    const val REVISION = "24c3b9e164f0c3ddef643962f7ffeef034cc515e"
    private const val DIR = "parakeet"

    val LANGUAGES = setOf(
        "bg", "hr", "cs", "da", "nl", "en", "et", "fi", "fr", "de", "el", "hu", "it", "lv", "lt", "mt", "pl", "pt", "ro",
        "sk", "sl", "es", "sv", "ru", "uk",
    )

    fun supports(languageTag: String?): Boolean =
        !languageTag.isNullOrBlank() && Locale.forLanguageTag(languageTag).language.lowercase(Locale.ROOT) in LANGUAGES

    enum class Encoder { NPU, CPU }

    /** Which encoder files to keep on a phone with an NPU build (Meeting Spark Notes settings). */
    enum class Processors { NPU_WITH_CPU_BACKUP, NPU_ONLY, CPU_ONLY }

    fun processors(context: Context): Processors =
        ParakeetTranscription.processorChoice[context]?.let { name -> Processors.entries.firstOrNull { it.name == name } }
            ?: Processors.NPU_WITH_CPU_BACKUP

    /**
     * Saves [choice], deletes the encoder file it no longer keeps (they are 0.6 GB each) and fetches what it adds
     * (on an unmetered network, as usual). Returns whether a download is running or was started.
     */
    fun setProcessors(context: Context, choice: Processors): Boolean {
        val app = context.applicationContext
        ParakeetTranscription.processorChoice[app] = choice.name
        if (!downloading.get()) {
            val npuFile = npuBuild(app)?.second
            val keep = when (choice) {
                Processors.NPU_WITH_CPU_BACKUP -> listOfNotNull(npuFile, CPU)
                Processors.NPU_ONLY -> listOfNotNull(npuFile ?: CPU)
                Processors.CPU_ONLY -> listOf(CPU)
            }.map { it.localName }.toSet()
            File(app.filesDir, DIR).listFiles()?.filter { it.name.contains("_encoder_") && it.name !in keep }?.forEach { f ->
                Log.i(TAG, "Removing ${f.name} (${choice.name})")
                f.delete()
            }
        }
        return ensureDownloadStarted(app)
    }

    /** This phone's NPU build and its runtime status, or null when it has none (or no NPU runtime). */
    private fun npuBuild(context: Context): Pair<LiteRtNpuSupport.Status, FileSpec>? {
        val npu = runCatching { LiteRtNpuSupport.status(context) }.getOrNull() ?: return null
        val file = npu.socModel?.let { NPU[it.uppercase(Locale.ROOT)] } ?: return null
        if (!LiteRtNpuModelFactory.AVAILABLE || !(npu.available || npu.skelDownloadable)) return null
        return npu to file
    }

    /** Whether this phone has a Parakeet NPU build at all (whether or not it is used). */
    fun hasNpuBuild(context: Context): Boolean = npuBuild(context) != null

    /** Download size of the NPU encoder, the CPU encoder, and the decoder every choice needs. */
    fun sizes(context: Context): Triple<Long, Long, Long> = Triple(npuBuild(context)?.second?.bytes ?: 0L, CPU.bytes, DECODER.bytes)

    class FileSpec(val model: NpuArtifacts.Model, val path: String, val sha256: String, val bytes: Long) {
        val localName: String get() = path.substringAfterLast('/')
        fun artifact(vendor: LiteRtNpuSupport.Vendor?, soc: String): NpuArtifacts.Artifact = NpuArtifacts.Artifact(
            model = model, vendor = vendor, soc = soc, localName = localName, url = NpuArtifacts.url(REVISION, path),
            sha256 = sha256, bytes = bytes, inputs = emptyList(), outputs = emptyList(),
        )
    }

    private val ENC = NpuArtifacts.Model.PARAKEET_ENCODER
    private val NPU: Map<String, FileSpec> = mapOf(
        "SM8550" to FileSpec(ENC, "qualcomm/SM8550/parakeet_tdt_0.6b_v3_encoder_5s_w8a16_Qualcomm_SM8550.tflite",
            "c2835785e7d73a0b1d36879b7726db4781a565ef79bf65cb4cf10bf8ff276a44", 623_949_376L),
        "SM8650" to FileSpec(ENC, "qualcomm/SM8650/parakeet_tdt_0.6b_v3_encoder_5s_w8a16_Qualcomm_SM8650.tflite",
            "21975ad637fe585b5c87ba169073f8fe3225630ca882b91949ac9966123adff1", 623_945_280L),
        "SM8750" to FileSpec(ENC, "qualcomm/SM8750/parakeet_tdt_0.6b_v3_encoder_5s_w8a16_Qualcomm_SM8750.tflite",
            "3e7e2daa7a70a7764156d7c13994cad87af609310fde3bc84225c8a02dbfad0a", 624_059_968L),
        "SM8850" to FileSpec(ENC, "qualcomm/SM8850/parakeet_tdt_0.6b_v3_encoder_5s_w8a16_Qualcomm_SM8850.tflite",
            "0aa5136b6dd00458a2f7cf4483f998b0c22b92540ec7e336e03ed308360aa016", 624_637_504L),
        "MT6989" to FileSpec(ENC, "mediatek/MT6989/parakeet_tdt_0.6b_v3_encoder_5s_w8a16_MediaTek_MT6989.tflite",
            "7a8d2fc6bdf893cb52864dfaa2581b8a5d6c1baab5875b3a3903e742825438b4", 605_310_708L),
    )
    val CPU = FileSpec(ENC, "cpu_gpu/ANY/parakeet_tdt_0.6b_v3_encoder_5s_i8.tflite",
        "65f05858fa24a463df6c6cc55e16f92fde67fb30c19552ac2247e9b17cc93c18", 595_323_032L)
    /** The TDT decoder split into enc_proj / pred / joint signatures (same int8 weights as the published step decoder). */
    val DECODER = FileSpec(NpuArtifacts.Model.PARAKEET_DECODER, "cpu_gpu/ANY/parakeet_tdt_0.6b_v3_decoder_split_i8.tflite",
        "445fd4b041ffbb8f724d388f3ad2c5173151e0ade47f4bbe5ffc53b753103005", 18_543_384L)

    class Plan(val encoder: Encoder, val encoderFile: FileSpec, val vendor: LiteRtNpuSupport.Vendor?, val soc: String)

    /** This phone's encoder build: its NPU build (unless it failed here before), else the CPU file. */
    fun plan(context: Context): Plan {
        ParakeetTranscription.openingEncoder[context]?.let { stale ->
            // The process died while this encoder was opening (e.g. the low-memory killer): never try it again.
            Log.w(TAG, "Parakeet $stale encoder did not finish opening last time")
            ParakeetTranscription.edit(context, commit = true) {
                this[ParakeetTranscription.openingEncoder] = null
                this[ParakeetTranscription.encoderFallback] = Encoder.CPU.name
            }
        }
        val fallback = ParakeetTranscription.encoderFallback[context]
        val build = npuBuild(context)
        if (fallback == null && build != null && processors(context) != Processors.CPU_ONLY) {
            val (npu, npuFile) = build
            return Plan(Encoder.NPU, npuFile, npu.vendor, npu.socModel.orEmpty())
        }
        return Plan(Encoder.CPU, CPU, null, "ANY")
    }

    /** The NPU build failed on this phone: use the CPU from now on. */
    fun markBroken(context: Context, encoder: Encoder) {
        Log.w(TAG, "Parakeet $encoder encoder failed; using the CPU from now on")
        ParakeetTranscription.encoderFallback[context] = Encoder.CPU.name
    }

    /** Brackets an encoder open that could kill the process; [opening] null = it finished (opened or failed cleanly). */
    fun markOpening(context: Context, opening: Encoder?) {
        ParakeetTranscription.edit(context, commit = true) { this[ParakeetTranscription.openingEncoder] = opening?.name }
    }

    /** Forget a recorded failure (tests). */
    fun clearFallback(context: Context) {
        ParakeetTranscription.edit(context, commit = true) {
            this[ParakeetTranscription.encoderFallback] = null
            this[ParakeetTranscription.openingEncoder] = null
        }
    }

    fun file(context: Context, spec: FileSpec): File = File(File(context.filesDir, DIR), spec.localName)

    fun isInstalled(context: Context, plan: Plan = plan(context)): Boolean =
        listOf(plan.encoderFile, DECODER).all { installed(context, it) }

    private fun installed(context: Context, spec: FileSpec): Boolean =
        file(context, spec).let { f -> f.isFile && f.length() == spec.bytes }

    /** Whether the CPU encoder is on the phone, so a failing NPU build hands over without another download. */
    fun cpuBackupInstalled(context: Context): Boolean = installed(context, CPU)

    private val downloading = AtomicBoolean(false)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /**
     * Starts the background download of this phone's files when they are missing, the network is unmetered and the
     * storage has room (files + 500 MB). Returns true when a download is running or was started.
     */
    fun ensureDownloadStarted(context: Context): Boolean {
        val app = context.applicationContext
        val plan = plan(app)
        // Phones on the NPU build also keep the CPU encoder, so a failure there falls back without a new download.
        val backup = CPU.takeIf {
            plan.encoder == Encoder.NPU && processors(app) == Processors.NPU_WITH_CPU_BACKUP && !installed(app, it)
        }
        if (isInstalled(app, plan) && backup == null) return false
        if (downloading.get()) return true
        if (!unmetered(app)) {
            Log.i(TAG, "Parakeet files missing; waiting for an unmetered network")
            return false
        }
        val files = listOfNotNull(DECODER, plan.encoderFile, backup).filterNot { installed(app, it) }
        val need = files.sumOf { it.bytes }
        val free = runCatching { StatFs(app.filesDir.path).availableBytes }.getOrDefault(0L)
        if (free < need + 500L * 1024 * 1024) {
            Log.w(TAG, "Parakeet files need ${need / 1_000_000} MB; only ${free / 1_000_000} MB free")
            return false
        }
        if (!downloading.compareAndSet(false, true)) return true
        scope.launch {
            try {
                for (spec in files) {
                    val vendor = if (spec === plan.encoderFile) plan.vendor else null
                    val soc = if (spec === plan.encoderFile) plan.soc else "ANY"
                    try {
                        NpuArtifactDownloader.install(app, spec.artifact(vendor, soc), file(app, spec))
                    } catch (t: Throwable) {
                        // The backup is optional: transcription works without it.
                        if (spec === backup) Log.w(TAG, "Parakeet CPU backup not installed: ${t.message}") else throw t
                    }
                }
                Log.i(TAG, "Parakeet ${plan.encoder} files installed" + if (backup != null) " (+ CPU backup)" else "")
            } catch (t: Throwable) {
                Log.w(TAG, "Parakeet download failed: ${t.message}")
            } finally {
                downloading.set(false)
            }
        }
        return true
    }

    private fun unmetered(context: Context): Boolean {
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return false
        return cm.activeNetwork != null && !cm.isActiveNetworkMetered
    }
}
