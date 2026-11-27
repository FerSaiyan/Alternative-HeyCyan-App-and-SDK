package com.fersaiyan.cyanbridge.localmodels.engine

import android.content.Context
import com.fersaiyan.cyanbridge.llama.BuildConfig as LlamaBuildConfig
import com.fersaiyan.cyanbridge.shared.prefs.AgentPrefs
import com.fersaiyan.cyanbridge.shared.prefs.edit
import com.fersaiyan.cyanbridge.shared.prefs.get

/**
 * llama.cpp's Vulkan GPU path is experimental, and a faulty GPU driver kills the whole process natively, where no
 * try/catch can see it. Each risky step (the first GPU load and the first GPU reply in a process) is wrapped in
 * [attempt]: a marker is written first and cleared once the step returns. A marker still present at the next
 * check means the GPU took the app down, so llama.cpp stays on the CPU on this phone for this app version.
 *
 * The GPU is opt-in: older versions stored GPU for GGUF models but ran them on the CPU, so a stored GPU setting
 * alone doesn't turn Vulkan on. Saving Local Models settings with GPU selected ([optIn]) does, and after a crash
 * it allows one more try.
 */
object LlamaGpuGuard {
    private val prefs = AgentPrefs.LlamaGpu

    /** Markers written in this process; any other marker is from a process that died mid-step. */
    @Volatile private var ownMarker = false

    /** The arm64 build packs the Vulkan backend module (it was built with a Vulkan SDK). */
    val packaged: Boolean get() = LlamaBuildConfig.LLAMA_VULKAN

    /** The GPU crashed the app during a guarded step on this app version. */
    fun blocked(context: Context): Boolean {
        val version = versionCode(context)
        if (!ownMarker && prefs.inFlightVersion[context] == version) {
            // commit(): the verdict must survive even if this process dies next.
            prefs.edit(context, commit = true) {
                prefs.inFlightVersion.write(this, -1L)
                prefs.crashedVersion.write(this, version)
            }
        }
        return prefs.crashedVersion[context] == version
    }

    fun optedIn(context: Context): Boolean = prefs.optedIn[context]

    fun usable(context: Context): Boolean = packaged && optedIn(context) && !blocked(context)

    fun <T> attempt(context: Context, step: () -> T): T {
        // commit(), not apply(): the marker must be on disk before the driver can crash the process.
        val version = versionCode(context)
        prefs.edit(context, commit = true) { prefs.inFlightVersion.write(this, version) }
        ownMarker = true
        try {
            return step()
        } finally {
            // A Kotlin exception is a handled failure (the caller falls back), not a crash.
            prefs.edit(context, commit = true) { prefs.inFlightVersion.write(this, -1L) }
            ownMarker = false
        }
    }

    /** The user saved GPU for a GGUF model: use Vulkan, and forget an earlier crash (one more try). */
    fun optIn(context: Context) {
        prefs.edit(context, commit = true) {
            prefs.inFlightVersion.write(this, -1L)
            prefs.crashedVersion.write(this, -1L)
            prefs.optedIn.write(this, true)
        }
    }

    fun describe(context: Context): String = when {
        !packaged -> "not in this build"
        blocked(context) -> "blocked (GPU crashed earlier)"
        !optedIn(context) -> "available, not chosen"
        else -> "on"
    }

    @Suppress("DEPRECATION") // the flags overload is API 33+; minSdk is 28
    private fun versionCode(context: Context): Long =
        runCatching { context.packageManager.getPackageInfo(context.packageName, 0).longVersionCode }.getOrDefault(0L)
}
