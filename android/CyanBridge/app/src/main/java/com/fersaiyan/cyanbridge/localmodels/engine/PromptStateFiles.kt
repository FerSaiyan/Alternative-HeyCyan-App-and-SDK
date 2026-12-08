package com.fersaiyan.cyanbridge.localmodels.engine

import android.content.Context
import com.fersaiyan.cyanbridge.BuildConfig
import com.fersaiyan.cyanbridge.shared.prefs.get
import com.fersaiyan.cyanbridge.shared.prefs.set
import java.io.File

/**
 * The primed spoken system turn saved to disk (patched LiteRT-LM patch D, CPU engines only): the prime after a load
 * (residency warm-up, prime after load, SpokenSystemTurnPrimer re-primes, the preparation step) restores it in
 * milliseconds instead of prefilling the system turn again (Fold6 CPU: 19 ms vs 1520 ms for ~330 tokens).
 *
 * Files sit in LiteRtCacheFiles.dir as `<model file>_<key hash>_<max tokens>.prompt_state` (so model deletion, "Clear
 * local data" and the obsolete-cache cleanup cover them). The key is the model file and size, the backend, the runtime
 * build and the system turn with its sampler (the engine's root key); the runtime checks its own fingerprint too and
 * refuses a mismatch. Saving a new one keeps the model's few most recently used others ([deleteOthers]). Only the
 * glasses questions' system turn is saved (GenerationConfig.cacheSystemTurn).
 */
object PromptStateFiles {
    const val SUFFIX = ".prompt_state"

    /** Instrumentation: false turns restoring and saving off (null: on wherever the runtime supports it). */
    @Volatile var override: Boolean? = null

    fun enabled(backendIsCpu: Boolean): Boolean = LiteRtLmPatches.STATE_PERSISTENCE && backendIsCpu && override != false

    /** GPU engines: only where restoring beat prefilling on this phone ([gpuRestoreFaster]); NPU: unsupported. */
    fun gpuAllowed(): Boolean = LiteRtLmPatches.STATE_PERSISTENCE && override != false

    /** The GPU decision holds for this app build, runtime, model file and context size; anything else re-decides. */
    fun gpuDecisionKey(modelPath: String, maxNumTokens: Int): String {
        val model = File(modelPath)
        return "${BuildConfig.VERSION_CODE}|${BuildConfig.LITERT_LM_VERSION}${if (BuildConfig.LITERT_LM_LOCAL_AAR) "+patched" else ""}|${model.name}|${model.length()}|$maxNumTokens"
    }

    /**
     * Whether restoring the saved GPU system turn was faster than prefilling it on this phone (measured once at the
     * first prime after [key] changed): Fold6 0.64-0.74 s restore vs 0.26 s prefill (no), A35 0.88 vs 1.51 s (yes).
     */
    fun gpuRestoreFaster(context: Context, key: String): Boolean? =
        com.fersaiyan.cyanbridge.shared.prefs.AgentPrefs.LocalModelRegistry.gpuStateRestore[context]
            ?.takeIf { it.substringBeforeLast('|') == key }?.substringAfterLast('|')?.toBooleanStrictOrNull()

    fun recordGpuDecision(context: Context, key: String, faster: Boolean) {
        com.fersaiyan.cyanbridge.shared.prefs.AgentPrefs.LocalModelRegistry.gpuStateRestore[context] = "$key|$faster"
    }

    /** Positive decimal hash, so the name stays a LiteRtCacheFiles cache name (`<model>_<digits>_<digits>...`). */
    internal fun keyHash(modelFile: File, backend: String, runtime: String, rootKey: String): Long {
        val text = listOf(modelFile.name, modelFile.length(), backend, runtime, rootKey).joinToString("\u0001")
        var h = 1125899906842597L
        for (c in text) h = 31 * h + c.code
        return h and Long.MAX_VALUE
    }

    fun file(context: Context, modelPath: String, rootKey: String, maxNumTokens: Int, backend: String = "CPU"): File {
        val model = File(modelPath)
        val runtime = BuildConfig.LITERT_LM_VERSION + if (BuildConfig.LITERT_LM_LOCAL_AAR) "+patched" else ""
        return File(LiteRtCacheFiles.dir(context), "${model.name}_${keyHash(model, backend, runtime, rootKey)}_$maxNumTokens$SUFFIX")
    }

    /** Saved states kept per model file: the questions' system turn with and without [phone], on CPU and GPU. */
    const val KEEP_PER_MODEL = 4

    /**
     * Keeps [keep] and the model's [KEEP_PER_MODEL] - 1 most recently used other saved states (a small LRU: the
     * system turn with or without [phone], the other backend), deleting the older ones.
     */
    fun deleteOthers(keep: File, modelFileName: String, keepCount: Int = KEEP_PER_MODEL) {
        keep.setLastModified(System.currentTimeMillis())
        keep.parentFile?.listFiles().orEmpty()
            .filter { it != keep && it.name.startsWith("${modelFileName}_") && it.name.endsWith(SUFFIX) }
            .sortedByDescending { it.lastModified() }
            .drop((keepCount - 1).coerceAtLeast(0))
            .forEach { it.delete() }
    }

    /** A saved state was restored: it is the most recently used one. */
    fun touch(file: File) {
        file.setLastModified(System.currentTimeMillis())
    }
}
