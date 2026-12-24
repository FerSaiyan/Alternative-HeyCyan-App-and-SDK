package com.fersaiyan.cyanbridge.shared.live

import com.fersaiyan.cyanbridge.shared.json.optString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

/**
 * Session lifecycle limits. Sources: Android 2.6.0 `GeminiLiveSessionPolicy` (idle, proxy cap,
 * image cap, token windows), `GeminiLiveClient` companion (resumption, visual hold, ingest wait,
 * expiry guard, backoff, echo tail) and `GeminiLiveForegroundService` companion (absolute maximum,
 * end-after-reply timeout).
 */
object LiveSessionPolicy {
    /** A finished answer keeps the session open this long for a follow-up (GeminiLiveViewModel). */
    const val POST_RESPONSE_IDLE_MS = GeminiLiveViewModel.POST_RESPONSE_IDLE_MS

    /** The old Free/Economy proxy can debit a daily session allowance; do not silently renew it. */
    const val METERED_SESSION_LIMIT_MS = 5L * 60L * 1_000L

    /** Non-renewable direct tokens may resume a session (with its handle) before 10 minutes; reconnect at 9. */
    const val SESSION_RESUMPTION_RECONNECT_MS = 9L * 60L * 1_000L

    /** Images per session in every direct mode unless the token says otherwise (max_images_per_session). */
    const val DEFAULT_IMAGES_PER_SESSION = 20

    /** The old Free/Economy proxy closes the session after its tenth image. */
    const val PROXY_IMAGES_PER_SESSION = 10

    /** How long after the user stops speaking the turn waits for its fresh still ([LiveVisualAudioHold]). */
    const val VISUAL_HOLD_TIMEOUT_MS = 3_000L

    /** HeyCyan stills take ~5–8 s with the headset link open (photo + per-packet download). */
    const val HEYCYAN_VISUAL_HOLD_TIMEOUT_MS = 6_500L

    /** Hard cap of a hold from the start of speech, in case the user keeps talking. */
    const val VISUAL_HOLD_MAX_MS = 20_000L

    /**
     * Time for a realtime photo frame to reach the model before its question (the fallback when a
     * single image+question turn cannot be used). Measured on direct sessions (Android 2026-12-01):
     * missed with 0 and 300 ms, seen at 600 ms; 800 ms leaves a margin.
     */
    const val IMAGE_INGEST_WAIT_MS = 800L

    /** The service's absolute maximum (MAX_WORK_DURATION_MS), then SESSION_ENDED and a stop 6 s later. */
    const val MAX_SESSION_DURATION_MS = 15L * 60L * 1_000L
    const val MAX_DURATION_ANNOUNCEMENT_GRACE_MS = 6_000L

    /** Gemini speaks a goodbye before Live ends after `end_session`; never wait longer than this. */
    const val END_AFTER_REPLY_TIMEOUT_MS = 8_000L

    /** Rotate to the next window this long before the token expires. */
    const val RENEW_LEAD_MS = 15_000L

    /**
     * Fetch the next window's token this long before the current one expires, so the rotation
     * ([RENEW_LEAD_MS]) does not wait for the relay (the token route takes about 0.35-0.6 s).
     */
    const val RENEWAL_PREFETCH_LEAD_MS = 25_000L

    /** A minted token must open its socket within 60 s; a prefetched token older than this is replaced. */
    const val PREFETCHED_TOKEN_MAX_AGE_MS = 50_000L

    /** Renew a direct token this long before it expires when reconnecting. */
    const val EXPIRY_GUARD_MS = 5_000L

    /** Sockets of renewed windows that may fail before setup (each renewal asks for another key). */
    const val MAX_PRE_SETUP_FAILURES = 2

    /** Gemini's voice on a headset link without echo cancellation: the microphone stays silenced this long after the reply. */
    const val HEADSET_ECHO_TAIL_MS = 1_000L

    private const val EXPIRY_SLACK_MS = 2_000L

    /**
     * Only the old proxy session (older servers) needs a new user action after it ends; direct
     * tokens (every mode) renew each window with a new token.
     */
    fun requiresExplicitRestart(config: LiveSessionConfig): Boolean = config.viaProxy

    /** Reconnect delay for attempt 1, 2, 3…: 1 s, 2 s, 4 s, 8 s, then 15 s (GeminiLiveClient.scheduleReconnect). */
    fun reconnectDelayMs(attempt: Int): Long =
        (1_000L shl (attempt - 1).coerceIn(0, 4)).coerceAtMost(15_000L)

