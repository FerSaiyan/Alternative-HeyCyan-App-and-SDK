package com.fersaiyan.cyanbridge.shared.platform

import com.fersaiyan.cyanbridge.shared.assistant.SpokenQuestionTexts
import com.fersaiyan.cyanbridge.shared.audio.PcmEnergy
import com.fersaiyan.cyanbridge.shared.audio.QuestionEndpoint
import com.fersaiyan.cyanbridge.shared.audio.TentativeEndpoint
import com.fersaiyan.cyanbridge.shared.customization.WakeSampleAudio
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** A spoken question recorded for a model that hears audio ([IosVoiceQuestion.record]). */
internal data class QuestionRecording(
    /** 16 kHz mono PCM16 WAV; null when nothing usable was recorded. */
    val path: String?,
    val heardSpeech: Boolean,
    /** Spoken instead of an answer (microphone refused or failed, question too long). */
    val error: String? = null,
    /** One log line: endpoint, speech, length, levels. */
    val summary: String = "",
)

/** 16 kHz mono PCM16, the format Android's question recorder writes and the relay and LiteRT-LM take. */
internal object QuestionAudio {
    const val SAMPLE_RATE = 16_000

    fun floatToPcm16(value: Float): Short = (value.coerceIn(-1f, 1f) * 32_767f).roundToInt().toShort()

    /** The listening tone: [ms] of a 1 kHz sine with 15 ms fades (no click on the glasses). */
    fun tone(ms: Int, hz: Double = 1_000.0, amplitude: Double = 0.35): ShortArray {
        val count = SAMPLE_RATE * ms / 1000
        val fade = SAMPLE_RATE * 15 / 1000
        return ShortArray(count) { i ->
            val envelope = minOf(1.0, i.toDouble() / fade, (count - 1 - i).toDouble() / fade).coerceAtLeast(0.0)
            (amplitude * envelope * kotlin.math.sin(2 * kotlin.math.PI * hz * i / SAMPLE_RATE) * 32_767).roundToInt().toShort()
        }
    }

    /** Length of the closing tone's two notes and the gap between them (the listening tone is 120 ms). */
    const val CLOSING_NOTE_MS = 55
    const val CLOSING_GAP_MS = 10

    /**
     * The closing tone after a question (Android plays a short beep, no "One moment"): two quick descending notes
     * (1320 Hz, then 880 Hz), so it is told apart from the single 1 kHz listening tone. [leadMs] of silence comes first:
     * the answer's Bluetooth A2DP stream starts on it, so the glasses do not clip the notes.
     */
    fun closingTone(leadMs: Int = 150): ShortArray =
        ShortArray(SAMPLE_RATE * leadMs / 1000) + tone(CLOSING_NOTE_MS, hz = 1_320.0) +
            ShortArray(SAMPLE_RATE * CLOSING_GAP_MS / 1000) + tone(CLOSING_NOTE_MS, hz = 880.0)

    /** A canonical 44-byte-header WAV of [pcm]. */
    fun wav(pcm: ShortArray): ByteArray {
        val bytes = ByteArray(pcm.size * 2)
        pcm.forEachIndexed { i, sample ->
            bytes[2 * i] = sample.toInt().toByte()
            bytes[2 * i + 1] = (sample.toInt() shr 8).toByte()
        }
        return WakeSampleAudio.toWav(bytes, SAMPLE_RATE)
    }
}

/**
 * Streaming sample-rate conversion to [outputRate] for speech: a box low-pass the width of the decimation step, then
 * linear interpolation. The HFP input runs at 16 kHz (mSBC) or 8 kHz (CVSD), the iPhone microphone at 48 kHz.
 */
internal class PcmResampler(private val inputRate: Int, private val outputRate: Int = QuestionAudio.SAMPLE_RATE) {
    init {
        require(inputRate > 0 && outputRate > 0) { "Sample rates must be positive ($inputRate -> $outputRate)" }
    }

    /** Input samples per output sample. */
    private val step = inputRate.toDouble() / outputRate
    private val window = if (step > 1.0) step.roundToInt().coerceAtLeast(1) else 1

    /** The last raw samples of the previous chunk, for the box filter. */
    private val tail = FloatArray(window - 1)

    /** Filtered samples not consumed yet, and the position of the next output sample in them. */
    private var pending = FloatArray(0)
    private var position = 0.0

