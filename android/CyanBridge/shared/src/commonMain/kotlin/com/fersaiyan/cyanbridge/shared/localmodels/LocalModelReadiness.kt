package com.fersaiyan.cyanbridge.shared.localmodels

/**
 * Whether the on-device model can answer a question now. Questions wait (they are not sent to Gemini Live) until it
 * is [Ready]; the glasses say why ([LocalModelReadinessCues]).
 */
sealed interface LocalModelReadiness {
    /** No model was chosen or downloaded (the user skipped the model, or it was deleted). */
    data object NotSelected : LocalModelReadiness

    /** The model is downloading; [percent] is null until the size is known. */
    data class Downloading(val percent: Int?) : LocalModelReadiness

    /** The download finished and the file is being checked (format and checksum). */
    data object Verifying : LocalModelReadiness

    /** The model's first preparation for this phone (cache prefill, GPU optimization) is running. */
    data object Preparing : LocalModelReadiness

    data object Ready : LocalModelReadiness

    /** The download failed or was interrupted (app killed); [retryable] when trying again can work. */
    data class Failed(val reason: String, val retryable: Boolean) : LocalModelReadiness

    /** This phone cannot run any on-device model (RAM or CPU), and none is installed. */
    data object Unsupported : LocalModelReadiness

    companion object {
        const val INTERRUPTED = "interrupted"

        /**
         * An installed model answers even while another one downloads; its first preparation is the only wait. A
         * preparation that runs again (after an app update wiped the GPU cache) does not block: the model was
         * prepared before. Without an installed model the download state decides.
         */
        fun resolve(inputs: LocalModelReadinessInputs): LocalModelReadiness = with(inputs) {
            when {
                remoteBackend -> Ready
                selectedModelId != null ->
                    if (service is ModelServicePhase.Preparing && service.modelId == selectedModelId && !selectedPrepared) {
                        Preparing
                    } else {
                        Ready
                    }
                service is ModelServicePhase.Downloading -> Downloading(service.percent)
                service is ModelServicePhase.Verifying -> Verifying
                service is ModelServicePhase.Preparing -> Preparing
                !deviceSupported -> Unsupported
                interruptedDownload -> Failed(INTERRUPTED, retryable = true)
                lastFailure != null -> lastFailure
                else -> NotSelected
            }
        }
    }
}

/** What the model download service is doing now (Android: ModelDownloadForegroundService.state). */
sealed interface ModelServicePhase {
    data object Idle : ModelServicePhase
    data class Downloading(val modelId: String, val percent: Int?) : ModelServicePhase
    data class Verifying(val modelId: String) : ModelServicePhase
    data class Preparing(val modelId: String) : ModelServicePhase
}

data class LocalModelReadinessInputs(
    /** A remote OpenAI-compatible backend stands in for the local model. */
    val remoteBackend: Boolean = false,
    /** The installed model questions use; null when none is installed. */
    val selectedModelId: String? = null,
    /** [selectedModelId] was prepared for this phone once (on any app version), or never needs it. */
    val selectedPrepared: Boolean = false,
    val service: ModelServicePhase = ModelServicePhase.Idle,
    /** The last download of this process failed (or was cancelled). */
    val lastFailure: LocalModelReadiness.Failed? = null,
    /** A partial download is on disk with nothing installed and no download running: the app was killed during it. */
    val interruptedDownload: Boolean = false,
    /** Some catalog model fits this phone (RAM and CPU architecture). */
    val deviceSupported: Boolean = true,
)

/** What the glasses say when a question waits for the local model, in the app languages (English otherwise). */
object LocalModelReadinessCues {
    fun spoken(state: LocalModelReadiness, languageTag: String): String? {
        val lang = languageTag.substringBefore('-').substringBefore('_').lowercase()
        return when (state) {
            LocalModelReadiness.Ready -> null
            is LocalModelReadiness.Downloading -> downloading(lang, state.percent)
            LocalModelReadiness.Verifying, LocalModelReadiness.Preparing -> preparing(lang)
            is LocalModelReadiness.Failed -> failed(lang)
            LocalModelReadiness.NotSelected -> notSetUp(lang)
            LocalModelReadiness.Unsupported -> unsupported(lang)
        }
    }

