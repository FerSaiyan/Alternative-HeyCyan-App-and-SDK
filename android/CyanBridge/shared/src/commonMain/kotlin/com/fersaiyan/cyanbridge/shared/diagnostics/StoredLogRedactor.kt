package com.fersaiyan.cyanbridge.shared.diagnostics

/**
 * For log lines a release build keeps on the phone (iOS has no system log an app can read back) and sends with a
 * support report: [DiagnosticRedactor]'s rules, and what was asked, heard or answered becomes its length only.
 */
object StoredLogRedactor {
    /** Quoted text, also when the line was cut before the closing quote. */
    private val QUOTED = Regex("\"([^\"\\n]{3,})(\"|$)")

    /** Lines that end with spoken or generated text. */
    private val SPOKEN = Regex(
        """(?i)\b(heard|transcript|reply in [^:\n]*|cue|by the AI provider|assistant [\w-]+|you asked)(\s*:\s+)([^\n<][^\n]*)""",
    )

    fun redact(line: String): String {
        val unquoted = QUOTED.replace(line) { "\"<${it.groupValues[1].length} chars>\"" }
        val silent = SPOKEN.replace(unquoted) { "${it.groupValues[1]}${it.groupValues[2]}<${it.groupValues[3].length} chars>" }
        return DiagnosticRedactor.redactText(silent)
    }
}