    fun process(input: ShortArray): ShortArray {
        if (input.isEmpty()) return ShortArray(0)
        if (inputRate == outputRate) return input.copyOf()
        // history = the previous chunk's last (window - 1) samples, then this chunk; output i averages
        // history[i .. i + window - 1].
        val history = FloatArray(window - 1 + input.size)
        tail.copyInto(history)
        for (i in input.indices) history[window - 1 + i] = input[i].toFloat()
        val filtered = FloatArray(input.size)
        var sum = 0f
        for (i in 0 until window - 1) sum += history[i]
        for (i in input.indices) {
            sum += history[i + window - 1]
            filtered[i] = sum / window
            sum -= history[i]
        }
        if (window > 1) history.copyInto(tail, 0, history.size - (window - 1), history.size)
        val buffer = pending + filtered
        val out = ArrayList<Short>((buffer.size / step).toInt() + 2)
        while (true) {
            val index = floor(position).toInt()
            if (index + 1 >= buffer.size) break
            val fraction = (position - index).toFloat()
            val value = buffer[index] + (buffer[index + 1] - buffer[index]) * fraction
            out += value.roundToInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
            position += step
        }
        val consumed = min(floor(position).toInt(), buffer.size)
        pending = buffer.copyOfRange(consumed, buffer.size)
        position -= consumed
        return out.toShortArray()
    }
}

/** What a question recording reports while it runs (Android: AudioQuestionRecorder.RecordingObserver). */
internal interface QuestionPcmObserver {
    /** Silence after speech that makes a tentative end (early start), or null for none. */
    val tentativeSilenceMs: Long? get() = null

    /** A capture attempt starts over (the microphone is opened again): what an earlier attempt reported is void. */
    fun onCaptureStarted() {}

    /** The question's 16 kHz samples as they are kept, in order (the voice check while speaking). */
    fun onPcm(samples: ShortArray) {}

    /** [tentativeSilenceMs] of silence followed speech: [pcm] is the recording so far (16 kHz). */
    fun onTentativeEnd(pcm: ShortArray) {}

    /** Speech came back after a tentative end: the question goes on. */
    fun onSpeechResumed() {}
}

/**
 * The endpointing of a spoken question over tap buffers (Android: AudioQuestionRecorder with [QuestionEndpoint]):
 * resampled to 16 kHz, 20 ms frames voiced at [voicedRms], [headSkipMs] dropped at the start, the samples kept up to
 * the endpoint.
 */
