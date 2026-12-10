package com.fersaiyan.cyanbridge.shared.glasses

enum class MetaPairingIssueAction {
    INSTALL_META_AI,
    OPEN_PAIRING,
    OPEN_META_AI,
    REQUEST_ACCESS,
    /** Meta AI's firmware or glasses-app update page (DAT 1.1.0 openFirmwareUpdate / openDATGlassesAppUpdate). */
    UPDATE_GLASSES,
}

/**
 * The email-invite path (CyanBridge's Meta release channel): chosen on the setup screen, recorded by Meta on an
 * earlier registration, or asked for by Meta AI ([needsInvite]).
 */
fun metaInviteMode(choice: MetaSetupChoice, path: MetaRegistrationPath, needsInvite: Boolean): Boolean =
    needsInvite || choice == MetaSetupChoice.EMAIL_INVITE || path == MetaRegistrationPath.RELEASE_CHANNEL

/** Button text for an action offered next to the issue's main one. */
fun MetaPairingIssueAction.label(): String = when (this) {
    MetaPairingIssueAction.INSTALL_META_AI -> "Install Meta AI"
    MetaPairingIssueAction.OPEN_PAIRING -> "Try again"
    MetaPairingIssueAction.OPEN_META_AI -> "Open Meta AI"
    MetaPairingIssueAction.REQUEST_ACCESS -> "Request access"
    MetaPairingIssueAction.UPDATE_GLASSES -> "Update in Meta AI"
}

data class MetaPairingIssue(
    val title: String,
    val message: String,
    val primaryLabel: String,
    val action: MetaPairingIssueAction,
    /** Further ways out, shown under the main action (never repeats it). */
    val secondaryActions: List<MetaPairingIssueAction> = emptyList(),
    /**
     * Whether the dialog offers Send logs. Off only for "Meta AI is required": a setup step, not a failure; logs
     * offered there produced reports with nothing to diagnose (log_mwqrass7_5bb17d7f, a Play pre-launch robot).
     */
    val offerLogs: Boolean = true,
    /** Which issue this is, so the shared dialog shows its translated title and text; null keeps [title]/[message]. */
    val kind: MetaPairingIssueKind? = null,
    /** False when [message] is the host's setup guidance, which the dialog shows as is. */
    val builtInMessage: Boolean = true,
    /** The Android permission named in [MetaPairingIssueKind.ANDROID_PERMISSION]'s text, if the error said which. */
    val permissionName: String? = null,
)

/** The issues [resolveMetaPairingIssue] knows (see MetaPairingIssueDialog for their translated texts). */
enum class MetaPairingIssueKind {
    INVITE_REQUIRED,
    META_AI_REQUIRED,
    GLASSES_UPDATE,
    GLASSES_APP_UPDATE,
    REGISTRATION_UNFINISHED,
    DAT_UPDATE,
    ACCESS_NOT_ENABLED,
    WEARABLES_UNAVAILABLE,
    PAIR_IN_META_AI,
    NO_GLASSES_PAIRED,
    RECONNECT_GLASSES,
    ANDROID_PERMISSION,
    GLASSES_CAMERA_DENIED,
    PERMISSION_NEEDED,
    GLASSES_NOT_READY,
    CALLBACK_FAILED,
    UNEXPECTED,
}

/**
 * [inviteMode]: the user is on (or was sent to) the email-invite path, i.e. CyanBridge's Meta release channel. While
 * not [registered] there, every failure also offers Request access (the invite form on the website): a missing or
 * pending invite shows up as many different DAT errors.
 */
fun resolveMetaPairingIssue(
    metaAiInstalled: Boolean,
    lastError: String?,
    setupGuidance: String?,
    metaAccessRequired: Boolean = false,
    inviteMode: Boolean = false,
    registered: Boolean = false,
): MetaPairingIssue? =
    baseMetaPairingIssue(metaAiInstalled, lastError, setupGuidance, metaAccessRequired)
        ?.withNextSteps(metaAiInstalled, inviteMode || metaAccessRequired, registered)

private fun MetaPairingIssue.withNextSteps(
    metaAiInstalled: Boolean,
    inviteMode: Boolean,
    registered: Boolean,
): MetaPairingIssue {
    val next = buildList {
        if (!metaAiInstalled) add(MetaPairingIssueAction.INSTALL_META_AI)
        when (action) {
            MetaPairingIssueAction.OPEN_META_AI -> add(MetaPairingIssueAction.OPEN_PAIRING)
            MetaPairingIssueAction.OPEN_PAIRING -> if (metaAiInstalled) add(MetaPairingIssueAction.OPEN_META_AI)
            MetaPairingIssueAction.UPDATE_GLASSES -> add(MetaPairingIssueAction.OPEN_PAIRING)
            MetaPairingIssueAction.INSTALL_META_AI, MetaPairingIssueAction.REQUEST_ACCESS -> Unit
        }
        if (inviteMode && !registered) add(MetaPairingIssueAction.REQUEST_ACCESS)
    }.distinct().filter { it != action }
    return copy(
        secondaryActions = next,
        offerLogs = action != MetaPairingIssueAction.INSTALL_META_AI,
    )
}

