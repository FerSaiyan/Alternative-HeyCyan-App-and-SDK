package com.fersaiyan.cyanbridge.localmodels.readiness

/**
 * Everything that decides which caches a LiteRT-LM load of a model reads and writes (GPU programs and weights,
 * XNNPACK, the MTP drafter's): the preparation step ("Optimizing <model> for this phone...") writes them with the
 * same inputs questions load with, and is redone in the background when one of them changes (owner 2026-12-07: the
 * slow first load, e.g. 38 s for the Adreno weight cache, happens there, never at a question).
 */
data class PreparationFingerprint(
    val appVersion: Long,
    /** LiteRT-LM line plus "patched" for the CyanBridge-patched runtime. */
    val runtime: String,
    /** The backend the load uses (after the GPU-answer fallback). */
    val backend: String,
    /** The per-model MTP mode and what AUTO means on the GPU. */
    val mtp: String,
    val adrenoWeightCache: Boolean,
    val hybridVision: Boolean,
) {
    fun encode(): String = "v$appVersion|$runtime|$backend|mtp=$mtp|awc=$adrenoWeightCache|hv=$hybridVision"

    companion object {
        /** A failed preparation is stored with this prefix: not retried until something in it changes. */
        const val FAILED_PREFIX = "failed:"

        /** Whether a stored value (null: never prepared, or deferred) asks for a background preparation now. */
        fun needsPreparation(stored: String?, current: PreparationFingerprint, cachesPresent: Boolean): Boolean = when {
            stored == null -> true
            stored == FAILED_PREFIX + current.encode() -> false
            stored != current.encode() -> true
            else -> !cachesPresent
        }
    }
}
