package com.fersaiyan.cyanbridge.ai.speaker

import com.fersaiyan.cyanbridge.shared.ui.onboarding.VoiceEnrollmentMessage
import com.fersaiyan.cyanbridge.shared.ui.onboarding.VoiceEnrollmentPhase
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** In-memory [VoiceprintFiles] for tests. */
class MemoryVoiceprintFiles : VoiceprintFiles {
    val files = linkedMapOf<String, ByteArray>()
    override fun read(path: String) = files[path]?.copyOf()
    override fun writeAtomically(path: String, bytes: ByteArray) { files[path] = bytes.copyOf() }
    override fun exists(path: String) = path in files
    override fun delete(path: String) { files.remove(path) }
    override fun rename(from: String, to: String): Boolean {
        val bytes = files.remove(from) ?: return false
        files[to] = bytes
        return true
    }
    override fun list(dir: String): List<String> = files.keys.mapNotNull { key ->
        val rest = if (dir.isEmpty()) key else key.removePrefix("$dir/").takeIf { it != key } ?: return@mapNotNull null
        rest.takeIf { '/' !in it }
    }
    override fun deleteTree(dir: String) {
        files.keys.filter { dir.isEmpty() || it.startsWith("$dir/") }.forEach { files.remove(it) }
    }
}

/** A voice = a tone at its own pitch; the fake model's embedding is the window's energy in 8 pitch bands. */
internal object FakeVoices {
    const val A = 180.0
    const val B = 620.0

    fun speech(pitch: Double, ms: Int, amplitude: Int = 3_000) =
        ShortArray(16 * ms) { (amplitude * sin(2 * PI * pitch * it / 16_000.0)).toInt().toShort() }

    fun silence(ms: Int) = ShortArray(16 * ms)

    private val bands = listOf(120.0, 180.0, 260.0, 340.0, 460.0, 620.0, 800.0, 1_000.0)

    fun embed(window: FloatArray): FloatArray = FloatArray(bands.size) { b ->
        var re = 0.0
        var im = 0.0
        for (i in window.indices step 4) {
            val phase = 2 * PI * bands[b] * i / 16_000.0
            re += window[i] * cos(phase)
            im += window[i] * sin(phase)
        }
        sqrt(re * re + im * im).toFloat()
    }
}

internal class FakeModelHost(var active: SpeakerModelSpec = SpeakerModelSpecs.DEFAULT) : SpeakerModelHost {
    val installed = mutableSetOf(SpeakerModelSpecs.DEFAULT.id, SpeakerModelSpecs.GPU.id)
    val broken = mutableListOf<String>()
    var failOpen: String? = null
    var opens = 0