internal class QuestionPcmRecorder(
    inputRate: Int,
    onsetTimeoutMs: Long,
    private val voicedRms: Double = QuestionEndpoint.VOICED_RMS_THRESHOLD,
    headSkipMs: Long = 0L,
    /** Sees the question while it is recorded (early start, the voice check while speaking). */
    private val observer: QuestionPcmObserver? = null,
) {
    private val resampler = PcmResampler(inputRate)
    private val endpoint = QuestionEndpoint(onsetTimeoutMs = onsetTimeoutMs)
    private val tentative = observer?.tentativeSilenceMs?.let { TentativeEndpoint(tentativeSilenceMs = it) }
    private var skip = (headSkipMs * QuestionAudio.SAMPLE_RATE / 1000).toInt()
    private var samples = ShortArray(QuestionAudio.SAMPLE_RATE * 4)
    private var size = 0
    private val frame = ShortArray(FRAME_SAMPLES)
    private var frameFill = 0
    private var frames = 0
    private var voicedFrames = 0
    private var maxRms = 0.0
    private var stallReason: String? = null

    var decision: QuestionEndpoint.Decision = QuestionEndpoint.Decision.CONTINUE
        private set

    val heardSpeech: Boolean get() = endpoint.heardSpeech

    fun append(input: ShortArray) {
        if (decision != QuestionEndpoint.Decision.CONTINUE) return
        val resampled = resampler.process(input)
        var start = 0
        if (skip > 0) {
            start = min(skip, resampled.size)
            skip -= start
        }
        val keptFrom = size
        for (i in start until resampled.size) {
            if (decision != QuestionEndpoint.Decision.CONTINUE) break
            val sample = resampled[i]
            keep(sample)
            frame[frameFill++] = sample
            if (frameFill == FRAME_SAMPLES) {
                frameFill = 0
                advance()
            }
        }
        if (observer != null && size > keptFrom) observer.onPcm(samples.copyOfRange(keptFrom, size))
    }

    /** The input stopped delivering: speech so far is the question, otherwise nobody spoke. */
    fun stalled(reason: String) {
        if (decision != QuestionEndpoint.Decision.CONTINUE) return
        stallReason = reason
        decision = if (heardSpeech) QuestionEndpoint.Decision.COMPLETE else QuestionEndpoint.Decision.NO_SPEECH
    }

    fun pcm(): ShortArray = samples.copyOf(size)

    fun summary(): String =
        "endpoint=$decision${stallReason?.let { " ($it)" }.orEmpty()} speech=$heardSpeech " +
            "audio=${size * 1000L / QuestionAudio.SAMPLE_RATE} ms voiced=$voicedFrames/$frames frames " +
            "maxRms=${maxRms.roundToInt()} threshold=${voicedRms.roundToInt()}"

    private fun keep(sample: Short) {
        if (size == samples.size) samples = samples.copyOf(samples.size * 2)
        samples[size++] = sample
    }

    private fun advance() {
        val rms = PcmEnergy.rms(frame, 0, FRAME_SAMPLES)
        val voiced = rms >= voicedRms
        frames++
        if (voiced) voicedFrames++
        maxRms = max(maxRms, rms)
        // Android AudioQuestionRecorder: the tentative end is checked before the endpoint, on the same frames.
        when (tentative?.advance(voiced, FRAME_MS)) {
            TentativeEndpoint.Event.TENTATIVE_END -> observer?.onTentativeEnd(pcm())
            TentativeEndpoint.Event.RESUMED -> observer?.onSpeechResumed()
            else -> Unit
        }
        decision = endpoint.advance(voiced = voiced, frameMs = FRAME_MS, elapsedMs = frames * FRAME_MS)
    }

    private companion object {
        const val FRAME_MS = 20L
        const val FRAME_SAMPLES = (QuestionAudio.SAMPLE_RATE * FRAME_MS / 1000).toInt()
    }
}

/** Fixed sentences of the iOS spoken flow, in the app language (Android's cues where it has them). */
internal class IosSpokenTexts(private val languageTag: String) {
    private val language = languageTag.substringBefore('-').substringBefore('_').lowercase()

    private fun pick(
        en: String, pt: String, es: String, de: String, fr: String, it: String, zh: String, ko: String, ru: String,
    ): String = when (language) {
        "pt" -> pt
        "es" -> es
        "de" -> de
        "fr" -> fr
        "it" -> it
        "zh" -> zh
        "ko" -> ko
        "ru" -> ru
        else -> en
    }

    val english: Boolean get() = language == "en"

    /** Android: ImageQuestionDefaults.questionFailedCueForLanguage. */
    val questionFailed: String
        get() = pick(
            en = "I couldn't process that question. Please try again.",
            pt = "Não consegui processar essa pergunta. Tente de novo.",
            es = "No pude procesar esa pregunta. Inténtalo de nuevo.",
            de = "Ich konnte diese Frage nicht verarbeiten. Bitte versuch es noch einmal.",
            fr = "Je n'ai pas pu traiter cette question. Veuillez réessayer.",
            it = "Non sono riuscito a elaborare la domanda. Riprova.",
            zh = "我无法处理这个问题，请再试一次。",
            ko = "질문을 처리하지 못했습니다. 다시 시도해 주세요.",
            ru = "Не удалось обработать вопрос. Попробуйте ещё раз.",
        )

    /** "I couldn't hear a voice question", shared with Android ([SpokenQuestionTexts.notHeard]). */
    val notHeard: String get() = SpokenQuestionTexts.notHeard(languageTag)

    /** "Anything else?" after the follow-up beep, shared with Android ([SpokenQuestionTexts.followUpCue]). */
    val followUpCue: String get() = SpokenQuestionTexts.followUpCue(languageTag)

    /** Queued before a `[camera]` photo (Android: "Okay. I'll check what you see."). */
    val looking: String
        get() = pick(
            en = "Let me take a look.",
            pt = "Vou dar uma olhada.",
            es = "Voy a mirar.",
            de = "Ich schaue mal.",
            fr = "Je regarde.",
            it = "Do un'occhiata.",
            zh = "我看一下。",
            ko = "한번 볼게요.",
            ru = "Сейчас посмотрю.",
        )

