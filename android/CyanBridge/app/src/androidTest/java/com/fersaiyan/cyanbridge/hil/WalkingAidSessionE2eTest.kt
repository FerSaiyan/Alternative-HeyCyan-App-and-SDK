package com.fersaiyan.cyanbridge.hil

import android.content.ComponentName
import android.content.Context
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.fersaiyan.cyanbridge.MainActivity
import com.fersaiyan.cyanbridge.agent.LocalAgentPrefs
import com.fersaiyan.cyanbridge.ai.image.GlassesQuestionTestHooks
import com.fersaiyan.cyanbridge.ai.questions.GlassesQuestions
import com.fersaiyan.cyanbridge.ai.router.QuestionRoutingPrefs
import com.fersaiyan.cyanbridge.ai.speaker.EnrollmentInfo
import com.fersaiyan.cyanbridge.ai.speaker.SpeakerModelStore
import com.fersaiyan.cyanbridge.ai.speaker.SpeakerModels
import com.fersaiyan.cyanbridge.ai.speaker.TemplateResult
import com.fersaiyan.cyanbridge.ai.speaker.VoiceProfile
import com.fersaiyan.cyanbridge.audio.AudioSessionCoordinator
import com.fersaiyan.cyanbridge.bridge.notifications.NotificationForwarderService
import com.fersaiyan.cyanbridge.devices.DeviceProfileStore
import com.fersaiyan.cyanbridge.plugins.walkingaid.WalkingAidMode
import com.fersaiyan.cyanbridge.plugins.walkingaid.WalkingAidModelInstaller
import com.fersaiyan.cyanbridge.plugins.walkingaid.WalkingAidPreferences
import com.fersaiyan.cyanbridge.plugins.walkingaid.WalkingAidService
import com.fersaiyan.cyanbridge.plugins.walkingaid.WalkingAidTestHooks
import com.fersaiyan.cyanbridge.plugins.walkingaid.WalkingAidVideoMode
import com.fersaiyan.cyanbridge.plugins.walkingaid.ocr.OcrModelStore
import com.fersaiyan.cyanbridge.plugins.walkingaid.ocr.RideNotificationPlate
import com.fersaiyan.cyanbridge.shared.devices.DeviceClass
import com.fersaiyan.cyanbridge.shared.devices.DeviceProfile
import com.fersaiyan.cyanbridge.shared.glasses.AiWakeWordRoute
import com.fersaiyan.cyanbridge.shared.glasses.GlassesAssistantMode
import com.fersaiyan.cyanbridge.shared.prefs.AssistantPrefs
import com.fersaiyan.cyanbridge.shared.prefs.set
import com.fersaiyan.cyanbridge.shared.settings.AgentProviderType
import com.fersaiyan.cyanbridge.shared.settings.QuestionRoutingMode
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CopyOnWriteArrayList

/**
 * A whole Walking Aid session on the emulator with a recorded glasses clip in place of the live stream
 * ([WalkingAidTestHooks.videoPath]: only the transport is replaced; LibVLC frame output, the detector (the YOLOX
 * walking detector, or YOLO11n), tracking, Explore narration, PP-OCR, speech, the voice filter and
 * the Pro relay are the production ones).
 *
 * Session "bus" (Explore mode, session_bus.mp4, 60 s): nothing is asked at the start; the clip turns the head right over
 * a street and back, then shows a 545 TRABALHADOR bus and a 216 CABRAL bus approaching (both with plates and fleet
 * numbers on the front), and both signs are read. Mid-session another voice asks a question (blocked, no AI request) and
 * the wearer asks "What is in front of me right now?" (answered by the Pro relay from Walking Aid's own newest frame,
 * while Walking Aid holds its narration).
 *
 * Session "ride" (session_ride.mp4, 52 s): an Uber-style notification ("Renault Duster prata • AYO9034") arrives while
 * Walking Aid runs and is announced. A black car with another plate approaches (no match), then the silver Duster
 * (match, named by model and colour).
 * The access popup itself is covered by WalkingAidRideAccessTest.
 *
 * Arguments: wa_e2e_dir (device dir with both clips and their .json timelines, staged by
 * tools/hil/run_walking_aid_e2e.sh); optional vf_model (speaker model file; downloaded from its pinned public
 * Hugging Face file otherwise) and wa_results (external files subdir).
 * Needs a linked Pro account (ProAccountSetupHilTest#linkApiToken) and network for the reader models. Every event is
 * written to <external files>/<wa_results>/<session>.jsonl for the runner's pace report.
 */
