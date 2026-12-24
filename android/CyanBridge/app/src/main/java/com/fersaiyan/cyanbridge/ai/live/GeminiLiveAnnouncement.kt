package com.fersaiyan.cyanbridge.ai.live

import com.fersaiyan.cyanbridge.shared.glasses.GlassesVideoRefusal
import com.fersaiyan.cyanbridge.shared.live.LiveAnnouncement
import com.fersaiyan.cyanbridge.shared.live.LiveAnnouncementMessages
import com.fersaiyan.cyanbridge.shared.live.LiveRoutes
import java.util.Locale

enum class GeminiLiveAnnouncement {
    /** A new session starts ([LiveStartCue]); not on renewals. */
    STARTING,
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
    /** The glasses refuse live video until they are charged; Live goes on with photos. */
    VIDEO_BATTERY_LOW,
    /** Their camera does not start until they were switched off; Live goes on with photos. */
    VIDEO_CAMERA_STUCK;

    /** The text the iPhone and Walking Aid use too. */
    internal val videoRefusal: GlassesVideoRefusal?
        get() = when (this) {
            VIDEO_BATTERY_LOW -> GlassesVideoRefusal.LOW_BATTERY
            VIDEO_CAMERA_STUCK -> GlassesVideoRefusal.CAMERA_STUCK
            else -> null
        }

    /** The user's usage ran out: the shared (iPhone) text, which the screen shows too. Null for other notices. */
    internal val usageLimit: LiveAnnouncement?
        get() = when (this) {
            FREE_DAILY_LIMIT_REACHED -> LiveAnnouncement.FREE_DAILY_LIMIT_REACHED
            QUOTA_EXHAUSTED -> LiveAnnouncement.QUOTA_EXHAUSTED
            QUOTA_EXHAUSTED_TOP_PLAN -> LiveAnnouncement.QUOTA_EXHAUSTED_TOP_PLAN
            else -> null
        }

    /** Why the session is over, or never started. */
    internal val endsSession: Boolean
        get() = usageLimit != null ||
            this in setOf(SESSION_ENDED, FREE_BUSY, PRIVATE_SESSION_BUSY, PRIVATE_RATE_LIMITED, GENERIC_FAILURE)

    internal companion object {
        fun of(refusal: GlassesVideoRefusal): GeminiLiveAnnouncement = entries.first { it.videoRefusal == refusal }

        fun quotaExhausted(plan: String?): GeminiLiveAnnouncement =
            if (LiveRoutes.isTopPlan(plan.orEmpty())) QUOTA_EXHAUSTED_TOP_PLAN else QUOTA_EXHAUSTED
    }
}

object GeminiLiveAnnouncementMessages {
    fun text(kind: GeminiLiveAnnouncement, languageTag: String): String {
        kind.usageLimit?.let { return LiveAnnouncementMessages.text(it, languageTag) }
        kind.videoRefusal?.let { return it.text(languageTag) }
        val language = Locale.forLanguageTag(languageTag).language.lowercase(Locale.ROOT)
        return translations[language]?.get(kind) ?: translations.getValue("en").getValue(kind)
    }

