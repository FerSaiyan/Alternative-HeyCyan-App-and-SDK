package com.fersaiyan.cyanbridge.shared.voiceprofile

import com.fersaiyan.cyanbridge.ai.speaker.RecordedPhrase
import com.fersaiyan.cyanbridge.ai.speaker.SpeakerModelSpec
import com.fersaiyan.cyanbridge.ai.speaker.SpeakerModelSpecs
import com.fersaiyan.cyanbridge.ai.speaker.VoiceEnrollmentController
import com.fersaiyan.cyanbridge.ai.speaker.VoiceProfileEngine
import com.fersaiyan.cyanbridge.ai.speaker.VoiceprintStore
import com.fersaiyan.cyanbridge.shared.format.formatFixed
import com.fersaiyan.cyanbridge.shared.litert.IosLiteRtModels
import com.fersaiyan.cyanbridge.shared.platform.PlatformLogger
import com.fersaiyan.cyanbridge.shared.platform.platformCurrentTimeMillis
import com.fersaiyan.cyanbridge.shared.platform.toKotlinBytes
import com.fersaiyan.cyanbridge.shared.ui.onboarding.VoiceEnrollmentMessage
import com.fersaiyan.cyanbridge.shared.ui.onboarding.VoiceEnrollmentPhase
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import platform.Foundation.NSData
import platform.Foundation.NSDocumentDirectory
import platform.Foundation.NSFileManager
import platform.Foundation.NSSearchPathForDirectoriesInDomains
import platform.Foundation.NSString
import platform.Foundation.NSTemporaryDirectory
import platform.Foundation.NSUTF8StringEncoding
import platform.Foundation.NSUserDomainMask
import platform.Foundation.dataWithContentsOfFile
import platform.Foundation.writeToFile
import kotlin.math.abs

/**
 * End-to-end check of the iOS voice profile on public audio (LibriSpeech test-clean speakers 2961 = A and 4507 = B,
 * bundled with the XCTest): downloads both speaker models, enrolls A's three phrases through the same
 * [VoiceEnrollmentController] the screen uses, then runs the "Answer only my voice" check on each question clip with
 * the GPU model (front end CPU + body Metal) and with the int8 CPU model. Compares each score with the host score of
 * the same clip under Android's protocol. Never touches the user's own profile or settings.
 *
 * Report: first line PASS or FAIL, then one line per check; also written to Documents/voiceprofile-selftest.txt.
 */
@OptIn(ExperimentalForeignApi::class)
object IosVoiceProfileSelfTest {
    private const val TAG = "VoiceProfileSelfTest"

    /** Host scores (ai_edge_litert, Android protocol) of the bundled clips, 2026-12-06. Null: not scored (too short). */
    private val HOST_SCORES: Map<String, Map<String, Float?>> = mapOf(
        SpeakerModelSpecs.GPU.id to mapOf(
            "A_q1" to 0.772f, "A_q2" to 0.703f, "A_q3" to 0.780f, "A_noisy" to 0.552f, "A_short" to null,
            "B_q1" to 0.191f, "B_q2" to 0.085f,
        ),
        SpeakerModelSpecs.DEFAULT.id to mapOf(
            "A_q1" to 0.779f, "A_q2" to 0.701f, "A_q3" to 0.790f, "A_noisy" to 0.566f, "A_short" to null,
            "B_q1" to 0.199f, "B_q2" to 0.073f,
        ),
    )

    /** A device score may differ from the host's by this much (Metal FP16 vs CPU fp32: cosine 0.9998). */
    private const val SCORE_TOLERANCE = 0.05f