    val liveUnavailable: String
        get() = pick(
            en = "Live mode isn't available on the iPhone yet.",
            pt = "O modo Live ainda não está disponível no iPhone.",
            es = "El modo Live todavía no está disponible en el iPhone.",
            de = "Der Live-Modus ist auf dem iPhone noch nicht verfügbar.",
            fr = "Le mode Live n'est pas encore disponible sur l'iPhone.",
            it = "La modalità Live non è ancora disponibile su iPhone.",
            zh = "iPhone 上暂时还不能使用实时模式。",
            ko = "iPhone에서는 아직 라이브 모드를 사용할 수 없어요.",
            ru = "Режим Live на iPhone пока недоступен.",
        )

    /** A glasses question the on-device model cannot answer while the iPhone is locked ([IosLockedQuestions]). */
    val openAppForAnswer: String
        get() = pick(
            en = "Your on-device AI can't run while the iPhone is locked. Open CyanBridge to get the answer.",
            pt = "A IA do seu iPhone não funciona com a tela bloqueada. Abra o CyanBridge para ouvir a resposta.",
            es = "La IA de tu iPhone no funciona con la pantalla bloqueada. Abre CyanBridge para oír la respuesta.",
            de = "Die KI auf deinem iPhone läuft bei gesperrtem Bildschirm nicht. Öffne CyanBridge, um die Antwort zu hören.",
            fr = "L'IA de votre iPhone ne fonctionne pas quand il est verrouillé. Ouvrez CyanBridge pour entendre la réponse.",
            it = "L'IA del tuo iPhone non funziona con lo schermo bloccato. Apri CyanBridge per ascoltare la risposta.",
            zh = "iPhone 锁定时无法运行本地 AI。打开 CyanBridge 即可听到回答。",
            ko = "iPhone이 잠겨 있으면 기기 내 AI를 실행할 수 없어요. CyanBridge를 열면 답변을 들을 수 있어요.",
            ru = "ИИ на iPhone не работает, пока экран заблокирован. Откройте CyanBridge, чтобы услышать ответ.",
        )

    /** A chat answer that stopped because the app left the screen (iOS stops the on-device model's GPU work). */
    val modelStoppedInBackground: String
        get() = pick(
            en = "The on-device model stopped because CyanBridge left the screen. Keep it open and ask again.",
            pt = "O modelo local parou porque o CyanBridge saiu da tela. Deixe o app aberto e pergunte de novo.",
            es = "El modelo local se detuvo porque CyanBridge salió de la pantalla. Déjalo abierto y pregunta de nuevo.",
            de = "Das lokale Modell wurde gestoppt, weil CyanBridge nicht mehr im Vordergrund war. Lass die App offen und frag noch einmal.",
            fr = "Le modèle local s'est arrêté car CyanBridge n'était plus à l'écran. Gardez l'app ouverte et reposez la question.",
            it = "Il modello locale si è fermato perché CyanBridge non era più sullo schermo. Tieni l'app aperta e chiedi di nuovo.",
            zh = "CyanBridge 离开屏幕后，本地模型已停止。请保持应用打开并重新提问。",
            ko = "CyanBridge가 화면에서 벗어나 로컬 모델이 멈췄어요. 앱을 열어 둔 채 다시 질문해 주세요.",
            ru = "Локальная модель остановилась, потому что CyanBridge ушёл с экрана. Оставьте приложение открытым и спросите ещё раз.",
        )

    val phoneUnavailable: String
        get() = pick(
            en = "Sorry, I can't control your iPhone.",
            pt = "Desculpe, não consigo controlar o seu iPhone.",
            es = "Lo siento, no puedo controlar tu iPhone.",
            de = "Entschuldigung, ich kann dein iPhone nicht steuern.",
            fr = "Désolé, je ne peux pas contrôler votre iPhone.",
            it = "Mi dispiace, non posso controllare il tuo iPhone.",
            zh = "抱歉，我无法控制你的 iPhone。",
            ko = "죄송해요, iPhone을 제어할 수 없어요.",
            ru = "Извините, я не могу управлять вашим iPhone.",
        )