    /** The installed model cannot answer photo questions (not a Gemma LiteRT model). */
    fun noPhotoModel(languageTag: String): String = when (languageTag.substringBefore('-').substringBefore('_').lowercase()) {
        "pt" -> "Seu modelo de IA local não responde perguntas sobre fotos. Escolha um modelo Gemma no app CyanBridge."
        "es" -> "Tu modelo de IA local no responde preguntas sobre fotos. Elige un modelo Gemma en la app CyanBridge."
        "de" -> "Dein lokales KI-Modell kann keine Fragen zu Fotos beantworten. Wähle in der CyanBridge-App ein Gemma-Modell."
        "fr" -> "Votre modèle d'IA local ne répond pas aux questions sur les photos. Choisissez un modèle Gemma dans l'application CyanBridge."
        "it" -> "Il tuo modello IA locale non risponde a domande sulle foto. Scegli un modello Gemma nell'app CyanBridge."
        "zh" -> "你的本地 AI 模型无法回答照片相关的问题。请在 CyanBridge 应用中选择 Gemma 模型。"
        "ko" -> "로컬 AI 모델은 사진 질문에 답할 수 없어요. CyanBridge 앱에서 Gemma 모델을 선택해 주세요."
        "ru" -> "Ваша локальная ИИ-модель не отвечает на вопросы о фото. Выберите модель Gemma в приложении CyanBridge."
        else -> "Your local AI model can't answer photo questions. Choose a Gemma model in the CyanBridge app."
    }

    private fun downloading(lang: String, percent: Int?): String {
        val p = percent?.coerceIn(0, 100)
        return when (lang) {
            "pt" -> if (p != null) "Seu modelo de IA local ainda está sendo baixado, cerca de ${p} por cento. Tente de novo em alguns minutos."
            else "Seu modelo de IA local ainda está sendo baixado. Tente de novo em alguns minutos."
            "es" -> if (p != null) "Tu modelo de IA local todavía se está descargando, alrededor del ${p} por ciento. Inténtalo de nuevo en unos minutos."
            else "Tu modelo de IA local todavía se está descargando. Inténtalo de nuevo en unos minutos."
            "de" -> if (p != null) "Dein lokales KI-Modell wird noch heruntergeladen, etwa ${p} Prozent. Bitte versuch es in ein paar Minuten noch einmal."
            else "Dein lokales KI-Modell wird noch heruntergeladen. Bitte versuch es in ein paar Minuten noch einmal."
            "fr" -> if (p != null) "Votre modèle d'IA local est encore en cours de téléchargement, environ ${p} pour cent. Réessayez dans quelques minutes."
            else "Votre modèle d'IA local est encore en cours de téléchargement. Réessayez dans quelques minutes."
            "it" -> if (p != null) "Il tuo modello IA locale è ancora in download, circa il ${p} per cento. Riprova tra qualche minuto."
            else "Il tuo modello IA locale è ancora in download. Riprova tra qualche minuto."
            "zh" -> if (p != null) "你的本地 AI 模型仍在下载，大约完成了百分之${p}。请几分钟后再试。"
            else "你的本地 AI 模型仍在下载。请几分钟后再试。"
            "ko" -> if (p != null) "로컬 AI 모델을 아직 다운로드하고 있어요. 약 ${p}퍼센트 완료됐어요. 몇 분 후에 다시 시도해 주세요."
            else "로컬 AI 모델을 아직 다운로드하고 있어요. 몇 분 후에 다시 시도해 주세요."
            "ru" -> if (p != null) "Ваша локальная ИИ-модель ещё загружается, примерно ${p} процентов. Попробуйте снова через несколько минут."
            else "Ваша локальная ИИ-модель ещё загружается. Попробуйте снова через несколько минут."
            else -> if (p != null) "Your local AI model is still downloading, about ${p} percent. Please try again in a few minutes."
            else "Your local AI model is still downloading. Please try again in a few minutes."
        }
    }

    private fun preparing(lang: String): String = when (lang) {
        "pt" -> "Seu modelo de IA local está sendo preparado para este celular. Tente de novo em um ou dois minutos."
        "es" -> "Tu modelo de IA local se está preparando para este teléfono. Inténtalo de nuevo en uno o dos minutos."
        "de" -> "Dein lokales KI-Modell wird für dieses Telefon vorbereitet. Bitte versuch es in ein, zwei Minuten noch einmal."
        "fr" -> "Votre modèle d'IA local est en cours de préparation pour ce téléphone. Réessayez dans une ou deux minutes."
        "it" -> "Il tuo modello IA locale è in preparazione per questo telefono. Riprova tra un paio di minuti."
        "zh" -> "正在为这部手机准备你的本地 AI 模型。请一两分钟后再试。"
        "ko" -> "이 휴대폰에 맞게 로컬 AI 모델을 준비하고 있어요. 1~2분 후에 다시 시도해 주세요."
        "ru" -> "Ваша локальная ИИ-модель готовится для этого телефона. Попробуйте снова через минуту-другую."
        else -> "Your local AI model is being prepared for this phone. Please try again in a minute or two."
    }

