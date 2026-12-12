package com.fersaiyan.cyanbridge.localmodels.residency

import com.fersaiyan.cyanbridge.localmodels.device.LocalBackendRamDefault

/**
 * The timeouts of the resident local model, in one place (owner decisions 2026-12-07). Shared by Android
 * (app ModelResidency) and iOS (IosModelResidency).
 *
 * - Glasses connected: no idle timeout on any backend. Only memory pressure, a trim of a cached process, or the
 *   glasses foreground service being refused (the process then becomes cached in the background) unload it.
 * - Glasses not connected: unload [DISCONNECTED_IDLE_UNLOAD_MS] after the last request, on every backend, never
 *   while a request or load runs.
 */
object ResidencyTimeouts {
    /** Glasses connected: null = no idle timeout. */
    val CONNECTED_IDLE_UNLOAD_MS: Long? = null

    /** Glasses not connected: unload after this long without a request (all backends). */
    const val DISCONNECTED_IDLE_UNLOAD_MS: Long = 15 * 60_000L

    /**
     * Hybrid vision (LocalVision): after a photo question the GPU vision part stays this long, then only it is
     * released and the CPU text model stays. Same as the disconnected timeout. Needs a runtime that can release it.
     */
    const val VISION_IDLE_RELEASE_MS: Long = 15 * 60_000L

    /** How often the controller checks idle time and available memory while a model is loaded. */
    const val TICK_MS: Long = 30_000L

    /** A Tick re-primes the questions' prompt cache (lost to a plugin or chat turn) at most this often. */
    const val REWARM_MIN_INTERVAL_MS: Long = 2 * 60_000L

    /**
     * A glasses question is under way for this long after its last sign (a photo signal, the photo prefill, a
     * question request starting or ending): nothing is released or unloaded then, also not under memory pressure. A
     * question's steps leave gaps with no request running (photo button -> photo -> recording -> answer; `[camera]`
     * decision -> photo -> answer); on the A35 a Tick in such a gap unloaded the GPU engine between the photo prefill
     * and the answer (Device Run a35_5, 2026-12-07).
     */
    const val QUESTION_GRACE_MS: Long = 60_000L

    /**
     * Deferred background jobs on the loaded model (chat memory extraction) run this long after its last reply ended
     * (finished, failed or stopped), before the disconnected idle unload (owner 2026-12-11).
     */
    const val BACKGROUND_JOB_IDLE_MS: Long = 5 * 60_000L
}

/**
 * Resident local model: pure decisions, no platform types (Android's ModelResidency and iOS's IosModelResidency feed it
 * events and apply the actions).
 *
 * Goal: the model is already loaded, warmed up and has its spoken system turn primed when a glasses question
 * starts, without holding gigabytes while nobody is likely to ask.
 * - Glasses connect or the app comes to the front: load with the backend the settings resolve to (CPU, NPU or GPU,
 *   also a GPU the user picked on a phone below [gpuResidentMinRamGb]), warm up the audio encoder and prime the
 *   system turn.
 * - Keep it: with glasses connected until memory pressure; without glasses for [ResidencyTimeouts] after the last
 *   request. A GPU engine stays resident only from the [gpuResidentMinRamGb] tier or while the app is visible:
 *   below it, without glasses, it goes as soon as the app is not visible (with glasses connected, as on bigger
 *   phones, only memory pressure unloads it).
 * - Memory: Android 14+ only reports [TRIM_UI_HIDDEN] and [TRIM_BACKGROUND] (the RUNNING_* levels are no longer
 *   delivered), so the controller also watches available memory on its [ResidencyEvent.Tick]. Near the system's
 *   low-memory point ([ResidencyInputs.memLow]) the vision encoder and the prompt caches (GPU/NPU spare, CPU clone
 *   root) go; the engine only once the system reports low memory ([ResidencyInputs.memCritical]), and warming waits
 *   for that level too.
 * - Never during a glasses question ([ResidencyTimeouts.QUESTION_GRACE_MS]): no release or unload between the photo
 *   request and the answer, whatever the memory or trim level. A cached (background) process gives the engine back at once:
 *   holding 0.4-2.3 GB there makes it the low-memory killer's first pick, and a killed process also drops the
 *   glasses' Bluetooth link.
 * - LiteRT-LM 0.20 cannot release the vision/audio encoders on their own; the next step after the prompt caches is
 *   the whole engine.
 * - Warming needs [ResidencyInputs.eligible] (questions would use the model). Memory pressure, the cached-process
 *   unload and the idle timeout apply to any loaded model, also one a plugin or the chat loaded while questions go
 *   elsewhere; such a model has no connected-glasses exemption from the idle timeout.
 * - While a plugin holds the model memory exclusively ([ResidencyInputs.exclusiveHold], the oral-lesion bench with its
 *   own Gemma): the regular model is unloaded and never warmed; when the hold ends it is warmed again if the usual
 *   rules allow ([ResidencyEvent.ExclusiveReleased]).
 * - A loaded, idle model whose glasses questions' prompt cache is gone (a plugin or chat turn used the engine) is
 *   primed again on a [ResidencyEvent.Tick] while glasses are connected, at most every [rewarmMinIntervalMs].
 * - Free cloud questions chosen (weak-phone screen or Settings) ([ResidencyInputs.loadDeferred], shared
 *   FreeCloudLoadDeferral, owner 2026-12-08): never warmed or re-primed, and a loaded model has no connected-glasses
 *   exemption (it idles out like a plugin's). Choosing it unloads the model the preparation left loaded
 *   ([ResidencyEvent.LoadDeferred]); the relay's daily limit warms it at once ([ResidencyEvent.FreeCloudLimitReached]).
 *   Every other user has loadDeferred false: unchanged.
 * - While a preparation is requested or running ([ResidencyInputs.preparing], moto g05 2026-12-08 bug A): no warm and
 *   no Tick action; the preparation loads the model itself, runs its speed probe and leaves the model loaded when
 *   [keepsPreparedModel] says so, then [ResidencyEvent.PreparationFinished] primes it.
 */
