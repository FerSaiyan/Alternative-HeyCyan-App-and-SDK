package com.fersaiyan.cyanbridge.localagent.userfacts

import android.content.Context
import android.os.SystemClock
import android.util.Log
import com.fersaiyan.cyanbridge.localmodels.residency.ResidencyTimeouts
import com.fersaiyan.cyanbridge.localmodels.session.LocalChatSessionManager
import com.fersaiyan.cyanbridge.localmodels.session.LocalGenerationPreemptedException
import com.fersaiyan.cyanbridge.localmodels.session.YieldToUserRequests
import com.fersaiyan.cyanbridge.shared.ai.BackgroundTextSkipped
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Memory extraction for local model chats, deferred (owner 2026-12-11). LiteRT keeps the chat's conversation open
 * between messages; an extraction prompt right after a reply would close it and the next message would prefill the
 * whole chat again. So the turns wait in [ChatMemoryQueue] and run, batched per chat, once the model has been idle for
 * [ResidencyTimeouts.BACKGROUND_JOB_IDLE_MS] after its last reply (finished, failed or stopped) while it is still
 * loaded, before the disconnected idle unload. A message or question restarts the wait; a user request arriving while
 * a batch runs stops it ([YieldToUserRequests]) and the batch stays queued. With no model loaded the queue waits for
 * the next load ([arm] from model residency) or the nightly window ([drain] with [allowLoad]).
 */
object DeferredChatMemory {
    private const val TAG = "DeferredChatMemory"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile private var waiter: Job? = null

    enum class DrainResult { DONE, WAITING, YIELDED }

    /**
     * Milliseconds until queued extraction may run, from the model's last use (a reply ending, failing or being
     * stopped; a load); null when no model is loaded. While a request runs or a question is under way the full wait
     * is returned: the reply's end starts it again.
     */
    fun msUntilDue(nowElapsedMs: Long = SystemClock.elapsedRealtime()): Long? {
        if (!LocalChatSessionManager.hasLoadedModel()) return null
        val idleMs = ResidencyTimeouts.BACKGROUND_JOB_IDLE_MS
        if (!modelFree()) return idleMs
        return (idleMs - (nowElapsedMs - LocalChatSessionManager.lastUseElapsedMs)).coerceAtLeast(0L)
    }

    private fun modelFree(): Boolean = LocalChatSessionManager.hasLoadedModel() && !LocalChatSessionManager.isGenerating() &&
        !LocalChatSessionManager.isLoading() && !LocalChatSessionManager.questionUnderWay()

    /** Waits for the idle time and runs the queue; called on a new queued turn and after every model load. */
    fun arm(context: Context) {
        val app = context.applicationContext
        synchronized(this) {
            if (waiter?.isActive == true) return
            waiter = scope.launch {
                while (!ChatMemoryQueue.isEmpty(app)) {
                    val wait = msUntilDue() ?: return@launch // no model: the next load arms again
                    if (wait > 0L) {
                        delay(wait)
                        continue
                    }
                    if (drain(app, allowLoad = false) != DrainResult.YIELDED) return@launch
                }
            }
        }
    }

    /**
     * Extracts every queued batch on the local model. Without [allowLoad] each batch first checks that the model is
     * still loaded and free; the nightly window passes true (the model may be loaded for it).
     */
    suspend fun drain(
        context: Context,
        allowLoad: Boolean,
        extract: suspend (ChatMemoryQueue.Batch) -> Result<ChatMemoryExtractor.Extracted> = { batch ->
            ChatMemoryExtractor.extract(context, batch.turns.map { it.user to it.reply }, batch.date, localOnly = true)
        },
    ): DrainResult {
        for (batch in ChatMemoryQueue.load(context)) {
            // Later batches only check that nothing else started: their own requests reset the idle time.
            if (!allowLoad && !modelFree()) return DrainResult.WAITING
            val result = withContext(YieldToUserRequests) { extract(batch) }
            val error = result.exceptionOrNull()
            when {
                error == null -> {
                    ChatMemoryAutoUpdater.store(context, batch.date, result.getOrThrow())
                    ChatMemoryQueue.remove(context, batch)
                }
                generateSequence(error) { it.cause }.any { it is LocalGenerationPreemptedException } -> {
                    Log.i(TAG, "A user request arrived: extraction stopped, ${batch.turns.size} turn(s) stay queued")
                    return DrainResult.YIELDED
                }
                // The local model is not ready (or chats moved to the cloud): local turns never go there; they wait.
                error is BackgroundTextSkipped -> return DrainResult.WAITING
                else -> {
                    // An unusable answer (no JSON): dropped, not retried forever.
                    Log.w(TAG, "Extraction failed, ${batch.turns.size} turn(s) dropped: ${error.message}")
                    ChatMemoryQueue.remove(context, batch)
                }
            }
        }
        return DrainResult.DONE
    }
}
