package com.fersaiyan.cyanbridge.shared.assistant

import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Voice shortcuts: management phrases, validation, matching, storage and the configuration dialogue. */
class VoiceShortcutsTest {
    private var now = 1_000L

    private fun book(storage: InMemoryVoiceShortcutStorage = InMemoryVoiceShortcutStorage(), language: String = "pt-BR") =
        VoiceShortcutBook(storage, clock = { now++ }, languageTag = { language })

    @Test
    fun managementPhrases() {
        val cases = listOf(
            "configurar foto" to VoiceShortcutManagement.ConfigurePhoto,
            "Hey Cyan, configurar palavra de foto" to VoiceShortcutManagement.ConfigurePhoto,
            "configurar fotografia" to VoiceShortcutManagement.ConfigurePhoto,
            "mudar palavra da foto" to VoiceShortcutManagement.ConfigurePhoto,
            "set photo keyword" to VoiceShortcutManagement.ConfigurePhoto,
            "configure photo" to VoiceShortcutManagement.ConfigurePhoto,
            "configurar comando" to VoiceShortcutManagement.ConfigureCommand,
            "set up a command" to VoiceShortcutManagement.ConfigureCommand,
            "crear comando" to VoiceShortcutManagement.ConfigureCommand,
            "apagar comando validade" to VoiceShortcutManagement.DeleteCommand("validade"),
            "Apagar o comando Bom Dia." to VoiceShortcutManagement.DeleteCommand("bom dia"),
            "delete command expiry" to VoiceShortcutManagement.DeleteCommand("expiry"),
            "borrar comando caducidad" to VoiceShortcutManagement.DeleteCommand("caducidad"),
            "apagar comando" to VoiceShortcutManagement.DeleteCommand(null),
            "apagar palavra de foto pastel de queijo" to VoiceShortcutManagement.DeletePhotoKeyword("pastel de queijo"),
            "remover palavra-chave da foto pastel" to VoiceShortcutManagement.DeletePhotoKeyword("pastel"),
            "remove photo keyword snap" to VoiceShortcutManagement.DeletePhotoKeyword("snap"),
            "apagar palavra de foto" to VoiceShortcutManagement.DeletePhotoKeyword(null),
            "listar comandos" to VoiceShortcutManagement.ListAll,
            "quais são meus comandos" to VoiceShortcutManagement.ListAll,
            "list commands" to VoiceShortcutManagement.ListAll,
            "what are my commands" to VoiceShortcutManagement.ListAll,
            "¿Cuáles son mis comandos?" to VoiceShortcutManagement.ListAll,
        )
        cases.forEach { (text, expected) -> assertEquals(expected, VoiceShortcutManagement.parse(text), text) }
        listOf("configurar o alarme", "apagar a luz", "o que é um comando", "add photo to the album", "apagar foto", "foto")
            .forEach { assertNull(VoiceShortcutManagement.parse(it), it) }
    }

    @Test
    fun triggerValidation() {
        assertEquals(VoiceShortcutRules.Check.Ok("pastel de queijo"), VoiceShortcutRules.check("Pastel de queijo."))
        assertEquals(VoiceShortcutRules.Check.Ok("validade"), VoiceShortcutRules.check("Hey Cyan, validade"))
        assertEquals(VoiceShortcutRules.Check.Empty, VoiceShortcutRules.check(""))
        assertEquals(VoiceShortcutRules.Check.Empty, VoiceShortcutRules.check(" ?! "))
        assertIs<VoiceShortcutRules.Check.Question>(VoiceShortcutRules.check("o que é isso"))
        assertIs<VoiceShortcutRules.Check.Question>(VoiceShortcutRules.check("what is this"))
        assertIs<VoiceShortcutRules.Check.Question>(VoiceShortcutRules.check("que horas são"))
        assertIs<VoiceShortcutRules.Check.Reserved>(VoiceShortcutRules.check("modo live"))
        assertIs<VoiceShortcutRules.Check.Reserved>(VoiceShortcutRules.check("configurar foto"))
        assertIs<VoiceShortcutRules.Check.Reserved>(VoiceShortcutRules.check("listar comandos"))
        assertIs<VoiceShortcutRules.Check.Reserved>(VoiceShortcutRules.check("vai chover amanhã"))
        assertIs<VoiceShortcutRules.Check.TooLong>(VoiceShortcutRules.check("um dois três quatro cinco seis"))
        assertIs<VoiceShortcutRules.Check.BuiltIn>(VoiceShortcutRules.check("Foto"))
    }

