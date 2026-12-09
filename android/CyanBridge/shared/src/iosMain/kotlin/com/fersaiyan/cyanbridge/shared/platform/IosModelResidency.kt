package com.fersaiyan.cyanbridge.shared.platform

import com.fersaiyan.cyanbridge.localmodels.provider.LocalModelPreloadPolicy
import com.fersaiyan.cyanbridge.localmodels.residency.ModelResidencyPolicy
import com.fersaiyan.cyanbridge.localmodels.residency.ResidencyAction
import com.fersaiyan.cyanbridge.localmodels.residency.ResidencyBackend
import com.fersaiyan.cyanbridge.localmodels.residency.ResidencyEvent
import com.fersaiyan.cyanbridge.localmodels.residency.ResidencyInputs
import com.fersaiyan.cyanbridge.localmodels.residency.ResidencyTimeouts
import com.fersaiyan.cyanbridge.localmodels.session.LocalModelLoadAnnouncer
import com.fersaiyan.cyanbridge.shared.glasses.GlassesAssistantMode
import com.fersaiyan.cyanbridge.shared.prefs.AgentPrefs
import com.fersaiyan.cyanbridge.shared.prefs.AssistantPrefs
import com.fersaiyan.cyanbridge.shared.settings.AgentProviderType
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import platform.Foundation.NSNotificationCenter
import platform.Foundation.NSOperationQueue
import platform.UIKit.UIApplicationDidEnterBackgroundNotification
import platform.UIKit.UIApplicationDidReceiveMemoryWarningNotification
import platform.UIKit.UIApplicationWillEnterForegroundNotification

/**
 * Android 2.6.1 "Keep AI ready while glasses are connected" (app localmodels/residency/ModelResidency, owner decisions
 * 2026-12-07) on iOS: when glasses connect or the app comes to the front, the selected on-device model is loaded and
 * the system turn of the next glasses question is primed, and it stays loaded while glasses are connected. The
 * decisions are the shared [ModelResidencyPolicy] (timeouts in [ResidencyTimeouts]); this object feeds it iOS events
 * and applies its actions. Settings switch on by default ([settingOn]).
 *
 * iOS differences:
 * - No connected-device service or notification: while glasses are connected the Bluetooth background mode keeps the
 *   app running; without glasses a background app is suspended, so it counts as a cached process (the model goes).
 * - iOS refuses GPU (Metal) work in the background: a GPU model is never loaded or primed there; it loads when the app
 *   comes to the front ([ResidencyEvent.AppForeground]). A CPU model loads in the background too.
 * - No memory levels: a memory warning counts as low memory for a minute ([ResidencyInputs.memCritical]), and the
 *   runtime cannot release its primed turn on its own, so the next step is the engine.
 */
internal object IosModelResidency {
    private const val TAG = "ModelResidency"

    /** A memory warning counts as low memory for this long. */
    private const val MEMORY_WARNING_MS = 60_000L

    val policy = ModelResidencyPolicy()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val lock = Mutex()
    private var installed = false
    private var tickJob: Job? = null
    private var glassesLinked: () -> Boolean = { false }

    /** The selected glasses are connected (IosAppController reports every change). */
    var glassesConnected = false
        private set

    private var lastWarmAt = 0L
    private var lastQuestionAt = 0L
    private var memoryWarningAt = 0L

    /**
     * The native plugins whose voice tags the spoken decision offers (set by IosAppController), so the primed system
     * turn is the one the next question sends (IosSpokenQuestions builds its prompts with them too).
     */
    var spokenPlugins: IosSpokenPlugins? = null

    /** Settings ▸ "Keep AI ready while glasses are connected" (default on, as on Android). */
    fun settingOn(): Boolean = AssistantPrefs.QuestionRouting.keepAiReady.get()

    /** The Settings switch changed: warms the model when glasses are connected (Android ModelResidency.setEnabled). */
    fun setEnabled(enabled: Boolean) {
        AssistantPrefs.QuestionRouting.keepAiReady.set(enabled)
        PlatformLogger.i(TAG, "Keep AI ready ${if (enabled) "on" else "off"}")
        if (enabled && glassesConnected) post(ResidencyEvent.GlassesConnected)
    }

    /**
     * IosAppController, once: the app's foreground, background and memory-warning events. [linked] tells whether the
     * selected glasses are connected now; it is read again with every event (families that report their link late).
     */
    fun install(linked: () -> Boolean) {
        glassesLinked = linked
        if (installed) return
        installed = true
        PlatformLogger.i(TAG, "Keep AI ready ${if (settingOn()) "on" else "off"}")
        val center = NSNotificationCenter.defaultCenter
        val main = NSOperationQueue.mainQueue
        center.addObserverForName(UIApplicationWillEnterForegroundNotification, `object` = null, queue = main) { _ ->
            post(ResidencyEvent.AppForeground)
        }
        center.addObserverForName(UIApplicationDidEnterBackgroundNotification, `object` = null, queue = main) { _ ->
            post(ResidencyEvent.AppBackground)
            // iOS suspends the app soon: the cached-process rule must run now, not on a tick that will not come.
            post(ResidencyEvent.Tick)
        }
        center.addObserverForName(UIApplicationDidReceiveMemoryWarningNotification, `object` = null, queue = main) { _ ->
            memoryWarningAt = platformElapsedRealtimeMillis()
            PlatformLogger.w(TAG, "Memory warning")
            post(ResidencyEvent.Tick)
        }
        // Android posts AppForeground when the first screen starts: the app is opening now.
        if (!IosBackgroundExecution.isInBackground) post(ResidencyEvent.AppForeground)
    }

