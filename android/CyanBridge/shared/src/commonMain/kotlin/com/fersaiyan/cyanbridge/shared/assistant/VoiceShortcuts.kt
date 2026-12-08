package com.fersaiyan.cyanbridge.shared.assistant

import com.fersaiyan.cyanbridge.shared.live.LiveVoiceCommand
import com.fersaiyan.cyanbridge.shared.platform.platformCurrentTimeMillis
import com.fersaiyan.cyanbridge.shared.platform.platformLanguageTag
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json

/**
 * Voice shortcuts, made and managed by voice ("Hey Cyan, configurar foto", "configurar comando", "apagar comando X",
 * "listar comandos") and listed in Settings:
 * - [VoiceShortcutType.PHOTO_KEYWORD]: an extra photo keyword, used like "foto" ([ExplicitPhotoCommand]);
 * - [VoiceShortcutType.COMMAND]: a trigger that runs a fixed [VoiceShortcut.prompt]; with [VoiceShortcut.photo] it takes
 *   one glasses photo and asks the prompt about it.
 * [VoiceShortcut.trigger] is kept as the recognizer wrote it (lowercase, punctuation removed); matching ignores case and
 * accents and only looks at the start of a transcript, longest trigger first.
 */
@Serializable
enum class VoiceShortcutType { PHOTO_KEYWORD, COMMAND }

@Serializable
data class VoiceShortcut(
    val type: VoiceShortcutType,
    val trigger: String,
    /** COMMAND: the question to ask (the photo keyword already taken off when [photo]); null asks the default image question. */
    val prompt: String? = null,
    val photo: Boolean = false,
    val createdAt: Long = 0L,
)

/** Where the list is kept (shared prefs on iOS, memory in tests). */
interface VoiceShortcutStorage {
    fun load(): String?

    fun save(json: String?)
}

class InMemoryVoiceShortcutStorage(var json: String? = null) : VoiceShortcutStorage {
    override fun load(): String? = json

    override fun save(json: String?) {
        this.json = json
    }
}

/** A command at the start of a transcript; [context] is what was said after its trigger. */
data class VoiceCommandMatch(val shortcut: VoiceShortcut, val context: String?)