class ModelResidencyPolicy(
    /** Unload after this long without a request while no glasses are connected. */
    val idleUnloadMs: Long = ResidencyTimeouts.DISCONNECTED_IDLE_UNLOAD_MS,
    /** Unload after this long without a request while glasses are connected; null = never. */
    val idleUnloadConnectedMs: Long? = ResidencyTimeouts.CONNECTED_IDLE_UNLOAD_MS,
    /** RAM tier (RamTier) from which a GPU engine stays resident while the app is not visible (owner: 8 GB). */
    val gpuResidentMinRamGb: Double = GPU_RESIDENT_MIN_RAM_GB,
    /** Hybrid vision: release the GPU vision part this long after its last photo. */
    val visionIdleReleaseMs: Long = ResidencyTimeouts.VISION_IDLE_RELEASE_MS,
    /** A Tick re-primes a lost prompt cache at most this often (a prime that keeps failing is not retried in a loop). */
    val rewarmMinIntervalMs: Long = ResidencyTimeouts.REWARM_MIN_INTERVAL_MS,
    /** A glasses question counts as under way for this long after its last sign ([ResidencyInputs.sinceQuestionMs]). */
    val questionGraceMs: Long = ResidencyTimeouts.QUESTION_GRACE_MS,
) {
    /** A glasses question is under way: its prepared photo part waits, or its last sign is recent. */
    private fun inQuestion(s: ResidencyInputs): Boolean = s.questionPartHeld || s.sinceQuestionMs < questionGraceMs

    fun decide(event: ResidencyEvent, s: ResidencyInputs): ResidencyAction {
        // Another model holds the memory (oral-lesion bench): the regular one goes and stays out.
        if (s.exclusiveHold) return if (s.loaded && !s.busy) ResidencyAction.Unload else ResidencyAction.None
        return when (event) {
            // Warm also primes a loaded model whose prompt cache is empty (after a load by something else, or a
            // release); the load itself is then a no-op.
            ResidencyEvent.GlassesConnected, ResidencyEvent.AppForeground -> warmIfUseful(s)
            ResidencyEvent.ExclusiveReleased -> if (s.glassesConnected || s.appVisible) warmIfUseful(s) else ResidencyAction.None
            ResidencyEvent.GlassesDisconnected, ResidencyEvent.AppBackground -> ResidencyAction.None
            // Today's free cloud questions are used up: load and warm now so the next (local) question is fast.
            ResidencyEvent.FreeCloudLimitReached -> warmIfUseful(s)
            // The preparation left the model loaded for us: prime it unless the preparation already did.
            ResidencyEvent.PreparationFinished -> if (s.glassesConnected || s.appVisible) warmIfUseful(s) else ResidencyAction.None
            // Free cloud chosen (weak-phone screen or Settings): the model the preparation left loaded goes (not mid-question).
            ResidencyEvent.LoadDeferred ->
                if (s.loadDeferred && s.loaded && !s.busy && !inQuestion(s)) ResidencyAction.Unload else ResidencyAction.None
            is ResidencyEvent.TrimMemory -> trim(event.level, s)
            ResidencyEvent.Tick -> tick(s)
        }
    }

    private fun warmIfUseful(s: ResidencyInputs): ResidencyAction =
        if (s.eligible && !s.loadDeferred && !s.preparing && (!s.loaded || !s.decisionHeld) && !s.memCriticalOrLow && !s.busy) ResidencyAction.Warm else ResidencyAction.None

    /**
     * At the end of a preparation that loaded the model itself: keep it loaded instead of unloading it for a warm to
     * load it again (18 s on the moto g05). Same conditions as a warm on glasses connect / app foreground.
     */
    fun keepsPreparedModel(s: ResidencyInputs): Boolean =
        !s.exclusiveHold && (s.glassesConnected || s.appVisible) && s.eligible && !s.loadDeferred && !s.memCriticalOrLow

    /** A GPU engine on a phone below the tier. */
    private fun gpuBelowTier(s: ResidencyInputs): Boolean =
        s.backend == ResidencyBackend.GPU && s.ramTierGb > 0.0 && s.ramTierGb < gpuResidentMinRamGb

    private fun trim(level: Int, s: ResidencyInputs): ResidencyAction {
        if (!s.loaded) return ResidencyAction.None
        // Never in the middle of a glasses question (the caches hold its prepared photo part; an unload loses the answer).
        if (inQuestion(s)) return ResidencyAction.None
        return when {
            // The process went on the LRU list (cached): give everything back unless a request still runs.
            level >= TRIM_BACKGROUND -> if (s.busy) ResidencyAction.ReleaseCaches else ResidencyAction.Unload
            level == TRIM_UI_HIDDEN -> ResidencyAction.None // the idle rules apply
            // Android 13 and older only: the device runs low while this process is not expendable.
            level >= TRIM_RUNNING_CRITICAL -> if (s.glassesConnected || s.busy) ResidencyAction.ReleaseCaches else ResidencyAction.Unload
            level >= TRIM_RUNNING_LOW -> when {
                s.visionReleasable && !s.busy -> ResidencyAction.ReleaseVision
                s.cachesHeld -> ResidencyAction.ReleaseCaches
                else -> ResidencyAction.None
            }
            else -> ResidencyAction.None
        }
    }

    private fun tick(s: ResidencyInputs): ResidencyAction {
        // A running preparation owns the model until it ends (its speed probe runs between generations).
        if (!s.loaded || s.busy || s.preparing || inQuestion(s)) return ResidencyAction.None
        // The GPU vision part of a hybrid engine goes first (~0.7 GB), then the prompt caches; the engine only once the
        // system itself is low on memory ([ResidencyInputs.memCritical]): near that point ([ResidencyInputs.memLow])
        // a GPU engine on a 6 GB phone sits all the time, and unloading there made every question reload it.
        if (s.memLow) return when {
            s.visionReleasable -> ResidencyAction.ReleaseVision
            s.cachesHeld -> ResidencyAction.ReleaseCaches
            s.memCriticalOrLow -> ResidencyAction.Unload
            else -> ResidencyAction.None
        }
        // Not visible, no foreground service and no running work (e.g. the glasses service was refused).
        if (s.processCached) return ResidencyAction.Unload
        if (s.visionReleasable && s.visionIdleMs >= visionIdleReleaseMs) return ResidencyAction.ReleaseVision
        // Connected glasses keep only the model their questions use; a plugin's or the chat's model idles out as usual,
        // and so does one whose questions go to free cloud by the weak-phone choice (loadDeferred).
        if (s.glassesConnected && s.eligible && !s.loadDeferred) {
            val limit = idleUnloadConnectedMs
            if (limit != null && s.idleMs >= limit) return ResidencyAction.Unload
            // A plugin or chat turn took the questions' prompt cache: prime it again while nothing else runs.
            return if (!s.decisionHeld && s.sinceWarmMs >= rewarmMinIntervalMs) ResidencyAction.Warm else ResidencyAction.None
        }
        if (gpuBelowTier(s) && !s.appVisible) return ResidencyAction.Unload
        return if (s.idleMs >= idleUnloadMs) ResidencyAction.Unload else ResidencyAction.None
    }

    companion object {
        // ComponentCallbacks2 values (kept here so the policy has no Android dependency).
        const val TRIM_RUNNING_LOW = 10
        const val TRIM_RUNNING_CRITICAL = 15
        const val TRIM_UI_HIDDEN = 20
        const val TRIM_BACKGROUND = 40

        /** Owner 2026-12-07: GPU residency from the 8 GB tier, the same tier as the GPU default. */
        const val GPU_RESIDENT_MIN_RAM_GB = LocalBackendRamDefault.GPU_DEFAULT_MIN_RAM_GB
    }
}

