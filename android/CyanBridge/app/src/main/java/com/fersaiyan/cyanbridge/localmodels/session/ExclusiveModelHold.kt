package com.fersaiyan.cyanbridge.localmodels.session

import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * A plugin that runs its own large model and needs the memory alone (owner decision 2026-12-07: the oral-lesion bench
 * with its fine-tuned Gemma 4; two Gemma engines do not fit in a phone's memory). While held:
 * - the regular model is unloaded and [LocalChatSessionManager.ensureModelLoaded] refuses to load it
 *   ([ModelHeldException], a message for the user), so questions, chat and plugins cannot load it next to the plugin's;
 * - model residency neither warms nor keeps it (ModelResidencyPolicy).
 * [release] lets residency warm it again where its rules allow.
 */
object ExclusiveModelHold {
    private const val TAG = "ExclusiveModelHold"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** The holder's name for messages ("the oral-lesion bench"), or null. */
    @Volatile var holder: String? = null
        private set

    val held: Boolean get() = holder != null

    /** Called when the hold ends (ModelResidency posts its re-warm event). */
    @Volatile var releasedListener: (() -> Unit)? = null

    /** Takes the hold for [name] and unloads the regular model in the background. */
    fun acquire(name: String) {
        holder = name
        Log.i(TAG, "Model memory held by $name; unloading the regular model")
        scope.launch { runCatching { LocalChatSessionManager.unload() }.onFailure { Log.w(TAG, "Unload failed: ${it.message}") } }
    }

    fun release(name: String) {
        if (holder != name) return
        holder = null
        Log.i(TAG, "Model memory released by $name")
        runCatching { releasedListener?.invoke() }
    }

    /** What a question or another feature tells the user while the hold is on. */
    fun message(name: String): String = "The AI model is in use by $name. Close it to ask questions."
}

/** The regular model cannot load while [ExclusiveModelHold] is held. */
class ModelHeldException(message: String) : IllegalStateException(message)