class VoiceShortcutBook(
    private val storage: VoiceShortcutStorage,
    private val clock: () -> Long = ::platformCurrentTimeMillis,
    val languageTag: () -> String = ::platformLanguageTag,
    private val log: (String) -> Unit = {},
) {
    private val _entries = MutableStateFlow(read())

    /** Every shortcut, oldest first (Settings observes it). */
    val entries: StateFlow<List<VoiceShortcut>> = _entries.asStateFlow()

    sealed interface Saved {
        data class Added(val shortcut: VoiceShortcut) : Saved

        /** A command with the same trigger was replaced. */
        data class Replaced(val shortcut: VoiceShortcut, val previous: VoiceShortcut) : Saved

        /** The same photo keyword already existed. */
        data class AlreadyThere(val shortcut: VoiceShortcut) : Saved

        data object Full : Saved
    }

    fun photoKeywords(): List<String> = entries.value.filter { it.type == VoiceShortcutType.PHOTO_KEYWORD }.map { it.trigger }

    fun commands(): List<VoiceShortcut> = entries.value.filter { it.type == VoiceShortcutType.COMMAND }

    /** Re-reads the stored list (another screen may have changed it). */
    fun reload() {
        _entries.value = read()
    }

    fun addPhotoKeyword(trigger: String): Saved {
        find(VoiceShortcutType.PHOTO_KEYWORD, trigger)?.let { return Saved.AlreadyThere(it) }
        if (entries.value.size >= MAX_ENTRIES) return Saved.Full
        val shortcut = VoiceShortcut(VoiceShortcutType.PHOTO_KEYWORD, trigger, createdAt = clock())
        write(entries.value + shortcut)
        log("Voice shortcuts: photo keyword \"$trigger\" added")
        return Saved.Added(shortcut)
    }

    fun addCommand(trigger: String, prompt: String?, photo: Boolean): Saved {
        val shortcut = VoiceShortcut(VoiceShortcutType.COMMAND, trigger, prompt, photo, clock())
        val previous = find(VoiceShortcutType.COMMAND, trigger)
        if (previous != null) {
            write(entries.value.map { if (it === previous) shortcut else it })
            log("Voice shortcuts: command \"$trigger\" replaced (photo=$photo): $prompt")
            return Saved.Replaced(shortcut, previous)
        }
        if (entries.value.size >= MAX_ENTRIES) return Saved.Full
        write(entries.value + shortcut)
        log("Voice shortcuts: command \"$trigger\" added (photo=$photo): $prompt")
        return Saved.Added(shortcut)
    }

    /** The shortcut of [type] whose trigger is [name] (case and accents ignored). */
    fun find(type: VoiceShortcutType, name: String): VoiceShortcut? {
        val key = SpokenText.plain(name)
        if (key.isEmpty()) return null
        return entries.value.firstOrNull { it.type == type && SpokenText.plain(it.trigger) == key }
    }

    /** Turns a command's photo on or off (Settings ▸ Voice commands); false when it is gone. */
    fun setPhoto(shortcut: VoiceShortcut, photo: Boolean): Boolean {
        if (shortcut.type != VoiceShortcutType.COMMAND || entries.value.none { it == shortcut }) return false
        if (shortcut.photo == photo) return true
        write(entries.value.map { if (it == shortcut) it.copy(photo = photo) else it })
        log("Voice shortcuts: command \"${shortcut.trigger}\" photo=$photo")
        return true
    }

    fun remove(shortcut: VoiceShortcut): Boolean {
        val left = entries.value.filterNot { it == shortcut }
        if (left.size == entries.value.size) return false
        write(left)
        log("Voice shortcuts: ${shortcut.type} \"${shortcut.trigger}\" removed")
        return true
    }

    /** The command whose trigger starts [transcript] (after the wake words), longest first. */
    fun matchCommand(transcript: String): VoiceCommandMatch? {
        val commands = commands()
        if (commands.isEmpty()) return null
        val words = SpokenText.words(transcript)
        val first = SpokenText.firstContentWord(words)
        val phrases = commands
            .map { it to SpokenText.words(it.trigger).map { w -> w.plain } }
            .filter { it.second.isNotEmpty() }
            .sortedByDescending { it.second.size }
        // The recognizer sometimes doubles the first word ("cor cor foto", 2026-11-30): try once without it.
        val starts = listOfNotNull(first, (first + 1).takeIf { words.getOrNull(first)?.plain == words.getOrNull(it)?.plain })
        for (start in starts) {
            phrases.firstOrNull { SpokenText.startsWith(words, start, it.second) }
                ?.let { (shortcut, phrase) -> return VoiceCommandMatch(shortcut, SpokenText.rest(transcript, words, start + phrase.size)) }
        }
        return null
    }

    private fun read(): List<VoiceShortcut> = storage.load()?.takeIf { it.isNotBlank() }?.let { json ->
        runCatching { JSON.decodeFromString(LIST, json) }.getOrElse {
            log("Voice shortcuts: stored list unreadable (${it.message}); starting empty")
            emptyList()
        }
    }.orEmpty()

    private fun write(list: List<VoiceShortcut>) {
        storage.save(if (list.isEmpty()) null else JSON.encodeToString(LIST, list))
        _entries.value = list
    }

    companion object {
        const val MAX_ENTRIES = 20
        private val JSON = Json { ignoreUnknownKeys = true; encodeDefaults = true }
        private val LIST = ListSerializer(VoiceShortcut.serializer())
    }
}

/** Checks a spoken trigger (a photo keyword or a command's word). */
object VoiceShortcutRules {
    const val MAX_TRIGGER_WORDS = 4
    const val MAX_PROMPT_CHARS = 500

    sealed interface Check {
        data class Ok(val trigger: String) : Check

        data object Empty : Check

        data class TooLong(val trigger: String) : Check

        /** A phrase the assistant already uses (management, Live, time, weather, a web search). */
        data class Reserved(val trigger: String) : Check

        /** Starts like a question ("o que", "what", "cuál"). */
        data class Question(val trigger: String) : Check

        /** Already a built-in photo keyword ("foto"). */
        data class BuiltIn(val trigger: String) : Check
    }

    /** Lowercase, accents kept, punctuation removed, single spaces; the wake words at the start dropped. */
    fun clean(heard: String): String {
        val words = SpokenText.words(heard)
        return words.drop(SpokenText.firstContentWord(words)).joinToString(" ") { it.spoken }
    }