    private fun failed(lang: String): String = when (lang) {
        "pt" -> "O download do seu modelo de IA local não terminou. Abra o app CyanBridge para tentar de novo."
        "es" -> "La descarga de tu modelo de IA local no terminó. Abre la app CyanBridge para intentarlo de nuevo."
        "de" -> "Der Download deines lokalen KI-Modells wurde nicht abgeschlossen. Öffne die CyanBridge-App, um es erneut zu versuchen."
        "fr" -> "Le téléchargement de votre modèle d'IA local n'a pas abouti. Ouvrez l'application CyanBridge pour réessayer."
        "it" -> "Il download del tuo modello IA locale non è terminato. Apri l'app CyanBridge per riprovare."
        "zh" -> "你的本地 AI 模型没有下载完成。请打开 CyanBridge 应用重试。"
        "ko" -> "로컬 AI 모델 다운로드가 끝나지 않았어요. CyanBridge 앱을 열어 다시 시도해 주세요."
        "ru" -> "Загрузка вашей локальной ИИ-модели не завершилась. Откройте приложение CyanBridge, чтобы повторить."
        else -> "Your local AI model didn't finish downloading. Open the CyanBridge app to try again."
    }

    /** Local Models is selected, nothing is downloaded, and the phone can run a model (NoLocalModelNotice). */
    private fun notSetUp(lang: String): String = when (lang) {
        "pt" -> "Os modelos locais estão selecionados, mas nenhum foi baixado ainda. Abra o CyanBridge no celular para baixar um, ou inicie o Gemini Live pelo app."
        "es" -> "Los modelos locales están seleccionados, pero todavía no se ha descargado ninguno. Abre CyanBridge en tu teléfono para descargar uno, o inicia Gemini Live desde la app."
        "de" -> "Lokale Modelle sind ausgewählt, aber noch keins ist heruntergeladen. Öffne CyanBridge auf deinem Telefon, um eins herunterzuladen, oder starte Gemini Live in der App."
        "fr" -> "Les modèles locaux sont sélectionnés, mais aucun n'est encore téléchargé. Ouvrez CyanBridge sur votre téléphone pour en télécharger un, ou lancez Gemini Live depuis l'application."
        "it" -> "I modelli locali sono selezionati, ma non ne è ancora stato scaricato nessuno. Apri CyanBridge sul telefono per scaricarne uno, oppure avvia Gemini Live dall'app."
        "zh" -> "已选择本地模型，但还没有下载任何模型。请在手机上打开 CyanBridge 下载一个，或在应用中启动 Gemini Live。"
        "ko" -> "로컬 모델이 선택되어 있지만 아직 다운로드된 모델이 없어요. 휴대폰에서 CyanBridge를 열어 모델을 다운로드하거나, 앱에서 Gemini Live를 시작해 주세요."
        "ru" -> "Выбраны локальные модели, но ни одна ещё не скачана. Откройте CyanBridge на телефоне, чтобы скачать модель, или запустите Gemini Live в приложении."
        else -> "Local models are selected, but none is downloaded yet. Open CyanBridge on your phone to download one, or start Gemini Live from the app."
    }

    private fun unsupported(lang: String): String = when (lang) {
        "pt" -> "Este celular não consegue rodar IA no aparelho. Você tem 10 respostas grátis na nuvem por dia, ou comece o teste grátis no CyanBridge."
        "es" -> "Este teléfono no puede ejecutar IA en el dispositivo. Tienes 10 respuestas gratis en la nube al día, o empieza la prueba gratis en CyanBridge."
        "de" -> "Dieses Telefon kann keine KI auf dem Gerät ausführen. Du hast 10 kostenlose Cloud-Antworten pro Tag, oder starte die kostenlose Testphase in CyanBridge."
        "fr" -> "Ce téléphone ne peut pas exécuter d'IA sur l'appareil. Vous avez 10 réponses gratuites dans le cloud par jour, ou commencez l'essai gratuit dans CyanBridge."
        "it" -> "Questo telefono non può eseguire l'IA sul dispositivo. Hai 10 risposte gratuite nel cloud al giorno, oppure inizia la prova gratuita in CyanBridge."
        "zh" -> "这部手机无法在本机运行 AI。你每天有 10 次免费云端回答，也可以在 CyanBridge 中开始免费试用。"
        "ko" -> "이 휴대폰에서는 기기 내 AI를 실행할 수 없어요. 하루에 무료 클라우드 답변 10회를 쓸 수 있고, CyanBridge에서 무료 체험을 시작할 수도 있어요."
        "ru" -> "Этот телефон не может запускать ИИ на устройстве. У вас 10 бесплатных облачных ответов в день, или начните бесплатный пробный период в CyanBridge."
        else -> "This phone can't run on-device AI. You get 10 free cloud answers a day, or start the free trial in CyanBridge."
    }
}
