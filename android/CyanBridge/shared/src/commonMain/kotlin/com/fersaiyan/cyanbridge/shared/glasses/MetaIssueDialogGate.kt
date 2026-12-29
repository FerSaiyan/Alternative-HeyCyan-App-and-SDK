package com.fersaiyan.cyanbridge.shared.glasses

import com.fersaiyan.cyanbridge.shared.platform.platformCurrentTimeMillis

/**
 * Keeps a closed Meta issue window closed: while the glasses are away, every background attempt fails with the same
 * issue. Another issue shows at once; the same one again only after [QUIET_MS].
 */
class MetaIssueDialogGate(private val now: () -> Long) {
    private var closedKind: MetaPairingIssueKind? = null
    private var quietUntilMs = 0L

    fun allows(kind: MetaPairingIssueKind?): Boolean = kind == null || kind != closedKind || now() >= quietUntilMs

    fun closed(kind: MetaPairingIssueKind?) {
        closedKind = kind
        quietUntilMs = now() + QUIET_MS
    }

    /** The user acted on the issue: if it is still there, they want to know now. */
    fun actedOn() {
        closedKind = null
    }

    companion object {
        const val QUIET_MS = 2 * 60_000L

        /** The glasses dashboard's window. */
        val dashboard = MetaIssueDialogGate(::platformCurrentTimeMillis)
    }
}