    /**
     * Whether a new command takes a photo: its prompt starts with a photo keyword ("foto, qual a validade"), or the
     * trigger or prompt names a photo or image ("texto na foto", "cor foto"), or the prompt asks about the view
     * ([TranscriptVisionIntent]: "qual é a cor do que eu estou segurando"). 2026-11-30: "Transcreva o texto na foto"
     * was saved without a photo and answered "I can't see any image".
     */
    fun needsPhoto(trigger: String, prompt: String?, photoKeywords: List<String> = emptyList()): Boolean {
        if (prompt != null && ExplicitPhotoCommand.parse(prompt, photoKeywords) is ExplicitPhotoCommand.Photo) return true
        val words = SpokenText.words(trigger).map { it.plain } + SpokenText.words(prompt.orEmpty()).map { it.plain }
        if (words.any { it in PHOTO_WORDS }) return true
        return prompt != null && TranscriptVisionIntent.needsCamera(prompt)
    }

    private val PHOTO_WORDS = setOf(
        "foto", "fotos", "fotografia", "imagem", "imagens", "camera", "photo", "photos", "picture", "pictures", "image",
        "images", "pic", "imagen", "imagenes", "camara",
    )

    fun check(heard: String?): Check {
        val trigger = clean(heard.orEmpty())
        if (trigger.isEmpty()) return Check.Empty
        val words = SpokenText.words(trigger).map { it.plain }
        if (words.size > MAX_TRIGGER_WORDS) return Check.TooLong(trigger)
        if (ExplicitPhotoCommand.isBuiltInKeyword(trigger)) return Check.BuiltIn(trigger)
        if (words.first() in QUESTION_STARTS || words.take(2).joinToString(" ") in QUESTION_PAIRS) return Check.Question(trigger)
        val reserved = words.first() in RESERVED_FIRST_WORDS ||
            VoiceShortcutManagement.parse(trigger) != null ||
            LiveVoiceCommand.isStartLive(trigger) ||
            LocalIntentClassifier.classify(trigger) != null ||
            ExplicitPhotoCommand.parse(trigger) is ExplicitPhotoCommand.Web
        return if (reserved) Check.Reserved(trigger) else Check.Ok(trigger)
    }

    private val QUESTION_STARTS = setOf(
        "que", "qual", "quais", "como", "quando", "onde", "quem", "porque", "quanto", "quantos", "quantas", "quanta",
        "what", "whats", "how", "when", "where", "who", "why", "which", "is", "are", "do", "does", "can", "could",
        "would", "will", "should", "cual", "cuales", "cuando", "donde", "quien", "cuanto", "cuantos", "cuantas",
    )
    private val QUESTION_PAIRS = setOf("o que", "por que", "pra que", "para que", "what s", "a que", "en que", "de que")

    /** Management verbs a trigger must not start with ("configurar …", "apagar …", "listar …"). */
    private val RESERVED_FIRST_WORDS = setOf(
        "configurar", "configure", "setup", "apagar", "remover", "remove", "excluir", "deletar", "delete", "borrar",
        "eliminar", "listar", "list",
    )
}

/** The management phrases of the voice shortcuts. */
sealed interface VoiceShortcutManagement {
    data object ConfigurePhoto : VoiceShortcutManagement

    data object ConfigureCommand : VoiceShortcutManagement

    /** [name] null when the phrase named no command. */
    data class DeleteCommand(val name: String?) : VoiceShortcutManagement

    data class DeletePhotoKeyword(val name: String?) : VoiceShortcutManagement

    data object ListAll : VoiceShortcutManagement

