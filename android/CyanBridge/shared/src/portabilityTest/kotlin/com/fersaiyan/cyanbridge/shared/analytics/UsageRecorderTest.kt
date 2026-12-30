package com.fersaiyan.cyanbridge.shared.analytics

import com.fersaiyan.cyanbridge.shared.live.GeminiLiveState
import com.fersaiyan.cyanbridge.shared.platform.createPlatformPreferences
import com.fersaiyan.cyanbridge.shared.prefs.AppPrefs.Analytics
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class UsageRecorderTest {
    private val prefs = createPlatformPreferences("usage_recorder_test").apply { clear() }
    private val host = FakeHost()
    private var now = 1_798_500_000_000L

    private class FakeHost : UsageHost {
        val sent = mutableListOf<JsonObject>()
        var online = true
        var dark = false
        override val platform = "android"
        override val appVersion = "2.8.0"
        override val distribution = "play"
        override fun installationId() = "install-1"
        override fun screenOff() = dark
        override suspend fun send(body: String): Boolean {
            if (online) sent += Json.parseToJsonElement(body).jsonObject
            return online
        }
    }

    private fun TestScope.recorder() = UsageRecorder(prefs, host, this) { now }

    /** "feature/outcome/step/reason[/dark]" -> count, of everything waiting. */
    private fun waiting(): Map<String, Int> = rows(UsageQueue.rows(Analytics.usageCounts.read(prefs)))

    private fun rows(array: kotlinx.serialization.json.JsonArray) = array.associate { row ->
        val o = row.jsonObject
        fun text(key: String) = o[key]?.jsonPrimitive?.content.orEmpty()
        val dark = if (o["screen_off"] != null) "/dark" else ""
        "${text("feature")}/${text("outcome")}/${text("step")}/${text("reason")}$dark" to o.getValue("count").jsonPrimitive.int
    }

    @Test
    fun nothingLeavesThePhoneBeforeAYesAndTheStepsBeforeItAreSentWithIt() = runTest {
        val usage = recorder()
        assertTrue(usage.shouldAsk)
        usage.record(UsageFeature.ONBOARDING, UsageOutcome.START, "welcome")
        usage.flush()
        advanceUntilIdle()
        assertTrue(host.sent.isEmpty())

        usage.choose(true)
        advanceUntilIdle()
        assertFalse(usage.shouldAsk)
        val body = host.sent.single()
        assertEquals(mapOf("onboarding/start/welcome/" to 1), rows(body.getValue("events").jsonArray))
        assertEquals("install-1", body.getValue("installation_id").jsonPrimitive.content)
        assertTrue(waiting().isEmpty())
    }

    @Test
    fun aNoDeletesTheCountsAndTurnsAllSharingOff() = runTest {
        val usage = recorder()
        usage.record(UsageFeature.ONBOARDING, UsageOutcome.START, "welcome")
        usage.choose(false)
        usage.started(UsageFeature.VOICE_QUESTION)
        usage.failed(UsageFeature.VOICE_QUESTION, "not_heard")
        usage.onForeground()
        advanceUntilIdle()

        assertTrue(host.sent.isEmpty())
        assertTrue(waiting().isEmpty())
        assertEquals("", Analytics.usageLastEvent.read(prefs))
        assertEquals("", Analytics.usageLastProblem.read(prefs))
        assertFalse(Analytics.sharingEnabled.read(prefs))
        assertFalse(usage.shouldAsk)
    }

    @Test
    fun peopleWhoSaidNoToTheOlderQuestionAreNeitherAskedNorCounted() = runTest {
        Analytics.sharingChoiceMade.write(prefs, true)
        Analytics.sharingEnabled.write(prefs, false)
        val usage = recorder()
        assertFalse(usage.shouldAsk)
        usage.record(UsageFeature.ONBOARDING, UsageOutcome.START, "welcome")
        assertTrue(waiting().isEmpty())
    }

    @Test
    fun peopleWhoAgreedToTheOlderQuestionAreAskedAgainAndSendNothingUntilThen() = runTest {
        Analytics.sharingChoiceMade.write(prefs, true)
        Analytics.sharingEnabled.write(prefs, true)
        val usage = recorder()
        assertTrue(usage.shouldAsk)
        assertFalse(usage.sharingEnabled)
        usage.onForeground()
        advanceUntilIdle()
        assertTrue(host.sent.isEmpty())
    }

    @Test
    fun anAttemptHasOneResult() = runTest {
        val usage = recorder()
        usage.started(UsageFeature.IMAGE_QUESTION)
        usage.questionFailed("no_photo")
        usage.questionAnswered()
        usage.questionFailed("assistant_error")
        assertEquals(mapOf("image_question/start//" to 1, "image_question/failure//no_photo" to 1), waiting())
    }

    @Test
    fun theScreenStateIsTheOneAtTheStart() = runTest {
        val usage = recorder()
        host.dark = true
        usage.started(UsageFeature.VOICE_QUESTION)
        host.dark = false
        usage.questionTakesPhoto()
        usage.questionAnswered()
        assertEquals(mapOf("voice_question/start///dark" to 1, "voice_question/success/camera//dark" to 1), waiting())
    }

    @Test
    fun aNewQuestionEndsTheOneThatNeverReported() = runTest {
        val usage = recorder()
        usage.started(UsageFeature.IMAGE_QUESTION)
        usage.started(UsageFeature.VOICE_QUESTION)
        usage.questionContinues(UsageFeature.VOICE_QUESTION)
        assertEquals(
            mapOf("image_question/start//" to 1, "image_question/cancel//no_result" to 1, "voice_question/start//" to 1),
            waiting(),
        )
    }

    @Test
    fun pairingFailsWithoutAConnectionAndSucceedsWithOne() = runTest {
        val usage = recorder()
        usage.pairingStarted("HEY_CYAN")
        advanceTimeBy(UsageRecorder.CONNECT_TIMEOUT_MS + 1)
        assertEquals(1, waiting()["connection/failure/hey_cyan/timeout"])

        usage.pairingStarted("HEY_CYAN")
        usage.glassesLinked("HEY_CYAN", true)
        usage.glassesLinked("HEY_CYAN", true)
        advanceUntilIdle()
        assertEquals(1, waiting()["connection/success/hey_cyan/"])
        assertEquals(1, waiting()["connected_day/success/hey_cyan/"])
        assertEquals(1, waiting()["connection/failure/hey_cyan/timeout"])

        // Picked again while connected: nothing new is reported, and that is not a failure.
        usage.pairingStarted("HEY_CYAN")
        advanceUntilIdle()
        assertEquals(2, waiting()["connection/success/hey_cyan/"])

        // The old glasses still being connected does not make the new ones a success; Meta glasses get longer.
        usage.pairingStarted("META_RAYBAN")
        advanceTimeBy(UsageRecorder.CONNECT_TIMEOUT_MS + 1)
        assertNull(waiting()["connection/failure/meta_rayban/timeout"])
        advanceUntilIdle()
        assertEquals(1, waiting()["connection/failure/meta_rayban/timeout"])
    }

    @Test
    fun aLiveSessionCanSucceedAndThenDropOrReachItsLimit() = runTest {
        val usage = recorder()
        fun start() = listOf(GeminiLiveState.REQUESTING_TOKEN, GeminiLiveState.CONNECTING, GeminiLiveState.LISTENING).forEach(usage::liveState)
        start()
        usage.liveState(GeminiLiveState.STOPPED)
        start()
        usage.liveState(GeminiLiveState.ERROR)
        start()
        usage.liveLimit()
        usage.liveState(GeminiLiveState.STOPPED)
        assertEquals(
            mapOf(
                "gemini_live/start//" to 3,
                "gemini_live/success//" to 3,
                "gemini_live/failure/dropped/error" to 1,
                "gemini_live/failure/dropped/limit" to 1,
            ),
            waiting(),
        )
    }

    @Test
    fun countsStayWhenOfflineAndOnlyWhatWasSentIsRemoved() = runTest {
        val usage = recorder()
        usage.choose(true)
        host.online = false
        usage.onForeground()
        usage.onForeground()
        advanceUntilIdle()
        assertEquals(mapOf("app/start//" to 1), waiting())

        host.online = true
        usage.started(UsageFeature.LIVESTREAM, "hey_cyan")
        usage.failed(UsageFeature.LIVESTREAM, "No IP")
        advanceUntilIdle()
        assertTrue(waiting().isEmpty())
        val body = host.sent.last()
        assertEquals("livestream", body.getValue("last_problem").jsonObject.getValue("feature").jsonPrimitive.content)
        assertEquals("livestream", body.getValue("last_event").jsonObject.getValue("feature").jsonPrimitive.content)
    }

    @Test
    fun aNewDayCountsTheAppAgain() = runTest {
        val usage = recorder()
        usage.onForeground()
        now += 86_400_000L
        usage.onForeground()
        assertEquals(2, UsageQueue.rows(Analytics.usageCounts.read(prefs)).size)
    }

    @Test
    fun theQueueIsBoundedAndFreeTextCannotGetIn() {
        var queue = "{}"
        repeat(UsageQueue.MAX_KEYS + 20) {
            queue = UsageQueue.add(queue, UsageQueue.key("2026-12-30", UsageEvent(UsageFeature.MODEL_DOWNLOAD, UsageOutcome.START, "m$it")))
        }
        assertEquals(UsageQueue.MAX_KEYS, UsageQueue.rows(queue).size)
        val key = UsageQueue.key("2026-12-30", UsageEvent(UsageFeature.APP, UsageOutcome.FAILURE, reason = "What is \"this\" | that? ".repeat(9)))
        assertEquals(6, key.split("|").size)
        assertTrue(key.split("|")[4].matches(Regex("[a-z0-9_.-]{0,40}")), key)
        assertNull(UsageQueue.event(""))
    }
}
