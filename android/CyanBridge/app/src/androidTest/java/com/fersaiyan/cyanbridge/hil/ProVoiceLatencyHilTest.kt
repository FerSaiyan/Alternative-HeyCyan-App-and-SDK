package com.fersaiyan.cyanbridge.hil

import android.content.Context
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.util.Log
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.fersaiyan.cyanbridge.MainActivity
import com.fersaiyan.cyanbridge.agent.LocalAgentPrefs
import com.fersaiyan.cyanbridge.agent.ProSubscriptionServerPrefs
import com.fersaiyan.cyanbridge.agent.ProSubscriptionVerifier
import com.fersaiyan.cyanbridge.ai.image.GlassesQuestionTestHooks
import com.fersaiyan.cyanbridge.ai.router.QuestionRoutingPrefs
import com.fersaiyan.cyanbridge.shared.glasses.AiWakeWordRoute
import com.fersaiyan.cyanbridge.shared.glasses.GlassesAssistantMode
import com.fersaiyan.cyanbridge.shared.prefs.AssistantPrefs
import com.fersaiyan.cyanbridge.shared.prefs.set
import com.fersaiyan.cyanbridge.shared.settings.AgentProviderType
import com.fersaiyan.cyanbridge.shared.settings.QuestionRoutingMode
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Paid latency probe of Pro (Non-live) spoken questions against production: five questions in a row
 * (a direct answer, a web search, a [camera] question and a photo-button question) through the real glasses question flow, the recording replaced by a fixture
 * ([GlassesQuestionTestHooks.questionAudio], so the microphone, end-of-speech detection and closing
 * beep are not part of it). From logcat it reports, per question, the route, question ready (the
 * end of speech) -> relay request -> first speech, and which relay ticket each call used: after the
 * first reply every call should use the ticket the previous reply chained. Timings go out as
 * instrumentation statuses and logcat lines with tag `ProVoiceLatencyHil`.
 */