    @Test
    fun customPhotoKeywordsMatchOnlyAtTheStart() {
        val shortcuts = book()
        shortcuts.addPhotoKeyword("pastel de queijo")
        assertEquals(
            ExplicitPhotoCommand.Photo("pastel de queijo", "qual a validade", custom = true),
            ExplicitPhotoCommand.parse("pastel de queijo qual a validade", shortcuts.photoKeywords()),
        )
        assertNull(ExplicitPhotoCommand.parse("eu comi pastel de queijo", shortcuts.photoKeywords()))
        assertIs<VoiceShortcutBook.Saved.AlreadyThere>(shortcuts.addPhotoKeyword("Pastel de Queijo"))
    }

    @Test
    fun commandsMatchLongestFirstAndKeepWhatFollowsAsDetail() {
        val shortcuts = book()
        shortcuts.addCommand("bom", "diga oi", photo = false)
        shortcuts.addCommand("bom dia", "me dê uma frase motivacional", photo = false)
        shortcuts.addCommand("validade", "qual a validade do produto na minha frente", photo = true)

        val match = shortcuts.matchCommand("Validade do leite")!!
        assertEquals("validade", match.shortcut.trigger)
        assertEquals("do leite", match.context)
        assertEquals(
            "qual a validade do produto na minha frente (detalhe do usuário: do leite)",
            VoiceShortcutTexts("pt-BR").withDetail(match.shortcut.prompt!!, match.context),
        )
        assertEquals("bom dia", shortcuts.matchCommand("Hey Cyan, bom dia flor")!!.shortcut.trigger)
        assertNull(shortcuts.matchCommand("bom dia")!!.context)
        assertNull(shortcuts.matchCommand("qual a validade disso"))
        // Commands win over photo keywords and normal questions in the SMART order.
        assertIs<SmartPreCheck.Command>(SmartPreChecks.classify("validade do leite", shortcuts, null, canTakePhoto = true))
        assertIs<SmartPreCheck.Photo>(SmartPreChecks.classify("foto, o que é isso", shortcuts, null, canTakePhoto = true))
        assertNull(SmartPreChecks.classify("qual a capital da França", shortcuts, null, canTakePhoto = true))
    }

    @Test
    fun theListSurvivesARestartAndIsCapped() {
        val storage = InMemoryVoiceShortcutStorage()
        val first = book(storage)
        first.addPhotoKeyword("pastel")
        first.addCommand("validade", "qual a validade", photo = true)
        val again = book(storage)
        assertEquals(first.entries.value, again.entries.value)
        assertEquals(listOf("pastel"), again.photoKeywords())
        assertTrue(again.commands().single().photo)

        repeat(VoiceShortcutBook.MAX_ENTRIES - 2) { again.addPhotoKeyword("palavra $it") }
        assertEquals(VoiceShortcutBook.Saved.Full, again.addPhotoKeyword("mais uma"))
        assertEquals(VoiceShortcutBook.MAX_ENTRIES, again.entries.value.size)
        // Replacing a command is allowed when full.
        assertIs<VoiceShortcutBook.Saved.Replaced>(again.addCommand("Validade", "outra pergunta", photo = false))

        // An unreadable stored list starts empty instead of crashing.
        assertTrue(book(InMemoryVoiceShortcutStorage("{not json")).entries.value.isEmpty())
    }

    @Test
    fun deletionByNameIgnoresCaseAndAccents() {
        val shortcuts = book()
        shortcuts.addCommand("café", "o que tem no cardápio", photo = false)
        val found = shortcuts.find(VoiceShortcutType.COMMAND, "CAFE")!!
        assertTrue(shortcuts.remove(found))
        assertTrue(shortcuts.entries.value.isEmpty())
        assertTrue(!shortcuts.remove(found))
    }

