package com.fersaiyan.cyanbridge.shared.analytics

import com.fersaiyan.cyanbridge.shared.live.GeminiLiveState
import com.fersaiyan.cyanbridge.shared.platform.PlatformPreferences
import com.fersaiyan.cyanbridge.shared.prefs.AppPrefs.Analytics
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.concurrent.Volatile

/** What the platform adds to an upload. */
interface UsageHost {
    val platform: String
    val appVersion: String
    val distribution: String

    /** The random installation id of the daily heartbeat. */
    fun installationId(): String

    /** Android: the screen is off. iPhone: the app is in the background. */
    fun screenOff(): Boolean

    /** One upload; true when the website stored it. Never sends an account token. */
    suspend fun send(body: String): Boolean
}

/**
 * Anonymous counts of which setup steps and features worked or failed (docs/product-analytics.md).
 *
 * Nothing is sent before the person agreed to [CONSENT_VERSION]'s text. Until they are asked, counts wait on the phone, so
 * a yes also covers the steps before the question and a no deletes them. Someone who turned analytics off before this
 * version is not asked again and nothing is counted.
 *
 * An attempt (a question, a pairing, a live session) is opened once and gets one result; a second result is ignored, so
 * the places that notice an ending need not know about each other. Thread safe; never throws into the feature it counts.
 */