    /** The selected glasses' link came up or went down. */
    fun onGlassesLink(connected: Boolean, source: String) {
        if (glassesConnected == connected) return
        glassesConnected = connected
        PlatformLogger.i(TAG, "Glasses link ${if (connected) "up" else "down"} ($source)")
        post(if (connected) ResidencyEvent.GlassesConnected else ResidencyEvent.GlassesDisconnected)
        // Disconnected in the background: the app is about to be suspended (see the background observer).
        if (!connected && IosBackgroundExecution.isInBackground) post(ResidencyEvent.Tick)
    }

    /** A glasses question started or ended (nothing is unloaded around it, [ResidencyTimeouts.QUESTION_GRACE_MS]). */
    fun questionActivity() {
        lastQuestionAt = platformElapsedRealtimeMillis()
    }

    /** Anything loaded a model (a question, the chat): the idle and memory checks start. */
    fun onModelLoaded() = post(ResidencyEvent.Tick)

    /** Feeds one event; nothing happens while the setting is off or before [install] (Android: the same). */
    fun post(event: ResidencyEvent) {
        if (!installed || !settingOn()) return
        scope.launch { handle(event) }
    }

    private suspend fun handle(event: ResidencyEvent): ResidencyAction = lock.withLock {
        syncLink()
        val inputs = inputs()
        val action = policy.decide(event, inputs)
        if (event != ResidencyEvent.Tick || action != ResidencyAction.None) {
            PlatformLogger.i(TAG, "event=$event action=$action $inputs")
        }
        apply(action, event)
        if (IosLocalModels.hasLoadedModel) ensureTicking() else tickJob?.cancel()
        action
    }

    private fun syncLink() {
        val linked = runCatching(glassesLinked).getOrDefault(glassesConnected)
        if (linked != glassesConnected) onGlassesLink(linked, "check")
    }

    private suspend fun apply(action: ResidencyAction, event: ResidencyEvent) {
        when (action) {
            ResidencyAction.None -> Unit
            ResidencyAction.Warm -> warm(event)
            // LiteRT-LM keeps the primed turn and the encoders with the engine: nothing smaller to give back on iOS.
            ResidencyAction.ReleaseCaches, ResidencyAction.ReleaseVision ->
                PlatformLogger.i(TAG, "$action: not available on iOS; the engine stays")
            ResidencyAction.Unload -> {
                PlatformLogger.i(TAG, "Unloading the local model")
                if (!IosLocalModels.unloadForResidency()) PlatformLogger.i(TAG, "Unload skipped: the model is in use")
            }
        }
    }

    /** Loads the selected model and primes the next glasses question's system turn ([IosLocalModels.warmForQuestions]). */
    private suspend fun warm(event: ResidencyEvent) {
        if (IosBackgroundExecution.isInBackground && IosLocalModels.runsOnGpu) {
            PlatformLogger.i(TAG, "Warm skipped: the GPU (Metal) cannot be used in the background; it loads when the app comes to the front")
            return
        }
        lastWarmAt = platformElapsedRealtimeMillis()
        // The daily-limit sentence already says the phone's AI answers next: no "Initializing local model" for this load.
        if (event == ResidencyEvent.FreeCloudLimitReached) LocalModelLoadAnnouncer.shared.quietForArmedQuestion()
        // A CPU model loading with the app in the background needs the time to finish.
        val task = if (IosBackgroundExecution.isInBackground) IosBackgroundExecution.begin("Keep AI ready") else null
        val started = platformElapsedRealtimeMillis()
        try {
            IosLocalModels.warmForQuestions(questionSystemPrompt())
            PlatformLogger.i(TAG, "Warm: loaded and primed in ${platformElapsedRealtimeMillis() - started} ms (gpu=${IosLocalModels.runsOnGpu})")
        } catch (failure: Throwable) {
            PlatformLogger.w(TAG, "Warm failed: ${failure.message}")
        } finally {
            task?.let { IosBackgroundExecution.end(it, "warm finished") }
        }
    }

    /** The spoken decision's system turn (IosSpokenPrompts.localDecision), which the next audio question starts with. */
    private fun questionSystemPrompt(): String {
        val environment = IosSystemSpokenEnvironment
        return IosSpokenPrompts(environment::languageTag, environment::languageLabel, environment::currentContext, spokenPlugins).localDecision()
    }