    override fun activeSpec() = active
    override fun isInstalled(spec: SpeakerModelSpec) = spec.id in installed
    override fun open(spec: SpeakerModelSpec): SpeakerWindowModel? {
        if (spec.id !in installed) return null
        if (failOpen == spec.id) error("no Metal")
        opens++
        return object : SpeakerWindowModel {
            override val spec = spec
            override fun embed(window: FloatArray) = FakeVoices.embed(window)
            override fun close() = Unit
        }
    }
    override fun onAcceleratedModelFailed(spec: SpeakerModelSpec, error: Throwable) {
        broken += spec.id
        active = SpeakerModelSpecs.DEFAULT
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class VoiceProfileEngineTest {
    private fun TestScope.engine(host: FakeModelHost, files: MemoryVoiceprintFiles = MemoryVoiceprintFiles()) =
        VoiceProfileEngine(VoiceprintStore(files), host, now = { 1_000L }, worker = UnconfinedTestDispatcher(testScheduler))

    private fun enroll(store: VoiceprintStore, pitch: Double = FakeVoices.A) {
        repeat(3) { store.savePendingPhrase(it, FakeVoices.silence(300) + FakeVoices.speech(pitch, 2_600) + FakeVoices.silence(300)) }
        store.complete(EnrollmentInfo("en-US", "phone_mic", 3, 1L, 2L))
    }

    @Test fun wearerPassesOtherVoiceIsBlockedAndOnlyNumbersAreLogged() = runTest {
        val host = FakeModelHost()
        val files = MemoryVoiceprintFiles()
        val engine = engine(host, files)
        enroll(engine.store)

        val wearer = engine.check(FakeVoices.speech(FakeVoices.A, 2_000), "voice")
        assertTrue(wearer.answer)
        assertEquals("wearer", wearer.reason)
        val other = engine.check(FakeVoices.speech(FakeVoices.B, 2_000), "voice")
        assertFalse(other.answer)
        assertEquals("not_wearer", other.reason)
        assertNotNull(other.score).let { assertEquals(SpeakerModelSpecs.DEFAULT.id, it.modelId) }

        // One template per model id, built once; two observation rows (numbers only).
        assertNotNull(engine.store.loadTemplate(SpeakerModelSpecs.DEFAULT.id))
        assertEquals(1, host.opens)
        val log = files.files.getValue(VoiceprintStore.OBSERVATIONS).decodeToString().trim().lines()
        assertEquals(VoiceprintStore.OBSERVATION_HEADER, log.first())
        assertEquals(listOf("wearer", "not_wearer"), log.drop(1).map { it.substringAfterLast(',') })
    }

    @Test fun failsOpenLikeAndroid() = runTest {
        val host = FakeModelHost()
        val engine = engine(host)
        // Not enrolled.
        assertEquals(SpeakerCheck(true, "not_enrolled"), engine.check(FakeVoices.speech(FakeVoices.B, 2_000), "voice"))
        enroll(engine.store)
        // Too little voiced speech, and too short to score.
        assertEquals("too_short", engine.check(FakeVoices.speech(FakeVoices.B, 400), "voice").reason)
        assertEquals("too_short", engine.check(FakeVoices.speech(FakeVoices.B, 700), "voice").reason)
        // No model installed: nothing to fall back to.
        host.installed.clear()
        val missing = engine.check(FakeVoices.speech(FakeVoices.B, 2_000), "voice")
        assertEquals(SpeakerCheck(true, "model_missing"), missing)
    }

    @Test fun aGpuModelThatFailsToLoadFallsBackToTheCpuModelInTheSameCheck() = runTest {
        val host = FakeModelHost(active = SpeakerModelSpecs.GPU).apply { failOpen = SpeakerModelSpecs.GPU.id }
        val engine = engine(host)
        enroll(engine.store)
        val check = engine.check(FakeVoices.speech(FakeVoices.B, 2_000), "image")
        assertEquals(listOf(SpeakerModelSpecs.GPU.id), host.broken)
        assertFalse(check.answer)
        assertEquals(SpeakerModelSpecs.DEFAULT.id, check.score?.modelId)
    }

    @Test fun templateMatchesTheSharedMath() = runTest {
        val engine = engine(FakeModelHost())
        val phrases = List(3) { FakeVoices.speech(FakeVoices.A, 2_600 + 400 * it) }
        val perPhrase = assertNotNull(engine.embedPhrases(phrases, SpeakerModelSpecs.DEFAULT))
        val template = assertNotNull(VoiceProfileEngine.buildTemplate(SpeakerModelSpecs.DEFAULT, perPhrase, 5L))
        assertContentEquals(SpeakerMath.template(perPhrase.flatten()), template.vector)
        assertEquals(SpeakerMath.leaveOneOutScores(perPhrase).min(), template.minLeaveOneOut)
        assertEquals(perPhrase.sumOf { it.size }, template.windows)
        assertNull(VoiceProfileEngine.buildTemplate(SpeakerModelSpecs.DEFAULT, listOf(emptyList()), 5L))
    }

    @Test fun enrollmentCommitsOnlyAfterThreeGoodConsistentPhrases() = runTest {
        val host = FakeModelHost()
        val engine = engine(host)
        val takes = ArrayDeque(
            listOf(
                RecordedPhrase(FakeVoices.speech(FakeVoices.A, 600), "phone_mic"), // too short
                RecordedPhrase(FakeVoices.speech(FakeVoices.A, 2_600), "phone_mic"),
                RecordedPhrase(FakeVoices.speech(FakeVoices.A, 2_600), "phone_mic"),
                RecordedPhrase(FakeVoices.speech(FakeVoices.B, 2_600), "phone_mic"), // someone else: inconsistent
                RecordedPhrase(FakeVoices.speech(FakeVoices.A, 2_600), "phone_mic"),
            ),
        )
        var filterOn = false
        val controller = VoiceEnrollmentController(
            scope = this, engine = engine, recorder = { takes.removeFirst() },
            languageTag = { "pt-BR" }, now = { 42L }, setAnswerOnlyMyVoice = { filterOn = it },
        )
        controller.recordCurrentPhrase()
        advanceUntilIdle()
        assertEquals(VoiceEnrollmentPhase.READY, controller.state.value.phase) // needs the microphone first
        controller.setMicGranted(true)
        fun take() { controller.recordCurrentPhrase(); advanceUntilIdle() }

        take()
        assertEquals(VoiceEnrollmentMessage.TOO_SHORT, controller.state.value.message)
        assertTrue(controller.state.value.consentGiven)
        take(); take(); take()
        controller.state.value.let {
            assertEquals(VoiceEnrollmentMessage.INCONSISTENT, it.message)
            assertEquals(2, it.currentIndex)
            assertEquals(setOf(0, 1), it.completed)
        }
        assertFalse(engine.isEnrolled())
        take()
        controller.state.value.let {
            assertEquals(VoiceEnrollmentPhase.DONE, it.phase)
            assertEquals(VoiceEnrollmentMessage.DONE_READY, it.message)
        }
        assertTrue(filterOn)
        val info = assertNotNull(engine.store.info())
        assertEquals("pt-BR", info.languageTag)
        assertEquals(42L, info.consentAtMs)
        assertNotNull(engine.store.loadTemplate(SpeakerModelSpecs.DEFAULT.id))
    }

    @Test fun enrollmentWithoutTheModelIsSavedAndAnAbandonedOneKeepsTheOldProfile() = runTest {
        val host = FakeModelHost().apply { installed.clear() }
        val engine = engine(host)
        enroll(engine.store, FakeVoices.B)
        val old = engine.store.loadPhrase(0)

        val abandoned = VoiceEnrollmentController(this, engine, { RecordedPhrase(FakeVoices.speech(FakeVoices.A, 2_600), "x") }, { "en" }, { 1L }, {})
        abandoned.setMicGranted(true)
        abandoned.recordCurrentPhrase()
        advanceUntilIdle()
        abandoned.dispose()
        assertContentEquals(old, engine.store.loadPhrase(0))
        assertNull(engine.store.loadPendingPhrase(0))

        val pending = VoiceEnrollmentController(this, engine, { RecordedPhrase(FakeVoices.speech(FakeVoices.A, 2_600), "x") }, { "en" }, { 1L }, {})
        pending.setMicGranted(true)
        repeat(3) { pending.recordCurrentPhrase(); advanceUntilIdle() }
        assertEquals(VoiceEnrollmentMessage.DONE_MODEL_PENDING, pending.state.value.message)
        assertNull(engine.store.loadTemplate(SpeakerModelSpecs.DEFAULT.id))
        // The model arrives later: the template is built from the stored phrases.
        host.installed += SpeakerModelSpecs.DEFAULT.id
        assertTrue(engine.check(FakeVoices.speech(FakeVoices.A, 2_000), "voice").answer)
        assertFalse(engine.check(FakeVoices.speech(FakeVoices.B, 2_000), "voice").answer)
    }

    @Test fun enrollmentRecordsOnlyWithTheGlassesAndAsksToConnectThem() = runTest {
        val engine = engine(FakeModelHost())
        var glassesConnected = false
        val phasesWhileRecording = mutableListOf<VoiceEnrollmentPhase>()
        lateinit var controller: VoiceEnrollmentController
        val recorder = object : VoiceEnrollmentRecorderPort {
            override suspend fun record(onLevel: (Float) -> Unit): RecordedPhrase {
                // The recorders refuse the phone's microphone.
                if (!glassesConnected) throw GlassesMicrophoneRequiredException()
                phasesWhileRecording += controller.state.value.phase
                onLevel(0.2f)
                phasesWhileRecording += controller.state.value.phase
                return RecordedPhrase(FakeVoices.speech(FakeVoices.A, 2_600), "bluetooth_hfp")
            }

            override fun microphone() = if (glassesConnected) EnrollmentMicrophone.GLASSES else EnrollmentMicrophone.PHONE
        }
        controller = VoiceEnrollmentController(this, engine, recorder, { "en" }, { 1L }, {})
        assertEquals(EnrollmentMicrophone.PHONE, controller.state.value.microphone)
        controller.setMicGranted(true)

        // No glasses: nothing is recorded, the dialog asks to connect them; closing it keeps the phrase to do.
        controller.recordCurrentPhrase()
        advanceUntilIdle()
        controller.state.value.let {
            assertTrue(it.glassesNeeded)
            assertEquals(VoiceEnrollmentPhase.READY, it.phase)
            assertNull(it.message)
            assertTrue(it.completed.isEmpty())
        }
        assertNull(engine.store.loadPendingPhrase(0))
        controller.dismissGlassesNeeded()
        assertFalse(controller.state.value.glassesNeeded)

        // Connected: "Try again" records; the screen says "Connecting" until the glasses' microphone delivers audio.
        controller.recordCurrentPhrase()
        advanceUntilIdle()
        assertTrue(controller.state.value.glassesNeeded)
        glassesConnected = true
        controller.recordCurrentPhrase()
        advanceUntilIdle()
        assertEquals(listOf(VoiceEnrollmentPhase.CONNECTING, VoiceEnrollmentPhase.LISTENING), phasesWhileRecording)
        controller.state.value.let {
            assertFalse(it.glassesNeeded)
            assertEquals(EnrollmentMicrophone.GLASSES, it.microphone)
            assertEquals(setOf(0), it.completed)
        }
        assertNotNull(engine.store.loadPendingPhrase(0))
        assertEquals(EnrollmentMicrophone.GLASSES, EnrollmentMicrophone.of("bluetooth_sco"))
        assertEquals(EnrollmentMicrophone.GLASSES, EnrollmentMicrophone.of("glasses_sdk"))
        assertEquals(EnrollmentMicrophone.PHONE, EnrollmentMicrophone.of("phone_mic"))
        assertNull(EnrollmentMicrophone.of("wired_headset"))
    }
}