/** The processor the loaded engine runs on (OTHER: unknown or not loaded). */
enum class ResidencyBackend { CPU, GPU, NPU, OTHER }

/** What the controller sees when it decides. */
data class ResidencyInputs(
    /** Local provider, a selected local model, no remote OpenAI server: the questions would use the model. */
    val eligible: Boolean,
    val loaded: Boolean,
    /** The spare (GPU/NPU), clone root (CPU) or a prepared photo part is held (what [ResidencyAction.ReleaseCaches] frees). */
    val cachesHeld: Boolean,
    val glassesConnected: Boolean,
    /**
     * No activity visible, no foreground service and no running work (importance cached): the low-memory killer's
     * first pick. False while a foreground service (the glasses service, a question, Live) protects the process.
     */
    val processCached: Boolean,
    /** A generation or load is running. */
    val busy: Boolean,
    /** Since the last request or load. */
    val idleMs: Long,
    /** ActivityManager.MemoryInfo.lowMemory, or available memory below the controller's margin. */
    val memLow: Boolean,
    /** An activity of the app is visible. */
    val appVisible: Boolean = false,
    /** The loaded engine's processor. */
    val backend: ResidencyBackend = ResidencyBackend.OTHER,
    /** Advertised RAM tier (RamTier), 0 when unknown. */
    val ramTierGb: Double = 0.0,
    /** Hybrid vision: the engine holds a vision encoder it can release on its own. */
    val visionReleasable: Boolean = false,
    /** Since that vision encoder last encoded a photo. */
    val visionIdleMs: Long = 0L,
    /**
     * The glasses questions' primed system turn is held (the current decision key, not another turn's cache); null:
     * same as [cachesHeld].
     */
    val decisionCacheHeld: Boolean? = null,
    /** A plugin holds the model memory exclusively (the oral-lesion bench's own Gemma is open). */
    val exclusiveHold: Boolean = false,
    /** Since the controller last warmed (loaded or primed) the model. */
    val sinceWarmMs: Long = Long.MAX_VALUE,
    /** Since the last sign of a glasses question (photo signal, photo prefill, question request start or end). */
    val sinceQuestionMs: Long = Long.MAX_VALUE,
    /** A photo question's prepared first part waits for its question. */
    val questionPartHeld: Boolean = false,
    /**
     * The system reports low memory (ActivityManager.MemoryInfo.lowMemory: available memory under the low-memory
     * killer's threshold for cached apps); [memLow] is that threshold plus the controller's margin. Null: same as
     * [memLow].
     */
    val memCritical: Boolean? = null,
    /**
     * Free cloud questions chosen (weak-phone screen or Settings) and today's not used up (shared FreeCloudLoadDeferral):
     * the questions' loads wait. False for everyone else.
     */
    val loadDeferred: Boolean = false,
    /** A preparation ("Optimizing ... for this phone", with its speed probe) is requested or running. */
    val preparing: Boolean = false,
) {
    /** [memCritical], or [memLow] where the caller does not tell them apart. */
    val memCriticalOrLow: Boolean get() = memCritical ?: memLow

    /** [decisionCacheHeld], or [cachesHeld] where the caller does not tell them apart. */
    val decisionHeld: Boolean get() = decisionCacheHeld ?: cachesHeld
}

