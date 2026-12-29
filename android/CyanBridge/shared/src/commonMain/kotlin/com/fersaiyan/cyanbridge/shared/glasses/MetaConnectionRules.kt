package com.fersaiyan.cyanbridge.shared.glasses

/**
 * When a Meta device session that failed may be opened again. DAT's STOPPED is final, so a retry always means a new
 * session. Only failures that can pass by themselves are retried: an update, taking the glasses off, heat, battery,
 * a missing permission or a lost registration need the user.
 */
object MetaSessionRecovery {
    /**
     * DAT reports STOPPED before the error that explains it (7 to 75 ms apart in support reports): wait this long for
     * the reason before saying only that the session stopped.
     */
    const val STOP_REASON_WAIT_MS = 500L

    /** How long a retry waits for the glasses' link to come back. */
    const val LINK_WAIT_MS = 6_000L

    private val RETRY_DELAYS_MS = listOf(1_000L, 2_500L)
    private val TEMPORARY_ERRORS = setOf(
        "UNEXPECTED_ERROR", "DEVICE_DISCONNECTED", "SESSION_ENDED_BY_DEVICE", "DWA_UNAVAILABLE",
    )

    val maxRetries: Int get() = RETRY_DELAYS_MS.size

    fun isTemporary(errorName: String?): Boolean = errorName in TEMPORARY_ERRORS

    /** The wait before retry number [retriesDone] + 1, or null when the failure is final. */
    fun retryDelayMs(errorName: String?, retriesDone: Int): Long? =
        if (isTemporary(errorName)) RETRY_DELAYS_MS.getOrNull(retriesDone) else null
}

/** Why Meta AI did not register CyanBridge; [text] is what [resolveMetaPairingIssue] recognises. */
enum class MetaRegistrationFailure(val text: String) {
    /** The user closed Meta AI's approval screen. */
    CANCELLED("Registration was cancelled in Meta AI (REGISTRATION_CANCELLED)"),

    /** DAT gave up waiting for Meta AI (30 s). */
    TIMED_OUT("Meta AI did not answer in time (REGISTRATION_TIMED_OUT)"),

    NO_INTERNET("The phone has no internet connection, which Meta AI needs to register CyanBridge (NO_INTERNET)"),

    /** Meta AI does not allow this account (no invite, Developer Mode off): the only failure that is about access. */
    REFUSED("Meta AI did not allow CyanBridge for this account (UNAUTHORIZED)"),

    /** Meta gave no reason. */
    UNSPECIFIED("Meta AI could not register CyanBridge and gave no reason (FAILED_TO_REGISTER)"),
    ;

    /** DAT can still report REGISTERED after these (one phone did, 6 s later): wait [SETTLE_MS] before an error. */
    val maySettle: Boolean get() = this != REFUSED

    companion object {
        const val SETTLE_MS = 10_000L

        /** DAT turns REGISTERING back after 30 s; only this window counts when its log could not be read. */
        private val TIMEOUT_WINDOW_MS = 29_000L..34_000L

        /**
         * [errorName]: DAT's RegistrationError. [elapsedMs]: since Register was tapped. [sdkLog]: DAT's own log lines
         * since then, the only place where it tells a cancel or a timeout from the other failures.
         * Null for errors that are not a failed registration (already registered, Meta AI missing, unregistering).
         */
        fun classify(errorName: String, elapsedMs: Long?, online: Boolean, sdkLog: List<String> = emptyList()): MetaRegistrationFailure? {
            if (errorName == "UNAUTHORIZED") return REFUSED
            if (errorName != "FAILED_TO_REGISTER" && errorName != "UNKNOWN") return null
            fun logged(text: String) = sdkLog.any { it.contains(text, ignoreCase = true) }
            return when {
                logged("registration activity was cancelled") -> CANCELLED
                !online -> NO_INTERNET
                logged("timeout reached - reverting from registering") -> TIMED_OUT
                elapsedMs != null && elapsedMs in TIMEOUT_WINDOW_MS -> TIMED_OUT
                else -> UNSPECIFIED
            }
        }
    }
}

/** One pair of glasses DAT lists. */
data class MetaDeviceCandidate(val id: String, val connected: Boolean, val worn: Boolean, val compatible: Boolean) {
    internal val rank: Int get() = when {
        connected && worn -> 0
        connected -> 1
        compatible -> 2
        else -> 3
    }
}

/**
 * The glasses to use: connected and worn first, then connected. The [current] pair stays unless another one is better,
 * so equal pairs do not alternate; while [busy] (a session is open) it always stays.
 */
fun selectMetaDevice(candidates: List<MetaDeviceCandidate>, current: String?, busy: Boolean): String? {
    val kept = candidates.firstOrNull { it.id == current }
    val best = candidates.minByOrNull { it.rank } ?: return null
    return if (kept != null && (busy || kept.rank <= best.rank)) kept.id else best.id
}
