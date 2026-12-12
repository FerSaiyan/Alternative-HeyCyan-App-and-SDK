package com.fersaiyan.cyanbridge.localmodels.readiness

/**
 * What a process death during "Optimizing <model> for this phone" means, without Android types (2.6.0 ANRs: the GPU
 * compile starved slow phones until Android killed the app). Only abnormal deaths count (ANR, crash, low memory,
 * excessive resource use; any death before Android 11, which keeps no exit reasons); a swipe, a force stop or an
 * ordinary kill does not. After [DEATHS_BEFORE_FALLBACK] for the same fingerprint a GPU model moves to the CPU (quick to
 * prepare; the user can try the GPU again from its settings). Any other backend records the preparation as failed, as an
 * ordinary failure does.
 */
object InterruptedPreparation {
    const val DEATHS_BEFORE_FALLBACK = 2

    /** The preparation in progress: written before the load, removed when it ends. */
    data class Marker(val pid: Int, val backend: String, val fingerprint: String) {
        fun encode(): String = "$pid|$backend|$fingerprint"

        companion object {
            fun decode(value: String?): Marker? {
                val parts = value?.split('|', limit = 3)?.takeIf { it.size == 3 } ?: return null
                return Marker(parts[0].toIntOrNull() ?: return null, parts[1], parts[2])
            }
        }
    }

    enum class Outcome {
        /** Not abnormal (or this process's own marker): nothing changes. */
        IGNORED,
        /** One more abnormal death; the preparation runs again as before. */
        COUNTED,
        /** The second one on the GPU: the model moves to the CPU. */
        CPU_FALLBACK,
        /** The second one on another backend: recorded as a failed preparation. */
        FAILED,
    }

    /** [Outcome] and the death count to store afterwards (null: none). */
    data class Decision(val outcome: Outcome, val deaths: String?)

    /**
     * [marker] was still set at start-up; [abnormal] says how its process ended. [storedDeaths] is the earlier count
     * ("<count>|<fingerprint>"; another fingerprint starts over).
     */
    fun afterDeath(marker: Marker, abnormal: Boolean, storedDeaths: String?): Decision {
        val previous = storedDeaths?.split('|', limit = 2)
            ?.takeIf { it.size == 2 && it[1] == marker.fingerprint }
            ?.first()?.toIntOrNull() ?: 0
        if (!abnormal) return Decision(Outcome.IGNORED, storedDeaths)
        val count = previous + 1
        if (count < DEATHS_BEFORE_FALLBACK) return Decision(Outcome.COUNTED, "$count|${marker.fingerprint}")
        return Decision(if (marker.backend == GPU) Outcome.CPU_FALLBACK else Outcome.FAILED, deaths = null)
    }

    /** android.app.ApplicationExitInfo reasons that count: ANR, CRASH, CRASH_NATIVE, LOW_MEMORY, EXCESSIVE_RESOURCE_USAGE. */
    private val ABNORMAL_REASONS = setOf(6, 4, 5, 3, 9)

    /** [reason] is the process's ApplicationExitInfo reason (null: none recorded); below API 30 every death counts. */
    fun abnormal(sdkInt: Int, reason: Int?): Boolean = sdkInt < 30 || reason in ABNORMAL_REASONS

    private const val GPU = "GPU"
}
