package com.fersaiyan.cyanbridge.shared.ai

/**
 * Failure texts that older paths return as if they were answers: Android's localized relay errors
 * ([RelayErrorClassifier] kinds, in every app language) and iOS's "Error: …". They must never be stored as a chat
 * title, memory, summary or fact.
 */
object ErrorReplyText {
    /** Compared with the start of the text, ignoring case. */
    private val ERROR_PREFIXES = listOf(
        "error:",
        // "Relay error: %s"
        "relay error", "relay-fehler", "error del relay", "erreur du relay", "errore relay", "erro do relay",
        "ошибка ретранслятора", "릴레이 오류", "中继错误",
        // "Authentication failed. Please sign in again."
        "authentication failed", "authentication required", "authentifizierung fehlgeschlagen",
        "échec de l'authentification", "falha na autenticação", "fallo de autenticación", "autenticazione fallita",
        "ошибка аутентификации", "인증 실패", "身份验证失败",
        // "An active subscription is required. …"
        "an active subscription is required", "ein aktives abonnement ist erforderlich", "é necessária uma assinatura ativa",
        "è richiesto un abbonamento attivo", "se requiere una suscripción activa", "un abonnement actif est requis",
        "требуется активная подписка", "활성 구독이 필요합니다", "需要有效的订阅",
    )

    fun looksLikeError(text: String): Boolean {
        val lower = text.trim().lowercase()
        return ERROR_PREFIXES.any { lower.startsWith(it) }
    }
}
