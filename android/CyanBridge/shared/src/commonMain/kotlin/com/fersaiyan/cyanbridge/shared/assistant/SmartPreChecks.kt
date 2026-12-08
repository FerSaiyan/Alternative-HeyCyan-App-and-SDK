package com.fersaiyan.cyanbridge.shared.assistant

/** What the SMART pre-checks make of a transcript, before the keyword camera check and any model. */
sealed interface SmartPreCheck {
    /** For the log: "SMART: explicit photo keyword 'foto' …". */
    val description: String

    data class Manage(val action: VoiceShortcutManagement) : SmartPreCheck {
        override val description: String get() = "voice shortcut management $action"
    }

    data class Command(val match: VoiceCommandMatch) : SmartPreCheck {
        override val description: String
            get() = "voice command '${match.shortcut.trigger}' (photo=${match.shortcut.photo})" +
                (match.context?.let { " detail \"$it\"" }.orEmpty())
    }

    data class Photo(val match: ExplicitPhotoCommand.Photo) : SmartPreCheck {
        override val description: String
            get() = "explicit photo keyword '${match.keyword}'" + (if (match.custom) " (custom)" else "") +
                " → question \"${match.question ?: "(default image question)"}\""
    }

    data class Local(val intent: LocalIntent) : SmartPreCheck {
        override val description: String get() = "local intent ${intent.label} (${intent.language})"
    }

    /** "procure na internet …": answered without the web and without a photo. */
    data class Web(val keyword: String) : SmartPreCheck {
        override val description: String get() = "web request '$keyword' (no web search on this phone)"
    }

    /** "ligar continuação" / "desligar continuação": the follow-up window setting ([SpokenFollowUps]). */
    data class FollowUps(val on: Boolean) : SmartPreCheck {
        override val description: String get() = "follow-ups ${if (on) "on" else "off"}"
    }
}

/**
 * The order of the SMART pre-checks (iOS transcript path, and the `[heard]` line of the Pro audio path):
 * management phrases (configurar/apagar/listar) > voice commands > photo keywords (custom, then built-in) > local
 * intents (time, date, notifications, weather) > web requests. Null: the keyword camera check and the model decide.
 */
object SmartPreChecks {
    fun classify(
        transcript: String,
        shortcuts: VoiceShortcutBook?,
        localAnswers: AssistantLocalAnswers?,
        canTakePhoto: Boolean,
    ): SmartPreCheck? {
        SpokenFollowUps.parseToggle(transcript)?.let { return SmartPreCheck.FollowUps(it) }
        if (shortcuts != null) {
            VoiceShortcutManagement.parse(transcript)?.let { return SmartPreCheck.Manage(it) }
            shortcuts.matchCommand(transcript)?.let { return SmartPreCheck.Command(it) }
        }
        val explicit = ExplicitPhotoCommand.parse(transcript, shortcuts?.photoKeywords().orEmpty())
        if (explicit is ExplicitPhotoCommand.Photo && canTakePhoto) return SmartPreCheck.Photo(explicit)
        // A web request about the weather or the time is still answered on the phone.
        localAnswers?.match(transcript)?.let { return SmartPreCheck.Local(it) }
        return (explicit as? ExplicitPhotoCommand.Web)?.let { SmartPreCheck.Web(it.keyword) }
    }

    /**
     * The audio path: the Pro model already decided [route] when its `[heard]` line arrives. Explicit commands (shortcut
     * management, voice commands, photo keywords) always win; a local intent replaces an `[answer]`/`[search]` reply
     * (the phone clock and the real forecast instead of the model's); web requests stay with the model (`[search]`).
     */
    fun forHeard(
        heard: String?,
        route: SpokenRoute?,
        shortcuts: VoiceShortcutBook?,
        localAnswers: AssistantLocalAnswers?,
        canTakePhoto: Boolean,
    ): SmartPreCheck? {
        if (heard.isNullOrBlank()) return null
        return when (val check = classify(heard, shortcuts, localAnswers, canTakePhoto)) {
            is SmartPreCheck.Manage, is SmartPreCheck.Command, is SmartPreCheck.FollowUps -> check
            is SmartPreCheck.Photo -> check.takeUnless { route == SpokenRoute.CAMERA }
            is SmartPreCheck.Local -> check.takeIf { route == null || route == SpokenRoute.ANSWER || route == SpokenRoute.SEARCH }
            is SmartPreCheck.Web, null -> null
        }
    }
}