private fun baseMetaPairingIssue(
    metaAiInstalled: Boolean,
    lastError: String?,
    setupGuidance: String?,
    metaAccessRequired: Boolean,
): MetaPairingIssue? {
    val error = lastError?.takeIf { it.isNotBlank() } ?: return null
    val normalized = error.lowercase()
    return when {
        metaAccessRequired -> MetaPairingIssue(
            title = "Meta access required",
            message = "Your Meta account is not invited to CyanBridge's Meta release channel yet. To request an invite, submit the email associated with your Meta account at:\n\nhttps://cyanbridgelabs.com/beta\n\nAfter you accept Meta's invite, turn Developer Mode off in Meta AI and tap Register. If you already use Developer Mode in Meta AI, choose \"I use Developer Mode\" on the Meta setup screen instead.",
            primaryLabel = "Request access",
            action = MetaPairingIssueAction.REQUEST_ACCESS,
            kind = MetaPairingIssueKind.INVITE_REQUIRED,
        )
        !metaAiInstalled || ("meta ai" in normalized && "not installed" in normalized) -> MetaPairingIssue(
            title = "Meta AI is required",
            message = "Meta AI is required for Meta Ray-Ban glasses. Please install or update Meta AI and try again.",
            primaryLabel = "Install Meta AI",
            action = MetaPairingIssueAction.INSTALL_META_AI,
            kind = MetaPairingIssueKind.META_AI_REQUIRED,
        )
        "firmware update" in normalized || "device_update_required" in normalized -> MetaPairingIssue(
            title = "Glasses update required",
            message = "Meta DAT reports that the glasses firmware must be updated. Update the glasses in Meta AI, reconnect them, and try again.",
            primaryLabel = "Update in Meta AI",
            action = MetaPairingIssueAction.UPDATE_GLASSES,
            kind = MetaPairingIssueKind.GLASSES_UPDATE,
        )
        "glasses app needs an update" in normalized || "dat_app_on_the_glasses_update_required" in normalized -> MetaPairingIssue(
            title = "Glasses app update required",
            message = "The app on your glasses that CyanBridge talks to is out of date. Update it in Meta AI, keep the glasses connected, and try again.",
            primaryLabel = "Update in Meta AI",
            action = MetaPairingIssueAction.UPDATE_GLASSES,
            kind = MetaPairingIssueKind.GLASSES_APP_UPDATE,
        )
        "returned without finishing registration" in normalized -> MetaPairingIssue(
            title = "Meta AI didn't finish registering CyanBridge",
            message = setupGuidance
                ?: "Meta AI returned without finishing CyanBridge's registration. Open Meta AI, check that the glasses are connected there, then tap Register again.",
            primaryLabel = "Register again",
            action = MetaPairingIssueAction.OPEN_PAIRING,
            kind = MetaPairingIssueKind.REGISTRATION_UNFINISHED,
            builtInMessage = setupGuidance == null,
        )
        "sdk update" in normalized || "sdk_update_required" in normalized -> MetaPairingIssue(
            title = "Meta DAT update required",
            message = "The installed glasses firmware requires a newer Meta DAT SDK than this CyanBridge build provides. Update CyanBridge when a newer build is available; you can also send logs so the exact versions are recorded.",
            primaryLabel = "Try again",
            action = MetaPairingIssueAction.OPEN_PAIRING,
            kind = MetaPairingIssueKind.DAT_UPDATE,
        )
        "release channel" in normalized ||
            "registeredsnapps" in normalized || "issessionverified" in normalized -> MetaPairingIssue(
            title = "Meta access required",
            message = "Your Meta account is not currently enabled for CyanBridge Meta access. Request access at:\n\nhttps://cyanbridgelabs.com/beta",
            primaryLabel = "Request access",
            action = MetaPairingIssueAction.REQUEST_ACCESS,
            kind = MetaPairingIssueKind.ACCESS_NOT_ENABLED,
        )
        ("meta dat registration is unavailable" in normalized ||
            "meta wearables is currently unavailable" in normalized) &&
            "developer mode" !in normalized -> MetaPairingIssue(
            title = "Meta Wearables unavailable",
            message = "Meta Wearables is currently unavailable for this account. This may happen if your account has not been added to the CyanBridge Meta testing channel. Request access at:\n\nhttps://cyanbridgelabs.com/beta",
            primaryLabel = "Request access",
            action = MetaPairingIssueAction.REQUEST_ACCESS,
            kind = MetaPairingIssueKind.WEARABLES_UNAVAILABLE,
        )
        "no meta glasses are paired with this phone" in normalized -> MetaPairingIssue(
            title = "Pair your glasses in Meta AI",
            message = setupGuidance
                ?: "No Meta glasses are paired with this phone. Pair your glasses in Meta AI, keep them powered on and nearby, then return to CyanBridge.",
            primaryLabel = "Open Meta AI",
            action = MetaPairingIssueAction.OPEN_META_AI,
            kind = MetaPairingIssueKind.PAIR_IN_META_AI,
            builtInMessage = setupGuidance == null,
        )
        "no dat device was discovered after meta registration" in normalized -> MetaPairingIssue(
            title = "No Meta glasses paired",
            message = setupGuidance
                ?: "You're registered for Meta access, but no Ray-Ban is paired in Meta AI. Pair your glasses in Meta AI first, keep them powered, unfolded, and connected there, then tap Refresh. If DAT still cannot see them, use Send logs.",
            primaryLabel = "Open Meta AI",
            action = MetaPairingIssueAction.OPEN_META_AI,
            kind = MetaPairingIssueKind.NO_GLASSES_PAIRED,
            builtInMessage = setupGuidance == null,
        )
        // The operation prefix is cameraPermission even for a transport failure.
        // Classify the specific disconnected condition before the generic permission branch.
        "powered off or disconnected" in normalized -> MetaPairingIssue(
            title = "Reconnect your Meta glasses",
            message = "CyanBridge is registered, but Meta DAT cannot reach the glasses yet. Power them on, unfold them, and confirm they are connected in Meta AI. Return here and try camera access again; re-registering CyanBridge is not needed.",
            primaryLabel = "Open Meta AI",
            action = MetaPairingIssueAction.OPEN_META_AI,
            kind = MetaPairingIssueKind.RECONNECT_GLASSES,
        )
        // Say which permission: the setup guidance describes another step (seen on the emulator E2E run).
        "android permission denied" in normalized -> MetaPairingIssue(
            title = "Permission needed",
            message = "Android did not allow CyanBridge to use " +
                error.substringAfter(':').trim().ifBlank { "a required permission" } +
                ". Tap Try again and allow it. If Android no longer asks, allow it in CyanBridge's app settings.",
            primaryLabel = "Try again",
            action = MetaPairingIssueAction.OPEN_PAIRING,
            kind = MetaPairingIssueKind.ANDROID_PERMISSION,
            permissionName = error.substringAfter(':').trim().takeIf { it.isNotBlank() },
        )
        "glasses camera permission was denied" in normalized -> MetaPairingIssue(
            title = "Glasses camera not allowed",
            message = "Meta AI did not allow camera access for the glasses. Tap Try again and approve camera access in Meta AI.",
            primaryLabel = "Try again",
            action = MetaPairingIssueAction.OPEN_PAIRING,
            kind = MetaPairingIssueKind.GLASSES_CAMERA_DENIED,
        )
        "permission" in normalized || "denied" in normalized -> MetaPairingIssue(
            title = "Permission needed",
            message = setupGuidance
                ?: "CyanBridge could not continue because a required Android or Meta glasses permission is missing. Grant the requested permission and try again.",
            primaryLabel = "Try again",
            action = MetaPairingIssueAction.OPEN_PAIRING,
            kind = MetaPairingIssueKind.PERMISSION_NEEDED,
            builtInMessage = setupGuidance == null,
        )
        "no eligible device" in normalized || "no compatible meta wearable" in normalized ||
            "no dat device" in normalized || "device unavailable" in normalized ||
            "powered off or disconnected" in normalized || "dat cannot see" in normalized ||
            "bluetooth" in normalized || "device" in normalized || "registration required" in normalized ||
            "registration is required" in normalized || "unavailable" in normalized ||
            "not connected" in normalized -> MetaPairingIssue(
            title = "Meta glasses are not ready",
            message = setupGuidance
                ?: "Open Meta AI and confirm that the glasses are powered, unfolded, nearby, and connected there. Return to CyanBridge and try again. If DAT still cannot see them, use Send logs.",
            primaryLabel = "Try again",
            action = MetaPairingIssueAction.OPEN_PAIRING,
            kind = MetaPairingIssueKind.GLASSES_NOT_READY,
            builtInMessage = setupGuidance == null,
        )
        "callback" in normalized || "deep link" in normalized || "opening the link" in normalized -> MetaPairingIssue(
            title = "Meta registration did not return correctly",
            message = "The Meta AI authorization flow did not return cleanly to CyanBridge. Re-open Meta AI, retry registration, and use Send logs if it happens again.",
            primaryLabel = "Try again",
            action = MetaPairingIssueAction.OPEN_PAIRING,
            kind = MetaPairingIssueKind.CALLBACK_FAILED,
        )
        else -> MetaPairingIssue(
            title = "We could not finish Meta pairing",
            message = setupGuidance
                ?: "CyanBridge received an unexpected response from Meta Wearables. Review the pairing steps, try again, and use Send logs if the problem repeats.",
            primaryLabel = "Try again",
            action = MetaPairingIssueAction.OPEN_PAIRING,
            kind = MetaPairingIssueKind.UNEXPECTED,
            builtInMessage = setupGuidance == null,
        )
    }
}