    companion object {
        private val CONFIGURE = setOf(
            "configurar", "configura", "configure", "set", "setup", "criar", "crie", "cria", "create", "adicionar", "adicione",
            "add", "mudar", "muda", "mude", "change", "definir", "defina", "crear", "crea", "agregar", "anadir", "cambiar",
            "novo", "nova", "new", "nuevo", "nueva",
        )
        private val DELETE = setOf(
            "apagar", "apaga", "apague", "remover", "remove", "remova", "excluir", "exclua", "exclui", "deletar", "delete",
            "deleta", "borrar", "borra", "eliminar", "elimina", "quitar", "quita",
        )
        private val ARTICLES = setOf("o", "a", "um", "uma", "the", "an", "my", "meu", "minha", "el", "la", "un", "una", "mi", "up", "novo", "nova", "new", "nuevo", "nueva")
        private val COMMAND_NOUNS = setOf("comando", "comandos", "command", "commands", "atalho", "atalhos", "shortcut", "macro", "atajo")
        private val KEYWORD_WORDS = setOf("palavra", "palavras", "chave", "keyword", "keywords", "palabra", "clave", "de", "da", "do", "for", "para", "the", "word")
        private val PHOTO_NOUNS = setOf("foto", "fotografia", "photo", "picture", "camera", "fotos", "photos")
        private val LIST = Regex(
            """^(?:(?:listar|lista|liste|list|mostrar|mostre|show|tell me)(?: (?:os|as|meus|minhas|my|mis|the|all|todos|todas|de|los|las|me))* (?:comandos|commands|atalhos|shortcuts|atajos)|""" +
                """(?:quais|qual) (?:sao |e )?(?:os )?(?:meus )?(?:comandos|atalhos)(?: eu tenho)?|(?:meus|my|mis) (?:comandos|commands|atalhos|shortcuts|atajos)|""" +
                """what are my (?:commands|shortcuts)|which commands do i have|cuales son mis (?:comandos|atajos)|que comandos tengo|quais comandos eu tenho)$""",
        )

        /** The management phrase at the start of [transcript] (after the wake words), or null. */
        fun parse(transcript: String): VoiceShortcutManagement? {
            val all = SpokenText.words(transcript)
            val first = SpokenText.firstContentWord(all)
            val words = all.drop(first)
            if (words.isEmpty()) return null
            val plain = words.map { it.plain }
            if (LIST.matches(plain.joinToString(" "))) return ListAll
            val verb = plain[0]
            var i = 1
            if (verb in CONFIGURE) {
                if (plain.size > 7) return null
                while (i < plain.size && plain[i] in ARTICLES) i++
                if (plain.getOrNull(i) in COMMAND_NOUNS) return ConfigureCommand
                while (i < plain.size && plain[i] in KEYWORD_WORDS) i++
                if (plain.getOrNull(i) !in PHOTO_NOUNS) return null
                // Only keyword words may follow ("set photo keyword"), not "add photo to the album".
                return if (plain.drop(i + 1).all { it in KEYWORD_WORDS }) ConfigurePhoto else null
            }
            if (verb in DELETE) {
                while (i < plain.size && plain[i] in ARTICLES) i++
                if (plain.getOrNull(i) in COMMAND_NOUNS) return DeleteCommand(name(transcript, all, first + i + 1))
                val start = i
                while (i < plain.size && plain[i] in KEYWORD_WORDS) i++
                if (plain.getOrNull(i) !in PHOTO_NOUNS) return null
                // "palavra de foto" / "photo keyword": the keyword words before or after the noun.
                i++
                val hadKeywordWord = i - 1 > start
                while (i < plain.size && plain[i] in setOf("keyword", "palavra", "chave", "palabra", "clave", "word")) i++
                return if (hadKeywordWord || i > start + 1) DeletePhotoKeyword(name(transcript, all, first + i)) else null
            }
            // A short phrase ending in "comandos" is the list even when its verb was misheard ("Tar comandos",
            // 2026-11-30, the start of "listar" cut off).
            if (plain.size <= 3 && plain.last() in LIST_NOUNS) return ListAll
            return null
        }

        private val LIST_NOUNS = setOf("comandos", "commands", "atalhos", "shortcuts", "atajos")

        private fun name(transcript: String, words: List<SpokenWord>, index: Int): String? =
            SpokenText.rest(transcript, words, index)?.let(VoiceShortcutRules::clean)?.takeIf { it.isNotBlank() }
    }
}

/** The dialogue's voice: speak a line and wait until it was spoken, then listen after the tone. */
interface VoiceShortcutDialogueVoice {
    suspend fun speakAndWait(text: String)

    /** The transcript, or null when nothing was said within [onsetMs]. */
    suspend fun listen(onsetMs: Long, maxMs: Long): String?
}

/**
 * Runs one management phrase: asks for what it needs, saves and returns the final sentence (spoken by the caller and
 * kept in the Glasses chat). Silence or an invalid phrase changes nothing.
 */