    /** Runs the test with the WAV clips in [clipsDir]; [completion] gets the report on a background thread. */
    fun run(clipsDir: String, completion: (String) -> Unit) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        scope.launch {
            val report = runCatching { runAll(clipsDir) }.getOrElse { "FAIL voice profile self-test: ${it.message ?: it}" }
            report.lines().forEach { PlatformLogger.i(TAG, it) }
            writeReport(report)
            completion(report)
            scope.cancel()
        }
    }

    private suspend fun runAll(clipsDir: String): String {
        checkNotNull(IosLiteRtModels.runner()) { "the iOS host did not register LiteRtModelBridge" }
        val lines = mutableListOf<String>()
        var ok = true
        for (spec in listOf(SpeakerModelSpecs.GPU, SpeakerModelSpecs.DEFAULT)) {
            val (passed, rows) = runOne(spec, clipsDir)
            ok = ok && passed
            lines += rows
        }
        return (listOf("${if (ok) "PASS" else "FAIL"} voice profile self-test") + lines).joinToString("\n")
    }

    private suspend fun runOne(spec: SpeakerModelSpec, clipsDir: String): Pair<Boolean, List<String>> {
        val rows = mutableListOf<String>()
        var ok = true
        fun row(pass: Boolean, text: String) {
            ok = ok && pass
            rows += "${if (pass) "OK  " else "FAIL"} [${spec.id}] $text"
        }
        // Models: the same pinned Hugging Face files and SHA-256 as Android.
        val installer = IosLiteRtModels.installer
        val files = checkNotNull(IosSpeakerModels.filesOf(spec)) { "${spec.id} is not hosted" }
        files.forEach { installer.install(it) }
        val host = IosSpeakerModels(pinned = spec)
        // A throwaway profile in tmp: the user's own voiceprint and switch stay untouched.
        val root = NSTemporaryDirectory() + "voiceprint-selftest-${spec.id}-${platformCurrentTimeMillis()}"
        val engine = VoiceProfileEngine(VoiceprintStore(IosVoiceprintFiles(root)), host, ::platformCurrentTimeMillis, { PlatformLogger.i(TAG, it) })
        try {
            // Enrollment through the screen's controller, fed with the three clips instead of the microphone.
            val takes = ArrayDeque((1..3).map { RecordedPhrase(readWav("$clipsDir/A_enroll$it.wav"), "selftest") })
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val controller = VoiceEnrollmentController(
                scope = scope, engine = engine, recorder = { takes.removeFirst() },
                languageTag = { "en-US" }, now = ::platformCurrentTimeMillis, setAnswerOnlyMyVoice = {},
            )
            controller.setMicGranted(true)
            repeat(3) { take ->
                controller.recordCurrentPhrase()
                // This take is over: accepted (one more phrase done), rejected (a message), or the profile is saved.
                withTimeout(120_000) {
                    controller.state.first {
                        it.phase == VoiceEnrollmentPhase.DONE ||
                            (it.phase == VoiceEnrollmentPhase.READY && (it.completed.size > take || it.message != null))
                    }
                }
            }
            val state = controller.state.value
            scope.cancel()
            val template = engine.store.loadTemplate(spec.id)
            row(
                state.phase == VoiceEnrollmentPhase.DONE && state.message == VoiceEnrollmentMessage.DONE_READY && template != null,
                "enroll A: ${state.phase} ${state.message} windows=${template?.windows} minLeaveOneOut=${template?.minLeaveOneOut?.let { f(it) }}",
            )
            if (template == null) return ok to rows

            val expected = HOST_SCORES.getValue(spec.id)
            for ((clip, hostScore) in expected) {
                val check = engine.check(readWav("$clipsDir/$clip.wav"), "selftest", spec)
                val score = check.score?.score
                val verdictOk = when (clip) {
                    "A_short" -> check.answer && check.reason == "too_short"
                    "A_noisy" -> check.answer
                    "B_q2" -> !check.answer && check.reason == "not_wearer"
                    // 0.19-0.20 on the host, a hair under blockBelow: blocked or uncertain, never the wearer.
                    "B_q1" -> check.reason == "not_wearer" || check.reason == "uncertain"
                    else -> check.answer && check.reason == "wearer"
                }
                val scoreOk = if (hostScore == null) score == null else score != null && abs(score - hostScore) <= SCORE_TOLERANCE
                row(
                    verdictOk && scoreOk,
                    "$clip answer=${check.answer} reason=${check.reason} score=${score?.let { f(it) }} host=${hostScore?.let { f(it) }} " +
                        "windows=${check.score?.windows} checkMs=${check.score?.elapsedMs}",
                )
            }
        } finally {
            engine.release()
            NSFileManager.defaultManager.removeItemAtPath(root, null)
        }
        return ok to rows
    }

    /** 16 kHz mono PCM16 samples of a RIFF/WAVE file (the "data" chunk). */
    internal fun readWav(path: String): ShortArray {
        val bytes = checkNotNull(NSData.dataWithContentsOfFile(path)) { "missing $path" }.toKotlinBytes()
        fun u32(at: Int) = (bytes[at].toInt() and 0xFF) or ((bytes[at + 1].toInt() and 0xFF) shl 8) or
            ((bytes[at + 2].toInt() and 0xFF) shl 16) or ((bytes[at + 3].toInt() and 0xFF) shl 24)
        check(bytes.size > 12 && bytes.decodeToString(0, 4) == "RIFF" && bytes.decodeToString(8, 12) == "WAVE") { "$path is not a WAV file" }
        var at = 12
        while (at + 8 <= bytes.size) {
            val id = bytes.decodeToString(at, at + 4)
            val size = u32(at + 4)
            if (id == "fmt ") {
                val channels = (bytes[at + 10].toInt() and 0xFF) or ((bytes[at + 11].toInt() and 0xFF) shl 8)
                val rate = u32(at + 12)
                val bits = (bytes[at + 22].toInt() and 0xFF) or ((bytes[at + 23].toInt() and 0xFF) shl 8)
                check(channels == 1 && rate == 16_000 && bits == 16) { "$path: need 16 kHz mono PCM16" }
            }
            if (id == "data") {
                val end = minOf(bytes.size, at + 8 + size)
                return VoiceprintStore.decodePcm(bytes.copyOfRange(at + 8, end))
            }
            at += 8 + size + (size and 1)
        }
        error("$path has no data chunk")
    }

    private fun f(v: Float) = formatFixed(v.toDouble(), 3)

    private fun writeReport(text: String) {
        val documents = NSSearchPathForDirectoriesInDomains(NSDocumentDirectory, NSUserDomainMask, true).first() as String
        @Suppress("CAST_NEVER_SUCCEEDS")
        (text as NSString).writeToFile("$documents/voiceprofile-selftest.txt", true, NSUTF8StringEncoding, null)
    }
}