    private val translations = mapOf(
        "en" to mapOf(
            GeminiLiveAnnouncement.STARTING to "Starting Live.",
            GeminiLiveAnnouncement.FREE_SESSION_RESTARTING to "Your free Live session has ended. Starting a new free Gemini Live session.",
            GeminiLiveAnnouncement.SESSION_RESTARTING to "Your Live session has ended. Starting a new Gemini Live session.",
            GeminiLiveAnnouncement.FREE_IMAGE_SESSION_RESTARTING to "Image limit reached for this session. Starting a new free Gemini Live session.",
            GeminiLiveAnnouncement.IMAGE_SESSION_RESTARTING to "Image limit reached for this session. Starting a new Gemini Live session.",
            GeminiLiveAnnouncement.IMAGE_LIMIT_REACHED to "Image limit reached for this session. Trigger Live again to start a new one.",
            GeminiLiveAnnouncement.SESSION_ENDED to "Your Live session has ended. Trigger Live again to start a new one.",
            GeminiLiveAnnouncement.FREE_BUSY to "Live is busy. Please try again in a moment.",
            GeminiLiveAnnouncement.PRIVATE_SESSION_BUSY to "Another Live session is still active. End it before starting Private Live.",
            GeminiLiveAnnouncement.PRIVATE_RATE_LIMITED to "Too many Live session starts. Wait a few minutes before trying Private Live again.",
            GeminiLiveAnnouncement.GENERIC_FAILURE to "Gemini Live session failed. Please try again.",
            GeminiLiveAnnouncement.ECONOMY_FALLBACK_PRIVATE to "Economy Live is busy, so this session uses Private Live at the Economy price.",
        ),
        "pt" to mapOf(
            GeminiLiveAnnouncement.STARTING to "Iniciando o Live.",
            GeminiLiveAnnouncement.FREE_SESSION_RESTARTING to "Sua sessão gratuita do Live terminou. Iniciando uma nova sessão gratuita do Gemini Live.",
            GeminiLiveAnnouncement.SESSION_RESTARTING to "Sua sessão do Live terminou. Iniciando uma nova sessão do Gemini Live.",
            GeminiLiveAnnouncement.FREE_IMAGE_SESSION_RESTARTING to "O limite de imagens desta sessão foi atingido. Iniciando uma nova sessão gratuita do Gemini Live.",
            GeminiLiveAnnouncement.IMAGE_SESSION_RESTARTING to "O limite de imagens desta sessão foi atingido. Iniciando uma nova sessão do Gemini Live.",
            GeminiLiveAnnouncement.IMAGE_LIMIT_REACHED to "O limite de imagens desta sessão foi atingido. Acione o Live novamente para iniciar outra.",
            GeminiLiveAnnouncement.SESSION_ENDED to "Sua sessão do Live terminou. Acione o Live novamente para iniciar outra.",
            GeminiLiveAnnouncement.FREE_BUSY to "O Live está ocupado. Tente novamente em instantes.",
            GeminiLiveAnnouncement.PRIVATE_SESSION_BUSY to "Outra sessão Live ainda está ativa. Encerre-a antes de iniciar o Live Privado.",
            GeminiLiveAnnouncement.PRIVATE_RATE_LIMITED to "Muitas tentativas de iniciar o Live. Aguarde alguns minutos antes de tentar o Live Privado novamente.",
            GeminiLiveAnnouncement.GENERIC_FAILURE to "A sessão do Gemini Live falhou. Tente novamente.",
            GeminiLiveAnnouncement.ECONOMY_FALLBACK_PRIVATE to "O Live Econômico está ocupado, então esta sessão usa o Live Privado pelo preço do Econômico.",
        ),
        "es" to mapOf(
            GeminiLiveAnnouncement.STARTING to "Iniciando Live.",
            GeminiLiveAnnouncement.FREE_SESSION_RESTARTING to "Tu sesión gratuita de Live terminó. Iniciando una nueva sesión gratuita de Gemini Live.",
            GeminiLiveAnnouncement.SESSION_RESTARTING to "Tu sesión de Live terminó. Iniciando una nueva sesión de Gemini Live.",
            GeminiLiveAnnouncement.FREE_IMAGE_SESSION_RESTARTING to "Se alcanzó el límite de imágenes de esta sesión. Iniciando una nueva sesión gratuita de Gemini Live.",
            GeminiLiveAnnouncement.IMAGE_SESSION_RESTARTING to "Se alcanzó el límite de imágenes de esta sesión. Iniciando una nueva sesión de Gemini Live.",
            GeminiLiveAnnouncement.IMAGE_LIMIT_REACHED to "Se alcanzó el límite de imágenes de esta sesión. Activa Live de nuevo para iniciar otra.",
            GeminiLiveAnnouncement.SESSION_ENDED to "Tu sesión de Live terminó. Activa Live de nuevo para iniciar otra.",
            GeminiLiveAnnouncement.FREE_BUSY to "Live está ocupado. Inténtalo de nuevo en un momento.",
            GeminiLiveAnnouncement.GENERIC_FAILURE to "La sesión de Gemini Live falló. Inténtalo de nuevo.",
            GeminiLiveAnnouncement.ECONOMY_FALLBACK_PRIVATE to "Live Economy está ocupado, así que esta sesión usa Live Privado al precio de Economy.",
        ),
        "de" to mapOf(
            GeminiLiveAnnouncement.STARTING to "Live wird gestartet.",
            GeminiLiveAnnouncement.FREE_SESSION_RESTARTING to "Deine kostenlose Live-Sitzung ist beendet. Eine neue kostenlose Gemini-Live-Sitzung wird gestartet.",
            GeminiLiveAnnouncement.SESSION_RESTARTING to "Deine Live-Sitzung ist beendet. Eine neue Gemini-Live-Sitzung wird gestartet.",
            GeminiLiveAnnouncement.FREE_IMAGE_SESSION_RESTARTING to "Das Bildlimit dieser Sitzung ist erreicht. Eine neue kostenlose Gemini-Live-Sitzung wird gestartet.",
            GeminiLiveAnnouncement.IMAGE_SESSION_RESTARTING to "Das Bildlimit dieser Sitzung ist erreicht. Eine neue Gemini-Live-Sitzung wird gestartet.",
            GeminiLiveAnnouncement.IMAGE_LIMIT_REACHED to "Das Bildlimit dieser Sitzung ist erreicht. Löse Live erneut aus, um eine neue Sitzung zu starten.",
            GeminiLiveAnnouncement.SESSION_ENDED to "Deine Live-Sitzung ist beendet. Löse Live erneut aus, um eine neue zu starten.",
            GeminiLiveAnnouncement.FREE_BUSY to "Live ist beschäftigt. Bitte versuche es gleich erneut.",
            GeminiLiveAnnouncement.GENERIC_FAILURE to "Die Gemini-Live-Sitzung ist fehlgeschlagen. Bitte versuche es erneut.",
            GeminiLiveAnnouncement.ECONOMY_FALLBACK_PRIVATE to "Live Economy ist ausgelastet, deshalb nutzt diese Sitzung Live Private zum Economy-Preis.",
        ),
        "fr" to mapOf(
            GeminiLiveAnnouncement.STARTING to "Démarrage de Live.",
            GeminiLiveAnnouncement.FREE_SESSION_RESTARTING to "Votre session Live gratuite est terminée. Démarrage d'une nouvelle session Gemini Live gratuite.",
            GeminiLiveAnnouncement.SESSION_RESTARTING to "Votre session Live est terminée. Démarrage d'une nouvelle session Gemini Live.",
            GeminiLiveAnnouncement.FREE_IMAGE_SESSION_RESTARTING to "La limite d'images de cette session est atteinte. Démarrage d'une nouvelle session Gemini Live gratuite.",
            GeminiLiveAnnouncement.IMAGE_SESSION_RESTARTING to "La limite d'images de cette session est atteinte. Démarrage d'une nouvelle session Gemini Live.",
            GeminiLiveAnnouncement.IMAGE_LIMIT_REACHED to "La limite d'images de cette session est atteinte. Déclenchez de nouveau Live pour en démarrer une autre.",
            GeminiLiveAnnouncement.SESSION_ENDED to "Votre session Live est terminée. Déclenchez de nouveau Live pour en démarrer une autre.",
            GeminiLiveAnnouncement.FREE_BUSY to "Live est occupé. Veuillez réessayer dans un instant.",
            GeminiLiveAnnouncement.GENERIC_FAILURE to "La session Gemini Live a échoué. Veuillez réessayer.",
            GeminiLiveAnnouncement.ECONOMY_FALLBACK_PRIVATE to "Live Économie est saturé : cette session utilise Live Privé au prix Économie.",
        ),
        "it" to mapOf(
            GeminiLiveAnnouncement.STARTING to "Avvio di Live.",
            GeminiLiveAnnouncement.FREE_SESSION_RESTARTING to "La sessione Live gratuita è terminata. Avvio di una nuova sessione Gemini Live gratuita.",
            GeminiLiveAnnouncement.SESSION_RESTARTING to "La sessione Live è terminata. Avvio di una nuova sessione Gemini Live.",
            GeminiLiveAnnouncement.FREE_IMAGE_SESSION_RESTARTING to "È stato raggiunto il limite di immagini per questa sessione. Avvio di una nuova sessione Gemini Live gratuita.",
            GeminiLiveAnnouncement.IMAGE_SESSION_RESTARTING to "È stato raggiunto il limite di immagini per questa sessione. Avvio di una nuova sessione Gemini Live.",
            GeminiLiveAnnouncement.IMAGE_LIMIT_REACHED to "È stato raggiunto il limite di immagini per questa sessione. Attiva di nuovo Live per avviarne una nuova.",
            GeminiLiveAnnouncement.SESSION_ENDED to "La sessione Live è terminata. Attiva di nuovo Live per avviarne una nuova.",
            GeminiLiveAnnouncement.FREE_BUSY to "Live è occupato. Riprova tra un momento.",
            GeminiLiveAnnouncement.GENERIC_FAILURE to "La sessione Gemini Live non è riuscita. Riprova.",
            GeminiLiveAnnouncement.ECONOMY_FALLBACK_PRIVATE to "Live Economy è occupato, quindi questa sessione usa Live Privato al prezzo Economy.",
        ),
        "zh" to mapOf(
            GeminiLiveAnnouncement.STARTING to "正在启动实时模式。",
            GeminiLiveAnnouncement.FREE_SESSION_RESTARTING to "您的免费 Live 会话已结束。正在启动新的免费 Gemini Live 会话。",
            GeminiLiveAnnouncement.SESSION_RESTARTING to "您的 Live 会话已结束。正在启动新的 Gemini Live 会话。",
            GeminiLiveAnnouncement.FREE_IMAGE_SESSION_RESTARTING to "本次会话已达到图片上限。正在启动新的免费 Gemini Live 会话。",
            GeminiLiveAnnouncement.IMAGE_SESSION_RESTARTING to "本次会话已达到图片上限。正在启动新的 Gemini Live 会话。",
            GeminiLiveAnnouncement.IMAGE_LIMIT_REACHED to "本次会话已达到图片上限。请再次触发 Live 以启动新会话。",
            GeminiLiveAnnouncement.SESSION_ENDED to "您的 Live 会话已结束。请再次触发 Live 以启动新会话。",
            GeminiLiveAnnouncement.FREE_BUSY to "Live 当前繁忙。请稍后重试。",
            GeminiLiveAnnouncement.GENERIC_FAILURE to "Gemini Live 会话失败。请重试。",
            GeminiLiveAnnouncement.ECONOMY_FALLBACK_PRIVATE to "Live 经济模式繁忙，本次会话将以经济模式的价格使用 Live 私密模式。",
        ),
        "ko" to mapOf(
            GeminiLiveAnnouncement.STARTING to "라이브를 시작합니다.",
            GeminiLiveAnnouncement.FREE_SESSION_RESTARTING to "무료 Live 세션이 종료되었습니다. 새로운 무료 Gemini Live 세션을 시작합니다.",
            GeminiLiveAnnouncement.SESSION_RESTARTING to "Live 세션이 종료되었습니다. 새로운 Gemini Live 세션을 시작합니다.",
            GeminiLiveAnnouncement.FREE_IMAGE_SESSION_RESTARTING to "이 세션의 이미지 한도에 도달했습니다. 새로운 무료 Gemini Live 세션을 시작합니다.",
            GeminiLiveAnnouncement.IMAGE_SESSION_RESTARTING to "이 세션의 이미지 한도에 도달했습니다. 새로운 Gemini Live 세션을 시작합니다.",
            GeminiLiveAnnouncement.IMAGE_LIMIT_REACHED to "이 세션의 이미지 한도에 도달했습니다. 새 세션을 시작하려면 Live를 다시 실행하세요.",
            GeminiLiveAnnouncement.SESSION_ENDED to "Live 세션이 종료되었습니다. 새 세션을 시작하려면 Live를 다시 실행하세요.",
            GeminiLiveAnnouncement.FREE_BUSY to "Live가 사용 중입니다. 잠시 후 다시 시도하세요.",
            GeminiLiveAnnouncement.GENERIC_FAILURE to "Gemini Live 세션에 실패했습니다. 다시 시도하세요.",
            GeminiLiveAnnouncement.ECONOMY_FALLBACK_PRIVATE to "Live 이코노미가 혼잡해 이번 세션은 이코노미 가격으로 Live 프라이빗을 사용합니다.",
        ),
        "ru" to mapOf(
            GeminiLiveAnnouncement.STARTING to "Запускаю Live.",
            GeminiLiveAnnouncement.FREE_SESSION_RESTARTING to "Бесплатный сеанс Live завершён. Запускается новый бесплатный сеанс Gemini Live.",
            GeminiLiveAnnouncement.SESSION_RESTARTING to "Сеанс Live завершён. Запускается новый сеанс Gemini Live.",
            GeminiLiveAnnouncement.FREE_IMAGE_SESSION_RESTARTING to "Достигнут лимит изображений для этого сеанса. Запускается новый бесплатный сеанс Gemini Live.",
            GeminiLiveAnnouncement.IMAGE_SESSION_RESTARTING to "Достигнут лимит изображений для этого сеанса. Запускается новый сеанс Gemini Live.",
            GeminiLiveAnnouncement.IMAGE_LIMIT_REACHED to "Достигнут лимит изображений для этого сеанса. Запустите Live снова, чтобы начать новый.",
            GeminiLiveAnnouncement.SESSION_ENDED to "Сеанс Live завершён. Запустите Live снова, чтобы начать новый.",
            GeminiLiveAnnouncement.FREE_BUSY to "Live сейчас занят. Повторите попытку через некоторое время.",
            GeminiLiveAnnouncement.GENERIC_FAILURE to "Сеанс Gemini Live завершился с ошибкой. Повторите попытку.",
            GeminiLiveAnnouncement.ECONOMY_FALLBACK_PRIVATE to "Live Эконом сейчас занят, поэтому этот сеанс использует Live Приватный по цене Эконом.",
        ),
    )
}

