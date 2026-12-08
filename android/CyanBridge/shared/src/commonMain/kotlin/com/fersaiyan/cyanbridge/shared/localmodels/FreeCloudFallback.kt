package com.fersaiyan.cyanbridge.shared.localmodels

/**
 * Owner decision 2026-12-07 (2.6.1), replacing the 2026-12-06 "open free Gemini Live" fallback: without a usable local
 * model, glasses voice and camera questions of a user without a paid plan go to the CyanBridge cloud (cheap router) on
 * the relay's free daily allowance (10 questions per UTC day, owner 2026-12-08; follow-ups in the same
 * conversation are not counted, shared/ai/FreeCloudFollowup), and the app offers to download a model or start the
 * trial. Gemini Live stays the Live mode, started when asked for.
 *
 * Covers no model chosen, a first download still running or being checked, a failed download, and phones that can't
 * run a local model ([LocalModelReadiness.Unsupported]). A downloaded model's first preparation (usually short) still
 * waits; an installed model is [LocalModelReadiness.Ready].
 */
object FreeCloudFallback {
    const val DAILY_FREE_QUESTIONS = 10

    const val GEMMA_E2B_ID = "gemma4-e2b-it-litert"
    const val QWEN_08B_ID = "qwen3.5-0.8b-litert"

    /**
     * The model the free cloud offer (and any other "download a model" offer on a phone) proposes: Gemma 4 E2B whenever
     * this phone can run it, from the 4 GB tier (owner 2026-12-08); Qwen 0.8B only when Gemma can't (owner: it is slower
     * and less accurate on most phones); none when neither can, so only the trial is left.
     */
    fun offeredModelIds(canRun: (String) -> Boolean): List<String> = when {
        canRun(GEMMA_E2B_ID) -> listOf(GEMMA_E2B_ID)
        canRun(QWEN_08B_ID) -> listOf(QWEN_08B_ID)
        else -> emptyList()
    }

    /**
     * Glasses voice and camera questions use free cloud: no usable local model ([applies]), or a weak phone whose user
     * chose free cloud questions on the weak-phone screen ([weakPhoneChoice] CLOUD, owner 2026-12-08) while today's free
     * questions last. Once the relay says they are used up ([limitReachedToday]) the installed model answers until the
     * next UTC day. Without a usable model the questions stay on free cloud (the relay then brings the offer).
     */
    fun routes(readiness: LocalModelReadiness?, weakPhoneChoice: WeakPhoneChoice?, limitReachedToday: Boolean): Boolean =
        applies(readiness) ||
            (weakPhoneChoice == WeakPhoneChoice.CLOUD && !limitReachedToday &&
                (readiness == LocalModelReadiness.Ready || readiness == LocalModelReadiness.Preparing))

    /**
     * After the relay's daily limit: answer with the installed model instead of offering downloads (a weak phone that
     * chose free cloud questions and has a model).
     */
    fun answersLocallyAfterLimit(readiness: LocalModelReadiness?, weakPhoneChoice: WeakPhoneChoice?): Boolean =
        weakPhoneChoice == WeakPhoneChoice.CLOUD && !applies(readiness) && readiness != null

    /**
     * The free cloud offer (download a model, or the trial) appears only without a usable local model ([applies]).
     * A weak phone whose user chose free cloud questions and has Gemma installed never sees it, not with its first
     * free question of the day nor at the daily limit (moto g05 release check 2026-12-08, bug C).
     */
    fun showsOffer(readiness: LocalModelReadiness?): Boolean = applies(readiness)

    fun applies(readiness: LocalModelReadiness?): Boolean = when (readiness) {
        LocalModelReadiness.NotSelected,
        LocalModelReadiness.Verifying,
        is LocalModelReadiness.Downloading,
        is LocalModelReadiness.Failed,
        LocalModelReadiness.Unsupported,
        -> true
        LocalModelReadiness.Preparing,
        LocalModelReadiness.Ready,
        null,
        -> false
    }
}
