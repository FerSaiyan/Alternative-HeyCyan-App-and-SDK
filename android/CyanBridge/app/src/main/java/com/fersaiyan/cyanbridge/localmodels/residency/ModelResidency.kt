package com.fersaiyan.cyanbridge.localmodels.residency

import android.app.Activity
import android.app.ActivityManager
import android.app.Application
import android.content.ComponentCallbacks2
import android.content.Context
import android.content.res.Configuration
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import com.fersaiyan.cyanbridge.agent.LocalAgentPrefs
import com.fersaiyan.cyanbridge.ai.questions.GlassesQuestions
import com.fersaiyan.cyanbridge.glasses.GlassesConnectionService
import com.fersaiyan.cyanbridge.glasses.GlassesLinkState
import com.fersaiyan.cyanbridge.localmodels.device.RamTier
import com.fersaiyan.cyanbridge.localmodels.provider.LocalModelPreloadPolicy
import com.fersaiyan.cyanbridge.localmodels.provider.LocalModelsProvider
import com.fersaiyan.cyanbridge.localmodels.remote.RemoteOpenAiPrefs
import com.fersaiyan.cyanbridge.localmodels.session.LocalChatSessionManager
import com.fersaiyan.cyanbridge.localmodels.settings.LocalComputeBackend
import com.fersaiyan.cyanbridge.localmodels.storage.LocalModelStorageRepository
import com.fersaiyan.cyanbridge.shared.prefs.AssistantPrefs.QuestionRouting
import com.fersaiyan.cyanbridge.shared.prefs.get
import com.fersaiyan.cyanbridge.shared.prefs.set
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Resident local model (owner decisions 2026-12-07): on by default, Settings > "Keep AI ready while glasses are
 * connected" ([settingOn]; [override] from instrumentation). Decisions are in [ModelResidencyPolicy], the timeouts in
 * [ResidencyTimeouts]; this object feeds the policy Android events and applies its actions.
 *
 * Events: the glasses link of every family (GlassesLinkState), the app's first activity started / last one
 * stopped, onTrimMemory, a model loaded by anything, and a [tickMs] tick while a model is loaded.
 *
 * While glasses are connected, GlassesConnectionService (a `connectedDevice` foreground service with a notification,
 * same setting) keeps the process, and so the model, alive in the background. Where Android refuses to start it, the
 * process becomes cached in the background and the model is unloaded, as before.
 */
object ModelResidency {
    private const val TAG = "ModelResidency"

    /** Instrumentation: forces the setting (null: the pref decides). */
    @Volatile var override: Boolean? = null
    @Volatile var policy: ModelResidencyPolicy = ModelResidencyPolicy()
    /** How often the loaded model's idle time and available memory are checked. */
    @Volatile var tickMs: Long = ResidencyTimeouts.TICK_MS
    /** Available memory below the system's low-memory threshold plus this counts as low. */
    @Volatile var memMarginBytes: Long = 512L * 1024 * 1024
    /** Instrumentation: every decision (event, inputs, action). */
    @Volatile var listener: ((ResidencyEvent, ResidencyInputs, ResidencyAction) -> Unit)? = null

    @Volatile private var app: Application? = null
    @Volatile var glassesConnected: Boolean = false
        private set
    @Volatile private var startedActivities = 0

    /** An activity of the app is visible (started). */
    val appVisible: Boolean get() = startedActivities > 0

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Mutex()
    @Volatile private var tickJob: Job? = null
    @Volatile private var ramTierGb: Double = -1.0

    /** The Settings switch (default on). */
    fun settingOn(context: Context): Boolean = QuestionRouting.keepAiReady[context]

    fun enabled(context: Context): Boolean = override ?: settingOn(context)

    /** The Settings switch changed: starts/stops the glasses service and warms the model when glasses are connected. */
    fun setEnabled(context: Context, enabled: Boolean) {
        QuestionRouting.keepAiReady[context] = enabled
        GlassesConnectionService.sync(context)
        if (enabled && glassesConnected) post(ResidencyEvent.GlassesConnected)
    }