@RunWith(AndroidJUnit4::class)
class WalkingAidSessionE2eTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val args = InstrumentationRegistry.getArguments()
    private val context: Context = instrumentation.targetContext
    private lateinit var dir: File
    private lateinit var saved: Map<String, Map<String, *>>
    private var scenario: ActivityScenario<MainActivity>? = null
    private var listenerWasAllowed = false
    private var detector: String? = null
    private val listener get() = ComponentName(context, NotificationForwarderService::class.java).flattenToString()

    private data class Event(val t: Long, val source: String, val name: String, val detail: String)

    private class Session(val name: String, val startedAt: Long) {
        val events = CopyOnWriteArrayList<Event>()
        fun add(source: String, name: String, detail: String) =
            events.add(Event(SystemClock.elapsedRealtime() - startedAt, source, name, detail))
        fun of(source: String, name: String) = events.filter { it.source == source && it.name == name }
        fun spoken(vararg kinds: String) = of("wa", "speak").filter { e -> kinds.isEmpty() || kinds.any { "kind=$it " in e.detail } }
        val firstFrameT: Long get() = of("wa", "frame").firstOrNull()?.t ?: 0L
    }

    @Before
    fun setUp() {
        dir = File(args.getString("wa_e2e_dir").orEmpty())
        assumeTrue("pass -e wa_e2e_dir (tools/hil/run_walking_aid_e2e.sh)", File(dir, "session_bus.mp4").isFile)
        saved = PREFS.associateWith { name -> context.getSharedPreferences(name, Context.MODE_PRIVATE).all.toMap() }
        shell("pm grant ${context.packageName} android.permission.RECORD_AUDIO")
        shell("pm grant ${context.packageName} android.permission.POST_NOTIFICATIONS")
        // Without it the session would use photos.
        shell("pm grant ${context.packageName} android.permission.NEARBY_WIFI_DEVICES")
        listenerWasAllowed = NotificationForwarderService.isListenerBound(context)
        context.getSharedPreferences("cyanbridge_prefs", Context.MODE_PRIVATE).edit()
            .putBoolean("onboarding_completed", true)
            .putBoolean("battery_opt_guide_suppress", true)
            .commit()

        // Glasses: EyeVue continuous video (the clip replaces its stream); answers from the linked Pro account.
        DeviceProfileStore.saveLastSelected(context, DeviceProfile("02:00:00:00:00:01", "EyeVue E2E", DeviceClass.EYEVUE, DeviceClass.EYEVUE, true))
        LocalAgentPrefs.setGlassesAssistantMode(context, GlassesAssistantMode.CUSTOM_AI_PROVIDER)
        LocalAgentPrefs.setProviderType(context, AgentProviderType.PRO_SUBSCRIPTION)
        // The link step runs in another process whose async prefs writes may not land: verify here, and keep
        // questions on the Non-live model (Live would open its own glasses stream next to Walking Aid's).
        val verified = com.fersaiyan.cyanbridge.agent.ProSubscriptionVerifier.verifyNow(context)
        assumeTrue("no active Pro account (run ProAccountSetupHilTest#linkApiToken): ${verified.message}", verified.active)
        assertTrue("Pro not active locally after verification", com.fersaiyan.cyanbridge.agent.ProSubscriptionPrefs.isActiveLocally(context))
        QuestionRoutingPrefs.setMode(context, QuestionRoutingMode.CLASSIC)
        AssistantPrefs.WakeWord.route[context] = AiWakeWordRoute.IMAGE_QUESTION
        WalkingAidPreferences.setVideoMode(context, WalkingAidVideoMode.EYEVUE_VIDEO)
        WalkingAidPreferences.setMode(context, WalkingAidMode.EXPLORE)
        WalkingAidPreferences.setYoloModelType(context, WalkingAidPreferences.MODEL_TYPE_YOLO11)
        WalkingAidPreferences.setSpeechRate(context, 1.0f)
        WalkingAidPreferences.setAnnouncementPauseMs(context, 1_000L)
        WalkingAidPreferences.setImageDescriptionSource(context, "local")
        context.getSharedPreferences("walking_aid_prefs", Context.MODE_PRIVATE).edit()
            .putBoolean("tts_enabled", true).putBoolean("sign_reader_enabled", true).putBoolean("enabled", false).commit()
        // The runner stages the YOLOX walking detector (default) or YOLO11n (WALKING_AID_E2E_DETECTOR=yolo11n).
        detector = WalkingAidModelInstaller.activeDetector(context)?.id
        assumeTrue("no Walking Aid detector installed (the runner stages it)", detector != null)
        OcrModelStore.skipNpu = true
        if (!OcrModelStore.isInstalled(context)) OcrModelStore.install(context)
        assertTrue("reader models did not install", OcrModelStore.isInstalled(context))

        // "Answer only my voice": the wearer (Piper lessac) enrolls; Piper faber is another person.
        val model = File(args.getString("vf_model").orEmpty())
        if (model.isFile) {
            SpeakerModelStore.stagedFile(context, SpeakerModels.DEFAULT)!!.also { it.parentFile?.mkdirs(); model.copyTo(it, overwrite = true) }
        } else if (!SpeakerModelStore.isInstalled(context, SpeakerModels.DEFAULT)) {
            runBlocking { SpeakerModelStore.download(context, SpeakerModels.DEFAULT) } // public, pinned HF file
        }
        VoiceProfile.delete(context)
        val store = VoiceProfile.store(context)
        ENROLL.forEachIndexed { i, name -> store.savePendingPhrase(i, wavPcm(fixture(name))) }
        store.complete(EnrollmentInfo("en-US", "test", ENROLL.size, consentAtMs = 1L, completedAtMs = 1L))
        VoiceProfile.setAnswerOnlyMyVoice(context, true)
        assertTrue(runBlocking { VoiceProfile.ensureTemplate(context, SpeakerModels.DEFAULT) } is TemplateResult.Ready)

        scenario = ActivityScenario.launch(MainActivity::class.java)
        SystemClock.sleep(3_000)
    }

    @After
    fun tearDown() {
        WalkingAidService.stop(context)
        WalkingAidTestHooks.reset()
        GlassesQuestionTestHooks.reset()
        RideNotificationPlate.clear()
        shell("cmd notification cancel_all")
        if (!listenerWasAllowed) shell("cmd notification disallow_listener $listener")
        scenario?.close()
        VoiceProfile.delete(context)
        OcrModelStore.skipNpu = false
        if (::saved.isInitialized) saved.forEach { (name, values) -> restore(name, values) }
    }

    @Test
    fun busSession_exploreDeltaPaceSignNotPlateAndMidSessionQuestions() {
        val session = runSession("bus", "session_bus.mp4") { s ->
            assertNotNull("no video frame was analyzed", s.await("wa", "frame", 60_000))
            // Mid-session: another person speaks, then the wearer asks about the scene.
            SystemClock.sleep(4_000)
            ask(s, "stranger", fixture("ptbr_read_sign__piper-faber.wav"))
            ask(s, "wearer", fixture("en_whats_ahead__piper-lessac.wav"))
        }
        val report = StringBuilder()

        // --- Explore: the delta, at a natural pace ---------------------------------------------------------------
        val explore = session.spoken("explore")
        // The street pan (clip 0-24 s: two people, then cars, then back): each described once, not again after the
        // head turn or on turning back. The bus photos later have people of their own.
        val street = explore.filter { it.t < session.firstFrameT + 23_000 }
        val people = street.count { Regex("(?i)\\b(person|people)\\b").containsMatchIn(it.detail) }
        val cars = street.count { Regex("(?i)\\bcars?\\b").containsMatchIn(it.detail) }
        // Turning back (clip 16-24 s) shows only what was already described: no people or cars phrase that does not
        // say more of them than already said (a first mention of the second person is news, "person ahead" again is not).
        fun countOf(e: Event) = Regex("text=(\\d+) ").find(e.detail)?.groupValues?.get(1)?.toInt() ?: 1
        fun kindOf(e: Event) = when {
            Regex("(?i)\\b(person|people)\\b").containsMatchIn(e.detail) -> "person"
            Regex("(?i)\\bcars?\\b").containsMatchIn(e.detail) -> "car"
            else -> null
        }
        val back = street.filter { it.t >= session.firstFrameT + 16_500 && kindOf(it) != null }
            .filter { e -> countOf(e) <= street.filter { it.t < e.t && kindOf(it) == kindOf(e) }.maxOfOrNull(::countOf).let { it ?: 0 } }
        report.appendLine("explore utterances=${explore.size}; street pan: people=$people cars=$cars; repeated on turning back=${back.map { it.detail.substringAfter("text=") }}")
        assertTrue("turning back repeated: ${back.map { it.detail.substringAfter("text=") }}", back.isEmpty())
        assertTrue("nothing was described", explore.isNotEmpty())
        assertTrue("the two people were described $people times (head turn repeated them)", people <= 2)
        assertTrue("worn accessories were narrated", explore.none { Regex("(?i)\\btie\\b").containsMatchIn(it.detail) })
        assertTrue("the same description was repeated: ${repeats(explore)}", repeats(explore).isEmpty())
        val gaps = pauses(session, explore)
        report.appendLine("explore pauses ms=$gaps")
        assertTrue("utterances overlapped or followed without a pause: $gaps", gaps.all { it >= 700 })
        val perMinute = explore.size * 60_000.0 / (session.events.last().t - session.firstFrameT).coerceAtLeast(1)
        report.appendLine("explore per minute=${"%.1f".format(perMinute)}")
        assertTrue("narration too dense: ${"%.1f".format(perMinute)} per minute", perMinute <= 24)

        // --- Bus: the destination sign, never a plate or fleet number ---------------------------------------------
        val reader = session.spoken("reader")
        val signs = session.of("wa", "reader_read").mapNotNull { Regex("sign=(.*)$").find(it.detail)?.groupValues?.get(1) }
        report.appendLine("reader said=${reader.map { it.detail.substringAfter("text=") }} signs=$signs")
        for ((name, inViewMs) in listOf("trabalhador" to 24_000L, "cabral" to 38_000L)) {
            val said = reader.filter { name in it.detail.lowercase() }
            assertTrue("the sign $name was said ${said.size} times", said.size == 1)
            assertTrue("$name announced before its bus was in view", said.single().t >= session.firstFrameT + inViewMs)
        }
        assertTrue("something else was said as a bus sign", reader.size == 2)
        val spokenText = session.spoken().joinToString(" ") { it.detail.substringAfter("text=") }
        assertFalse("a plate was spoken: $spokenText", Regex("(?i)\\b[A-Z]{3}[ -]?[0-9][A-Z0-9][0-9]{2}\\b").containsMatchIn(spokenText))
        assertFalse("a fleet number was spoken: $spokenText", Regex("(?i)\\b(PI ?006|CA ?001)\\b").containsMatchIn(spokenText))
        assertTrue("a sign read contained a plate: $signs", signs.none { Regex("[A-Z]{3}[0-9][A-Z0-9][0-9]{2}").containsMatchIn(it.replace(" ", "")) })

        // --- Questions: voice filter, answer from Walking Aid's frame, no talking over each other -------------------
        val stranger = session.of("test", "question").first { "who=stranger" in it.detail }
        val wearer = session.of("test", "question").first { "who=wearer" in it.detail }
        report.appendLine("questions: ${stranger.detail} | ${wearer.detail}")
        assertTrue("another voice was not blocked: ${stranger.detail}", "blocked=true" in stranger.detail)
        assertTrue("another voice reached the AI: ${stranger.detail}", "provider=false" in stranger.detail)
        assertTrue("the wearer's question was not answered: ${wearer.detail}", "blocked=false" in wearer.detail && "reply=true" in wearer.detail)
        val context = session.of("q", "turn_context").lastOrNull()?.detail.orEmpty()
        report.appendLine("model context=$context")
        assertTrue("the session did not reach the model: '$context'", "Walking Aid running" in context)
        val overlaps = speechDuringAssistant(session)
        report.appendLine("walking aid speech while the assistant was busy=${overlaps.map { it.detail }}")
        assertTrue("Walking Aid talked over the assistant: $overlaps", overlaps.isEmpty())
        println("WA_E2E report bus\n$report")
    }

    /**
     * Fast narration (two groups per sentence, short pauses) on the bus clip's street pan. No sign reader and no
     * mid-session questions: pacing only, no Pro quota. A sentence cut off after its first group keeps that group
     * heard, so the listener never gets the same kind again moments later with a fresh count.
     */
    @Test
    fun busExplore_fastNarration_pairsWithoutRepeats() {
        context.getSharedPreferences("walking_aid_prefs", Context.MODE_PRIVATE).edit()
            .putBoolean("fast_narration", true).putBoolean("sign_reader_enabled", false).commit()
        val session = runSession("bus_fast", "session_bus.mp4") { }
        val explore = session.spoken("explore")
        val phrases = phrases(explore)
        val street = phrases.filter { it.t < session.firstFrameT + 23_000 }
        val report = StringBuilder()
        report.appendLine("explore=${explore.map { it.detail.substringAfter("text=") }}")
        assertTrue("nothing was described", explore.isNotEmpty())
        assertTrue("no two-group sentence was spoken", explore.any { e -> phrases(listOf(e)).size >= 2 })
        assertTrue("the same description was repeated: ${repeats(explore)}", repeats(explore).isEmpty())
        // The same kind again within 5 s, in a later sentence, without more of it than just said: heard as a repeat.
        val nearRepeats = street.filterIndexed { i, p ->
            p.kind != null && street.take(i).any { q -> q.kind == p.kind && q.t != p.t && p.t - q.t < 5_000 && p.count <= q.count }
        }
        assertTrue("near-repeats: ${nearRepeats.map { it.text }}", nearRepeats.isEmpty())
        val back = street.filter { p -> p.t >= session.firstFrameT + 16_500 && p.kind != null &&
            p.count <= (street.filter { it.t < p.t && it.kind == p.kind }.maxOfOrNull { it.count } ?: 0) }
        assertTrue("turning back repeated: ${back.map { it.text }}", back.isEmpty())
        val gaps = pauses(session, explore)
        report.appendLine("pauses ms=$gaps")
        assertTrue("utterances overlapped: $gaps", gaps.all { it >= 250 })
        println("WA_E2E report bus_fast\n$report")
    }

    /**
     * Walking mode (the default): the scene is described and bus signs are read next to the hazard warnings,
     * per direction ("2 cars on your right", never a running total "around you"), without exact repeats, and never
     * within moments of a warning. Warnings are news only: the same words are not warned again moments later (re-found
     * boxes, "Bus ahead." / "bus approaching" ping-pong), and on the bus clip the head turn over parked cars and the bus
     * pulling in are described, not warned (before 2026-12-11: 21 warnings and 1 description in this minute).
     */
    @Test
    fun busWalking_describeNarratesBesideWarnings() {
        WalkingAidPreferences.setMode(context, WalkingAidMode.WALKING)
        context.getSharedPreferences("walking_aid_prefs", Context.MODE_PRIVATE).edit()
            .putBoolean("safety_disclaimer_enabled", false).commit()
        // -e wa_walking_clip <name>.mp4 (staged next to the bus clip, with its .json) runs the same session on another
        // street clip (tools/hil/run_walking_aid_e2e.sh: WALKING_AID_E2E_WALKING_CLIPS).
        val clip = args.getString("wa_walking_clip") ?: "session_bus.mp4"
        val name = if (clip == "session_bus.mp4") "bus_walking" else "walking_" + clip.removeSuffix(".mp4")
        val session = runSession(name, clip) { }
        val explore = session.spoken("explore")
        val warnings = session.spoken("warning")
        val report = StringBuilder()
        report.appendLine("explore=${explore.map { it.detail.substringAfter("text=") }}")
        report.appendLine("warnings=${warnings.map { it.detail.substringAfter("text=") }}")
        assertTrue("Walking mode did not describe the surroundings", explore.isNotEmpty())
        val totals = explore.filter { "around you" in it.detail }
        assertTrue("running totals were spoken: ${totals.map { it.detail }}", totals.isEmpty())
        assertTrue("the same description was repeated: ${repeats(explore)}", repeats(explore).isEmpty())
        val crowding = explore.filter { e -> warnings.any { w -> e.t > w.t && e.t - w.t < 2_500 } }
        assertTrue("narration crowded a warning: ${crowding.map { it.detail }}", crowding.isEmpty())
        fun text(e: Event) = e.detail.substringAfter("text=")
        val repeated = warnings.filterIndexed { i, w -> warnings.take(i).any { text(it) == text(w) && w.t - it.t < 8_000 } }
        assertTrue("a warning was repeated: ${repeated.map { "${text(it)} @${(it.t - session.firstFrameT) / 1000}s" }}", repeated.isEmpty())
        if (clip == "session_bus.mp4") {
            assertTrue("warnings outnumber descriptions: $report", warnings.size <= explore.size)
            val signs = session.spoken("reader")
            report.appendLine("reader=${signs.map { it.detail.substringAfter("text=") }}")
            assertTrue("bus signs were not read in Walking mode: $report", signs.any { "cabral" in it.detail.lowercase() })
            // A warning is heard to its end: a sign waits for it (or is said again after it).
            val overWarning = signs.filter { r -> warnings.any { w -> r.t > w.t && r.t - w.t < 2_500 } }
            assertTrue("a sign was said over a warning: ${overWarning.map(::text)}", overWarning.isEmpty())
            val turn = warnings.filter { it.t - session.firstFrameT in 5_000..21_000 && "approaching" in it.detail }
            assertTrue("parked cars passing during the head turn were warned as approaching: ${turn.map(::text)}", turn.isEmpty())
        }
        println("WA_E2E report $name\n$report")
    }

    private data class Phrase(val t: Long, val text: String, val kind: String?, val count: Int)

    /** Each sentence of each utterance ("Person ahead. Car on your right." is two), with its kind and count. */
    private fun phrases(spoken: List<Event>): List<Phrase> = spoken.flatMap { e ->
        e.detail.substringAfter("text=").split(Regex("(?<=\\.)\\s+")).filter { it.isNotBlank() }.map { text ->
            val kind = when {
                Regex("(?i)\\b(person|people)\\b").containsMatchIn(text) -> "person"
                Regex("(?i)\\bcars?\\b").containsMatchIn(text) -> "car"
                Regex("(?i)\\b(bus|buses)\\b").containsMatchIn(text) -> "bus"
                else -> null
            }
            Phrase(e.t, text, kind, Regex("^(\\d+) ").find(text.trim())?.groupValues?.get(1)?.toInt() ?: 1)
        }
    }

    @Test
    fun rideSession_notificationDuringTheSessionFindsTheCar() {
        WalkingAidTestHooks.extraRidePackages = setOf("com.android.shell")
        shell("cmd notification allow_listener $listener")
        SystemClock.sleep(2_000)
        val session = runSession("ride", "session_ride.mp4") { s ->
            assertNotNull("no video frame was analyzed", s.await("wa", "frame", 60_000))
            SystemClock.sleep(3_000)
            shellScript("cmd notification post -S bigtext -t 'Seu motorista está chegando' ride-e2e 'Ricardo • Renault Duster prata • AYO9034'")
            assertNotNull("the ride notification was not seen", s.await("wa", "ride", 30_000))
        }
        val report = StringBuilder()
        val ride = session.of("wa", "ride").lastOrNull()
        report.appendLine("ride notification=${ride?.detail}")
        assertTrue("ride notification not parsed: ${ride?.detail}", ride != null && "plate=AYO9034" in ride.detail && "Duster" in ride.detail)
        val explore = session.spoken("explore")
        report.appendLine("explore=${explore.map { it.detail.substringAfter("text=") }}")
        assertTrue("the same description was repeated: ${repeats(explore)}", repeats(explore).isEmpty())
        val reader = session.spoken("reader")
        val plates = session.of("wa", "reader_read").mapNotNull { Regex("plate=(\\S+)").find(it.detail)?.groupValues?.get(1) }
        report.appendLine("reader said=${reader.map { it.detail.substringAfter("text=") }} plates=$plates")
        // The ride is told when its notification arrives, and again when its car is in view.
        val told = reader.filter { "Duster" in it.detail && "A Y O 9 0 3 4" in it.detail }
        assertTrue("the ride was not announced from its notification: $report", told.isNotEmpty() && told.first().t < session.firstFrameT + 20_000)
        val match = told.drop(1).firstOrNull()
        assertNotNull("the ride (silver Duster AYO9034) was not announced", match)
        assertTrue("ride announced before the Duster was in view", match!!.t >= session.firstFrameT + 32_000)
        println("WA_E2E report ride\n$report")
    }

    /**
     * The video freezes for ten seconds: the wearer hears that nothing can be warned about, once, and hears when the
     * picture is back.
     */
    @Test
    fun cameraLost_isSaidOnceAndWhenItIsBack() {
        val session = runSession("camera_lost", "session_bus.mp4") { s ->
            assertNotNull("no video frame was analyzed", s.await("wa", "frame", 60_000))
            SystemClock.sleep(3_000)
            WalkingAidTestHooks.dropFrames = true
            SystemClock.sleep(10_000)
            WalkingAidTestHooks.dropFrames = false
            SystemClock.sleep(4_000)
        }
        val camera = session.of("wa", "camera").map { it.detail }
        assertTrue("camera events: $camera", camera == listOf("lost", "back"))
        val said = session.spoken("system").map { it.detail.substringAfter("text=") }
        assertTrue("the wearer was not told: $said", said.size == 2 && "can't see" in said[0] && "again" in said[1])
        println("WA_E2E report camera_lost\n$said")
    }

    // --- Session plumbing -------------------------------------------------------------------------------------------

    private fun runSession(name: String, clip: String, during: (Session) -> Unit): Session {
        val meta = JSONObject(File(dir, clip.replace(".mp4", ".json")).readText())
        val durationMs = (meta.getDouble("duration_s") * 1000).toLong()
        val session = Session(name, SystemClock.elapsedRealtime())
        session.add("test", "detector", detector.orEmpty())
        GlassesQuestionTestHooks.questionAudio = { null }
        WalkingAidTestHooks.events = { event, detail -> session.add("wa", event, detail.replace("\n", " ")) }
        GlassesQuestionTestHooks.events = { event, detail -> session.add("q", event, detail.replace("\n", " ").take(400)) }
        WalkingAidTestHooks.videoPath = File(dir, clip).absolutePath
        val busyWatcher = Thread {
            var busy = false
            while (!Thread.currentThread().isInterrupted) {
                val now = AudioSessionCoordinator.isSpeechBusy() || GlassesQuestions.get(context).isQuestionActive()
                if (now != busy) { busy = now; session.add("test", if (busy) "assistant_busy" else "assistant_idle", "") }
                try { Thread.sleep(50) } catch (_: InterruptedException) { break }
            }
        }.apply { start() }
        try {
            WalkingAidService.start(context)
            during(session)
            // Play the clip to its end (frames start a second or two after the service), then stop.
            val firstFrame = session.await("wa", "frame", 60_000)
            assertNotNull("no video frame was analyzed", firstFrame)
            val endAt = session.startedAt + firstFrame!!.t + durationMs - 1_500
            while (SystemClock.elapsedRealtime() < endAt) SystemClock.sleep(200)
        } finally {
            WalkingAidService.stop(context)
            val deadline = SystemClock.elapsedRealtime() + 15_000
            while (WalkingAidService.isRunning() && SystemClock.elapsedRealtime() < deadline) SystemClock.sleep(200)
            busyWatcher.interrupt()
            write(session)
        }
        return session
    }

    /** One glasses wake (photo + spoken question) during the session; records whether it was blocked and answered. */
    private fun ask(session: Session, who: String, clip: File) {
        var served = false
        GlassesQuestionTestHooks.questionAudio = { if (served) null else clip.also { served = true } }
        val from = session.events.size
        session.add("test", "ask", "who=$who")
        scenario!!.onActivity { it.debugGlassesEvent(MainActivity.DEBUG_EVENT_WAKE) }
        val deadline = SystemClock.elapsedRealtime() + 90_000
        var settledAt = Long.MAX_VALUE
        while (SystemClock.elapsedRealtime() < minOf(deadline, settledAt)) {
            val new = session.events.drop(from)
            if (settledAt == Long.MAX_VALUE && new.any { it.source == "q" && (it.name == "reply" || it.name == "speaker_blocked") }) {
                settledAt = SystemClock.elapsedRealtime() + 6_000
            }
            SystemClock.sleep(200)
        }
        // Let the answer be spoken before the next step.
        val idleBy = SystemClock.elapsedRealtime() + 30_000
        while (AudioSessionCoordinator.isSpeechBusy() && SystemClock.elapsedRealtime() < idleBy) SystemClock.sleep(200)
        val new = session.events.drop(from)
        val blocked = new.any { it.source == "q" && it.name == "speaker_blocked" }
        val provider = new.any { it.source == "q" && it.name == "provider_request" }
        val reply = new.lastOrNull { it.source == "q" && it.name == "reply" }?.detail?.substringAfter("text=").orEmpty()
        val frame = new.any { it.source == "q" && it.name == "image_query" }
        session.add("test", "question", "who=$who blocked=$blocked provider=$provider reply=${reply.isNotBlank()} image=$frame text=${reply.take(300)}")
    }

    private fun Session.await(source: String, name: String, timeoutMs: Long): Event? {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (SystemClock.elapsedRealtime() < deadline) {
            events.firstOrNull { it.source == source && it.name == name }?.let { return it }
            SystemClock.sleep(100)
        }
        return null
    }

    /** Descriptions said again within 20 s with the same words (nothing new was in view to say). */
    private fun repeats(spoken: List<Event>): List<String> = spoken.filterIndexed { i, e ->
        spoken.take(i).any { it.detail.substringAfter("text=") == e.detail.substringAfter("text=") && e.t - it.t < 20_000 }
    }.map { "${it.detail.substringAfter("text=")} @${it.t / 1000}s" }

    /** Silence between one Explore utterance finishing and the next starting (negative = overlap). */
    private fun pauses(session: Session, spoken: List<Event>): List<Long> {
        val done = session.of("wa", "speak_done").associateBy { Regex("id=(\\S+)").find(it.detail)?.groupValues?.get(1) }
        return spoken.zipWithNext().mapNotNull { (a, b) ->
            val id = Regex("id=(\\S+)").find(a.detail)?.groupValues?.get(1)
            val end = done[id]?.takeIf { "outcome=DONE" in it.detail }?.t ?: return@mapNotNull null
            b.t - end
        }
    }

    /** Walking Aid narration or reader speech that started while the assistant was listening or speaking. */
    private fun speechDuringAssistant(session: Session): List<Event> {
        val intervals = mutableListOf<LongRange>()
        var start: Long? = null
        session.events.filter { it.source == "test" && it.name.startsWith("assistant_") }.forEach {
            if (it.name == "assistant_busy") start = it.t else start?.let { s -> intervals += s..it.t; start = null }
        }
        start?.let { intervals += it..Long.MAX_VALUE }
        return session.spoken("explore", "reader").filter { e -> intervals.any { e.t in it } }
    }

    private fun write(session: Session) {
        val out = File(context.getExternalFilesDir(null), args.getString("wa_results") ?: "walking-aid-e2e").apply { mkdirs() }
        File(out, "${session.name}.jsonl").printWriter().use { w ->
            session.events.forEach { e ->
                w.println(JSONObject().put("t", e.t).put("source", e.source).put("name", e.name).put("detail", e.detail))
            }
        }
    }

    private fun shell(command: String): String {
        val pfd = instrumentation.uiAutomation.executeShellCommand(command)
        return ParcelFileDescriptor.AutoCloseInputStream(pfd).bufferedReader().use { it.readText() }
    }

    /** Runs [script] in `sh` (executeShellCommand does not parse quotes). */
    private fun shellScript(script: String): String {
        val (out, input) = instrumentation.uiAutomation.executeShellCommandRw("sh")
        ParcelFileDescriptor.AutoCloseOutputStream(input).bufferedWriter().use { it.write(script + "\nexit\n") }
        return ParcelFileDescriptor.AutoCloseInputStream(out).bufferedReader().use { it.readText() }
    }

    /** A voice clip from the test APK's assets (walkingaid/ first, then the glasses question fixtures). */
    private fun fixture(name: String): File {
        val out = File(context.cacheDir, "wa-e2e-fixtures/$name").apply { parentFile?.mkdirs() }
        if (!out.isFile) {
            val assets = instrumentation.context.assets
            val path = listOf("walkingaid/$name", "glasses_questions/$name").first { p -> runCatching { assets.open(p).close() }.isSuccess }
            assets.open(path).use { input -> out.outputStream().use { input.copyTo(it) } }
        }
        return out
    }

    private fun wavPcm(file: File): ShortArray {
        val bytes = file.readBytes()
        val buffer = ByteBuffer.wrap(bytes, 44, bytes.size - 44).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        return ShortArray(buffer.remaining()).also { buffer.get(it) }
    }

    @Suppress("UNCHECKED_CAST")
    private fun restore(name: String, values: Map<String, *>) {
        val editor = context.getSharedPreferences(name, Context.MODE_PRIVATE).edit().clear()
        values.forEach { (key, value) ->
            when (value) {
                is String -> editor.putString(key, value)
                is Boolean -> editor.putBoolean(key, value)
                is Int -> editor.putInt(key, value)
                is Long -> editor.putLong(key, value)
                is Float -> editor.putFloat(key, value)
                is Set<*> -> editor.putStringSet(key, value as Set<String>)
            }
        }
        editor.commit()
    }

    private companion object {
        val ENROLL = listOf(
            "en_memory_wife__piper-lessac.wav", "en_tell_joke__piper-lessac.wav", "en_read_sign__piper-lessac.wav",
        )
        val PREFS = listOf(
            "walking_aid_prefs", "question_routing", "ai_wake_word", "local_agent_prefs", "cyanbridge_prefs", "device_profile",
        )
    }
}
