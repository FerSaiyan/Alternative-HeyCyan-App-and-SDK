package com.fersaiyan.cyanbridge.shared.platform

import com.fersaiyan.cyanbridge.shared.billing.ProModelCatalog
import com.fersaiyan.cyanbridge.shared.billing.ProModelOption
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Which spoken questions go straight to a model that hears audio, and which keep the transcript path. */
class SpokenQuestionSelectionTest {
    private fun inputs(
        enabled: Boolean = true,
        background: Boolean = false,
        pro: Boolean = false,
        proModel: String? = "google/gemini-3.7-flash",
        proAudio: Boolean = false,
        remote: Boolean = false,
        local: Boolean = false,
        localLoaded: Boolean = false,
        localAudio: Boolean = false,
        photoEveryQuestion: Boolean = false,
        glassesMic: Boolean = false,
    ) = SpokenPathInputs(
        enabled = enabled,
        inBackground = background,
        proRouting = pro,
        proQuestionsModel = proModel,
        proModelHearsAudio = proAudio,
        remoteServer = remote,
        localModelActive = local,
        localModelName = "gemma-4-E2B-it.litertlm".takeIf { local },
        localModelLoaded = localLoaded,
        localModelHearsAudio = localAudio,
        photoEveryQuestion = photoEveryQuestion,
        glassesMicInBackground = glassesMic,
    )

    private fun path(inputs: SpokenPathInputs) = SpokenQuestionSelection.choose(inputs).path

    @Test
    fun screenOffWithTheGlassesMicrophoneOnlyProAudioLeavesTheTranscript() {
        assertEquals(SpokenQuestionPath.AUDIO_PRO, path(inputs(background = true, glassesMic = true, pro = true, proAudio = true)))
        // The on-device model needs the GPU, which iOS refuses in the background.
        assertEquals(SpokenQuestionPath.TRANSCRIPT, path(inputs(background = true, glassesMic = true, local = true, localLoaded = true, localAudio = true)))
        assertEquals(SpokenQuestionPath.TRANSCRIPT, path(inputs(background = true, glassesMic = true, pro = true, proAudio = false)))
        assertEquals(SpokenQuestionPath.TRANSCRIPT, path(inputs(background = true, glassesMic = false, pro = true, proAudio = true)))
    }

    @Test
    fun photoWithEveryQuestionKeepsTheTranscriptSoThePhotoGoesWithIt() {
        assertEquals(SpokenQuestionPath.TRANSCRIPT, path(inputs(local = true, localLoaded = true, localAudio = true, photoEveryQuestion = true)))
        assertEquals(SpokenQuestionPath.TRANSCRIPT, path(inputs(pro = true, proAudio = true, photoEveryQuestion = true)))
    }

    @Test
    fun photoWithEveryQuestionIsTheWakeWordImageAction() {
        val before = com.fersaiyan.cyanbridge.shared.prefs.AssistantPrefs.WakeWord.route.get()
        try {
            com.fersaiyan.cyanbridge.shared.assistant.WakePhoto.setEnabled(true)
            assertEquals(com.fersaiyan.cyanbridge.shared.glasses.AiWakeWordRoute.IMAGE_QUESTION, com.fersaiyan.cyanbridge.shared.prefs.AssistantPrefs.WakeWord.route.get())
            assertTrue(com.fersaiyan.cyanbridge.shared.assistant.WakePhoto.enabled())
            com.fersaiyan.cyanbridge.shared.assistant.WakePhoto.setEnabled(false)
            assertFalse(com.fersaiyan.cyanbridge.shared.assistant.WakePhoto.enabled())
        } finally {
            com.fersaiyan.cyanbridge.shared.prefs.AssistantPrefs.WakeWord.route.set(before)
        }
    }

    @Test
    fun proWithAnAudioQuestionsModelSendsTheRecording() {
        assertEquals(SpokenQuestionPath.AUDIO_PRO, path(inputs(pro = true, proAudio = true)))
    }

    @Test
    fun proWithoutAudioKeepsTheTranscriptEvenWhenTheLocalModelHears() {
        // Pro answers first (IosAssistantBrain's order), so its model decides.
        assertEquals(SpokenQuestionPath.TRANSCRIPT, path(inputs(pro = true, proAudio = false, local = true, localLoaded = true, localAudio = true)))
    }