    /** The image cap of a session: the token's, else 20 (the old proxy closes after its tenth). */
    fun imageLimit(config: LiveSessionConfig?): Int = when {
        config == null -> DEFAULT_IMAGES_PER_SESSION
        config.maxImagesPerSession > 0 -> config.maxImagesPerSession
        config.viaProxy -> PROXY_IMAGES_PER_SESSION
        else -> DEFAULT_IMAGES_PER_SESSION
    }

    fun visualInputLimit(config: LiveSessionConfig?): Int = imageLimit(config)

    /** A window that Google closed because its token expired (renew it at once, no backoff). */
    fun closedForExpiry(code: Int?, reason: String?, expiresAtMs: Long, nowMs: Long): Boolean =
        nowMs >= expiresAtMs - EXPIRY_SLACK_MS ||
            (code == 1011 && reason.orEmpty().contains("expired", ignoreCase = true))

    /**
     * Gemini refused the window's session resumption handle: the window is on another key or project (an Economy
     * session the server renewed as Private, 2026-12-11) or the session is gone. Only a new session connects then.
     */
    fun resumptionRejected(code: Int?, reason: String?): Boolean =
        code == 1008 && reason.orEmpty().contains("session not found", ignoreCase = true)

    /** A short reason for a renewal after a non-expiry socket failure (the server cools that key down). */
    fun connectError(code: Int?, reason: String?): String =
        listOfNotNull(code?.let { "close $it" }, reason?.trim()?.takeIf { it.isNotEmpty() }?.take(120))
            .joinToString(": ").ifBlank { "socket failed" }

    /** When the window rotation starts: [RENEW_LEAD_MS] before the token expires. */
    fun windowRotationDelayMs(expiresAtMs: Long, nowMs: Long): Long =
        (expiresAtMs - RENEW_LEAD_MS - nowMs).coerceAtLeast(0L)

    fun renewalPrefetchDelayMs(expiresAtMs: Long, nowMs: Long): Long =
        (expiresAtMs - RENEWAL_PREFETCH_LEAD_MS - nowMs).coerceAtLeast(0L)

    fun prefetchedTokenUsable(requestedAtMs: Long, nowMs: Long): Boolean =
        nowMs - requestedAtMs in 0..PREFETCHED_TOKEN_MAX_AGE_MS
}

/**
 * Classifies a Live WebSocket handshake/transport failure into the user-facing terminal outcomes
 * that must not be retried. Port of Android's `GeminiLiveSocketFailurePolicy`
 * (app/.../ai/live/GeminiLiveSocketFailurePolicy.kt). [Outcome.Retryable] falls through to the
 * generic reconnect handling.
 *
 * iOS note: NSURLSessionWebSocketTask exposes the HTTP status of a refused upgrade but not its body,
 * so on iOS a 429 is classified with an empty body ([Outcome.FreeQueued] with a null detail).
 */
object LiveSocketFailurePolicy {
    sealed interface Outcome {
        /** Free tier spent its daily Live minutes (HTTP 429 `live_free_daily_limit`). */
        data object FreeDailyLimit : Outcome

        /** Economy proxy: the plan's quota is used up (HTTP 402). */
        data object QuotaExhausted : Outcome

        /** Economy proxy rejected the session with a 4xx. */
        data class EconomyRejected(val detail: String) : Outcome

        /** The free proxy is full (any 429); a null [detail] means use the localized queue text. */
        data class FreeQueued(val detail: String?) : Outcome

        data object Retryable : Outcome
    }

    /** Only 429 bodies are read, mirroring what the socket listener consumes. */
    fun shouldReadBody(httpCode: Int?): Boolean = httpCode == 429

    fun classify(config: LiveSessionConfig, httpCode: Int?, responseBody: String, failureMessage: String?): Outcome {
        // Only the old proxy answers the handshake itself; a direct Google handshake falls through.
        if (!config.viaProxy) return Outcome.Retryable
        if (httpCode == 429 && config.freeTier && responseBody.contains("live_free_daily_limit")) {
            return Outcome.FreeDailyLimit
        }
        if (config.economy && httpCode == 402) return Outcome.QuotaExhausted
        if (config.economy && httpCode != null && httpCode in 400..499) {
            return Outcome.EconomyRejected(
                when (httpCode) {
                    429 -> "Live is busy or another session is active. Please try again shortly."
                    else -> "Unable to start Economy Live. Check your Pro subscription and try again."
                },
            )
        }
        // Free queue: only the CyanBridge free proxy returns localized live_free_queued.
        if (httpCode == 429 && config.reservationId == LiveSessionConfig.FREE_PROXY_RESERVATION) {
            val queued = responseBody.contains("live_free_queued") || responseBody.contains("live_rate_limited") ||
                failureMessage?.contains("429") == true
            // Any 429 during free is treated as the queue for UX.
            return Outcome.FreeQueued(if (queued) message(responseBody) else null)
        }
        return Outcome.Retryable
    }

