package com.fersaiyan.cyanbridge.localmodels.engine

import android.content.Context
import android.os.SystemClock
import android.util.Log
import com.fersaiyan.cyanbridge.localmodels.session.LocalChatSessionManager
import com.fersaiyan.cyanbridge.shared.prefs.AssistantPrefs.QuestionRouting
import com.fersaiyan.cyanbridge.shared.prefs.get
import com.fersaiyan.cyanbridge.shared.prefs.isSet
import com.fersaiyan.cyanbridge.localmodels.settings.LocalBackendDefaults
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.util.Collections

/**
 * Hybrid vision (owner design 2026-12-07; question_routing/hybrid_vision, default by RAM tier, see [defaultHybrid]): where the text model runs on
 * the CPU (below the 8 GB tier, or by choice), photos are encoded on the GPU (1.3-2.0 s cached init, ~0.7 GB) instead
 * of the CPU vision encoder (15-25 s per photo on mid-range phones). The text model, which makes the route decision,
 * stays on the CPU.
 *
 * The GPU vision part should load only when a photo is coming ([photoLikely]): the decision stream wrote `[camera]`
 * (SpokenQuestionFlow), the AI photo button was pressed (ImageQuestionCapture), or, with [Preload.AT_QUESTION_START],
 * at the start of every question. After a photo question it stays for ResidencyTimeouts.VISION_IDLE_RELEASE_MS, then
 * only the vision part is released (ModelResidencyPolicy: also first under memory pressure); the CPU text model stays.
 *
 * LiteRT-LM 0.20 initializes the vision encoder with the engine, so on the stock runtime the hybrid engine holds GPU
 * vision from the load on and [photoLikely] / the release do nothing (LiteRtLocalInferenceEngine.lazyVisionSupported).
 * The patched runtime (lazy vision, patch B) skips it in text/audio conversations on every engine; [photoLikely]
 * then loads it ahead of the photo for GPU, NPU and hybrid engines alike.
 */
object LocalVision {
    private const val TAG = "LocalVision"

    /** Why a photo is likely now ([photoLikely]). */
    const val QUESTION_START = "question_start"
    const val CAMERA_ROUTE = "camera_route"
    const val PHOTO_BUTTON = "photo_button"
    const val PHOTO_QUESTION = "photo_question"

    enum class Preload {
        /** `[camera]` in the decision, the AI photo button, a question that comes with its photo. */
        ON_PHOTO_SIGNAL,
        /** Also at the start of every question (voice ones too). */
        AT_QUESTION_START,
    }

    /** Instrumentation: forces the flag (null: the pref, else the RAM-tier default decides). */
    @Volatile var override: Boolean? = null
    /** Instrumentation: forces the preload mode (null: [defaultPreload] for this phone's RAM tier). */
    @Volatile var preload: Preload? = null

    /** Instrumentation: every signal (reason, elapsedRealtime). */
    val signals: MutableList<Pair<String, Long>> = Collections.synchronizedList(mutableListOf())

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    fun hybridEnabled(context: Context): Boolean =
        override ?: QuestionRouting.hybridVision.takeIf { it.isSet(context) }?.get(context) ?: defaultHybrid(tierGb(context))

    /**
     * Owner defaults 2026-12-07: hybrid on the 6 GB tier, where the text model runs on the CPU by default (A35 photo
     * question 19.5 -> 15 s; the engine falls back to the CPU encoder when the GPU one cannot start). Off from 8 GB
     * (text and vision on the GPU there) and on 4 GB: one 4 GB phone measured (moto g05: 98 -> 74 s, still unusable),
     * the full model on the GPU was killed or failed on 5/5 4 GB phones, so the GPU memory is not risked there.
     */
    fun defaultHybrid(tierGb: Double): Boolean = tierGb >= 6.0 && tierGb < LocalBackendDefaults.GPU_DEFAULT_MIN_RAM_GB

    /** Vision preload at the start of every question from the 6 GB tier; on 4 GB only on [camera] / the photo button. */
    fun defaultPreload(tierGb: Double): Preload = if (tierGb >= 6.0) Preload.AT_QUESTION_START else Preload.ON_PHOTO_SIGNAL

    fun preloadMode(context: Context): Preload = preload ?: defaultPreload(tierGb(context))

    /** Gemma 4 E2B's vision signatures (visual tokens per photo); 280 is the model's default. */
    val VISUAL_TOKEN_BUDGETS = listOf(70, 140, 280)

    /** Instrumentation only: forces the budget (0: the model's default); null: [defaultVisualTokenBudget]. */
    @Volatile var budgetOverride: Int? = null

    /**
     * Visual tokens per photo for local photo turns, or null for the model's default (280). The photo's cost scales
     * with it: the vision encoder (Mali GPU on the A35: 4.9 s at 280, 2.2 s at 140, 1.0 s at 70) and the text model's
     * prefill of the image tokens (A35 CPU: 2.6 / 1.7 / 0.85 s). Device Run 2026-12-07, PhotoProfileTest; the same
     * answers on three public photo/question pairs (socks, sign, plant) at every budget.
     */
    fun visualTokenBudget(context: Context): Int? {
        val chosen = budgetOverride ?: return defaultVisualTokenBudget(tierGb(context))
        return chosen.takeIf { it in VISUAL_TOKEN_BUDGETS && it != VISUAL_TOKEN_BUDGETS.last() }
    }

    /**
     * Always the model's full 280 visual tokens (null), on every RAM tier (owner decision 2026-12-07). Fewer tokens
     * were faster on 4-6 GB phones but made the model invent sign text on a photo without a sign (140: 7/10 runs,
     * 70: 2/10, 280: 0/34), which is not acceptable for blind users. No user-facing setting.
     */
    @Suppress("UNUSED_PARAMETER")
    fun defaultVisualTokenBudget(tierGb: Double): Int? = null

    private fun tierGb(context: Context): Double =
        runCatching { com.fersaiyan.cyanbridge.localmodels.device.DeviceCapabilityService.ramTierGb(context) }.getOrDefault(0.0)

    /** A photo is likely to reach the model soon ([reason]: one of the constants above). */
    fun photoLikely(context: Context, reason: String) {
        signals += reason to SystemClock.elapsedRealtime()
        // Every reason is a glasses question under way: model residency keeps the engine until its answer.
        LocalChatSessionManager.noteQuestionActivity()
        // Stock runtime: the vision encoder loads with the engine, nothing to do. Patched: any engine (hybrid, GPU,
        // NPU) skips it in text/audio conversations, so it is loaded here before the photo arrives.
        if (!LiteRtLmPatches.LAZY_VISION) return
        if (reason == QUESTION_START && preloadMode(context) != Preload.AT_QUESTION_START) return
        scope.launch {
            val t = SystemClock.elapsedRealtime()
            runCatching { LocalChatSessionManager.ensureVision() }
                .onSuccess { loaded -> if (loaded) Log.i(TAG, "Vision ready for $reason in ${SystemClock.elapsedRealtime() - t} ms") }
                .onFailure { Log.w(TAG, "Vision preload ($reason) failed: ${it.message}") }
        }
    }
}
