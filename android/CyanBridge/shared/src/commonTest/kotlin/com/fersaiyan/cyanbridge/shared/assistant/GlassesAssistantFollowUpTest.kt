package com.fersaiyan.cyanbridge.shared.assistant

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The follow-up window on the transcript path ([SpokenFollowUps]): listen again after an answer, end on silence. */
@OptIn(ExperimentalCoroutinesApi::class)
class GlassesAssistantFollowUpTest {
    private class Recorder {
        val events = mutableListOf<String>()
        val statuses = mutableListOf<String>()
        /** What [AssistantVoice.listen] hears first, then each follow-up window in turn (null: silence). */
        val heard = ArrayDeque<String?>()
        var followUpsOn = true
        val settingChanges = mutableListOf<Boolean>()
    }

    private fun TestScope.assistant(recorder: Recorder, hooks: AssistantGlassesHooks = AssistantGlassesHooks.None): GlassesAssistant {
        val voice = object : AssistantVoice {
            override suspend fun listen(initialTimeoutMs: Long): String? {
                recorder.events += "listen"
                return recorder.heard.removeFirstOrNull()
            }
            override suspend fun listenForFollowUp(initialTimeoutMs: Long): String? {
                recorder.events += "follow-up window $initialTimeoutMs"
                return recorder.heard.removeFirstOrNull()
            }
            override fun stopSpeaking() {}
            override fun say(text: String) { recorder.events += "say $text" }
            override fun waitCue() = "wait"
            override fun questionCue() = "ask"
            override fun usePlaybackRoute() {}
            override fun releaseAudio() {}
            override fun streamingSpeech(beforeFirstChunk: suspend () -> Unit) = object : AssistantSpeechStream {
                override fun append(text: String) { recorder.events += "speak $text" }
                override suspend fun finish() {}
                override fun cancel() {}
            }
        }
        val brain = object : AssistantBrain {
            override suspend fun preload() {}
            override suspend fun answerImage(image: ByteArray, question: String, onToken: (String) -> Unit): String {
                recorder.events += "photo answer $question"
                return "a photo answer"
            }
            override suspend fun answerText(question: String, onToken: (String) -> Unit): String {
                recorder.events += "answer $question"
                return "answer to $question"
            }
            override fun defaultImageQuestion() = "describe"
        }
        val output = object : AssistantOutput {
            override fun status(text: String) { recorder.statuses += text }
            override suspend fun saveAnswer(question: String, answer: String, photo: ByteArray?) {}
        }
        return GlassesAssistant(
            this, voice, brain, output, { hooks },
            followUps = { recorder.followUpsOn },
            setFollowUps = { recorder.settingChanges += it; recorder.followUpsOn = it },
        )
    }

    @Test
    fun afterAnAnswerItListensAgainUntilSilence() = runTest {
        val recorder = Recorder().apply { heard += listOf("quem descobriu o Brasil", "e em que ano", null) }
        assistant(recorder).askByVoice()
        advanceUntilIdle()

        val window = "follow-up window ${SpokenFollowUps.LISTEN_MS}"
        assertEquals(
            listOf("listen", "answer quem descobriu o Brasil", window, "answer e em que ano", window),
            recorder.events.filter { it == "listen" || it.startsWith("answer") || it.startsWith("follow-up") },
        )
        // Silence after a follow-up window ends quietly: no "not heard" notice.
        assertTrue(recorder.statuses.none { it.startsWith("No question heard") }, recorder.statuses.toString())
        assertEquals("Follow-up window closed", recorder.statuses.last())
    }

    @Test
    fun silenceWithTheWakePhotoDescribesIt() = runTest {
        val recorder = Recorder().apply {
            followUpsOn = false
            heard += listOf(null)
        }
        val wakePhoto = object : AssistantGlassesHooks {
            override fun photoTakenAtWake() = true
            override suspend fun photoForQuestion() = byteArrayOf(1, 2, 3)
        }
        assistant(recorder, wakePhoto).askByVoice()
        advanceUntilIdle()

        assertEquals(listOf("photo answer describe"), recorder.events.filter { it.startsWith("photo answer") })
        assertTrue(recorder.statuses.none { it.startsWith("No question heard") }, recorder.statuses.toString())
    }

    @Test
    fun silenceWithoutAWakePhotoIsNotHeard() = runTest {
        val recorder = Recorder().apply {
            followUpsOn = false
            heard += listOf(null)
        }
        assistant(recorder).askByVoice()
        advanceUntilIdle()

        assertTrue(recorder.events.none { it.startsWith("photo answer") })
        assertTrue(recorder.statuses.any { it.startsWith("No question heard") }, recorder.statuses.toString())
    }

    @Test
    fun withFollowUpsOffItAnswersOnce() = runTest {
        val recorder = Recorder().apply {
            followUpsOn = false
            heard += listOf("quem descobriu o Brasil", "never asked")
        }
        assistant(recorder).askByVoice()
        advanceUntilIdle()

        assertTrue(recorder.events.none { it.startsWith("follow-up") }, recorder.events.toString())
        assertEquals(1, recorder.events.count { it.startsWith("answer") })
    }

    @Test
    fun theVoiceCommandSwitchesTheSettingAndSaysSo() = runTest {
        val recorder = Recorder().apply {
            followUpsOn = false
            heard += listOf("Ligar continuação")
        }
        assistant(recorder).askByVoice()
        advanceUntilIdle()

        assertEquals(listOf(true), recorder.settingChanges)
        assertTrue(recorder.events.any { it.startsWith("speak ") }, recorder.events.toString())
        // Switching it on does not open a follow-up window by itself.
        assertTrue(recorder.events.none { it.startsWith("follow-up") })
    }

    @Test
    fun togglePhrases() {
        listOf("ligar continuação", "Ativar a continuação", "ligue continuacao", "turn on follow-ups", "activar continuación")
            .forEach { assertEquals(true, SpokenFollowUps.parseToggle(it), it) }
        listOf("desligar continuação", "Desativar continuação", "turn off follow ups", "desactivar continuación")
            .forEach { assertEquals(false, SpokenFollowUps.parseToggle(it), it) }
        listOf("continuação da novela", "ligar a luz", "qual a continuação do filme").forEach { assertNull(SpokenFollowUps.parseToggle(it), it) }
        assertTrue(SpokenFollowUps.confirmation(true, "pt-BR").startsWith("Continuação ligada"))
        assertFalse(SpokenFollowUps.confirmation(false, "en").contains("beep"))
    }
}
