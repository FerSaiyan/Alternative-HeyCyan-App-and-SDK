package com.fersaiyan.cyanbridge.ai.questions

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.util.Log
import com.fersaiyan.cyanbridge.ai.vision.ImageQuestionDefaults
import com.fersaiyan.cyanbridge.localagent.LocalAgentController
import com.fersaiyan.cyanbridge.plugins.PluginVoiceCommands
import com.fersaiyan.cyanbridge.shared.assistant.SpokenConversation

/**
 * Keeps LiteRT-LM's cached decision system turn in step with the setup it depends on. Spoken and photo questions offer
 * [phone] only when the Local Agent can run phone tasks (`LocalAgentController.unavailableReason == null`), and a native
 * plugin's tag only while that plugin is on in Plugins (PluginVoiceCommands.offered; ImageQuestionDefaults.spokenDecisionRoutes).
 * The engine caches whichever system turn the last question used (the CPU root, the GPU/NPU spare); when phone control
 * or a voice plugin is toggled, Tasker is installed or removed, or the app comes back to the front with a different
 * setup, the new one is primed in the background ([GlassesQuestions.primeSpokenSystemTurn]).
 */
internal object SpokenSystemTurnPrimer {
    private const val TAG = "SpokenSystemTurn"

    /** The routes of the last decision question's system turn; null before the first one. */
    @Volatile private var cachedSetup: RouteSetup? = null

    /** What changes the decision turn's route list: [phone] and the plugin tags. */
    data class RouteSetup(val phoneTasks: Boolean, val plugins: Set<ImageQuestionDefaults.PluginRoute>) {
        override fun toString(): String =
            (listOfNotNull("phone".takeIf { phoneTasks }) + plugins.map { it.route.tag }).joinToString(",").ifEmpty { "none" }
    }

    /** The setup a decision question would use now. */
    fun currentSetup(context: Context): RouteSetup = RouteSetup(
        phoneTasks = runCatching { LocalAgentController.unavailableReason(context) == null }.getOrDefault(false),
        plugins = runCatching { PluginVoiceCommands.offered(context) }.getOrDefault(emptySet()),
    )

    /** A decision question was built with this setup (it is what the engine now caches). */
    fun noteUsed(setup: RouteSetup) {
        cachedSetup = setup
    }

    /** The Local Agent setup may have changed (kept for its callers): see [onSetupMaybeChanged]. */
    fun onPhoneSetupMaybeChanged(context: Context, reason: String) = onSetupMaybeChanged(context, reason)

    /** Phone control or a voice plugin may have changed: re-prime the cache when the setup differs from the cached one. */
    fun onSetupMaybeChanged(context: Context, reason: String) {
        val app = context.applicationContext
        val cached = cachedSetup ?: return // nothing cached yet: the next question builds the current setup
        val now = currentSetup(app)
        if (now == cached) return
        // The open conversation was started with the old route list: the next question starts a new one.
        SpokenConversation.reset()
        cachedSetup = now
        Log.i(TAG, "Route setup changed ($reason): $cached -> $now, priming the system turn")
        GlassesQuestions.get(app).primeSpokenSystemTurn()
    }

    /**
     * The memory in the cached system turn was written (user facts, today's confirmed facts or summary;
     * SpokenMemoryContext): prime the new text in the background. The engine skips it when the text did not change
     * (same cache key).
     */
    fun onMemoryChanged(context: Context) {
        if (cachedSetup == null) return // nothing cached yet: the next question builds the current text
        Log.i(TAG, "Memory changed: priming the system turn")
        GlassesQuestions.get(context.applicationContext).primeSpokenSystemTurn()
    }

    /** Tasker installed, updated or removed while the app runs. */
    fun registerPackageWatcher(context: Context) {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (intent.data?.schemeSpecificPart == TASKER_PACKAGE) onSetupMaybeChanged(context, intent.action.orEmpty())
            }
        }
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_PACKAGE_ADDED)
            addAction(Intent.ACTION_PACKAGE_REMOVED)
            addAction(Intent.ACTION_PACKAGE_REPLACED)
            addDataScheme("package")
        }
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.applicationContext.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                context.applicationContext.registerReceiver(receiver, filter)
            }
        }.onFailure { Log.w(TAG, "Package watcher not registered", it) }
    }

    private const val TASKER_PACKAGE = "net.dinglisch.android.taskerm"
}