    @Test
    fun theLoadedOnDeviceModelThatHearsAudioGetsTheRecording() {
        assertEquals(SpokenQuestionPath.AUDIO_LOCAL, path(inputs(local = true, localLoaded = true, localAudio = true)))
    }

    @Test
    fun anOnDeviceModelThatIsNotLoadedOrCannotHearKeepsTheTranscript() {
        assertEquals(SpokenQuestionPath.TRANSCRIPT, path(inputs(local = true, localLoaded = false)))
        assertEquals(SpokenQuestionPath.TRANSCRIPT, path(inputs(local = true, localLoaded = true, localAudio = false)))
    }

    @Test
    fun aCustomServerAnswersBeforeTheOnDeviceModel() {
        assertEquals(SpokenQuestionPath.TRANSCRIPT, path(inputs(remote = true, local = true, localLoaded = true, localAudio = true)))
    }

    @Test
    fun theFreeRelayKeepsTheTranscript() {
        assertEquals(SpokenQuestionPath.TRANSCRIPT, path(inputs()))
    }

    @Test
    fun theSwitchAndTheBackgroundKeepTheTranscriptPath() {
        assertEquals(SpokenQuestionPath.TRANSCRIPT, path(inputs(enabled = false, pro = true, proAudio = true)))
        val background = SpokenQuestionSelection.choose(inputs(background = true, pro = true, proAudio = true))
        assertEquals(SpokenQuestionPath.TRANSCRIPT, background.path)
        assertTrue("background" in background.reason)
    }

    @Test
    fun everyInputIsInTheLogLine() {
        val line = inputs(pro = true, proAudio = true, local = true).describe()
        listOf("enabled=true", "background=false", "pro=true", "proModel=google/gemini-3.7-flash", "proAudio=true", "local=gemma-4-E2B-it.litertlm")
            .forEach { assertTrue(it in line, it) }
    }

    @Test
    fun aProModelHearsAudioOnlyWhenTheCatalogSaysSoAndItIsNotLive() {
        val ids = setOf("google/gemini-3.7-flash", "xiaomi/mimo-v2.6-flash")
        assertTrue(IosProSpokenModels.hearsAudio("google/gemini-3.7-flash", ids))
        assertTrue(IosProSpokenModels.hearsAudio("Google/Gemini-3.7-Flash · Vision", ids))
        assertFalse(IosProSpokenModels.hearsAudio("deepseek/deepseek-v4-flash", ids))
        assertFalse(IosProSpokenModels.hearsAudio("google/gemini-3.8-live", ids + "google/gemini-3.8-live"))
        // Never fetched: unknown means no (the transcript path, as before).
        assertFalse(IosProSpokenModels.hearsAudio("google/gemini-3.7-flash", null))
    }

    @Test
    fun autoIsTheCheapRouterWhichHearsAudioWhenListedUnderEitherId() {
        // Android 2.6.0 ProSubscriptionAiPrefs.questionsModelHearsAudio.
        assertFalse(IosProSpokenModels.hearsAudio("auto", setOf("google/gemini-3.7-flash")))
        assertTrue(IosProSpokenModels.hearsAudio("auto", setOf("cyanbridge/cheap")))
        assertTrue(IosProSpokenModels.hearsAudio("auto", setOf("openrouter/free")))
        assertTrue(IosProSpokenModels.hearsAudio("openrouter/free", setOf("cyanbridge/cheap")))
        assertTrue(IosProSpokenModels.hearsAudio(null, setOf("cyanbridge/cheap")))
    }

    @Test
    fun theCachedListHoldsTheModelsMarkedSupportsAudio() {
        val catalog = ProModelCatalog(
            models = listOf(
                ProModelOption("Google/Gemini-3.7-Flash", "Gemini", supportsVision = true, supportsAudio = true),
                ProModelOption("deepseek/deepseek-v4-flash", "DeepSeek", supportsVision = false, supportsAudio = false),
            ),
            liveModes = emptyList(),
        )
        assertEquals(setOf("google/gemini-3.7-flash"), IosProSpokenModels.audioCapableIds(catalog))
    }
}