sealed interface ResidencyEvent {
    data object GlassesConnected : ResidencyEvent
    data object GlassesDisconnected : ResidencyEvent
    data object AppForeground : ResidencyEvent
    data object AppBackground : ResidencyEvent
    data class TrimMemory(val level: Int) : ResidencyEvent
    /** A plugin's exclusive hold on the model memory ended (the oral-lesion bench closed). */
    data object ExclusiveReleased : ResidencyEvent
    /** Periodic check while a model is loaded (idle timeout, available memory). */
    data object Tick : ResidencyEvent
    /** The relay said today's free cloud questions are used up while the load was deferred (FreeCloudRoute.onDailyLimit). */
    data object FreeCloudLimitReached : ResidencyEvent
    /** Free cloud questions were chosen (weak-phone screen or Settings) (WeakPhoneNotice.setChoice). */
    data object LoadDeferred : ResidencyEvent
    /** A preparation ended and left the model loaded for residency (PreparationPlan.unloadAfter). */
    data object PreparationFinished : ResidencyEvent
}

sealed interface ResidencyAction {
    data object None : ResidencyAction
    /** Load the selected model, warm it up and prime the spoken system turn. */
    data object Warm : ResidencyAction
    /** Close the primed spare / clone root and any prepared photo part; keep the engine. */
    data object ReleaseCaches : ResidencyAction
    /** Hybrid vision: release only the GPU vision encoder; keep the CPU text model. */
    data object ReleaseVision : ResidencyAction
    data object Unload : ResidencyAction
}