    private fun message(body: String): String? = runCatching {
        (Json.parseToJsonElement(body.ifBlank { "{}" }) as? JsonObject)?.optString("message", "")?.takeIf { it.isNotBlank() }
    }.getOrNull()

    /** Fallback free-queue text for the app language tag (lowercased prefix match). */
    fun freeQueueMessage(languageTag: String): String {
        val tag = languageTag.lowercase()
        return when {
            tag.startsWith("pt") -> "Muitos usuários gratuitos no modo Live agora. Você está na fila — tente novamente em instantes."
            tag.startsWith("es") -> "Demasiados usuarios gratuitos en el modo Live ahora mismo. Estás en cola — inténtalo de nuevo en un momento."
            tag.startsWith("de") -> "Zu viele kostenlose Nutzer im Live-Modus. Du bist in der Warteschlange — bitte versuche es gleich erneut."
            tag.startsWith("fr") -> "Trop d'utilisateurs gratuits en mode Live. Vous êtes en file d'attente — réessayez dans un instant."
            tag.startsWith("it") -> "Troppi utenti gratuiti in modalità Live. Sei in coda — riprova tra un momento."
            tag.startsWith("zh") -> "当前 Live 模式的免费用户过多，您已进入排队，请稍后重试。"
            tag.startsWith("ko") -> "현재 Live 모드에 무료 사용자가 많아 대기열에 있습니다. 잠시 후 다시 시도해 주세요."
            tag.startsWith("ru") -> "Слишком много бесплатных пользователей в режиме Live. Вы в очереди — попробуйте ещё раз через мгновение."
            else -> "Too many free users on Live mode right now, you are in queue. Please try again in a moment."
        }
    }
}

/** Spoken Live notices. Port of Android's `GeminiLiveAnnouncement` plus the iOS start/end cues. */
enum class LiveAnnouncement {
    FREE_SESSION_RESTARTING,
    SESSION_RESTARTING,
    FREE_IMAGE_SESSION_RESTARTING,
    IMAGE_SESSION_RESTARTING,
    IMAGE_LIMIT_REACHED,
    SESSION_ENDED,
    FREE_DAILY_LIMIT_REACHED,

    /** A paid plan's cloud quota is used up; the top plan has nothing to upgrade to. */
    QUOTA_EXHAUSTED,
    QUOTA_EXHAUSTED_TOP_PLAN,
    FREE_BUSY,
    PRIVATE_SESSION_BUSY,
    PRIVATE_RATE_LIMITED,
    GENERIC_FAILURE,

    /** Economy was full, so the session runs on a Private token at the Economy price (said once per session). */
    ECONOMY_FALLBACK_PRIVATE,

    /** Android ImageQuestionDefaults.initializingLiveCueForLanguage, spoken when a session starts. */
    INITIALIZING,

    /** iOS only: a short cue when Live closed by itself (idle, goodbye), since the glasses have no screen. */
    ENDED,

    /** iOS only: Live was started without a signed-in CyanBridge account. */
    SIGN_IN_REQUIRED,
    ;

    /** Announcements after which the session is over (GeminiLiveForegroundService.onAnnouncement). */
    val terminal: Boolean
        get() = this in setOf(IMAGE_LIMIT_REACHED, SESSION_ENDED, FREE_BUSY, GENERIC_FAILURE) || usageLimit

    /** The user's usage ran out; the screen shows the spoken text. */
    val usageLimit: Boolean
        get() = this in setOf(FREE_DAILY_LIMIT_REACHED, QUOTA_EXHAUSTED, QUOTA_EXHAUSTED_TOP_PLAN)

    companion object {
        fun quotaExhausted(plan: String?): LiveAnnouncement =
            if (LiveRoutes.isTopPlan(plan.orEmpty())) QUOTA_EXHAUSTED_TOP_PLAN else QUOTA_EXHAUSTED
    }
}

/** Localized announcement texts (Android GeminiLiveAnnouncementMessages; en fallback). */
object LiveAnnouncementMessages {
    fun text(kind: LiveAnnouncement, languageTag: String): String {
        val language = languageTag.substringBefore('-').substringBefore('_').lowercase()
        return translations[language]?.get(kind) ?: translations.getValue("en").getValue(kind)
    }