class VoiceShortcutDialogue(
    private val book: VoiceShortcutBook,
    private val voice: VoiceShortcutDialogueVoice,
    private val defaultImageQuestion: () -> String,
    private val log: (String) -> Unit = {},
    private val onsetMs: Long = 6_000L,
    private val triggerMaxMs: Long = 10_000L,
    private val promptMaxMs: Long = 30_000L,
) {
    suspend fun run(action: VoiceShortcutManagement): String {
        val texts = VoiceShortcutTexts(book.languageTag())
        log("Voice shortcuts: $action")
        return when (action) {
            VoiceShortcutManagement.ConfigurePhoto -> configurePhoto(texts)
            VoiceShortcutManagement.ConfigureCommand -> configureCommand(texts)
            is VoiceShortcutManagement.DeleteCommand -> delete(texts, VoiceShortcutType.COMMAND, action.name)
            is VoiceShortcutManagement.DeletePhotoKeyword -> delete(texts, VoiceShortcutType.PHOTO_KEYWORD, action.name)
            VoiceShortcutManagement.ListAll -> texts.list(book.entries.value)
        }.also { log("Voice shortcuts: → $it") }
    }

    private suspend fun ask(text: String, maxMs: Long): String? {
        voice.speakAndWait(text)
        return voice.listen(onsetMs, maxMs)?.trim()?.takeIf { it.isNotEmpty() }.also { log("Voice shortcuts: heard \"${it ?: "(silence)"}\"") }
    }

    private suspend fun configurePhoto(texts: VoiceShortcutTexts): String {
        val heard = ask(texts.askPhotoKeyword, triggerMaxMs) ?: return texts.nothingHeard
        return when (val check = VoiceShortcutRules.check(heard)) {
            is VoiceShortcutRules.Check.Ok -> when (val saved = book.addPhotoKeyword(check.trigger)) {
                is VoiceShortcutBook.Saved.Added -> texts.photoKeywordSaved(check.trigger)
                is VoiceShortcutBook.Saved.AlreadyThere -> texts.photoKeywordExists(saved.shortcut.trigger)
                is VoiceShortcutBook.Saved.Replaced -> texts.photoKeywordSaved(check.trigger)
                VoiceShortcutBook.Saved.Full -> texts.full
            }
            else -> texts.invalid(check)
        }
    }

    private suspend fun configureCommand(texts: VoiceShortcutTexts): String {
        val heard = ask(texts.askCommandTrigger, triggerMaxMs) ?: return texts.nothingHeard
        val trigger = when (val check = VoiceShortcutRules.check(heard)) {
            is VoiceShortcutRules.Check.Ok -> check.trigger
            else -> return texts.invalid(check)
        }
        val spoken = ask(texts.askCommandPrompt, promptMaxMs)?.take(VoiceShortcutRules.MAX_PROMPT_CHARS)
            ?: return texts.noPrompt
        // A prompt starting with a photo keyword takes a photo and asks the rest ("foto, qual a validade" → "qual a validade").
        val keyword = ExplicitPhotoCommand.parse(spoken, book.photoKeywords()) as? ExplicitPhotoCommand.Photo
        val prompt = if (keyword != null) keyword.question else spoken
        // Also when it names a photo or asks about the view ("transcreva o texto na foto", "qual a cor disto").
        val photo = keyword != null || VoiceShortcutRules.needsPhoto(trigger, spoken, book.photoKeywords())
        val question = prompt ?: defaultImageQuestion()
        return when (val saved = book.addCommand(trigger, prompt, photo)) {
            is VoiceShortcutBook.Saved.Added -> texts.commandSaved(trigger, photo, question, replaced = false)
            is VoiceShortcutBook.Saved.Replaced -> texts.commandSaved(trigger, photo, question, replaced = true)
            is VoiceShortcutBook.Saved.AlreadyThere -> texts.commandSaved(saved.shortcut.trigger, photo, question, replaced = true)
            VoiceShortcutBook.Saved.Full -> texts.full
        }
    }

    private fun delete(texts: VoiceShortcutTexts, type: VoiceShortcutType, name: String?): String {
        val all = book.entries.value
        if (name == null) return texts.whichOne(type) + " " + texts.list(all)
        val shortcut = book.find(type, name) ?: return texts.notFound(name) + " " + texts.list(all)
        book.remove(shortcut)
        return texts.deleted(shortcut)
    }
}

/** The voice shortcut sentences and Settings labels in the app language (pt, en, es; English otherwise). */
class VoiceShortcutTexts(languageTag: String) {
    private val language = languageTag.substringBefore('-').substringBefore('_').lowercase().let { if (it in setOf("pt", "es")) it else "en" }