    /** Android: ImageQuestionDefaults.webSearchEmptyCueForLanguage. */
    val webSearchEmpty: String
        get() = pick(
            en = "I searched the web but couldn't find an answer to that.",
            pt = "Pesquisei na web, mas não encontrei uma resposta para isso.",
            es = "Busqué en la web, pero no encontré una respuesta.",
            de = "Ich habe im Web gesucht, aber keine Antwort darauf gefunden.",
            fr = "J'ai cherché sur le web, mais je n'ai pas trouvé de réponse.",
            it = "Ho cercato sul web, ma non ho trovato una risposta.",
            zh = "我在网上搜索了，但没有找到答案。",
            ko = "웹에서 찾아봤지만 답을 찾지 못했어요.",
            ru = "Я поискал в интернете, но не нашёл ответа.",
        )

    /** Android: ImageQuestionDefaults.webSearchFailedCueForLanguage. */
    fun webSearchFailed(offline: Boolean): String = if (offline) {
        pick(
            en = "I couldn't search the web: there's no internet connection.",
            pt = "Não consegui pesquisar na web: sem conexão com a internet.",
            es = "No pude buscar en la web: no hay conexión a internet.",
            de = "Ich konnte nicht im Web suchen: keine Internetverbindung.",
            fr = "Je n'ai pas pu chercher sur le web : pas de connexion internet.",
            it = "Non ho potuto cercare sul web: nessuna connessione a internet.",
            zh = "无法进行网络搜索：没有网络连接。",
            ko = "웹 검색을 할 수 없어요. 인터넷에 연결되어 있지 않습니다.",
            ru = "Не удалось выполнить поиск: нет подключения к интернету.",
        )
    } else {
        pick(
            en = "I couldn't search the web right now. Please try again later.",
            pt = "Não consegui pesquisar na web agora. Tente mais tarde.",
            es = "No pude buscar en la web ahora. Inténtalo más tarde.",
            de = "Ich konnte gerade nicht im Web suchen. Versuch es später noch einmal.",
            fr = "Je n'ai pas pu chercher sur le web pour l'instant. Réessayez plus tard.",
            it = "Non ho potuto cercare sul web adesso. Riprova più tardi.",
            zh = "现在无法进行网络搜索，请稍后再试。",
            ko = "지금은 웹 검색을 할 수 없어요. 나중에 다시 시도해 주세요.",
            ru = "Сейчас не удалось выполнить поиск в интернете. Попробуйте позже.",
        )
    }

    val microphonePermission: String
        get() = pick(
            en = "Allow microphone access for CyanBridge in the iPhone Settings.",
            pt = "Permita o acesso ao microfone para o CyanBridge nos Ajustes do iPhone.",
            es = "Permite el acceso al micrófono para CyanBridge en los Ajustes del iPhone.",
            de = "Erlaube CyanBridge den Mikrofonzugriff in den iPhone-Einstellungen.",
            fr = "Autorisez l'accès au micro pour CyanBridge dans les Réglages de l'iPhone.",
            it = "Consenti l'accesso al microfono per CyanBridge nelle Impostazioni dell'iPhone.",
            zh = "请在 iPhone 设置中允许 CyanBridge 使用麦克风。",
            ko = "iPhone 설정에서 CyanBridge의 마이크 접근을 허용해 주세요.",
            ru = "Разрешите CyanBridge доступ к микрофону в настройках iPhone.",
        )

    /** Voice questions as text need both. */
    val speechPermission: String
        get() = pick(
            en = "I can't hear questions yet. Allow the microphone and speech recognition for CyanBridge in the iPhone Settings.",
            pt = "Ainda não consigo ouvir perguntas. Permita o microfone e o reconhecimento de fala para o CyanBridge nos Ajustes do iPhone.",
            es = "Todavía no puedo oír preguntas. Permite el micrófono y el reconocimiento de voz para CyanBridge en los Ajustes del iPhone.",
            de = "Ich kann noch keine Fragen hören. Erlaube CyanBridge Mikrofon und Spracherkennung in den iPhone-Einstellungen.",
            fr = "Je ne peux pas encore entendre les questions. Autorisez le micro et la reconnaissance vocale pour CyanBridge dans les Réglages de l'iPhone.",
            it = "Non posso ancora sentire le domande. Consenti il microfono e il riconoscimento vocale per CyanBridge nelle Impostazioni dell'iPhone.",
            zh = "我还听不到提问。请在 iPhone 设置中允许 CyanBridge 使用麦克风和语音识别。",
            ko = "아직 질문을 들을 수 없어요. iPhone 설정에서 CyanBridge의 마이크와 음성 인식을 허용해 주세요.",
            ru = "Я пока не слышу вопросы. Разрешите CyanBridge микрофон и распознавание речи в настройках iPhone.",
        )

