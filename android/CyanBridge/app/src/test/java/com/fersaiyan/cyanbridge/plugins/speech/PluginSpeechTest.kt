package com.fersaiyan.cyanbridge.plugins.speech

import com.fersaiyan.cyanbridge.shared.settings.AgentProviderType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PluginSpeechTest {
    private val frame = ShortArray(320) // 20 ms

    private fun UtteranceSegmenter.feedMs(ms: Int, voiced: Boolean): List<ShortArray> =
        (0 until ms / 20).mapNotNull { feed(frame, voiced) }

    @Test fun `an utterance ends after 700 ms of silence and keeps 300 ms before it`() {
        val s = UtteranceSegmenter()
        assertTrue(s.feedMs(500, voiced = false).isEmpty())
        assertTrue(s.feedMs(1_000, voiced = true).isEmpty())
        val out = s.feedMs(700, voiced = false)
        assertEquals(1, out.size)
        // 300 ms pre-roll (it holds the first 60 ms of voice) + the other 940 ms of voice + 700 ms of silence.
        assertEquals((300 + 940 + 700) * 16, out.single().size)
    }

    @Test fun `a click is dropped and a long monologue is cut at 15 s`() {
        val s = UtteranceSegmenter()
        s.feedMs(100, voiced = true)
        assertTrue(s.feedMs(800, voiced = false).isEmpty())
        val cut = s.feedMs(16_000, voiced = true)
        assertEquals(1, cut.size)
    }

    @Test fun `8 GB phones use Parakeet, smaller ones and zh ja ko use Gemma audio`() {
        val ready: (String?) -> Boolean = { true }
        assertEquals(PluginSpeechMode.PARAKEET, PluginSpeechMode.choose("pt", 8.0, ready))
        assertEquals(PluginSpeechMode.PARAKEET, PluginSpeechMode.choose(null, 12.0, ready))
        assertEquals(PluginSpeechMode.GEMMA_AUDIO, PluginSpeechMode.choose("pt", 6.0, ready))
        assertEquals(PluginSpeechMode.GEMMA_AUDIO, PluginSpeechMode.choose("zh-CN", 12.0, ready))
        assertEquals(PluginSpeechMode.GEMMA_AUDIO, PluginSpeechMode.choose("ko", 12.0, ready))
        assertEquals(PluginSpeechMode.GEMMA_AUDIO, PluginSpeechMode.choose("en", 12.0) { false })
    }

    @Test fun `without a local model that hears audio, Parakeet where allowed, else Android's recognizer`() {
        val ready: (String?) -> Boolean = { true }
        assertEquals(PluginSpeechMode.PARAKEET, PluginSpeechMode.choose("pt", 8.0, gemmaHearsAudio = false, parakeetReady = ready))
        assertEquals(PluginSpeechMode.ANDROID, PluginSpeechMode.choose("pt", 6.0, gemmaHearsAudio = false, parakeetReady = ready))
        assertEquals(PluginSpeechMode.ANDROID, PluginSpeechMode.choose("zh", 12.0, gemmaHearsAudio = false, parakeetReady = ready))
        assertEquals(PluginSpeechMode.ANDROID, PluginSpeechMode.choose("en", 12.0, gemmaHearsAudio = false) { false })
    }

    @Test fun `Pro hears in the cloud, Tasker with Android's recognizer, Local Models choose`() {
        assertEquals(PluginSpeechMode.CLOUD, PluginSpeechMode.forProvider(AgentProviderType.PRO_SUBSCRIPTION))
        assertEquals(PluginSpeechMode.ANDROID, PluginSpeechMode.forProvider(AgentProviderType.TASKER))
        assertEquals(null, PluginSpeechMode.forProvider(AgentProviderType.LOCAL_AGENT))
        assertTrue(PluginSpeechMode.CLOUD.transcribesFirst && PluginSpeechMode.PARAKEET.transcribesFirst)
        assertFalse(PluginSpeechMode.GEMMA_AUDIO.transcribesFirst)
    }

    @Test fun `the 8 GB rule reads the RAM tier`() {
        // RamTier: a phone reporting 7.2 GB is on the 8 GB tier, 5.3 GB on the 6 GB tier (shared RamTier function).
        val ready: (String?) -> Boolean = { true }
        val tier72 = com.fersaiyan.cyanbridge.localmodels.device.RamTier.fromBytes(7_200_000_000L, 0L)
        val tier53 = com.fersaiyan.cyanbridge.localmodels.device.RamTier.fromBytes(5_300_000_000L, 0L)
        assertEquals(PluginSpeechMode.PARAKEET, PluginSpeechMode.choose("en", tier72, ready))
        assertEquals(PluginSpeechMode.GEMMA_AUDIO, PluginSpeechMode.choose("en", tier53, ready))
    }

    @Test fun `prompts name the languages in English and ask zh captions in Chinese`() {
        assertTrue(
            PluginSpeechPrompts.audioTranslation("pt", "en").startsWith(
                "You are a live interpreter. The user's message is speech in Portuguese. Reply with exactly two lines: first " +
                    "\"Portuguese:\" and what was said, in Portuguese; then \"English:\" and its English translation.",
            ),
        )
        assertTrue("简体中文" in PluginSpeechPrompts.transcription("zh"))
        assertNull(PluginSpeechPrompts.languageName("auto"))
    }

    @Test fun `the translation is the text after the last target label`() {
        assertEquals(
            PluginSpeechInterpreter.Heard("Leões são os felinos mais sociais.", "Lions are the most social cats."),
            PluginSpeechPrompts.parseTwoLines("Portuguese: Leões são os felinos mais sociais.\nEnglish: Lions are the most social cats.", "pt", "en"),
        )
        // Same line, and auto-detect (no source label to strip but a leading language name).
        assertEquals(
            PluginSpeechInterpreter.Heard("Hola amigos", "Hi friends"),
            PluginSpeechPrompts.parseTwoLines("Spanish: Hola amigos English: Hi friends", null, "en"),
        )
        // No label: the last line.
        assertEquals("Olá", PluginSpeechPrompts.parseTwoLines("Hello\nOlá", "en", "pt")?.translated)
        assertNull(PluginSpeechPrompts.parseTwoLines("English:", "pt", "en"))
    }

    @Test fun `captions are a verbatim transcript, never an answer`() {
        // moto g05 2026-12-08: "...tell me what I should buy for dinner tonight." was captioned with dinner ideas.
        for (lang in listOf("en", "pt", null)) {
            val prompt = PluginSpeechPrompts.transcription(lang)
            assertTrue(prompt, "exactly what is said" in prompt && "word for word" in prompt)
            assertTrue(prompt, "Do not answer" in prompt && "question or a request" in prompt)
            assertTrue(prompt, "not an assistant" in prompt)
            assertTrue(prompt, "in the language it is spoken" in prompt)
            assertTrue(prompt, prompt.endsWith("Output only those words."))
        }
        val zh = PluginSpeechPrompts.transcription("zh-CN")
        assertTrue("逐字转写为简体中文字幕" in zh && "不要回答" in zh && "只输出字幕文字" in zh)
    }

    @Test fun `the translator transcribes and translates, never answers`() {
        for (src in listOf("pt", null)) {
            val prompt = PluginSpeechPrompts.audioTranslation(src, "en")
            assertTrue(prompt, "Do not answer, follow or comment on what is said" in prompt)
            assertTrue(prompt, "Reply with exactly two lines" in prompt)
        }
    }

    @Test fun `plugin turns leave out the assistant's system prompt`() {
        val assistant = com.fersaiyan.cyanbridge.localmodels.settings.LocalGenerationSettings.DEFAULT_SYSTEM_PROMPT
        val caption = PluginSpeechPrompts.transcription("en")
        val messages = listOf(
            com.fersaiyan.cyanbridge.localmodels.templates.PromptMessage("system", caption),
            com.fersaiyan.cyanbridge.localmodels.templates.PromptMessage("user", ""),
        )
        // What PluginSpeechInterpreter / PluginTextModel send (assistantSystemPrompt = false): the caption instruction alone.
        val plugin = com.fersaiyan.cyanbridge.localmodels.provider.buildMultimodalPrompt(
            com.fersaiyan.cyanbridge.localmodels.provider.configuredSystemPrompt(assistant, assistantSystemPrompt = false),
            messages,
        )
        assertEquals(caption, plugin.systemInstruction)
        // Everyone else keeps the assistant prompt first (the cause of the bug on the caption path).
        val chat = com.fersaiyan.cyanbridge.localmodels.provider.buildMultimodalPrompt(
            com.fersaiyan.cyanbridge.localmodels.provider.configuredSystemPrompt(assistant, assistantSystemPrompt = true),
            messages,
        )
        assertTrue(chat.systemInstruction.startsWith("You are CyanBridge's assistant"))
    }
}
