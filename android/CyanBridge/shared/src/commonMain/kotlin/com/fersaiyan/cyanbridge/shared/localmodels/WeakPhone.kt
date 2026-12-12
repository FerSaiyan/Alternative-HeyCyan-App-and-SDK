package com.fersaiyan.cyanbridge.shared.localmodels

import kotlin.math.roundToInt

/** The answer to the weak-phone setup screen (pref question_routing/weak_phone_choice); unset = not asked yet. */
enum class WeakPhoneChoice(val key: String) {
    /** "Use free cloud questions": glasses voice and camera questions use free cloud while the day's questions last. */
    CLOUD("cloud"),

    /** "Use the on-phone AI anyway": unchanged, the local model answers. */
    LOCAL("local"),
    ;

    companion object {
        fun fromKey(key: String?): WeakPhoneChoice? = entries.firstOrNull { it.key == key }
    }
}

/**
 * Where [WeakPhoneChoice] was last set (pref question_routing/weak_phone_choice_source); unset = before 2026-12-08's
 * deferral or never chosen. Cloud chosen from any source defers the local model's load ([FreeCloudLoadDeferral]);
 * unset does not.
 */
enum class WeakPhoneChoiceSource(val key: String) {
    /** The weak-phone setup screen (dialog, or the screen that waited for the app). */
    POPUP("popup"),

    /** Settings > Local models' "Use free cloud questions" switch. */
    SETTINGS("settings"),

    /**
     * The speed warning before a setup download ([SpeedWarning], owner 2026-12-11): the same two answers as [POPUP],
     * given before the model is on the phone; treated exactly like [POPUP] (stored apart only to tell them apart in
     * diagnostics).
     */
    ONBOARDING("onboarding"),
    ;

    companion object {
        fun fromKey(key: String?): WeakPhoneChoiceSource? = entries.firstOrNull { it.key == key }
    }
}

/**
 * Owner decisions 2026-12-08: a user who picked "Use free cloud questions" on the weak-phone screen or with the
 * Settings ▸ Local models switch does not get the local model loaded or warmed by anything that only serves glasses questions (model residency on glasses connect /
 * app foreground and its Tick re-prime, the prime after a load, the question-time preload, the background
 * re-preparation) while today's free cloud questions last. When the relay says they are used up (402
 * free_cloud_daily_limit) the load and warm-up start at once ([warmsOnDailyLimit]); the next UTC day defers again
 * (a model still loaded then is unloaded by the usual residency rules for a model the questions do not use).
 *
 * Nowhere else: a cloud choice without a recorded source (made before the source was stored), users who never saw the
 * screen, chose the on-phone AI, have Pro, a remote OpenAI server or the Tasker provider, or have no usable model
 * ([FreeCloudFallback.applies]) keep today's loading. The chat, plugins, Walking Aid
 * and the oral-lesion bench load their models as before.
 */
object FreeCloudLoadDeferral {
    data class Inputs(
        val choice: WeakPhoneChoice?,
        val source: WeakPhoneChoiceSource?,
        /** The relay's daily limit was stored for the current UTC day ([limitReachedOn]). */
        val limitReachedToday: Boolean,
        val readiness: LocalModelReadiness?,
        val proActive: Boolean = false,
        val remoteOpenAiActive: Boolean = false,
        val taskerProvider: Boolean = false,
    )

    /** The local model's question-only loads wait (see the object's description). */
    fun defers(i: Inputs): Boolean =
        i.source != null &&
            i.choice == WeakPhoneChoice.CLOUD &&
            !i.limitReachedToday &&
            !i.proActive && !i.remoteOpenAiActive && !i.taskerProvider &&
            // An installed model that free cloud replaces (not the no-model free cloud of FreeCloudFallback.applies).
            !FreeCloudFallback.applies(i.readiness) && i.readiness != null &&
            FreeCloudFallback.routes(i.readiness, i.choice, i.limitReachedToday)

    /**
     * The relay's 402 free_cloud_daily_limit arrived; [beforeSignal] are the inputs before it was stored. True: the
     * deferral held until now, so load and warm the model right away for the next question.
     */
    fun warmsOnDailyLimit(beforeSignal: Inputs): Boolean = defers(beforeSignal)

    /** The stored limit day (yyyy-MM-dd, UTC) is [todayUtc]; any other day (or none) defers again. */
    fun limitReachedOn(storedDay: String, todayUtc: String): Boolean = storedDay.isNotEmpty() && storedDay == todayUtc
}

/**
 * The weak-phone setup screen (owner-approved 2026-12-08): after "Optimizing <model> for this phone", a phone the speed
 * probe rates too slow (PhoneSpeedClass.TOO_SLOW, app localmodels/readiness) is offered free cloud questions instead of
 * the on-phone AI. Only too_slow is acted on; slow_photos is logged, its text is not approved yet.
 */
object WeakPhone {
    const val TOO_SLOW = "too_slow"

    /** Show the screen: the probe rated the phone too slow, the screen can show the predicted times, and no answer yet. */
    fun shouldPrompt(speedClassKey: String?, hasPhotoTime: Boolean, choice: WeakPhoneChoice?): Boolean =
        speedClassKey == TOO_SLOW && hasPhotoTime && choice == null

    /** Settings ▸ Local models shows the weak-phone line when the phone is rated too slow or the user already chose. */
    fun showsSettingsLine(speedClassKey: String?, choice: WeakPhoneChoice?): Boolean =
        speedClassKey == TOO_SLOW || choice != null

    /** {voice}: a voice question's predicted seconds, whole seconds (at least 1). */
    fun voiceSeconds(ms: Long): Int = (ms / 1000.0).roundToInt().coerceAtLeast(1)

    /** {photo}: whole seconds under 10 s, then to the nearest 5 s, and to the nearest 10 s from a minute. */
    fun photoSeconds(ms: Long): Int {
        val s = ms / 1000.0
        return when {
            s < 10.0 -> s.roundToInt().coerceAtLeast(1)
            s < 60.0 -> ((s / 5.0).roundToInt() * 5)
            else -> ((s / 10.0).roundToInt() * 10)
        }
    }

    /** {ram}: the RAM tier in whole gigabytes (RamTier, e.g. 4). */
    fun ramGb(ramTierGb: Double): Int = ramTierGb.roundToInt().coerceAtLeast(1)
}

/**
 * Setup's speed warning (owner 2026-12-11): before the chosen model downloads, a phone expected ([ModelExpectation],
 * from this phone's speed check or the phone-speed table) to take over [THRESHOLD_MS] for a voice or a photo answer
 * is offered free cloud AI first or the on-phone AI only, instead of "What to expect". Not asked once the weak-phone
 * question was answered anywhere (the screen, Settings, an earlier setup).
 */
object SpeedWarning {
    const val THRESHOLD_MS = 10_000L

    fun shouldWarn(expectation: ModelExpectation?, choice: WeakPhoneChoice?): Boolean {
        if (expectation == null || choice != null) return false
        val voiceMs = expectation.voiceMs ?: return false
        return voiceMs > THRESHOLD_MS || (expectation.photoMs ?: 0L) > THRESHOLD_MS
    }
}