    private fun t(pt: String, en: String, es: String) = when (language) {
        "pt" -> pt
        "es" -> es
        else -> en
    }

    val askPhotoKeyword get() = t(
        "Certo. Diga a palavra-chave para tirar foto depois do bipe.",
        "Okay. Say the photo keyword after the beep.",
        "Vale. Di la palabra clave para tomar una foto después del pitido.",
    )
    val askCommandTrigger get() = t(
        "Certo. Diga a palavra do novo comando depois do bipe.",
        "Okay. Say the word for the new command after the beep.",
        "Vale. Di la palabra del nuevo comando después del pitido.",
    )
    val askCommandPrompt get() = t("Agora diga o que ele faz.", "Now say what it does.", "Ahora di qué hace.")
    val nothingHeard get() = t(
        "Não ouvi nada, então nada mudou.",
        "I didn't hear anything, so nothing changed.",
        "No oí nada, así que no cambió nada.",
    )
    val noPrompt get() = t(
        "Não ouvi o que o comando faz, então nada mudou.",
        "I didn't hear what the command does, so nothing changed.",
        "No oí qué hace el comando, así que no cambió nada.",
    )
    val full get() = t(
        "Você já tem ${VoiceShortcutBook.MAX_ENTRIES} atalhos. Apague um antes de criar outro.",
        "You already have ${VoiceShortcutBook.MAX_ENTRIES} shortcuts. Delete one before adding another.",
        "Ya tienes ${VoiceShortcutBook.MAX_ENTRIES} atajos. Borra uno antes de crear otro.",
    )

    fun photoKeywordSaved(keyword: String) = t(
        "Pronto. Para tirar foto, diga: Hey Cyan, $keyword, e a sua pergunta.",
        "Done. To take a photo, say: Hey Cyan, $keyword, and your question.",
        "Listo. Para tomar una foto, di: Hey Cyan, $keyword, y tu pregunta.",
    )

    fun photoKeywordExists(keyword: String) = t(
        "A palavra de foto '$keyword' já existe.",
        "The photo keyword '$keyword' is already set.",
        "La palabra de foto '$keyword' ya existe.",
    )

    fun commandSaved(trigger: String, photo: Boolean, question: String, replaced: Boolean): String {
        val q = question.trim().trimEnd('.', '?', '!')
        val start = if (replaced) {
            t("Pronto, substituí o comando '$trigger'.", "Done, I replaced the command '$trigger'.", "Listo, reemplacé el comando '$trigger'.")
        } else {
            t("Pronto.", "Done.", "Listo.")
        }
        val rest = if (photo) {
            t("Quando disser '$trigger', vou tirar uma foto e perguntar: $q.", "When you say '$trigger', I'll take a photo and ask: $q.", "Cuando digas '$trigger', tomaré una foto y preguntaré: $q.")
        } else {
            t("Quando disser '$trigger', vou perguntar: $q.", "When you say '$trigger', I'll ask: $q.", "Cuando digas '$trigger', preguntaré: $q.")
        }
        return "$start $rest"
    }

    fun invalid(check: VoiceShortcutRules.Check): String = when (check) {
        is VoiceShortcutRules.Check.Ok -> ""
        VoiceShortcutRules.Check.Empty -> nothingHeard
        is VoiceShortcutRules.Check.TooLong -> t(
            "'${check.trigger}' é longo demais: use até ${VoiceShortcutRules.MAX_TRIGGER_WORDS} palavras. Nada mudou.",
            "'${check.trigger}' is too long: use up to ${VoiceShortcutRules.MAX_TRIGGER_WORDS} words. Nothing changed.",
            "'${check.trigger}' es demasiado largo: usa hasta ${VoiceShortcutRules.MAX_TRIGGER_WORDS} palabras. No cambió nada.",
        )
        is VoiceShortcutRules.Check.Reserved -> t(
            "'${check.trigger}' já é um comando do assistente. Escolha outra palavra.",
            "'${check.trigger}' is already an assistant command. Choose another word.",
            "'${check.trigger}' ya es un comando del asistente. Elige otra palabra.",
        )
        is VoiceShortcutRules.Check.Question -> t(
            "'${check.trigger}' parece o começo de uma pergunta. Escolha outra palavra.",
            "'${check.trigger}' sounds like the start of a question. Choose another word.",
            "'${check.trigger}' parece el comienzo de una pregunta. Elige otra palabra.",
        )
        is VoiceShortcutRules.Check.BuiltIn -> t(
            "'${check.trigger}' já tira foto sem configurar nada.",
            "'${check.trigger}' already takes a photo, no setup needed.",
            "'${check.trigger}' ya toma una foto sin configurar nada.",
        )
    }