    private val translations: Map<String, Map<LiveAnnouncement, String>> = mapOf(
        "en" to mapOf(
            LiveAnnouncement.FREE_SESSION_RESTARTING to "Your free Live session has ended. Starting a new free Gemini Live session.",
            LiveAnnouncement.SESSION_RESTARTING to "Your Live session has ended. Starting a new Gemini Live session.",
            LiveAnnouncement.FREE_IMAGE_SESSION_RESTARTING to "Image limit reached for this session. Starting a new free Gemini Live session.",
            LiveAnnouncement.IMAGE_SESSION_RESTARTING to "Image limit reached for this session. Starting a new Gemini Live session.",
            LiveAnnouncement.IMAGE_LIMIT_REACHED to "Image limit reached for this session. Trigger Live again to start a new one.",
            LiveAnnouncement.SESSION_ENDED to "Your Live session has ended. Trigger Live again to start a new one.",
            LiveAnnouncement.FREE_DAILY_LIMIT_REACHED to "Your free Live usage for today has ended. Please consider our Pro Sub, starting at 1 dollar a month, for more usage.",
            LiveAnnouncement.QUOTA_EXHAUSTED to "Your cloud models usage quota has run out. Please consider upgrading.",
            LiveAnnouncement.QUOTA_EXHAUSTED_TOP_PLAN to "Your cloud models usage quota has run out.",
            LiveAnnouncement.FREE_BUSY to "Live is busy. Please try again in a moment.",
            LiveAnnouncement.PRIVATE_SESSION_BUSY to "Another Live session is still active. End it before starting Private Live.",
            LiveAnnouncement.PRIVATE_RATE_LIMITED to "Too many Live session starts. Wait a few minutes before trying Private Live again.",
            LiveAnnouncement.GENERIC_FAILURE to "Gemini Live session failed. Please try again.",
            LiveAnnouncement.ECONOMY_FALLBACK_PRIVATE to "Economy Live is busy, so this session uses Private Live at the Economy price.",
            LiveAnnouncement.INITIALIZING to "Initializing Live.",
            LiveAnnouncement.ENDED to "Live ended.",
            LiveAnnouncement.SIGN_IN_REQUIRED to "Sign in to CyanBridge in the app to use Live.",
        ),
        "pt" to mapOf(
            LiveAnnouncement.FREE_SESSION_RESTARTING to "Sua sessão gratuita do Live terminou. Iniciando uma nova sessão gratuita do Gemini Live.",
            LiveAnnouncement.SESSION_RESTARTING to "Sua sessão do Live terminou. Iniciando uma nova sessão do Gemini Live.",
            LiveAnnouncement.FREE_IMAGE_SESSION_RESTARTING to "O limite de imagens desta sessão foi atingido. Iniciando uma nova sessão gratuita do Gemini Live.",
            LiveAnnouncement.IMAGE_SESSION_RESTARTING to "O limite de imagens desta sessão foi atingido. Iniciando uma nova sessão do Gemini Live.",
            LiveAnnouncement.IMAGE_LIMIT_REACHED to "O limite de imagens desta sessão foi atingido. Acione o Live novamente para iniciar outra.",
            LiveAnnouncement.SESSION_ENDED to "Sua sessão do Live terminou. Acione o Live novamente para iniciar outra.",
            LiveAnnouncement.FREE_DAILY_LIMIT_REACHED to "Seu uso gratuito do Live por hoje acabou. Para usar mais, considere nossa assinatura Pro, a partir de um dólar por mês.",
            LiveAnnouncement.QUOTA_EXHAUSTED to "Sua cota de uso dos modelos na nuvem acabou. Considere fazer um upgrade do seu plano.",
            LiveAnnouncement.QUOTA_EXHAUSTED_TOP_PLAN to "Sua cota de uso dos modelos na nuvem acabou.",
            LiveAnnouncement.FREE_BUSY to "O Live está ocupado. Tente novamente em instantes.",
            LiveAnnouncement.PRIVATE_SESSION_BUSY to "Outra sessão Live ainda está ativa. Encerre-a antes de iniciar o Live Privado.",
            LiveAnnouncement.PRIVATE_RATE_LIMITED to "Muitas tentativas de iniciar o Live. Aguarde alguns minutos antes de tentar o Live Privado novamente.",
            LiveAnnouncement.GENERIC_FAILURE to "A sessão do Gemini Live falhou. Tente novamente.",
            LiveAnnouncement.ECONOMY_FALLBACK_PRIVATE to "O Live Econômico está ocupado, então esta sessão usa o Live Privado pelo preço do Econômico.",
            LiveAnnouncement.INITIALIZING to "Inicializando o Live.",
            LiveAnnouncement.ENDED to "Live encerrado.",
            LiveAnnouncement.SIGN_IN_REQUIRED to "Entre na sua conta CyanBridge no app para usar o Live.",
        ),
        "es" to mapOf(
            LiveAnnouncement.FREE_SESSION_RESTARTING to "Tu sesión gratuita de Live terminó. Iniciando una nueva sesión gratuita de Gemini Live.",
            LiveAnnouncement.SESSION_RESTARTING to "Tu sesión de Live terminó. Iniciando una nueva sesión de Gemini Live.",
            LiveAnnouncement.FREE_IMAGE_SESSION_RESTARTING to "Se alcanzó el límite de imágenes de esta sesión. Iniciando una nueva sesión gratuita de Gemini Live.",
            LiveAnnouncement.IMAGE_SESSION_RESTARTING to "Se alcanzó el límite de imágenes de esta sesión. Iniciando una nueva sesión de Gemini Live.",
            LiveAnnouncement.IMAGE_LIMIT_REACHED to "Se alcanzó el límite de imágenes de esta sesión. Activa Live de nuevo para iniciar otra.",
            LiveAnnouncement.SESSION_ENDED to "Tu sesión de Live terminó. Activa Live de nuevo para iniciar otra.",
            LiveAnnouncement.FREE_DAILY_LIMIT_REACHED to "Tu uso gratuito de Live de hoy ha terminado. Para usarlo más, considera nuestra suscripción Pro, desde un dólar al mes.",
            LiveAnnouncement.QUOTA_EXHAUSTED to "Se ha agotado tu cuota de uso de los modelos en la nube. Considera mejorar tu plan.",
            LiveAnnouncement.QUOTA_EXHAUSTED_TOP_PLAN to "Se ha agotado tu cuota de uso de los modelos en la nube.",
            LiveAnnouncement.FREE_BUSY to "Live está ocupado. Inténtalo de nuevo en un momento.",
            LiveAnnouncement.GENERIC_FAILURE to "La sesión de Gemini Live falló. Inténtalo de nuevo.",
            LiveAnnouncement.ECONOMY_FALLBACK_PRIVATE to "Live Economy está ocupado, así que esta sesión usa Live Privado al precio de Economy.",
            LiveAnnouncement.INITIALIZING to "Inicializando Live.",
            LiveAnnouncement.ENDED to "Live finalizado.",
            LiveAnnouncement.SIGN_IN_REQUIRED to "Inicia sesión en CyanBridge en la app para usar Live.",
        ),
        "de" to mapOf(
            LiveAnnouncement.FREE_SESSION_RESTARTING to "Deine kostenlose Live-Sitzung ist beendet. Eine neue kostenlose Gemini-Live-Sitzung wird gestartet.",
            LiveAnnouncement.SESSION_RESTARTING to "Deine Live-Sitzung ist beendet. Eine neue Gemini-Live-Sitzung wird gestartet.",
            LiveAnnouncement.FREE_IMAGE_SESSION_RESTARTING to "Das Bildlimit dieser Sitzung ist erreicht. Eine neue kostenlose Gemini-Live-Sitzung wird gestartet.",
            LiveAnnouncement.IMAGE_SESSION_RESTARTING to "Das Bildlimit dieser Sitzung ist erreicht. Eine neue Gemini-Live-Sitzung wird gestartet.",
            LiveAnnouncement.IMAGE_LIMIT_REACHED to "Das Bildlimit dieser Sitzung ist erreicht. Löse Live erneut aus, um eine neue Sitzung zu starten.",
            LiveAnnouncement.SESSION_ENDED to "Deine Live-Sitzung ist beendet. Löse Live erneut aus, um eine neue zu starten.",
            LiveAnnouncement.FREE_DAILY_LIMIT_REACHED to "Deine kostenlose Live-Nutzung für heute ist aufgebraucht. Für mehr Nutzung gibt es unser Pro-Abo, ab einem Dollar im Monat.",
            LiveAnnouncement.QUOTA_EXHAUSTED to "Dein Nutzungskontingent für Cloud-Modelle ist aufgebraucht. Du kannst auf einen größeren Tarif wechseln.",
            LiveAnnouncement.QUOTA_EXHAUSTED_TOP_PLAN to "Dein Nutzungskontingent für Cloud-Modelle ist aufgebraucht.",
            LiveAnnouncement.FREE_BUSY to "Live ist beschäftigt. Bitte versuche es gleich erneut.",
            LiveAnnouncement.GENERIC_FAILURE to "Die Gemini-Live-Sitzung ist fehlgeschlagen. Bitte versuche es erneut.",
            LiveAnnouncement.ECONOMY_FALLBACK_PRIVATE to "Live Economy ist ausgelastet, deshalb nutzt diese Sitzung Live Private zum Economy-Preis.",
            LiveAnnouncement.INITIALIZING to "Live wird initialisiert.",
            LiveAnnouncement.ENDED to "Live beendet.",
            LiveAnnouncement.SIGN_IN_REQUIRED to "Melde dich in der App bei CyanBridge an, um Live zu nutzen.",
        ),
        "fr" to mapOf(
            LiveAnnouncement.FREE_SESSION_RESTARTING to "Votre session Live gratuite est terminée. Démarrage d'une nouvelle session Gemini Live gratuite.",
            LiveAnnouncement.SESSION_RESTARTING to "Votre session Live est terminée. Démarrage d'une nouvelle session Gemini Live.",
            LiveAnnouncement.FREE_IMAGE_SESSION_RESTARTING to "La limite d'images de cette session est atteinte. Démarrage d'une nouvelle session Gemini Live gratuite.",
            LiveAnnouncement.IMAGE_SESSION_RESTARTING to "La limite d'images de cette session est atteinte. Démarrage d'une nouvelle session Gemini Live.",
            LiveAnnouncement.IMAGE_LIMIT_REACHED to "La limite d'images de cette session est atteinte. Déclenchez de nouveau Live pour en démarrer une autre.",
            LiveAnnouncement.SESSION_ENDED to "Votre session Live est terminée. Déclenchez de nouveau Live pour en démarrer une autre.",
            LiveAnnouncement.FREE_DAILY_LIMIT_REACHED to "Votre utilisation gratuite de Live est terminée pour aujourd'hui. Pour en profiter davantage, pensez à notre abonnement Pro, à partir d'un dollar par mois.",
            LiveAnnouncement.QUOTA_EXHAUSTED to "Votre quota d'utilisation des modèles cloud est épuisé. Pensez à passer à un forfait supérieur.",
            LiveAnnouncement.QUOTA_EXHAUSTED_TOP_PLAN to "Votre quota d'utilisation des modèles cloud est épuisé.",
            LiveAnnouncement.FREE_BUSY to "Live est occupé. Veuillez réessayer dans un instant.",
            LiveAnnouncement.GENERIC_FAILURE to "La session Gemini Live a échoué. Veuillez réessayer.",
            LiveAnnouncement.ECONOMY_FALLBACK_PRIVATE to "Live Économie est saturé : cette session utilise Live Privé au prix Économie.",
            LiveAnnouncement.INITIALIZING to "Initialisation de Live.",
            LiveAnnouncement.ENDED to "Live terminé.",
            LiveAnnouncement.SIGN_IN_REQUIRED to "Connectez-vous à CyanBridge dans l'app pour utiliser Live.",
        ),
        "it" to mapOf(
            LiveAnnouncement.FREE_SESSION_RESTARTING to "La sessione Live gratuita è terminata. Avvio di una nuova sessione Gemini Live gratuita.",
            LiveAnnouncement.SESSION_RESTARTING to "La sessione Live è terminata. Avvio di una nuova sessione Gemini Live.",
            LiveAnnouncement.FREE_IMAGE_SESSION_RESTARTING to "È stato raggiunto il limite di immagini per questa sessione. Avvio di una nuova sessione Gemini Live gratuita.",
            LiveAnnouncement.IMAGE_SESSION_RESTARTING to "È stato raggiunto il limite di immagini per questa sessione. Avvio di una nuova sessione Gemini Live.",
            LiveAnnouncement.IMAGE_LIMIT_REACHED to "È stato raggiunto il limite di immagini per questa sessione. Attiva di nuovo Live per avviarne una nuova.",
            LiveAnnouncement.SESSION_ENDED to "La sessione Live è terminata. Attiva di nuovo Live per avviarne una nuova.",
            LiveAnnouncement.FREE_DAILY_LIMIT_REACHED to "Il tuo utilizzo gratuito di Live per oggi è terminato. Per usarlo di più, valuta il nostro abbonamento Pro, a partire da un dollaro al mese.",
            LiveAnnouncement.QUOTA_EXHAUSTED to "La tua quota di utilizzo dei modelli cloud è esaurita. Valuta il passaggio a un piano superiore.",
            LiveAnnouncement.QUOTA_EXHAUSTED_TOP_PLAN to "La tua quota di utilizzo dei modelli cloud è esaurita.",
            LiveAnnouncement.FREE_BUSY to "Live è occupato. Riprova tra un momento.",
            LiveAnnouncement.GENERIC_FAILURE to "La sessione Gemini Live non è riuscita. Riprova.",
            LiveAnnouncement.ECONOMY_FALLBACK_PRIVATE to "Live Economy è occupato, quindi questa sessione usa Live Privato al prezzo Economy.",
            LiveAnnouncement.INITIALIZING to "Inizializzazione di Live.",
            LiveAnnouncement.ENDED to "Live terminato.",
            LiveAnnouncement.SIGN_IN_REQUIRED to "Accedi a CyanBridge nell'app per usare Live.",
        ),
        "zh" to mapOf(
            LiveAnnouncement.FREE_SESSION_RESTARTING to "您的免费 Live 会话已结束。正在启动新的免费 Gemini Live 会话。",
            LiveAnnouncement.SESSION_RESTARTING to "您的 Live 会话已结束。正在启动新的 Gemini Live 会话。",
            LiveAnnouncement.FREE_IMAGE_SESSION_RESTARTING to "本次会话已达到图片上限。正在启动新的免费 Gemini Live 会话。",
            LiveAnnouncement.IMAGE_SESSION_RESTARTING to "本次会话已达到图片上限。正在启动新的 Gemini Live 会话。",
            LiveAnnouncement.IMAGE_LIMIT_REACHED to "本次会话已达到图片上限。请再次触发 Live 以启动新会话。",
            LiveAnnouncement.SESSION_ENDED to "您的 Live 会话已结束。请再次触发 Live 以启动新会话。",
            LiveAnnouncement.FREE_DAILY_LIMIT_REACHED to "您今天的免费 Live 用量已用完。如需更多用量，请考虑我们的 Pro 订阅，每月一美元起。",
            LiveAnnouncement.QUOTA_EXHAUSTED to "您的云端模型用量配额已用完。请考虑升级套餐。",
            LiveAnnouncement.QUOTA_EXHAUSTED_TOP_PLAN to "您的云端模型用量配额已用完。",
            LiveAnnouncement.FREE_BUSY to "Live 当前繁忙。请稍后重试。",
            LiveAnnouncement.GENERIC_FAILURE to "Gemini Live 会话失败。请重试。",
            LiveAnnouncement.ECONOMY_FALLBACK_PRIVATE to "Live 经济模式繁忙，本次会话将以经济模式的价格使用 Live 私密模式。",
            LiveAnnouncement.INITIALIZING to "正在初始化实时模式。",
            LiveAnnouncement.ENDED to "实时模式已结束。",
            LiveAnnouncement.SIGN_IN_REQUIRED to "请在应用中登录 CyanBridge 以使用 Live。",
        ),
        "ko" to mapOf(
            LiveAnnouncement.FREE_SESSION_RESTARTING to "무료 Live 세션이 종료되었습니다. 새로운 무료 Gemini Live 세션을 시작합니다.",
            LiveAnnouncement.SESSION_RESTARTING to "Live 세션이 종료되었습니다. 새로운 Gemini Live 세션을 시작합니다.",
            LiveAnnouncement.FREE_IMAGE_SESSION_RESTARTING to "이 세션의 이미지 한도에 도달했습니다. 새로운 무료 Gemini Live 세션을 시작합니다.",
            LiveAnnouncement.IMAGE_SESSION_RESTARTING to "이 세션의 이미지 한도에 도달했습니다. 새로운 Gemini Live 세션을 시작합니다.",
            LiveAnnouncement.IMAGE_LIMIT_REACHED to "이 세션의 이미지 한도에 도달했습니다. 새 세션을 시작하려면 Live를 다시 실행하세요.",
            LiveAnnouncement.SESSION_ENDED to "Live 세션이 종료되었습니다. 새 세션을 시작하려면 Live를 다시 실행하세요.",
            LiveAnnouncement.FREE_DAILY_LIMIT_REACHED to "오늘의 무료 Live 사용량을 모두 사용했습니다. 더 사용하려면 한 달에 1달러부터 시작하는 Pro 구독을 고려해 주세요.",
            LiveAnnouncement.QUOTA_EXHAUSTED to "클라우드 모델 사용 할당량을 모두 사용했습니다. 요금제 업그레이드를 고려해 주세요.",
            LiveAnnouncement.QUOTA_EXHAUSTED_TOP_PLAN to "클라우드 모델 사용 할당량을 모두 사용했습니다.",
            LiveAnnouncement.FREE_BUSY to "Live가 사용 중입니다. 잠시 후 다시 시도하세요.",
            LiveAnnouncement.GENERIC_FAILURE to "Gemini Live 세션에 실패했습니다. 다시 시도하세요.",
            LiveAnnouncement.ECONOMY_FALLBACK_PRIVATE to "Live 이코노미가 혼잡해 이번 세션은 이코노미 가격으로 Live 프라이빗을 사용합니다.",
            LiveAnnouncement.INITIALIZING to "라이브를 초기화하고 있습니다.",
            LiveAnnouncement.ENDED to "라이브가 종료되었습니다.",
            LiveAnnouncement.SIGN_IN_REQUIRED to "Live를 사용하려면 앱에서 CyanBridge에 로그인하세요.",
        ),
        "ru" to mapOf(
            LiveAnnouncement.FREE_SESSION_RESTARTING to "Бесплатный сеанс Live завершён. Запускается новый бесплатный сеанс Gemini Live.",
            LiveAnnouncement.SESSION_RESTARTING to "Сеанс Live завершён. Запускается новый сеанс Gemini Live.",
            LiveAnnouncement.FREE_IMAGE_SESSION_RESTARTING to "Достигнут лимит изображений для этого сеанса. Запускается новый бесплатный сеанс Gemini Live.",
            LiveAnnouncement.IMAGE_SESSION_RESTARTING to "Достигнут лимит изображений для этого сеанса. Запускается новый сеанс Gemini Live.",
            LiveAnnouncement.IMAGE_LIMIT_REACHED to "Достигнут лимит изображений для этого сеанса. Запустите Live снова, чтобы начать новый.",
            LiveAnnouncement.SESSION_ENDED to "Сеанс Live завершён. Запустите Live снова, чтобы начать новый.",
            LiveAnnouncement.FREE_DAILY_LIMIT_REACHED to "Бесплатное использование Live на сегодня закончилось. Чтобы пользоваться больше, рассмотрите подписку Pro — от одного доллара в месяц.",
            LiveAnnouncement.QUOTA_EXHAUSTED to "Ваша квота на использование облачных моделей исчерпана. Рассмотрите переход на более высокий тариф.",
            LiveAnnouncement.QUOTA_EXHAUSTED_TOP_PLAN to "Ваша квота на использование облачных моделей исчерпана.",
            LiveAnnouncement.FREE_BUSY to "Live сейчас занят. Повторите попытку через некоторое время.",
            LiveAnnouncement.GENERIC_FAILURE to "Сеанс Gemini Live завершился с ошибкой. Повторите попытку.",
            LiveAnnouncement.ECONOMY_FALLBACK_PRIVATE to "Live Эконом сейчас занят, поэтому этот сеанс использует Live Приватный по цене Эконом.",
            LiveAnnouncement.INITIALIZING to "Инициализация Live.",
            LiveAnnouncement.ENDED to "Live завершён.",
            LiveAnnouncement.SIGN_IN_REQUIRED to "Войдите в CyanBridge в приложении, чтобы использовать Live.",
        ),
    )
}

