package com.fersaiyan.cyanbridge.localmodels.engine

import android.content.Context
import android.os.Looper
import android.util.Log
import com.fersaiyan.cyanbridge.localmodels.settings.LocalModelRuntime
import com.fersaiyan.cyanbridge.localmodels.settings.LocalModelSettingsRepository
import com.fersaiyan.cyanbridge.localmodels.storage.InstalledLocalModel
import com.fersaiyan.cyanbridge.shared.prefs.AgentPrefs.LocalModelRegistry
import com.fersaiyan.cyanbridge.shared.prefs.get
import com.fersaiyan.cyanbridge.shared.prefs.set
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * [LiteRtModelProbe.mediaSupport] per model file, keyed by (path, size, mtime), in memory and in a small preference.
 * Opening the bundle (ModelInfo.from) takes seconds on a busy phone, so it never runs on the main thread (2.6.0 ANRs:
 * the AI button and the wake word routed a question through it). The cache is filled on IO when a model is
 * downloaded, imported, selected, prepared or loaded, and at app open; a main-thread reader that misses gets null and
 * starts the fill. Question routing does not read it for catalog models (their audio input is in the catalog).
 */
internal object LiteRtMediaSupportCache {
    private const val TAG = "LiteRtMediaSupport"

    /** A probe result for one file version; [support] null = the runtime could not tell (callers count it as capable). */
    data class Probed(val size: Long, val mtime: Long, val support: LiteRtMediaSupport?)

    private val memory = ConcurrentHashMap<String, Probed>()
    private val filling = ConcurrentHashMap.newKeySet<String>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    internal var probe: (String) -> LiteRtMediaSupport? = { LiteRtModelProbe.mediaSupport(it) }
    internal var isMainThread: () -> Boolean = { Looper.getMainLooper().isCurrentThread }

    /**
     * The cached result for [path], or null when it is not known yet. Off the main thread a miss probes (and caches);
     * on the main thread it only starts the fill on IO.
     */
    fun lookup(context: Context, path: String): Probed? {
        cached(context, path)?.let { return it }
        if (isMainThread()) {
            prefetch(context, path)
            return null
        }
        return fill(context, path)
    }

    /** The media support of [path] as the probe reports it; null when unknown (also a main-thread miss). */
    fun mediaSupport(context: Context, path: String): LiteRtMediaSupport? = lookup(context, path)?.support

    /**
     * Whether an imported package (no catalog entry, LocalModelAudioInput) hears audio, from the cache only: never
     * probes, on any thread. Null when not probed yet; the probe then starts on IO (import and selection start it too).
     * A probe that could not tell counts as hearing it, as the engine does.
     */
    fun cachedHearsAudio(context: Context, path: String): Boolean? {
        val probed = cached(context, path)
        if (probed == null) {
            prefetch(context, path)
            return null
        }
        return probed.support?.audio != false
    }

    /** Fills the cache for [path] on IO (download, selection, app open); no-op when it is cached already. */
    fun prefetch(context: Context, path: String) {
        val appContext = context.applicationContext ?: context
        if (!filling.add(path)) return
        scope.launch {
            try {
                if (cached(appContext, path) == null) fill(appContext, path)
            } finally {
                filling.remove(path)
            }
        }
    }

    /** [prefetch] for an installed LiteRT model (other runtimes have no media probe). */
    fun prefetch(context: Context, model: InstalledLocalModel) {
        val runtime = runCatching { LocalModelSettingsRepository.getForModel(context, model.id).modelRuntime }.getOrNull()
        if (runtime == LocalModelRuntime.LITERT) prefetch(context, model.absolutePath)
    }

    private fun cached(context: Context, path: String): Probed? {
        val file = File(path)
        val size = file.length()
        val mtime = file.lastModified()
        memory[path]?.takeIf { it.size == size && it.mtime == mtime }?.let { return it }
        val stored = runCatching { decode(LocalModelRegistry.mediaSupport[path][context]) }.getOrNull()
            ?.takeIf { it.size == size && it.mtime == mtime }
            ?: return null
        memory[path] = stored
        return stored
    }

    private fun fill(context: Context, path: String): Probed {
        val file = File(path)
        val size = file.length()
        val mtime = file.lastModified()
        val result = runCatching { probe(path) }
        val probed = Probed(size, mtime, result.getOrNull())
        memory[path] = probed
        // A failed probe stays in memory only (counted as capable, as before); the next process tries again.
        if (result.isSuccess && probed.support != null) {
            runCatching { LocalModelRegistry.mediaSupport[path][context] = encode(probed) }
        } else {
            result.exceptionOrNull()?.let { Log.w(TAG, "Media probe failed for ${file.name}: ${it.message}") }
        }
        return probed
    }

    internal fun encode(p: Probed): String = "${p.size}|${p.mtime}|${p.support?.audio}|${p.support?.vision}"

    internal fun decode(value: String?): Probed? {
        val parts = value?.split('|')?.takeIf { it.size == 4 } ?: return null
        return Probed(
            size = parts[0].toLongOrNull() ?: return null,
            mtime = parts[1].toLongOrNull() ?: return null,
            support = LiteRtMediaSupport(audio = parts[2].toBooleanStrictOrNull() ?: return null, vision = parts[3].toBooleanStrictOrNull() ?: return null),
        )
    }

    internal fun clearForTest() {
        memory.clear()
        filling.clear()
    }
}