    val microphoneFailed: String
        get() = pick(
            en = "I couldn't use the microphone. Please try again.",
            pt = "Não consegui usar o microfone. Tente de novo.",
            es = "No pude usar el micrófono. Inténtalo de nuevo.",
            de = "Ich konnte das Mikrofon nicht verwenden. Bitte versuch es noch einmal.",
            fr = "Je n'ai pas pu utiliser le micro. Veuillez réessayer.",
            it = "Non sono riuscito a usare il microfono. Riprova.",
            zh = "无法使用麦克风，请再试一次。",
            ko = "마이크를 사용할 수 없었어요. 다시 시도해 주세요.",
            ru = "Не удалось включить микрофон. Попробуйте ещё раз.",
        )

    val questionTooLong: String
        get() = pick(
            en = "The question went over two minutes. Please ask again, more briefly.",
            pt = "A pergunta passou de dois minutos. Pergunte de novo, mais curto.",
            es = "La pregunta superó los dos minutos. Pregunta de nuevo, más corto.",
            de = "Die Frage war länger als zwei Minuten. Bitte frag noch einmal, kürzer.",
            fr = "La question a dépassé deux minutes. Reposez-la plus brièvement.",
            it = "La domanda ha superato i due minuti. Riprova in modo più breve.",
            zh = "问题超过两分钟了，请简短地再问一次。",
            ko = "질문이 2분을 넘었어요. 더 짧게 다시 물어봐 주세요.",
            ru = "Вопрос длился больше двух минут. Задайте его ещё раз покороче.",
        )

    val quotaExhausted: String
        get() = pick(
            en = "Your Pro plan's monthly quota is used up.",
            pt = "A cota mensal do seu plano Pro acabou.",
            es = "Se agotó la cuota mensual de tu plan Pro.",
            de = "Das monatliche Kontingent deines Pro-Plans ist aufgebraucht.",
            fr = "Le quota mensuel de votre forfait Pro est épuisé.",
            it = "La quota mensile del tuo piano Pro è esaurita.",
            zh = "你的 Pro 套餐本月额度已用完。",
            ko = "Pro 요금제의 이번 달 사용량을 모두 썼어요.",
            ru = "Месячная квота вашего тарифа Pro исчерпана.",
        )

    /**
     * Today's free cloud questions are used up and the relay sent no sentence of its own (Android:
     * R.string.relay_free_cloud_daily_limit with FreeCloudFallback.DAILY_FREE_QUESTIONS).
     */
    val freeCloudDailyLimit: String
        get() = pick(
            en = "You've used today's $FREE_QUESTIONS free cloud answers. Download a local model in CyanBridge to keep asking for free, or start the free trial.",
            pt = "Você usou as $FREE_QUESTIONS respostas grátis na nuvem de hoje. Baixe um modelo local no CyanBridge para continuar perguntando de graça, ou comece o teste grátis.",
            es = "Ya usaste las $FREE_QUESTIONS respuestas gratis en la nube de hoy. Descarga un modelo local en CyanBridge para seguir preguntando gratis, o empieza la prueba gratis.",
            de = "Sie haben die $FREE_QUESTIONS kostenlosen Cloud-Antworten für heute verbraucht. Laden Sie in CyanBridge ein lokales Modell herunter, um weiter kostenlos zu fragen, oder starten Sie die kostenlose Testphase.",
            fr = "Vous avez utilisé les $FREE_QUESTIONS réponses gratuites dans le cloud d'aujourd'hui. Téléchargez un modèle local dans CyanBridge pour continuer gratuitement, ou commencez l'essai gratuit.",
            it = "Hai usato le $FREE_QUESTIONS risposte gratuite nel cloud di oggi. Scarica un modello locale in CyanBridge per continuare gratis, oppure inizia la prova gratuita.",
            zh = "你今天的 $FREE_QUESTIONS 次免费云端回答已用完。在 CyanBridge 中下载本地模型即可继续免费提问，或开始免费试用。",
            ko = "오늘 무료 클라우드 답변 ${FREE_QUESTIONS}회를 모두 사용했어요. CyanBridge에서 로컬 모델을 다운로드하면 계속 무료로 질문할 수 있고, 무료 체험을 시작할 수도 있어요.",
            ru = "Вы использовали $FREE_QUESTIONS бесплатных облачных ответов на сегодня. Скачайте локальную модель в CyanBridge, чтобы и дальше спрашивать бесплатно, или начните бесплатный пробный период.",
        )