    fun whichOne(type: VoiceShortcutType) = if (type == VoiceShortcutType.COMMAND) {
        t("Diga qual apagar, por exemplo: apagar comando validade.", "Say which one, for example: delete command expiry.", "Di cuál, por ejemplo: borrar comando caducidad.")
    } else {
        t("Diga qual apagar, por exemplo: apagar palavra de foto pastel.", "Say which one, for example: remove photo keyword snap.", "Di cuál, por ejemplo: borrar palabra de foto pastel.")
    }

    fun notFound(name: String) = t("Não encontrei '$name'.", "I couldn't find '$name'.", "No encontré '$name'.")

    fun deleted(shortcut: VoiceShortcut) = if (shortcut.type == VoiceShortcutType.COMMAND) {
        t("Apaguei o comando '${shortcut.trigger}'.", "I deleted the command '${shortcut.trigger}'.", "Borré el comando '${shortcut.trigger}'.")
    } else {
        t("Apaguei a palavra de foto '${shortcut.trigger}'.", "I removed the photo keyword '${shortcut.trigger}'.", "Borré la palabra de foto '${shortcut.trigger}'.")
    }

    /** The spoken list: photo keywords, then commands with a short prompt; "none" when empty. */
    fun list(entries: List<VoiceShortcut>): String {
        val keywords = entries.filter { it.type == VoiceShortcutType.PHOTO_KEYWORD }.map { it.trigger }
        val commands = entries.filter { it.type == VoiceShortcutType.COMMAND }
        if (keywords.isEmpty() && commands.isEmpty()) {
            return t("Você não tem atalhos de voz.", "You have no voice shortcuts.", "No tienes atajos de voz.")
        }
        val parts = mutableListOf<String>()
        if (keywords.isNotEmpty()) parts += t("Palavras de foto: ", "Photo keywords: ", "Palabras de foto: ") + keywords.joinToString(", ") + "."
        if (commands.isNotEmpty()) {
            parts += t("Comandos: ", "Commands: ", "Comandos: ") + commands.joinToString("; ") { command ->
                val prompt = short(command.prompt ?: t("descrever a foto", "describe the photo", "describir la foto"))
                "'${command.trigger}'" + if (command.photo) t(", com foto: ", ", with a photo: ", ", con foto: ") + prompt else ": $prompt"
            } + "."
        }
        return parts.joinToString(" ")
    }

    /** What the user said after a command's trigger, added to its prompt. */
    fun withDetail(prompt: String, detail: String?): String =
        if (detail.isNullOrBlank()) prompt else "$prompt (" + t("detalhe do usuário", "user detail", "detalle del usuario") + ": $detail)"

    // ── Settings ──

    val settingsTitle get() = t("Atalhos de voz", "Voice shortcuts", "Atajos de voz")
    val settingsPhotoKeywords get() = t("Palavras de foto", "Photo keywords", "Palabras de foto")
    val settingsCommands get() = t("Comandos", "Commands", "Comandos")
    val settingsNone get() = t(
        "Nenhum atalho. As palavras embutidas sempre tiram foto: foto, olhe, veja, leia…",
        "No shortcuts. The built-in words always take a photo: photo, look, read…",
        "Ningún atajo. Las palabras integradas siempre toman una foto: foto, mira, lee…",
    )
    val settingsHint get() = t(
        "Diga 'Hey Cyan, configurar comando' ou 'configurar foto' para criar.",
        "Say 'Hey Cyan, set up command' or 'set photo keyword' to create one.",
        "Di 'Hey Cyan, configurar comando' o 'configurar foto' para crear uno.",
    )
    val settingsRemove get() = t("Remover", "Remove", "Quitar")
    val settingsDescribePhoto get() = t("descrever a foto", "describe the photo", "describir la foto")

    fun settingsPhotoSwitch(trigger: String) = t("Foto em '$trigger'", "Photo for '$trigger'", "Foto en '$trigger'")

    private fun short(text: String) = if (text.length <= 60) text else text.take(57).trimEnd() + "…"
}