    /** MyApplication.onCreate: registers the lifecycle, memory and glasses-link callbacks. */
    fun install(application: Application) {
        app = application
        application.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            override fun onActivityStarted(activity: Activity) {
                if (startedActivities++ == 0) {
                    // Glasses that connected while the app was in the background: Android allows the start now.
                    GlassesConnectionService.sync(application)
                    post(ResidencyEvent.AppForeground)
                }
            }
            override fun onActivityStopped(activity: Activity) {
                startedActivities = (startedActivities - 1).coerceAtLeast(0)
                if (startedActivities == 0) post(ResidencyEvent.AppBackground)
            }
            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
            override fun onActivityResumed(activity: Activity) = Unit
            override fun onActivityPaused(activity: Activity) = Unit
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
            override fun onActivityDestroyed(activity: Activity) = Unit
        })
        application.registerComponentCallbacks(object : ComponentCallbacks2 {
            override fun onTrimMemory(level: Int) = post(ResidencyEvent.TrimMemory(level))
            override fun onConfigurationChanged(newConfig: Configuration) = Unit
            @Deprecated("Deprecated in Java") override fun onLowMemory() = Unit
        })
        GlassesLinkState.listener = { links ->
            onGlassesLink(links.anyConnected, links.connectedSources.joinToString { it.name.lowercase() })
            GlassesConnectionService.sync(application, links)
        }
        // Anything that loads a model (a question, the chat, a background job) starts the idle and memory checks, and
        // the wait of chat memory extraction queued while no model was loaded.
        LocalChatSessionManager.modelLoadedListener = {
            post(ResidencyEvent.Tick)
            com.fersaiyan.cyanbridge.localagent.userfacts.DeferredChatMemory.arm(application)
        }
        com.fersaiyan.cyanbridge.localmodels.session.ExclusiveModelHold.releasedListener = { post(ResidencyEvent.ExclusiveReleased) }
    }

    /** The glasses link came up (or went down), from GlassesLinkState; instrumentation may call it directly. */
    fun onGlassesLink(connected: Boolean, source: String) {
        if (glassesConnected == connected) return
        glassesConnected = connected
        Log.i(TAG, "Glasses link ${if (connected) "up" else "down"} ($source)")
        post(if (connected) ResidencyEvent.GlassesConnected else ResidencyEvent.GlassesDisconnected)
    }

    /** Feeds one event (instrumentation calls this directly, e.g. with a trim level). */
    fun post(event: ResidencyEvent) {
        val context = app ?: return
        if (!enabled(context)) return
        scope.launch { handle(context, event) }
    }

    /** Handles [event] now and returns the action taken (instrumentation). */
    suspend fun handleNow(event: ResidencyEvent): ResidencyAction? {
        val context = app ?: return null
        return handle(context, event)
    }

    private suspend fun handle(context: Context, event: ResidencyEvent): ResidencyAction = lock.withLock {
        val inputs = inputs(context)
        val action = policy.decide(event, inputs)
        if (event != ResidencyEvent.Tick || action != ResidencyAction.None) {
            Log.i(TAG, "event=$event action=$action $inputs")
        }
        listener?.invoke(event, inputs, action)
        apply(context, action, event)
        if (LocalChatSessionManager.hasLoadedModel()) ensureTicking(context) else tickJob?.cancel()
        action
    }

    @Volatile private var lastWarmAt = 0L

    /**
     * The preparation that loaded the model may leave it loaded (glasses connected or the app in front, "Keep AI ready"
     * on, questions use it): see [ModelResidencyPolicy.keepsPreparedModel].
     */
    fun keepsPreparedModel(context: Context): Boolean {
        if (app == null || !enabled(context)) return false
        return policy.keepsPreparedModel(inputs(context))
    }

    private suspend fun apply(context: Context, action: ResidencyAction, event: ResidencyEvent) {
        when (action) {
            ResidencyAction.None -> Unit
            ResidencyAction.Warm -> runCatching {
                lastWarmAt = SystemClock.elapsedRealtime()
                // The relay's daily-limit sentence already says the phone's AI answers from now on: the question that
                // heard it must not also say "Initializing local model" for this load (a later question still does).
                if (event == ResidencyEvent.FreeCloudLimitReached) {
                    com.fersaiyan.cyanbridge.localmodels.session.LocalModelLoadAnnouncer.shared.quietForArmedQuestion()
                }
                val t = SystemClock.elapsedRealtime()
                // The backend the user's settings resolve to (CPU, NPU or GPU); the load also warms up the audio encoder.
                val details = LocalModelsProvider().prepareSelectedModel(context) ?: return@runCatching
                // Queued after the load's audio warm-up (operationMutex), like VoiceQuestionFlow.primeAfterLoad.
                GlassesQuestions.get(context.applicationContext).primeSpokenSystemTurn()
                Log.i(TAG, "Warm: loaded in ${SystemClock.elapsedRealtime() - t} ms backend=${details.activeBackend}; priming")
            }.onFailure { Log.w(TAG, "Warm failed: ${it.message}") }
            ResidencyAction.ReleaseCaches -> LocalChatSessionManager.releasePromptCaches()
            ResidencyAction.ReleaseVision -> LocalChatSessionManager.releaseVision()
            ResidencyAction.Unload -> {
                Log.i(TAG, "Unloading the local model")
                if (!LocalChatSessionManager.unloadUnlessQuestion(policy.questionGraceMs)) Log.i(TAG, "Unload skipped: a glasses question started")
            }
        }
    }

    private fun ensureTicking(context: Context) {
        if (tickJob?.isActive == true) return
        tickJob = scope.launch {
            while (isActive) {
                delay(tickMs)
                if (!enabled(context) || !LocalChatSessionManager.hasLoadedModel()) break
                handle(context, ResidencyEvent.Tick)
            }
        }
    }

    private fun ramTier(am: ActivityManager?, mem: ActivityManager.MemoryInfo): Double {
        if (ramTierGb < 0.0 && am != null) {
            val advertised = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) mem.advertisedMem else 0L
            ramTierGb = RamTier.fromBytes(mem.totalMem, advertised)
        }
        return ramTierGb.coerceAtLeast(0.0)
    }

    private fun inputs(context: Context): ResidencyInputs {
        val am = context.getSystemService(ActivityManager::class.java)
        val mem = ActivityManager.MemoryInfo().also { am?.getMemoryInfo(it) }
        val me = ActivityManager.RunningAppProcessInfo().also { ActivityManager.getMyMemoryState(it) }
        val eligible = runCatching {
            LocalModelPreloadPolicy.shouldPreload(
                assistantMode = LocalAgentPrefs.getGlassesAssistantMode(context),
                providerType = LocalAgentPrefs.getProviderType(context),
                remoteOpenAiActive = RemoteOpenAiPrefs.isActive(context),
                hasSelectedModel = LocalModelStorageRepository.resolveSelectedModel(context) != null,
            )
        }.getOrDefault(false)
        val lastUse = LocalChatSessionManager.lastUseElapsedMs
        return ResidencyInputs(
            eligible = eligible,
            loaded = LocalChatSessionManager.hasLoadedModel(),
            cachesHeld = LocalChatSessionManager.promptCachesHeld(),
            glassesConnected = glassesConnected,
            processCached = !appVisible && me.importance >= ActivityManager.RunningAppProcessInfo.IMPORTANCE_CACHED,
            busy = LocalChatSessionManager.isGenerating() || LocalChatSessionManager.isLoading(),
            idleMs = if (lastUse == 0L) Long.MAX_VALUE else SystemClock.elapsedRealtime() - lastUse,
            memLow = mem.lowMemory || mem.availMem < mem.threshold + memMarginBytes,
            memCritical = mem.lowMemory,
            appVisible = appVisible,
            backend = when (LocalChatSessionManager.loadedBackend()) {
                LocalComputeBackend.CPU -> ResidencyBackend.CPU
                LocalComputeBackend.GPU -> ResidencyBackend.GPU
                LocalComputeBackend.NPU_EXPERIMENTAL -> ResidencyBackend.NPU
                null -> ResidencyBackend.OTHER
            },
            ramTierGb = ramTier(am, mem),
            visionReleasable = LocalChatSessionManager.visionReleasable(),
            visionIdleMs = LocalChatSessionManager.visionIdleMs(),
            decisionCacheHeld = LocalChatSessionManager.decisionCacheHeld(),
            exclusiveHold = com.fersaiyan.cyanbridge.localmodels.session.ExclusiveModelHold.held,
            sinceWarmMs = if (lastWarmAt == 0L) Long.MAX_VALUE else SystemClock.elapsedRealtime() - lastWarmAt,
            sinceQuestionMs = LocalChatSessionManager.lastQuestionActivityMs.let { if (it == 0L) Long.MAX_VALUE else SystemClock.elapsedRealtime() - it },
            questionPartHeld = LocalChatSessionManager.preparedPartHeld(),
            loadDeferred = com.fersaiyan.cyanbridge.ai.router.FreeCloudRoute.loadDeferred(context),
            preparing = com.fersaiyan.cyanbridge.localmodels.readiness.LocalModelReadinessMonitor.activity.pending,
        )
    }
}