@RunWith(AndroidJUnit4::class)
class ProVoiceLatencyHilTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context: Context = instrumentation.targetContext
    private val events = CopyOnWriteArrayList<Triple<String, String, Long>>()
    private lateinit var saved: Map<String, Map<String, *>>
    private var scenario: ActivityScenario<MainActivity>? = null
    private lateinit var fixtures: File

    @Before
    fun setUp() {
        assumeTrue("No Pro API token on this device", ProSubscriptionServerPrefs.getApiToken(context).isNotBlank())
        val entitlement = ProSubscriptionVerifier.verifyNow(context, strictForTesting = true)
        assertTrue("An active paid plan is required: ${entitlement.plan}",
            entitlement.active && entitlement.plan in setOf("cheap", "standard", "max"))
        saved = PREFS.associateWith { name -> context.getSharedPreferences(name, Context.MODE_PRIVATE).all.toMap() }
        shell("pm grant ${context.packageName} android.permission.RECORD_AUDIO")
        shell("pm grant ${context.packageName} android.permission.POST_NOTIFICATIONS")
        fixtures = File(context.cacheDir, "pro-voice-latency").apply { deleteRecursively(); mkdirs() }
        listOf(FIRST, JOKE, SEARCH, READ_SIGN, COLOR, SIGN, SOCKS).forEach { name ->
            instrumentation.context.assets.open("glasses_questions/$name").use { input ->
                File(fixtures, name).outputStream().use { input.copyTo(it) }
            }
        }
        context.getSharedPreferences("cyanbridge_prefs", Context.MODE_PRIVATE).edit()
            .putBoolean("onboarding_completed", true)
            .putBoolean("battery_opt_guide_suppress", true)
            .commit()
        LocalAgentPrefs.setGlassesAssistantMode(context, GlassesAssistantMode.CUSTOM_AI_PROVIDER)
        LocalAgentPrefs.setProviderType(context, AgentProviderType.PRO_SUBSCRIPTION)
        QuestionRoutingPrefs.setMode(context, QuestionRoutingMode.SMART)
        AssistantPrefs.WakeWord.route[context] = AiWakeWordRoute.VOICE_QUESTION
        GlassesQuestionTestHooks.events = { event, detail -> events += Triple(event, detail, System.currentTimeMillis()) }
        scenario = ActivityScenario.launch(MainActivity::class.java)
        SystemClock.sleep(3_000)
    }

    @After
    fun tearDown() {
        GlassesQuestionTestHooks.reset()
        scenario?.close()
        if (::saved.isInitialized) saved.forEach { (name, values) -> restore(name, values) }
    }

    @Test
    fun smartVoiceQuestionsAndChainedTicket() {
        val failures = mutableListOf<String>()
        // q1 also loads the relay's audio-model list (until then a question is transcribed on the phone and takes
        // the Classic decision + answer route); the others take the SMART route: q2 a direct answer, q3 a web
        // search, q4 a [camera] question (the test photo), q5 the photo button with its photo.
        val questions = listOf(
            Question("q1", FIRST),
            Question("q2", JOKE),
            // Without Google's AI answer (read out as it is for English), the model answers from the results.
            Question("q3", SEARCH, webResultsOnly = true),
            Question("q4", READ_SIGN, photo = SIGN),
            Question("q5", COLOR, photo = SOCKS, event = MainActivity.DEBUG_EVENT_PHOTO_BUTTON),
        )
        for (question in questions) {
            val name = question.name
            val result = ask(question)
            report("$name.route", result.route)
            result.fixtureAt?.let { metric("$name.wake_to_question_ready_ms", it - result.firedAt) }
            if (result.fixtureAt != null && result.requestAt != null) metric("$name.question_ready_to_relay_request_ms", result.requestAt - result.fixtureAt)
            if (result.requestAt != null && result.audioAt != null) metric("$name.relay_request_to_first_speech_ms", result.audioAt - result.requestAt)
            if (result.fixtureAt != null && result.audioAt != null) metric("$name.question_ready_to_first_speech_ms", result.audioAt - result.fixtureAt)
            report("$name.first_speech_kind", result.audioKind)
            // A second relay call (the answer after the camera, the photo or the web search): its first words now
            // come while it streams; before, they came only after its whole reply (about the reply-done time).
            if (result.answerCallAt != null) {
                result.answerSpeechAt?.let { metric("$name.answer_call_to_first_speech_ms", it - result.answerCallAt) }
                result.answerDoneAt?.let { metric("$name.answer_call_to_reply_done_ms", it - result.answerCallAt) }
                report("$name.answer_speech_kind", result.answerSpeechKind)
            }
            report("$name.tickets", result.tickets.joinToString(",").ifEmpty { "none" })
            report("$name.reply", result.reply.replace("\n", " ").take(160))
            if (result.audioAt == null) failures += "$name: nothing spoken within ${ANSWER_TIMEOUT_MS / 1000} s"
            if (question.expect != null && !result.reply.contains(question.expect, ignoreCase = true)) {
                failures += "$name: expected '${question.expect}' in '${result.reply.take(160)}'"
            }
        }
        assertTrue("Pro voice latency checks failed: $failures", failures.isEmpty())
    }

    /**
     * Web questions read out from Google's AI Overview (the ReadOut path, no model turn): pass
     * `-e web_clips <device dir>` with 16 kHz WAV questions. Per question it reports the route, the overview lead's
     * tail and what the chip stripper removed (WebSearchAssist debug lines) and what was read out.
     */
    @Test
    fun webSearchReadOut() {
        val dir = InstrumentationRegistry.getArguments().getString("web_clips")
        assumeTrue("pass -e web_clips <device dir>", dir != null)
        val clips = File(dir!!).listFiles { file -> file.name.endsWith(".wav") }.orEmpty().sortedBy { it.name }
        assumeTrue("no .wav questions in $dir", clips.isNotEmpty())
        clips.forEach { clip -> clip.copyTo(File(fixtures, clip.name), overwrite = true) }
        for (clip in clips) {
            val name = clip.nameWithoutExtension
            // Each question on its own (no earlier question in the conversation), unless -e web_continue true
            // asks them as follow-ups of one conversation.
            if (InstrumentationRegistry.getArguments().getString("web_continue") != "true") {
                com.fersaiyan.cyanbridge.shared.assistant.SpokenConversation.reset()
            }
            val since = System.currentTimeMillis()
            val result = ask(Question(name, clip.name))
            val web = shell("logcat -d -v epoch -s WebSearchAssist:V").lines().filter { line ->
                val at = ((line.trim().substringBefore(' ').toDoubleOrNull() ?: return@filter false) * 1000).toLong()
                at >= since
            }
            report("$name.route", result.route)
            web.firstOrNull { "engine=" in it }?.let { report("$name.search", it.substringAfter("WebSearchAssist").take(200)) }
            shell("logcat -d -v epoch -s AIHijack:D").lines().lastOrNull { "Relay decision reply=" in it }
                ?.let { report("$name.decision_reply", it.substringAfter("Relay decision ").take(700)) }
            web.firstOrNull { "lead tail=" in it }?.let { report("$name.lead_tail", it.substringAfter("lead tail=")) }
            web.firstOrNull { "chips stripped" in it }?.let { report("$name.stripped", it.substringAfter("chips stripped ").take(900)) }
            web.firstOrNull { "AI Overview text=" in it }?.let { report("$name.overview_text", it.substringAfter("text=").take(900)) }
            web.filter { "AI answer +" in it }.joinToString(" | ") { it.substringAfter("AI answer ") }.takeIf { it.isNotEmpty() }
                ?.let { report("$name.lead_timeline", it.take(600)) }
            report("$name.read_out", result.reply.replace("\n", " ").take(600))
        }
    }

    private class Question(
        val name: String,
        val clip: String,
        val photo: String? = null,
        val event: String = MainActivity.DEBUG_EVENT_WAKE,
        val webResultsOnly: Boolean = false,
    ) {
        val expect: String? = when (photo) {
            SIGN -> "parking"
            SOCKS -> "yellow"
            else -> null
        }
    }

    private class Asked(
        val firedAt: Long,
        val fixtureAt: Long?,
        val requestAt: Long?,
        val audioAt: Long?,
        val audioKind: String,
        val route: String,
        val tickets: List<String>,
        val answerCallAt: Long?,
        val answerSpeechAt: Long?,
        val answerSpeechKind: String,
        val answerDoneAt: Long?,
        val reply: String,
    )

    /**
     * Asks one question by a debug glasses event and reads its timeline from logcat: the fixture handed over instead
     * of the recording (the end of speech), the relay requests (their ticket lines) and replies (their chained
     * tickets), and the first speech (a cue, a streamed TTS start, or a TTS enqueue on the other paths).
     */
    private fun ask(question: Question): Asked {
        events.clear()
        var served = false
        GlassesQuestionTestHooks.questionAudio = { if (served) null else File(fixtures, question.clip).also { served = true } }
        GlassesQuestionTestHooks.photo = question.photo?.let { name -> { File(fixtures, name) } }
        GlassesQuestionTestHooks.webResultsOnly = question.webResultsOnly
        val firedAt = System.currentTimeMillis()
        scenario!!.onActivity { it.debugGlassesEvent(question.event) }
        val deadline = firedAt + ANSWER_TIMEOUT_MS
        while (System.currentTimeMillis() < deadline && events.none { it.first == "reply" }) SystemClock.sleep(500)
        // Let the answer finish and the follow-up window (no speech) close before the next question.
        SystemClock.sleep(SETTLE_MS)
        val lines = logSince(firedAt)
        fun isSpeech(line: String) = "Streaming TTS started" in line || "TTS enqueue id=" in line
        fun kind(line: String?) = when {
            line == null -> "none"
            "Streaming TTS started" in line -> "streamed_tts_start"
            "spoken_decision_web" in line || "spoken_decision_look" in line -> "cue"
            else -> "tts_enqueue"
        }
        val speech = lines.firstOrNull { isSpeech(it.second) }
        val calls = lines.filter { TICKET.containsMatchIn(it.second) }.map { it.first }
        val answerCall = calls.getOrNull(1)
        val answerSpeech = answerCall?.let { at ->
            lines.firstOrNull { (time, line) -> time >= at && isSpeech(line) && kind(line) != "cue" }
        }
        return Asked(
            firedAt = firedAt,
            fixtureAt = lines.firstOrNull { "Using test question audio" in it.second }?.first,
            requestAt = calls.firstOrNull() ?: events.firstOrNull { it.first == "provider_request" }?.third,
            audioAt = speech?.first,
            audioKind = kind(speech?.second),
            route = lines.firstNotNullOfOrNull { ROUTE.find(it.second)?.groupValues?.get(1) }
                ?: if (lines.any { "On-device transcript ready" in it.second }) "transcript" else "unknown",
            tickets = lines.mapNotNull { TICKET.find(it.second)?.groupValues?.get(1) },
            answerCallAt = answerCall,
            answerSpeechAt = answerSpeech?.first,
            answerSpeechKind = kind(answerSpeech?.second),
            answerDoneAt = answerCall?.let { at -> lines.firstOrNull { (time, line) -> time > at && "Relay reply chained a ticket" in line }?.first },
            reply = events.lastOrNull { it.first == "reply" }?.second?.substringAfter("text=").orEmpty(),
        )
    }

    /** Timestamped logcat lines of the question flow since [sinceMs] (wall clock). */
    private fun logSince(sinceMs: Long): List<Pair<Long, String>> =
        shell("logcat -d -v epoch -s RelayPrepare:V SpeechQueueController:V ImageQuestionAudio:V AIHijack:V").lines().mapNotNull { line ->
            val at = ((line.trim().substringBefore(' ').toDoubleOrNull() ?: return@mapNotNull null) * 1000).toLong()
            if (at >= sinceMs) at to line else null
        }

    private fun metric(name: String, value: Long) = report(name, value.toString())

    private fun report(name: String, value: String) {
        Log.i(TAG, "$name=$value")
        instrumentation.sendStatus(2, Bundle().apply { putString(TAG, "$name=$value") })
    }

    private fun shell(command: String): String {
        val pfd = instrumentation.uiAutomation.executeShellCommand(command)
        return ParcelFileDescriptor.AutoCloseInputStream(pfd).bufferedReader().use { it.readText() }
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
        const val TAG = "ProVoiceLatencyHil"
        const val FIRST = "en_capital_city__piper-lessac.wav"
        const val JOKE = "en_tell_joke__piper-lessac.wav"
        const val SEARCH = "en_next_holiday__piper-lessac.wav"
        const val READ_SIGN = "en_read_sign__piper-lessac.wav"
        const val COLOR = "en_color_of_object__piper-lessac.wav"
        const val SIGN = "sign_no_parking.jpg"
        const val SOCKS = "socks_yellow.jpg"
        const val ANSWER_TIMEOUT_MS = 90_000L
        const val SETTLE_MS = 12_000L
        val ROUTE = Regex("""Spoken decision route=(\w+)""")
        val TICKET = Regex("""Relay ticket (?:used|expired) source=(\w+)""")
        val PREFS = listOf("question_routing", "ai_wake_word", "local_agent_prefs", "cyanbridge_prefs")
    }
}
