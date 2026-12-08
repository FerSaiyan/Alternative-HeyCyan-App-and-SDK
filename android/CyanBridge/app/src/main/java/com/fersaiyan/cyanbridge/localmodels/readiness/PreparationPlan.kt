package com.fersaiyan.cyanbridge.localmodels.readiness

/**
 * The preparation step's decisions, without Android types (moto g05 release check 2026-12-08, bug A): the speed probe
 * (PhoneSpeed) runs once per [PreparationFingerprint] whatever loaded the model.
 *
 * - Only the preparation records the fingerprint. A load by residency, a question, the chat or a plugin writes the same
 *   caches but skips the steps after the load (audio warm-up, the primed system turn saved to disk, the speed probe and
 *   with it the weak-phone screen), so it no longer counts as a preparation.
 * - The selected model already loaded with the questions' inputs (a residency warm won the race at app open, a
 *   question loaded it at the press) is not a reason to defer: the preparation runs its remaining steps on it
 *   ([Start.ON_LOADED_MODEL]) and leaves it loaded. Only another model being loaded defers it, as before.
 * - Model residency does not warm while a preparation is requested or running ([PreparationActivity]); the
 *   preparation leaves the model loaded when residency would keep it ([unloadAfter]) and residency then primes it.
 */
object PreparationPlan {
    enum class Start {
        /** Nothing loaded: load with the questions' inputs, then the remaining steps. */
        LOAD,
        /** This model is loaded already: no load of our own; the remaining steps on it; it stays loaded. */
        ON_LOADED_MODEL,
        /** Another model is loaded (two never sit in memory together): runs later (app open, model unload). */
        DEFER,
    }

    fun start(loadedModelPath: String?, modelPath: String): Start = when (loadedModelPath) {
        null -> Start.LOAD
        modelPath -> Start.ON_LOADED_MODEL
        else -> Start.DEFER
    }

    /**
     * Whether the background preparation (app open, model unload) starts now: nothing else downloading or preparing, no
     * free cloud load deferral, not another model loaded, the fingerprint asks for it ([PreparationFingerprint.needsPreparation])
     * and this process has not tried this fingerprint yet.
     */
    fun startsInBackground(
        serviceIdle: Boolean,
        loadDeferred: Boolean,
        loadedModelPath: String?,
        modelPath: String,
        stored: String?,
        current: PreparationFingerprint,
        cachesPresent: Boolean,
        alreadyAttempted: Boolean,
    ): Boolean = serviceIdle &&
        !loadDeferred &&
        start(loadedModelPath, modelPath) != Start.DEFER &&
        PreparationFingerprint.needsPreparation(stored, current, cachesPresent) &&
        !alreadyAttempted

    /**
     * Whether the preparation unloads [modelPath] at its end: only a model it loaded itself ([Start.LOAD]), nobody
     * else asked for one meanwhile ([onlyOurs]), still loaded and idle, and model residency would not keep it
     * ([residencyKeeps]: glasses connected or the app in front, "Keep AI ready" on, questions use it). Unloading
     * there only made residency load it again (18 s on the moto g05).
     */
    fun unloadAfter(
        start: Start,
        onlyOurs: Boolean,
        loadedModelPath: String?,
        modelPath: String,
        requestRunning: Boolean,
        residencyKeeps: Boolean,
    ): Boolean = start == Start.LOAD && onlyOurs && loadedModelPath == modelPath && !requestRunning && !residencyKeeps
}

/**
 * A preparation is requested (the service was asked to start one) or running: model residency does not warm
 * meanwhile ([com.fersaiyan.cyanbridge.localmodels.residency.ResidencyInputs.preparing]). A request the service never
 * picked up stops counting after [REQUEST_TIMEOUT_MS], so a lost start can't block residency for good.
 */
class PreparationActivity(private val clock: () -> Long) {
    private val lock = Any()
    private var requestedAtMs = 0L
    private var running = 0

    fun requested() = synchronized(lock) { requestedAtMs = clock() }

    /** The service did not start it (busy, model gone, start refused). */
    fun declined() = synchronized(lock) { requestedAtMs = 0L }

    fun started() = synchronized(lock) {
        running++
        requestedAtMs = 0L
    }

    fun finished() = synchronized(lock) { running = (running - 1).coerceAtLeast(0) }

    val pending: Boolean
        get() = synchronized(lock) {
            running > 0 || (requestedAtMs != 0L && clock() - requestedAtMs < REQUEST_TIMEOUT_MS)
        }

    companion object {
        const val REQUEST_TIMEOUT_MS = 60_000L
    }
}
