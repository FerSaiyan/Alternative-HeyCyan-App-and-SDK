package com.fersaiyan.cyanbridge.shared.speech

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Android's MultilingualSpeechChunkerTest (app/src/test, before the chunker moved to commonMain), ported to kotlin.test:
 * the same inputs and assertions; the timers run on the test's virtual clock instead of Dispatchers.Default.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class MultilingualSpeechChunkerTest {

    private val producedChunks = mutableListOf<String>()

    /** The Android test's setUp chunker, on [scope]. */
    private fun chunker(scope: CoroutineScope) = MultilingualSpeechChunker(
        config = SpeechChunkingConfig(
            firstChunkMinCodePoints = 5,
            normalChunkMinCodePoints = 5,
            firstChunkPreferredMaxCodePoints = 30,
            preferredChunkMaxCodePoints = 60,
            hardChunkMaxCodePoints = 100,
            candidateBoundaryDelayMs = 0L,
            firstChunkIdleFlushMs = 50L,
            normalChunkIdleFlushMs = 50L,
        ),
        scope = scope,
        onChunkReady = { _, chunk -> producedChunks.add(chunk) },
    ).also { it.startSession(1L) }

    private fun TestScope.chunker() = chunker(backgroundScope)

    @Test
    fun testAbbreviationsAndSentencesInEachLanguageKeepAllText() = runTest {
        val chunker = chunker()
        listOf(
            "Dr. Smith is here. He is waiting." to listOf("Dr. Smith", "Smith is here"),
            "O Dr. Silva chegou. Ele está esperando. Há uma porta à frente." to listOf("Dr. Silva", "esperando"),
            "Dr. Müller ist hier. Er wartet. Links befindet sich eine Tür." to listOf("Dr. Müller", "eine Tür"),
            "Le Dr Martin est arrivé. Il attend. Attention ! Une marche devant vous." to listOf("Dr Martin", "Attention !"),
            "Il dott. Rossi è arrivato. Sta aspettando. C'è una porta davanti." to listOf("dott. Rossi", "davanti"),
            "Доктор Иванов здесь. Он ждёт. Впереди дверь." to listOf("Доктор Иванов", "дверь"),
        ).forEachIndexed { index, (text, expected) ->
            producedChunks.clear()
            chunker.startSession(100L + index)
            chunker.append(text)
            chunker.finish()

            val fullSpoken = producedChunks.joinToString(" ")
            expected.forEach { assertTrue(fullSpoken.contains(it), "'$it' kept in: $fullSpoken") }
        }
    }

    @Test
    fun testDecimalAndVersionSplits() = runTest {
        val chunker = chunker()
        chunker.append("The value is 3.14 meters. Use version 2.1.0.")
        chunker.finish()

        val fullSpoken = producedChunks.joinToString(" ")
        assertTrue(fullSpoken.contains("3.14"), "Decimal 3.14 preserved")
        assertTrue(fullSpoken.contains("2.1.0"), "Version 2.1.0 preserved")
    }

    @Test
    fun testShortValidAnswers() = runTest {
        val chunker = chunker()
        chunker.append("Yes.")
        chunker.finish()
        assertEquals(1, producedChunks.size)
        assertEquals("Yes.", producedChunks[0])

        producedChunks.clear()
        chunker.startSession(2L)
        chunker.append("Door ahead.")
        chunker.finish()
        assertEquals("Door ahead.", producedChunks.joinToString(" "))
    }

    @Test
    fun testFirstStableClauseFlushesAtCommaBeforeGenerationFinishes() = runTest {
        val chunker = chunker()
        chunker.append("A person is ahead, standing by the doorway")

        assertTrue(producedChunks.isNotEmpty(), "First clause should be available immediately")
        assertEquals("A person is ahead,", producedChunks.first())
    }

    @Test
    fun testTerminalPeriodConfirmsBeforeIdleTimeout() = runTest {
        val fastChunks = mutableListOf<String>()
        val fastChunker = MultilingualSpeechChunker(
            config = SpeechChunkingConfig(
                firstChunkMinCodePoints = 5,
                normalChunkMinCodePoints = 5,
                candidateBoundaryDelayMs = 20L,
                firstChunkIdleFlushMs = 1_000L,
                normalChunkIdleFlushMs = 1_000L,
            ),
            scope = backgroundScope,
            onChunkReady = { _, chunk -> fastChunks.add(chunk) },
        )
        fastChunker.startSession(90L)
        fastChunker.append("Door ahead.")

        delay(100L)

        assertEquals(listOf("Door ahead."), fastChunks)
        fastChunker.reset()
    }

    /** The Android default (100 ms): a final "." is spoken after the confirmation delay, long before the idle flush. */
    @Test
    fun aFinalPeriodIsConfirmedAfterTheDefaultCandidateDelay() = runTest {
        val chunks = mutableListOf<String>()
        val chunker = MultilingualSpeechChunker(scope = backgroundScope) { _, chunk -> chunks += chunk }
        chunker.startSession(1L)
        chunker.append("The door is ahead.")
        delay(99L)
        assertTrue(chunks.isEmpty(), chunks.toString())
        delay(2L)
        assertEquals(listOf("The door is ahead."), chunks)
    }

    @Test
    fun testChineseStreamingNoWhitespace() = runTest {
        val chunker = chunker()
        chunker.append("前")
        chunker.append("方有")
        chunker.append("一扇门")
        chunker.append("。")
        chunker.append("请向左")
        chunker.append("移动")
        chunker.append("。")
        chunker.finish()

        val combined = producedChunks.joinToString("")
        assertTrue(combined.contains("前方有一扇门。"), "Chinese text assembled cleanly")
        assertTrue(combined.contains("请向左移动。"), "Second sentence assembled cleanly")
    }

    @Test
    fun testAwkwardDecimalStreamFragments() = runTest {
        val chunker = chunker()
        chunker.append("3")
        chunker.append(".")
        chunker.append("14")
        chunker.append(" meters")
        chunker.append(".")
        chunker.finish()

        val combined = producedChunks.joinToString(" ")
        assertTrue(combined.contains("3.14 meters."), "Decimal fragmented chunks combined without wrong split")
    }

    @Test
    fun testAccumulatedCallbacksDoNotDuplicateSpeech() = runTest {
        val chunker = chunker()
        chunker.append("There")
        chunker.append("There is")
        chunker.append("There is a door.")
        chunker.finish()

        assertEquals(listOf("There is a door."), producedChunks)
    }

    @Test
    fun testUrlsAcronymsFilesAndNumberedListsRemainIntact() = runTest {
        val chunker = chunker()
        chunker.append("Visit example.com. Read U.S. policy. Open model.bin. 1. First item.")
        chunker.finish()

        val spoken = producedChunks.joinToString(" ")
        assertTrue(spoken.contains("example.com"))
        assertTrue(spoken.contains("U.S."))
        assertTrue(spoken.contains("model.bin"))
        assertTrue(spoken.contains("1. First item."))
    }

    @Test
    fun testSurrogatePairsRemainWholeWhenForcedToSplit() = runTest {
        val chunks = mutableListOf<String>()
        val smallChunker = MultilingualSpeechChunker(
            config = SpeechChunkingConfig(
                firstChunkMinCodePoints = 1,
                normalChunkMinCodePoints = 1,
                firstChunkPreferredMaxCodePoints = 4,
                preferredChunkMaxCodePoints = 4,
                hardChunkMaxCodePoints = 5,
            ),
            scope = backgroundScope,
            onChunkReady = { _, chunk -> chunks.add(chunk) },
        )
        smallChunker.startSession(1L)
        smallChunker.append("😀😀😀😀😀😀")
        smallChunker.finish()

        assertEquals("😀😀😀😀😀😀", chunks.joinToString(""))
        assertTrue(chunks.none { it.last().isHighSurrogate() })
    }

    @Test
    fun testClosingPunctuationQuotesAndParens() = runTest {
        val chunker = chunker()
        chunker.append("He said, \"Look out!\" And then he left.")
        chunker.finish()

        val combined = producedChunks.joinToString(" ")
        assertTrue(combined.contains("\"Look out!\""), "Quotes after exclamation mark preserved")
    }

    @Test
    fun testTextNormalizerSpeechSanitization() {
        val markdown = "**Warning:** Please visit https://example.com for details.\n- Item 1\n- Item 2"
        val normalized = StreamingTextNormalizer.normalizeForSpeech(markdown, "en")

        assertTrue(!normalized.contains("**"), "Markdown bold stripped")
        assertTrue(!normalized.contains("- "), "Bullet markers stripped")
        assertTrue(normalized.contains("a link is included"), "URL transformed for speech")
    }

    @Test
    fun theNormalizerSpeaksCodeEmailsAndListsInTheAppLanguage() {
        val text = "## Passos\n1. Abra `config.txt`\n2. Escreva para ana@example.com\n```\nval x = 1\n```\nPronto!!"
        assertEquals(
            "Passos Abra config.txt Escreva para endereço de e-mail incluído [bloco de código no ecrã] Pronto!",
            StreamingTextNormalizer.normalizeForSpeech(text, "pt-BR"),
        )
        // Android's Locale.forLanguageTag: "pt_BR" is not a language tag, so the texts are English.
        assertEquals("Visit a link is included", StreamingTextNormalizer.normalizeForSpeech("Visit www.example.com", "pt_BR"))
        assertEquals("<think>", StreamingTextNormalizer.normalizeForSpeech("<THINK>hidden</think><think>", "en"))
    }

    @Test
    fun speechLanguageMatchesJavaLocaleForLanguageTag() {
        assertEquals("pt", speechLanguage("pt-BR"))
        assertEquals("pt", speechLanguage("PT"))
        assertEquals("zh", speechLanguage("zh-Hans-CN"))
        assertEquals("", speechLanguage("pt_BR"))
        assertEquals("", speechLanguage("und"))
        assertEquals("", speechLanguage("x-foo"))
        assertEquals("", speechLanguage(""))
        assertEquals("", speechLanguage(null))
        assertEquals("he", speechLanguage("iw"))
        assertEquals("", speechLanguage("ab1"))
    }

    @Test
    fun testSessionIdCancellationProtection() = runTest {
        val chunker = chunker()
        chunker.startSession(10L)
        chunker.append("Session 10 text.", 10L)

        // Session 10 cancelled when session 11 starts
        chunker.startSession(11L)
        chunker.append("Session 11 text.", 10L) // Stale session 10 append
        chunker.append("Session 11 valid text.", 11L)
        chunker.finish(11L)

        val fullSpoken = producedChunks.joinToString(" ")
        assertTrue(!fullSpoken.contains("Session 11 text."), "Stale session 10 text rejected")
        assertTrue(fullSpoken.contains("Session 11 valid text."), "Session 11 text accepted")
    }

    /** The real defaults, with only the first-chunk policy changed. */
    private fun TestScope.policyChunker(policy: FirstChunkPolicy) = MultilingualSpeechChunker(
        config = SpeechChunkingConfig(firstChunk = policy),
        scope = backgroundScope,
        onChunkReady = { _, chunk -> producedChunks.add(chunk) },
    ).also { it.startSession(1L) }

    @Test
    fun wordsPolicySpeaksTheFirstWholeWordsBeforeAnyPunctuation() = runTest {
        val chunker = policyChunker(FirstChunkPolicy.WORDS)
        chunker.append("Isso é um note")
        assertEquals(emptyList(), producedChunks, "9 code points of whole words: still waiting")
        chunker.append("book da Dell, com")
        assertEquals(listOf("Isso é um notebook da Dell,"), producedChunks)
        chunker.append(" tela de 14 polegadas. Ele está ligado.")
        chunker.finish()
        assertEquals("Isso é um notebook da Dell, com tela de 14 polegadas. Ele está ligado.", producedChunks.joinToString(" "))
    }

    @Test
    fun wholeSentencePolicyWaitsThroughCommasAndPausesForTheSentenceEnd() = runTest {
        val chunker = policyChunker(FirstChunkPolicy.WHOLE_SENTENCE)
        chunker.append("Isso é um notebook da Dell, com tela de 14 polegadas")
        delay(2_000)
        assertEquals(emptyList(), producedChunks, "no cut at the comma, the preferred length or a pause")
        chunker.append(". Ele está ligado")
        delay(200)
        assertEquals(listOf("Isso é um notebook da Dell, com tela de 14 polegadas."), producedChunks)
        chunker.finish()
        assertEquals(listOf("Isso é um notebook da Dell, com tela de 14 polegadas.", "Ele está ligado"), producedChunks)
    }

    @Test
    fun clausePolicyStillStartsAtTheFirstComma() = runTest {
        val chunker = policyChunker(FirstChunkPolicy.CLAUSE)
        chunker.append("Isso é um notebook da Dell, com")
        assertEquals(listOf("Isso é um notebook da Dell,"), producedChunks)
    }
}