    @Test
    fun theListIsSpokenInTheAppLanguage() {
        val shortcuts = book()
        assertEquals("Você não tem atalhos de voz.", VoiceShortcutTexts("pt-BR").list(shortcuts.entries.value))
        shortcuts.addPhotoKeyword("pastel")
        shortcuts.addCommand("validade", "qual a validade do produto", photo = true)
        shortcuts.addCommand("bom dia", "me dê uma frase motivacional", photo = false)
        assertEquals(
            "Palavras de foto: pastel. Comandos: 'validade', com foto: qual a validade do produto; 'bom dia': me dê uma frase motivacional.",
            VoiceShortcutTexts("pt-BR").list(shortcuts.entries.value),
        )
        assertTrue(VoiceShortcutTexts("en").list(shortcuts.entries.value).startsWith("Photo keywords: pastel. Commands:"))
    }

    // ── The dialogue ──

    private class FakeVoice(vararg answers: String?) : VoiceShortcutDialogueVoice {
        val heard = ArrayDeque(answers.toList())
        val spoken = mutableListOf<String>()
        val listens = mutableListOf<Long>()

        override suspend fun speakAndWait(text: String) {
            spoken += text
        }

        override suspend fun listen(onsetMs: Long, maxMs: Long): String? {
            listens += maxMs
            return heard.removeFirstOrNull()
        }
    }

    private suspend fun dialogue(shortcuts: VoiceShortcutBook, voice: FakeVoice, action: VoiceShortcutManagement) =
        VoiceShortcutDialogue(shortcuts, voice, defaultImageQuestion = { "Descreva o que está na minha frente" }).run(action)

    @Test
    fun aCommandIsMadeInTwoSteps() = runTest {
        val shortcuts = book()
        val voice = FakeVoice("Validade.", "Foto, qual a validade do produto na minha frente?")
        val final = dialogue(shortcuts, voice, VoiceShortcutManagement.ConfigureCommand)

        assertEquals(
            "Pronto. Quando disser 'validade', vou tirar uma foto e perguntar: qual a validade do produto na minha frente.",
            final,
        )
        assertEquals(listOf(VoiceShortcutTexts("pt").askCommandTrigger, VoiceShortcutTexts("pt").askCommandPrompt), voice.spoken)
        // The trigger is short; the prompt may take up to 30 s.
        assertEquals(listOf(10_000L, 30_000L), voice.listens)
        val command = shortcuts.commands().single()
        assertEquals(VoiceShortcut(VoiceShortcutType.COMMAND, "validade", "qual a validade do produto na minha frente?", photo = true, createdAt = command.createdAt), command)
    }

    @Test
    fun aVoiceOnlyCommandAndReplacingOne() = runTest {
        val shortcuts = book()
        dialogue(shortcuts, FakeVoice("bom dia", "me dê uma frase motivacional"), VoiceShortcutManagement.ConfigureCommand)
        assertTrue(!shortcuts.commands().single().photo)
        val final = dialogue(shortcuts, FakeVoice("Bom dia", "diga a previsão do tempo"), VoiceShortcutManagement.ConfigureCommand)
        assertEquals("Pronto, substituí o comando 'bom dia'. Quando disser 'bom dia', vou perguntar: diga a previsão do tempo.", final)
        assertEquals("diga a previsão do tempo", shortcuts.commands().single().prompt)
    }

    @Test
    fun silenceOrAnInvalidWordChangesNothing() = runTest {
        val shortcuts = book()
        assertEquals(VoiceShortcutTexts("pt").nothingHeard, dialogue(shortcuts, FakeVoice(null), VoiceShortcutManagement.ConfigureCommand))
        assertEquals(VoiceShortcutTexts("pt").noPrompt, dialogue(shortcuts, FakeVoice("validade", null), VoiceShortcutManagement.ConfigureCommand))
        val question = dialogue(shortcuts, FakeVoice("o que é isso"), VoiceShortcutManagement.ConfigureCommand)
        assertTrue(question.contains("parece o começo de uma pergunta"), question)
        val long = dialogue(shortcuts, FakeVoice("um dois três quatro cinco seis"), VoiceShortcutManagement.ConfigurePhoto)
        assertTrue(long.contains("até 4 palavras"), long)
        assertTrue(shortcuts.entries.value.isEmpty())
    }

    @Test
    fun aPhotoKeywordIsSavedAndConfirmed() = runTest {
        val shortcuts = book()
        val voice = FakeVoice("Pastel de queijo.")
        assertEquals("Pronto. Para tirar foto, diga: Hey Cyan, pastel de queijo, e a sua pergunta.", dialogue(shortcuts, voice, VoiceShortcutManagement.ConfigurePhoto))
        assertEquals(listOf("Certo. Diga a palavra-chave para tirar foto depois do bipe."), voice.spoken)
        assertEquals(listOf("pastel de queijo"), shortcuts.photoKeywords())
    }