    private fun ensureTicking() {
        if (tickJob?.isActive == true) return
        tickJob = scope.launch {
            while (isActive) {
                delay(ResidencyTimeouts.TICK_MS)
                if (!settingOn() || !IosLocalModels.hasLoadedModel) break
                handle(ResidencyEvent.Tick)
            }
        }
    }

    /** The glasses questions would use the on-device model (Android LocalModelPreloadPolicy with the provider routes). */
    private fun eligible(): Boolean = runCatching {
        val mode = GlassesAssistantMode.entries.firstOrNull { it.name == AgentPrefs.LocalAgent.glassesAssistantMode.get() }
            ?: GlassesAssistantMode.CUSTOM_AI_PROVIDER
        // A Pro choice answers on the relay only with an active plan; a lapsed one answers locally (GlassesAssistantRoutingPolicy).
        val provider = if (IosProRouting.isActive) AgentProviderType.PRO_SUBSCRIPTION else AgentProviderType.LOCAL_AGENT
        LocalModelPreloadPolicy.shouldPreload(
            assistantMode = mode,
            providerType = provider,
            remoteOpenAiActive = IosRemoteModelSettings.isActive,
            hasSelectedModel = IosLocalModels.isActive,
        )
    }.getOrDefault(false)

    private fun inputs(): ResidencyInputs {
        val now = platformElapsedRealtimeMillis()
        val background = IosBackgroundExecution.isInBackground
        val memoryWarning = memoryWarningAt != 0L && now - memoryWarningAt < MEMORY_WARNING_MS
        val loaded = IosLocalModels.hasLoadedModel
        val lastUse = IosLocalModels.lastUseElapsedMs
        return iosResidencyInputs(
            eligible = eligible(),
            loaded = loaded,
            glassesConnected = glassesConnected,
            inBackground = background,
            busy = IosLocalModels.isBusy,
            idleMs = if (lastUse == 0L) Long.MAX_VALUE else now - lastUse,
            memoryWarning = memoryWarning,
            onGpu = IosLocalModels.runsOnGpu,
            ramTierGb = IosDeviceCapability.ramGb,
            questionTurnPrimed = loaded && IosLocalModels.questionTurnHeld(questionSystemPrompt()),
            sinceWarmMs = if (lastWarmAt == 0L) Long.MAX_VALUE else now - lastWarmAt,
            sinceQuestionMs = if (lastQuestionAt == 0L) Long.MAX_VALUE else now - lastQuestionAt,
            // iOS has no weak-phone screen: free cloud is never chosen over an installed model, so no load waits for it.
            loadDeferred = false,
        )
    }
}

/**
 * The shared [ResidencyInputs] from what iOS can tell (pure, for tests): a background app without glasses counts as a
 * cached process (iOS suspends it); a memory warning is low and critical memory; the primed turn cannot be released
 * on its own ([ResidencyInputs.cachesHeld] false); no hybrid vision, exclusive hold or preparation step.
 */
internal fun iosResidencyInputs(
    eligible: Boolean,
    loaded: Boolean,
    glassesConnected: Boolean,
    inBackground: Boolean,
    busy: Boolean,
    idleMs: Long,
    memoryWarning: Boolean,
    onGpu: Boolean,
    ramTierGb: Double,
    questionTurnPrimed: Boolean,
    sinceWarmMs: Long,
    sinceQuestionMs: Long,
    loadDeferred: Boolean,
): ResidencyInputs = ResidencyInputs(
    eligible = eligible,
    loaded = loaded,
    cachesHeld = false,
    glassesConnected = glassesConnected,
    processCached = inBackground && !glassesConnected,
    busy = busy,
    idleMs = idleMs,
    memLow = memoryWarning,
    appVisible = !inBackground,
    backend = when {
        !loaded -> ResidencyBackend.OTHER
        onGpu -> ResidencyBackend.GPU
        else -> ResidencyBackend.CPU
    },
    ramTierGb = ramTierGb,
    decisionCacheHeld = loaded && questionTurnPrimed,
    sinceWarmMs = sinceWarmMs,
    sinceQuestionMs = sinceQuestionMs,
    memCritical = memoryWarning,
    loadDeferred = loadDeferred,
)

/**
 * "Initializing local model" (Android GlassesQuestions.armLocalModelLoadCue): once a glasses question is recorded, the
 * glasses say it if the question has to wait for a cold load of the on-device model, already running (Keep AI ready, a
 * preload) or started later by the answer. Warm models stay silent. Queued, so it never cuts off a cue still playing.
 */
internal object IosLocalModelLoadCue {
    fun arm() {
        LocalModelLoadAnnouncer.shared.arm { modelId ->
            PlatformLogger.i(ASSISTANT_TAG, "Cold load during question model=$modelId; speaking initializing cue")
            IosChatPlatform.enqueueSpeech(IosSpokenTexts(platformLanguageTag()).initializingLocalModel)
        }
    }

    fun disarm() = LocalModelLoadAnnouncer.shared.disarm()
}
