package com.fersaiyan.cyanbridge.plugins

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.core.app.NotificationCompat
import com.fersaiyan.cyanbridge.R
import com.fersaiyan.cyanbridge.audio.TtsSpeaker
import com.fersaiyan.cyanbridge.shared.analytics.UsageAnalytics
import com.fersaiyan.cyanbridge.shared.prefs.PluginPrefs
import com.fersaiyan.cyanbridge.shared.prefs.get
import com.fersaiyan.cyanbridge.shared.prefs.set
import java.text.DateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Running sessions of the live plugins (Walking Aid, Live Caption Relay, Hands-Free Translator): when each started,
 * and its auto-stop. A session stops by itself after [DEFAULT_LIMIT_MINUTES] unless the plugin's "Keep running until I
 * stop it" switch is on ([keepRunning]); it then says so on the glasses. Their ongoing notifications show the elapsed
 * time and when they stop ([decorate]). Meeting Spark Notes keeps its own meeting timer.
 */
object PluginSessions {
    private const val TAG = "PluginSessions"
    const val DEFAULT_LIMIT_MINUTES = 15
    private const val LIMIT_MS = DEFAULT_LIMIT_MINUTES * 60_000L

    data class Session(val startedAtMs: Long, val stopsAtMs: Long?)

    private val sessions = ConcurrentHashMap<String, Session>()
    private val timeouts = ConcurrentHashMap<String, Runnable>()
    private val main = Handler(Looper.getMainLooper())
    private val _changes = MutableStateFlow(0L)

    /** Bumps whenever a session begins or ends, so screens showing Running/Stopped can refresh. */
    val changes: StateFlow<Long> = _changes.asStateFlow()

    fun keepRunning(context: Context, pluginId: String): Boolean = PluginPrefs.Community.keepRunning[pluginId][context]

    /** Saves the switch; a running session gets or loses its auto-stop at once (counted from its start). */
    fun setKeepRunning(context: Context, pluginId: String, keep: Boolean, nameRes: Int, stop: (Context) -> Unit) {
        PluginPrefs.Community.keepRunning[pluginId][context] = keep
        val running = sessions[pluginId] ?: return
        schedule(context.applicationContext, pluginId, running.startedAtMs, nameRes, stop)
    }

    /**
     * A session began (call once the plugin really runs). [stop] stops the plugin when the limit passes; [nameRes] is
     * its spoken name. Returns the session for the notification.
     */
    fun begin(context: Context, pluginId: String, nameRes: Int, nowMs: Long = System.currentTimeMillis(), stop: (Context) -> Unit): Session {
        UsageAnalytics.pluginStarted(pluginId)
        return schedule(context.applicationContext, pluginId, nowMs, nameRes, stop)
    }

    private fun schedule(app: Context, pluginId: String, startedAtMs: Long, nameRes: Int, stop: (Context) -> Unit): Session {
        timeouts.remove(pluginId)?.let(main::removeCallbacks)
        val stopsAt = if (keepRunning(app, pluginId)) null else startedAtMs + LIMIT_MS
        val session = Session(startedAtMs, stopsAt)
        sessions[pluginId] = session
        _changes.value += 1
        if (stopsAt != null) {
            val timeout = Runnable {
                if (sessions[pluginId] !== session) return@Runnable
                Log.i(TAG, "$pluginId reached its ${DEFAULT_LIMIT_MINUTES}-minute limit: stopping")
                end(pluginId)
                stop(app)
                PluginSpeech.speak(app, app.getString(R.string.plugin_session_auto_stopped, app.getString(nameRes), DEFAULT_LIMIT_MINUTES))
            }
            timeouts[pluginId] = timeout
            main.postDelayed(timeout, (stopsAt - System.currentTimeMillis()).coerceAtLeast(0L))
        }
        return session
    }

    /** The session ended (stopped by the user, by voice, by the timer or by a failure). */
    fun end(pluginId: String) {
        val ended = sessions.remove(pluginId) != null
        timeouts.remove(pluginId)?.let(main::removeCallbacks)
        if (ended) _changes.value += 1
    }

    fun current(pluginId: String): Session? = sessions[pluginId]

    /** The elapsed time (a chronometer from the start) and when it stops, on a plugin's ongoing notification. */
    fun decorate(builder: NotificationCompat.Builder, context: Context, pluginId: String): NotificationCompat.Builder {
        val session = sessions[pluginId] ?: return builder
        return builder
            .setShowWhen(true)
            .setWhen(session.startedAtMs)
            .setUsesChronometer(true)
            .setSubText(stopText(context, session.stopsAtMs))
    }

    /** "Stops at 10:45" or "Runs until you stop it". */
    fun stopText(context: Context, stopsAtMs: Long?): String =
        if (stopsAtMs == null) {
            context.getString(R.string.plugin_session_until_stopped)
        } else {
            context.getString(R.string.plugin_session_stops_at, DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(stopsAtMs)))
        }
}

/** Short spoken notices from plugins (a due reminder, an auto-stop) through the phone's TTS, in the app's language. */
object PluginSpeech {
    private val lock = Any()
    private var speaker: TtsSpeaker? = null

    fun speak(context: Context, text: String) {
        val current = synchronized(lock) {
            speaker ?: TtsSpeaker(context.applicationContext, "PluginSpeech", onInit = { engine, ok ->
                if (ok) engine.setLanguage(Locale.getDefault()) else synchronized(lock) { if (speaker === engine) speaker = null }
            }).also { speaker = it }
        }
        current.whenReady { it.speak(text, "plugin_${System.currentTimeMillis()}") }
    }
}