    /** A question waits for a cold load of the on-device model (Android: ImageQuestionDefaults.initializingLocalModelCueForLanguage). */
    val initializingLocalModel: String
        get() = pick(
            en = "Initializing local model.",
            pt = "Inicializando o modelo local.",
            es = "Inicializando el modelo local.",
            de = "Lokales Modell wird initialisiert.",
            fr = "Initialisation du modèle local.",
            it = "Inizializzazione del modello locale.",
            zh = "正在初始化本地模型。",
            ko = "로컬 모델을 초기화하고 있습니다.",
            ru = "Инициализация локальной модели.",
        )

    val subscriptionInactive: String
        get() = pick(
            en = "Your Pro subscription isn't active on this iPhone. Sign in again in Settings.",
            pt = "Sua assinatura Pro não está ativa neste iPhone. Entre de novo nos Ajustes.",
            es = "Tu suscripción Pro no está activa en este iPhone. Vuelve a iniciar sesión en Ajustes.",
            de = "Dein Pro-Abo ist auf diesem iPhone nicht aktiv. Melde dich in den Einstellungen erneut an.",
            fr = "Votre abonnement Pro n'est pas actif sur cet iPhone. Reconnectez-vous dans les réglages.",
            it = "Il tuo abbonamento Pro non è attivo su questo iPhone. Accedi di nuovo nelle impostazioni.",
            zh = "你的 Pro 订阅在这台 iPhone 上未生效，请在设置中重新登录。",
            ko = "이 iPhone에서 Pro 구독이 활성화되어 있지 않아요. 설정에서 다시 로그인해 주세요.",
            ru = "Подписка Pro на этом iPhone не активна. Войдите снова в настройках.",
        )

    private companion object {
        const val FREE_QUESTIONS = com.fersaiyan.cyanbridge.shared.localmodels.FreeCloudFallback.DAILY_FREE_QUESTIONS
    }
}

/** An audio session port as the glasses-microphone choice sees it (AVAudioSessionPortDescription). */
internal data class AudioPort(val uid: String, val name: String, val type: String, val dataSource: String? = null) {
    /** The Bluetooth address a port's UID starts with ("AA:BB:CC:DD:EE:FF-tsco" -> "AA:BB:CC:DD:EE:FF"). */
    val address: String get() = uid.substringBefore('-').uppercase()

    override fun toString(): String = "$type:$name uid=$uid" + (dataSource?.let { " source=$it" } ?: "")
}

/**
 * Which HFP input is the glasses' microphone. iOS can list the same glasses twice (two "M02_3300" entries in
 * Settings ▸ Bluetooth, 2026-11-25): taking the first HFP input could pick a stale one that delivers silence.
 */
internal object GlassesHfpInput {
    /** AVAudioSessionPortBluetoothHFP. */
    const val HFP = "BluetoothHFP"

    data class Choice(val port: AudioPort, val reason: String)

    /**
     * The HFP input already in the route (iOS picked the live one when the session went active); else the one of the
     * same device as a Bluetooth output in the route; else the last one listed. [excluding]: UIDs that delivered
     * digital silence this question. Null without another HFP input.
     */
    fun choose(
        available: List<AudioPort>,
        routeInputs: List<AudioPort>,
        routeOutputs: List<AudioPort>,
        excluding: Set<String> = emptySet(),
    ): Choice? {
        val hfp = available.filter { it.type == HFP && it.uid !in excluding }
        if (hfp.isEmpty()) return null
        routeInputs.firstOrNull { input -> input.type == HFP && hfp.any { it.uid == input.uid } }?.let { input ->
            return Choice(hfp.first { it.uid == input.uid }, "already the route's input")
        }
        val outputAddresses = routeOutputs.filter { it.type.startsWith("Bluetooth") }.map { it.address }.toSet()
        hfp.firstOrNull { it.address in outputAddresses }?.let { return Choice(it, "same device as the route's Bluetooth output") }
        return Choice(hfp.last(), if (hfp.size > 1) "last of ${hfp.size} HFP inputs" else "the only HFP input")
    }
}