/** Port of Android's `GeminiLiveReconnectAnnouncementPolicy` (GeminiLiveAnnouncement.kt). */
object LiveReconnectAnnouncementPolicy {
    const val FREE_PROXY_ROTATION_ANNOUNCEMENT_AFTER_MS = 4 * 60 * 1000L + 45 * 1000L

    fun resolve(
        proxySession: Boolean,
        freeTier: Boolean,
        setupCompleted: Boolean,
        listeningDurationMs: Long,
        reason: String,
    ): LiveAnnouncement? {
        if (!proxySession || !setupCompleted) return null
        val imageLimit = reason.contains("image limit", ignoreCase = true)
        val sessionRotation = reason.contains("session_rotation", ignoreCase = true) ||
            listeningDurationMs >= FREE_PROXY_ROTATION_ANNOUNCEMENT_AFTER_MS
        return when {
            imageLimit && freeTier -> LiveAnnouncement.FREE_IMAGE_SESSION_RESTARTING
            imageLimit -> LiveAnnouncement.IMAGE_SESSION_RESTARTING
            sessionRotation && freeTier -> LiveAnnouncement.FREE_SESSION_RESTARTING
            sessionRotation -> LiveAnnouncement.SESSION_RESTARTING
            else -> null
        }
    }

    fun detail(announcement: LiveAnnouncement?): String? = when (announcement) {
        LiveAnnouncement.FREE_SESSION_RESTARTING -> "Starting a new free Gemini Live session"
        LiveAnnouncement.SESSION_RESTARTING -> "Starting a new Gemini Live session"
        LiveAnnouncement.FREE_IMAGE_SESSION_RESTARTING -> "Image limit reached; starting a new free Gemini Live session"
        LiveAnnouncement.IMAGE_SESSION_RESTARTING -> "Image limit reached; starting a new Gemini Live session"
        else -> null
    }
}
