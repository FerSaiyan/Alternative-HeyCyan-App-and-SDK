package com.fersaiyan.cyanbridge.plugins

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import com.fersaiyan.cyanbridge.localmodels.session.LocalChatSessionManager
import com.fersaiyan.cyanbridge.localmodels.session.LocalRequestTag
import com.fersaiyan.cyanbridge.shared.plugins.QuestionPluginPause
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicLong

/**
 * Listening plugins pause during a glasses question and resume on their own once it is over (owner 2026-12-08; the
 * rules are in the shared [QuestionPluginPause]). The question side acquires and releases holds ([acquire],
 * [release]: GlassesQuestions' start and end, AssistantSpeaker's question speech, the image question's follow-up
 * window). The shared speech sources (PluginSpeechSource, PluginVoiceRecognizer, SpeakerLabelledRecognizer) register
 * as [Participant]s: a pause closes their audio session (microphone and route), a resume opens a new one. Plugin
 * model turns go through [PluginTurns], which waits while [paused] and stops a running turn when a pause starts.
 * Participant callbacks run on the main thread.
 */
object PluginQuestionPause {
    private const val TAG = "PluginQuestionPause"

    /** A listening source; [onPause] / [onResume] run on the main thread. */
    interface Participant {
        fun onPause()
        fun onResume()
    }

    private val lock = Any()
    private val machine = QuestionPluginPause()
    private val participants = mutableMapOf<String, Participant>()
    private val main by lazy { Handler(Looper.getMainLooper()) }
    private val followUps = AtomicLong()
    private val tickRunnable = Runnable { tick() }

    private val pausedState = MutableStateFlow(false)

    /** True while a glasses question holds the plugins (until the resume): no plugin model turn starts. */
    val paused: StateFlow<Boolean> = pausedState.asStateFlow()

    /** The question flow's own hold is on (its speech counts as question speech). */
    fun questionActive(): Boolean = synchronized(lock) { machine.isHeld(QuestionPluginPause.QUESTION) }

    fun acquire(key: String) = drive("acquire $key") { machine.acquire(key, now()) }

    fun release(key: String) = drive("release $key") { machine.release(key, now()) }

    /** A long question (several follow-ups) is still going: its hold counts from now ([QuestionPluginPause.maxHoldMs]). */
    fun refreshQuestion() = drive(null) {
        machine.refresh(QuestionPluginPause.QUESTION, now())
        emptyList()
    }

    /** A hold for an image question's follow-up listening window; release the returned key when it closes. */
    fun acquireFollowUp(): String = QuestionPluginPause.followUpKey(followUps.incrementAndGet()).also(::acquire)

    /**
     * A source starts listening. True: capture now. False: a question holds the plugins; the source captures from
     * [Participant.onResume].
     */
    fun register(id: String, participant: Participant): Boolean {
        val now = synchronized(lock) {
            participants[id] = participant
            machine.started(id)
        }
        if (!now) Log.i(TAG, "$id starts paused (glasses question)")
        return now
    }

    /** The source stopped for good (the user, a voice command, an error): it is never resumed. */
    fun unregister(id: String) {
        synchronized(lock) {
            participants.remove(id)
            machine.stopped(id)
        }
    }

    private fun tick() = drive(null) { machine.tick(now()) }

    private fun drive(log: String?, step: () -> List<QuestionPluginPause.Action>) {
        val (actions, deadline) = synchronized(lock) {
            val actions = step().mapNotNull { action -> participants[action.pluginId]?.let { action to it } }
            pausedState.value = machine.isPaused
            actions to machine.nextDeadlineMs()
        }
        if (log != null) Log.d(TAG, "$log paused=${pausedState.value}")
        main.removeCallbacks(tickRunnable)
        if (deadline != null) main.postDelayed(tickRunnable, (deadline - now()).coerceAtLeast(0L))
        if (actions.isEmpty()) return
        main.post {
            actions.forEach { (action, participant) ->
                // Stopped between the decision and now: nothing to do.
                val current = synchronized(lock) { participants[action.pluginId] === participant }
                if (!current) return@forEach
                when (action) {
                    is QuestionPluginPause.Action.Pause -> {
                        Log.i(TAG, "Pausing ${action.pluginId} for a glasses question")
                        runCatching { participant.onPause() }.onFailure { Log.w(TAG, "Pause of ${action.pluginId} failed", it) }
                    }
                    is QuestionPluginPause.Action.Resume -> {
                        Log.i(TAG, "Resuming ${action.pluginId} after the glasses question")
                        runCatching { participant.onResume() }.onFailure { Log.w(TAG, "Resume of ${action.pluginId} failed", it) }
                    }
                }
            }
        }
    }

    private fun now(): Long = SystemClock.elapsedRealtime()
}

/**
 * One plugin's model turns (local Gemma, Parakeet, or the relay with Pro) around glasses questions: a turn starts only
 * while [paused] is false; a pause that starts meanwhile stops it (the job, and the local generation it started, by its
 * own request tag, never another caller's) and it runs again from the start after the resume, so a phrase heard before
 * the question is still processed. [awaitResumed] holds a result (a caption, a spoken translation) until the resume.
 */
internal class PluginTurns(
    private val name: String,
    private val paused: StateFlow<Boolean> = PluginQuestionPause.paused,
    private val cancelLocal: suspend (tag: String) -> Unit = { tag -> LocalChatSessionManager.cancelTaggedGeneration(tag) },
) {
    private val counter = AtomicLong()

    suspend fun awaitResumed() {
        if (paused.value) Log.i(TAG, "$name waits for the glasses question to end")
        paused.first { !it }
    }

    suspend fun <T> run(turn: suspend () -> T): T {
        while (true) {
            awaitResumed()
            val tag = "plugin:$name:${counter.incrementAndGet()}"
            val stoppedForQuestion = java.util.concurrent.atomic.AtomicBoolean(false)
            val outcome: Outcome<T> = coroutineScope {
                val work = async(LocalRequestTag(tag)) { turn() }
                val watcher = launch {
                    paused.first { it }
                    stoppedForQuestion.set(true)
                    work.cancel(PausedForQuestion())
                    runCatching { cancelLocal(tag) }
                }
                try {
                    Outcome.Done(work.await())
                } catch (stopped: CancellationException) {
                    currentCoroutineContext().ensureActive()
                    if (!stoppedForQuestion.get()) throw stopped
                    Outcome.Again
                } finally {
                    watcher.cancel()
                }
            }
            when (outcome) {
                is Outcome.Done -> return outcome.value
                Outcome.Again -> Log.i(TAG, "$name turn stopped for a glasses question; it runs again after it")
            }
        }
    }

    private sealed interface Outcome<out T> {
        class Done<T>(val value: T) : Outcome<T>
        data object Again : Outcome<Nothing>
    }

    private class PausedForQuestion : CancellationException("Paused during a glasses question")

    private companion object {
        const val TAG = "PluginTurns"
    }
}