object GeminiLiveReconnectAnnouncementPolicy {
    const val FREE_PROXY_ROTATION_ANNOUNCEMENT_AFTER_MS = 4 * 60 * 1000L + 45 * 1000L

    fun resolve(
        proxySession: Boolean,
        freeTier: Boolean,
        setupCompleted: Boolean,
        listeningDurationMs: Long,
        reason: String,
    ): GeminiLiveAnnouncement? {
        if (!proxySession || !setupCompleted) return null
        val imageLimit = reason.contains("image limit", ignoreCase = true)
        val sessionRotation = reason.contains("session_rotation", ignoreCase = true) ||
            listeningDurationMs >= FREE_PROXY_ROTATION_ANNOUNCEMENT_AFTER_MS
        return when {
            imageLimit && freeTier -> GeminiLiveAnnouncement.FREE_IMAGE_SESSION_RESTARTING
            imageLimit -> GeminiLiveAnnouncement.IMAGE_SESSION_RESTARTING
            sessionRotation && freeTier ->
                GeminiLiveAnnouncement.FREE_SESSION_RESTARTING
            sessionRotation ->
                GeminiLiveAnnouncement.SESSION_RESTARTING
            else -> null
        }
    }

    fun detail(announcement: GeminiLiveAnnouncement?): String? = when (announcement) {
        GeminiLiveAnnouncement.FREE_SESSION_RESTARTING -> "Starting a new free Gemini Live session"
        GeminiLiveAnnouncement.SESSION_RESTARTING -> "Starting a new Gemini Live session"
        GeminiLiveAnnouncement.FREE_IMAGE_SESSION_RESTARTING -> "Image limit reached; starting a new free Gemini Live session"
        GeminiLiveAnnouncement.IMAGE_SESSION_RESTARTING -> "Image limit reached; starting a new Gemini Live session"
        else -> null
    }
}