class UsageRecorder(
    private val prefs: PlatformPreferences,
    private val host: UsageHost,
    private val scope: CoroutineScope,
    private val nowMs: () -> Long,
) {
    private class Attempt(var step: String, val screenOff: Boolean) {
        var succeeded = false
    }

    private val lock = SynchronizedObject()
    private val attempts = mutableMapOf<UsageFeature, Attempt>()

    /** The glasses' link as last reported; the pairing timeout trusts it when they were connected all along. */
    @Volatile
    private var linkedFamily: String? = null

    @Volatile
    private var liveLimitReached = false
    private var sending = false
    private var sendScheduled = false

    // ── The person's choice ──

    val sharingEnabled: Boolean
        get() = Analytics.usageChoiceVersion.read(prefs) >= CONSENT_VERSION && Analytics.usageSharing.read(prefs)

    /** The person has not seen this version's question: a new install, or one that agreed to the shorter text before it. */
    val shouldAsk: Boolean
        get() = Analytics.usageChoiceVersion.read(prefs) < CONSENT_VERSION &&
            (!Analytics.sharingChoiceMade.read(prefs) || Analytics.sharingEnabled.read(prefs))

    /** The answer covers all anonymous analytics: these counts, the daily signal and the glasses census. */
    fun choose(share: Boolean) = safely {
        Analytics.sharingEnabled.write(prefs, share)
        Analytics.sharingChoiceMade.write(prefs, true)
        Analytics.usageSharing.write(prefs, share)
        Analytics.usageChoiceVersion.write(prefs, CONSENT_VERSION)
        if (share) {
            flush()
        } else {
            synchronized(lock) {
                Analytics.usageCounts.write(prefs, "{}")
                Analytics.usageLastEvent.write(prefs, "")
                Analytics.usageLastProblem.write(prefs, "")
            }
        }
    }

    // ── Counting ──

    fun record(event: UsageEvent) = safely {
        if (!sharingEnabled && !shouldAsk) return@safely
        val key = UsageQueue.key(utcDay(nowMs() / 1000), event)
        synchronized(lock) {
            Analytics.usageCounts.write(prefs, UsageQueue.add(Analytics.usageCounts.read(prefs), key))
            if (event.feature != UsageFeature.APP && event.feature != UsageFeature.CONNECTED_DAY) {
                Analytics.usageLastEvent.write(prefs, key)
            }
            if (event.outcome == UsageOutcome.FAILURE) Analytics.usageLastProblem.write(prefs, key)
        }
        scheduleFlush()
    }

    fun record(feature: UsageFeature, outcome: UsageOutcome, step: String = "", reason: String = "") =
        record(UsageEvent(feature, outcome, step, reason))

    /** The app came to the front: the day's one APP count, then whatever is waiting. */
    fun onForeground() = safely {
        val today = utcDay(nowMs() / 1000)
        if (Analytics.usageLastOpenDay.read(prefs) != today) {
            Analytics.usageLastOpenDay.write(prefs, today)
            record(UsageFeature.APP, UsageOutcome.START)
        }
        flush()
    }

    // ── Attempts ──

    /** Opens an attempt. An earlier one of the same kind that never got a result is counted as such. */
    fun started(feature: UsageFeature, step: String = "") = safely {
        val screenOff = feature in QUESTIONS && runCatching { host.screenOff() }.getOrDefault(false)
        if (feature in QUESTIONS) QUESTIONS.forEach { ended(it, NO_RESULT) } else ended(feature, NO_RESULT)
        synchronized(lock) { attempts[feature] = Attempt(step, screenOff) }
        record(UsageEvent(feature, UsageOutcome.START, step, screenOff = screenOff))
    }

    /** It worked. [stays]: the attempt goes on (a live session), so a later failure counts as a drop. */
    fun succeeded(feature: UsageFeature, step: String? = null, stays: Boolean = false) = safely {
        val attempt = synchronized(lock) {
            val open = attempts[feature]?.takeIf { !it.succeeded } ?: return@safely
            open.succeeded = true
            if (!stays) attempts.remove(feature)
            open
        }
        record(UsageEvent(feature, UsageOutcome.SUCCESS, step ?: attempt.step, screenOff = attempt.screenOff))
    }

    fun failed(feature: UsageFeature, reason: String) = safely {
        val attempt = synchronized(lock) { attempts.remove(feature) } ?: return@safely
        val step = if (attempt.succeeded) DROPPED else attempt.step
        record(UsageEvent(feature, UsageOutcome.FAILURE, step, reason, attempt.screenOff))
    }

    /** The person ended it, or it ended without saying how. After a success this is the normal end and counts nothing. */
    fun ended(feature: UsageFeature, reason: String = "") = safely {
        val attempt = synchronized(lock) { attempts.remove(feature) } ?: return@safely
        if (!attempt.succeeded) record(UsageEvent(feature, UsageOutcome.CANCEL, attempt.step, reason, attempt.screenOff))
    }

    // ── Questions: one at a time, voice or photo ──

    /** Opens the question unless it is open already (its photo arrived). */
    fun questionContinues(feature: UsageFeature) = safely {
        if (!synchronized(lock) { feature in attempts }) started(feature)
    }

    /** A question that could not even start (a model still downloading, no microphone permission). */
    fun questionRefused(feature: UsageFeature, reason: String) {
        started(feature)
        failed(feature, reason)
    }

    /** The open spoken question needs a photo from the glasses: its result says so ([CAMERA]). */
    fun questionTakesPhoto() = safely {
        synchronized(lock) { attempts[UsageFeature.VOICE_QUESTION]?.step = CAMERA }
    }

    fun questionAnswered(step: String? = null) = safely { openQuestion()?.let { succeeded(it, step) } }

    fun questionFailed(reason: String) = safely { openQuestion()?.let { failed(it, reason) } }

    fun questionStopped(reason: String = "") = safely { openQuestion()?.let { ended(it, reason) } }

    private fun openQuestion(): UsageFeature? = synchronized(lock) { QUESTIONS.firstOrNull { it in attempts } }

    // ── Glasses ──

    /**
     * Pairing with the glasses the person picked; without a connection by [CONNECT_TIMEOUT_MS] it failed. Meta glasses
     * are registered in the Meta AI app, which takes the person longer.
     */
    fun pairingStarted(family: String) = safely {
        started(UsageFeature.CONNECTION, family)
        val attempt = synchronized(lock) { attempts[UsageFeature.CONNECTION] } ?: return@safely
        scope.launch {
            delay(if (family == META) META_TIMEOUT_MS else CONNECT_TIMEOUT_MS)
            if (synchronized(lock) { attempts[UsageFeature.CONNECTION] !== attempt }) return@launch
            if (linkedFamily == family) succeeded(UsageFeature.CONNECTION) else failed(UsageFeature.CONNECTION, "timeout")
        }
    }

    /** The glasses' link, as the dashboard shows it; may be reported as often as the platform likes. */
    fun glassesLinked(family: String, linked: Boolean) = safely {
        val now = family.takeIf { linked }
        if (now == linkedFamily) return@safely
        linkedFamily = now
        if (now == null) return@safely
        succeeded(UsageFeature.CONNECTION, family)
        val today = utcDay(nowMs() / 1000)
        if (Analytics.usageLastConnectedDay.read(prefs) == today) return@safely
        Analytics.usageLastConnectedDay.write(prefs, today)
        record(UsageFeature.CONNECTED_DAY, UsageOutcome.SUCCESS, family)
    }

    // ── The live conversation ──

    fun liveState(state: GeminiLiveState) = safely {
        when (state) {
            GeminiLiveState.REQUESTING_TOKEN, GeminiLiveState.CONNECTING -> {
                val open = synchronized(lock) { UsageFeature.GEMINI_LIVE in attempts }
                if (!open) {
                    liveLimitReached = false
                    started(UsageFeature.GEMINI_LIVE)
                }
            }
            GeminiLiveState.LISTENING -> succeeded(UsageFeature.GEMINI_LIVE, stays = true)
            GeminiLiveState.ERROR -> failed(UsageFeature.GEMINI_LIVE, if (liveLimitReached) "limit" else "error")
            GeminiLiveState.STOPPED ->
                if (liveLimitReached) failed(UsageFeature.GEMINI_LIVE, "limit") else ended(UsageFeature.GEMINI_LIVE)
            else -> Unit
        }
    }

    /** The daily or plan limit ends the session about to stop. */
    fun liveLimit() {
        liveLimitReached = true
    }

    // ── Upload ──

    private fun scheduleFlush() {
        synchronized(lock) {
            if (sendScheduled || !sharingEnabled) return
            sendScheduled = true
        }
        scope.launch {
            delay(FLUSH_DELAY_MS)
            synchronized(lock) { sendScheduled = false }
            flush()
        }
    }

    /** Sends the waiting counts; what cannot be sent now stays for the next time. */
    fun flush() = safely {
        val sent = synchronized(lock) {
            val waiting = Analytics.usageCounts.read(prefs)
            if (sending || !sharingEnabled || UsageQueue.rows(waiting).isEmpty()) return@safely
            sending = true
            waiting
        }
        scope.launch {
            val ok = runCatching { host.send(body(sent)) }.getOrDefault(false)
            synchronized(lock) {
                sending = false
                if (ok) Analytics.usageCounts.write(prefs, UsageQueue.remove(Analytics.usageCounts.read(prefs), sent))
            }
        }
    }

    private fun body(queue: String): String = buildJsonObject {
        put("installation_id", host.installationId())
        put("app_version", host.appVersion)
        put("platform", host.platform)
        put("distribution", host.distribution)
        put("events", UsageQueue.rows(queue))
        UsageQueue.event(Analytics.usageLastEvent.read(prefs))?.let { put("last_event", it) }
        UsageQueue.event(Analytics.usageLastProblem.read(prefs))?.let { put("last_problem", it) }
    }.toString()

    private inline fun safely(block: () -> Unit) {
        try {
            block()
        } catch (_: Exception) {
            // Counting must never break the feature it counts.
        }
    }

    companion object {
        /** Raise it when the question's text promises something new; everyone who shares is then asked again. */
        const val CONSENT_VERSION = 1
        const val CONNECT_TIMEOUT_MS = 90_000L
        const val META_TIMEOUT_MS = 300_000L
        private const val META = "META_RAYBAN"

        /** Counts are sent together this long after the first one. */
        const val FLUSH_DELAY_MS = 30_000L

        /** [UsageOutcome.CANCEL] reason: another attempt started and this one never reported an ending. */
        const val NO_RESULT = "no_result"

        /** Step of a spoken question that was answered with a photo from the glasses, or should have been. */
        const val CAMERA = "camera"

        /** Failure step: it had worked before it stopped. */
        const val DROPPED = "dropped"
        private val QUESTIONS = listOf(UsageFeature.VOICE_QUESTION, UsageFeature.IMAGE_QUESTION)
    }
}
