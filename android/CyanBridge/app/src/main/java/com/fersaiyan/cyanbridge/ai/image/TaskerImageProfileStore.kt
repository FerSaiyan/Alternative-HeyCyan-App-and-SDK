package com.fersaiyan.cyanbridge.ai.image

import android.content.Context
import com.fersaiyan.cyanbridge.shared.prefs.MediaPrefs.TaskerImageProfile
import com.fersaiyan.cyanbridge.shared.prefs.edit
import com.fersaiyan.cyanbridge.shared.prefs.get
import com.fersaiyan.cyanbridge.shared.prefs.set
import java.util.UUID

/** Who starts the assistant's voice mode. */
enum class VoiceStartRoute(val key: String) { DIRECT("direct"), TASKER("tasker") }

/** Stores versioned Tasker profile handshakes without making Gemini and ChatGPT overwrite each other. */
object TaskerImageProfileStore {
    /** Last verified target, retained for backward compatibility and diagnostics. */
    fun target(context: Context): String? = TaskerImageProfile.target[context]

    /** Last verified version, retained for backward compatibility. */
    fun version(context: Context): String? = TaskerImageProfile.version[context]

    /** Version most recently verified for this concrete assistant target. */
    fun version(context: Context, target: String): String? =
        TaskerImageProfile.versionFor[target.lowercase()][context]
            ?: if (target.equals(target(context), ignoreCase = true)) version(context) else null

    fun verifiedAt(context: Context, target: String): Long =
        TaskerImageProfile.verifiedAt[target.lowercase()][context]

    /** True/false: the assistant opened (or not) at the last voice start of [route]; null when never tried. */
    fun voiceOpened(context: Context, target: String, route: VoiceStartRoute): Boolean? =
        TaskerImageProfile.voiceOpened["${target}_${route.key}"][context]?.toBooleanStrictOrNull()

    fun recordVoiceStart(context: Context, target: String, route: VoiceStartRoute, opened: Boolean) {
        TaskerImageProfile.voiceOpened["${target}_${route.key}"][context] = opened.toString()
    }

    /** True/false: the last photo question was (not) sent in the assistant; null when never reported. */
    fun photoSent(context: Context, target: String): Boolean? =
        TaskerImageProfile.photoSent[target][context]?.toBooleanStrictOrNull()

    fun recordPhotoQuestion(context: Context, target: String, sent: Boolean) {
        TaskerImageProfile.photoSent[target][context] = sent.toString()
    }

    /** Counts every answer of a CyanBridge profile (it answers each event): no new answer means Tasker is silent. */
    @Volatile var answers: Int = 0
        private set

    fun noteAnswer() {
        answers++
    }

    fun beginVerification(context: Context): String {
        val token = UUID.randomUUID().toString()
        TaskerImageProfile.pendingToken[context] = token
        return token
    }

    fun verifyAndRecord(context: Context, target: String?, version: String?, token: String?): Boolean {
        if (target.isNullOrBlank() || version.isNullOrBlank() || token.isNullOrBlank()) return false
        if (token != TaskerImageProfile.pendingToken[context]) return false
        val normalizedTarget = target.lowercase()
        TaskerImageProfile.edit(context) {
            this[TaskerImageProfile.target] = normalizedTarget
            this[TaskerImageProfile.version] = version
            this[TaskerImageProfile.versionFor[normalizedTarget]] = version
            this[TaskerImageProfile.verifiedAt[normalizedTarget]] = System.currentTimeMillis()
            this[TaskerImageProfile.pendingToken] = null
        }
        return true
    }
}