    @Test
    fun deletingAndListingByVoice() = runTest {
        val shortcuts = book()
        shortcuts.addCommand("validade", "qual a validade", photo = true)
        val missingName = dialogue(shortcuts, FakeVoice(), VoiceShortcutManagement.DeleteCommand(null))
        assertTrue(missingName.startsWith("Diga qual apagar") && missingName.contains("'validade'"), missingName)
        val notFound = dialogue(shortcuts, FakeVoice(), VoiceShortcutManagement.DeleteCommand("xis"))
        assertTrue(notFound.startsWith("Não encontrei 'xis'.") && notFound.contains("'validade'"), notFound)
        assertEquals("Apaguei o comando 'validade'.", dialogue(shortcuts, FakeVoice(), VoiceShortcutManagement.DeleteCommand("Validade")))
        assertEquals("Você não tem atalhos de voz.", dialogue(shortcuts, FakeVoice(), VoiceShortcutManagement.ListAll))
    }

    // ── 2026-11-30 device log: commands that need a photo, doubled words, a misheard "listar" ──

    @Test
    fun aPromptAboutThePhotoTakesOneEvenWithoutAKeywordFirst() = runTest {
        val shortcuts = book()
        dialogue(shortcuts, FakeVoice("Texto", "Transcreva o texto na foto"), VoiceShortcutManagement.ConfigureCommand)
        dialogue(shortcuts, FakeVoice("Cor foto", "Qual é a cor do que eu estou segurando"), VoiceShortcutManagement.ConfigureCommand)
        dialogue(shortcuts, FakeVoice("Bom dia", "Me dê uma frase motivacional"), VoiceShortcutManagement.ConfigureCommand)

        val photo = shortcuts.commands().associate { it.trigger to it.photo }
        assertEquals(mapOf("texto" to true, "cor foto" to true, "bom dia" to false), photo)
        // The prompt is kept whole when no keyword starts it.
        assertEquals("Transcreva o texto na foto", shortcuts.find(VoiceShortcutType.COMMAND, "texto")?.prompt)
    }

    @Test
    fun needsPhotoRule() {
        assertTrue(VoiceShortcutRules.needsPhoto("leitura", "Leia o que tem na foto"))
        assertTrue(VoiceShortcutRules.needsPhoto("cor foto", "qual a cor"))
        assertTrue(VoiceShortcutRules.needsPhoto("image", "describe the image"))
        assertEquals(false, VoiceShortcutRules.needsPhoto("piada", "conte uma piada curta"))
        assertEquals(false, VoiceShortcutRules.needsPhoto("bom dia", null))
    }

    @Test
    fun aDoubledFirstWordStillMatches() {
        val shortcuts = book()
        shortcuts.addCommand("cor foto", "Qual é a cor", photo = true)
        assertEquals("cor foto", shortcuts.matchCommand("Cor cor foto")?.shortcut?.trigger)
        assertEquals("cor foto", shortcuts.matchCommand("Hey Cyan, cor foto")?.shortcut?.trigger)
        assertNull(shortcuts.matchCommand("cor cor"))
    }

    @Test
    fun aShortPhraseEndingInCommandsLists() {
        listOf("Tar comandos", "comandos", "mostra comandos").forEach {
            assertEquals(VoiceShortcutManagement.ListAll, VoiceShortcutManagement.parse(it), it)
        }
        assertEquals(VoiceShortcutManagement.ConfigureCommand, VoiceShortcutManagement.parse("configurar comandos"))
        assertNull(VoiceShortcutManagement.parse("quantos comandos de voz existem no mundo"))
    }

    @Test
    fun thePhotoOfACommandCanBeSwitched() {
        val storage = InMemoryVoiceShortcutStorage()
        val shortcuts = book(storage)
        shortcuts.addCommand("texto", "Transcreva o texto", photo = false)
        val command = shortcuts.commands().single()
        assertTrue(shortcuts.setPhoto(command, true))
        assertEquals(true, shortcuts.commands().single().photo)
        // Kept: a new book on the same storage reads it back.
        assertEquals(true, book(storage).commands().single().photo)
        assertEquals(false, shortcuts.setPhoto(command, true), "the old copy is gone")
    }
}
