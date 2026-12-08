package com.fersaiyan.cyanbridge.shared.platform

import com.fersaiyan.cyanbridge.shared.ai.RelaySettings
import com.fersaiyan.cyanbridge.shared.localmodels.FreeCloudFallback
import com.fersaiyan.cyanbridge.shared.localmodels.FreeCloudLoadDeferral
import com.fersaiyan.cyanbridge.shared.prefs.AppPrefs
import platform.Foundation.NSDate
import platform.Foundation.NSDateFormatter
import platform.Foundation.NSLocale
import platform.Foundation.NSTimeZone
import platform.Foundation.timeZoneForSecondsFromGMT

/**
 * Free cloud questions on iOS (Android 2.6.1 app ai/router/FreeCloudRoute, owner decision 2026-12-07/08): without a
 * usable on-device model and without a paid plan, glasses voice and camera questions go to the CyanBridge relay on the
 * account's free daily allowance (FreeCloudFallback.DAILY_FREE_QUESTIONS, counted by the server; follow-ups in the same
 * conversation are free, shared/ai/FreeCloudFollowup). They use the relay's cheap router ("auto"), never the Pro choice.
 * iOS has no weak-phone screen, so only "no usable model" ([FreeCloudFallback.applies]) turns it on.
 *
 * Not ported yet: Android's offer (download Gemma 4 E2B / Qwen 0.8B or start the trial) with the first free question of
 * a day; the no-local-model dialog of the Test buttons stays the way to Local Models.
 */
internal object IosFreeCloud {
    private const val TAG = "FreeCloud"

    /** The relay's cheap router; free cloud questions never ask for the Pro model choice. */
    const val MODEL = "auto"

    /** Glasses questions go to the relay on the free allowance. */
    val isActive: Boolean
        get() = runCatching {
            !IosProRouting.isActive &&
                !IosRemoteModelSettings.isActive &&
                FreeCloudFallback.routes(IosLocalModelReadiness.current(), weakPhoneChoice = null, limitReachedToday())
        }.getOrDefault(false)

    /** The relay answers glasses questions: an active Pro plan, or free cloud. */
    val relayAnswers: Boolean get() = IosProRouting.isActive || isActive

    /** The relay said today's free questions are used up (402 free_cloud_daily_limit) earlier this UTC day. */
    fun limitReachedToday(): Boolean = FreeCloudLoadDeferral.limitReachedOn(AppPrefs.Main.freeCloudLimitDay.get(), utcToday())

    /** The relay refused a free question: remembered for the rest of the UTC day (Android FreeCloudRoute.onDailyLimit). */
    fun onDailyLimit() {
        AppPrefs.Main.freeCloudLimitDay.set(utcToday())
        PlatformLogger.i(TAG, "Free cloud daily limit reached for ${utcToday()}")
    }

    /**
     * The relay account the free questions are counted on, created on first use (POST /auth/register, as for free
     * Gemini Live). False when there is none; the question then fails like any relay error.
     */
    suspend fun ensureAccount(): Boolean {
        if (IosProAccountPlatform.apiToken().isNotBlank()) return true
        return IosProAccountPlatform.client.fetchAccount()
            .onFailure { PlatformLogger.w(TAG, "No relay account for free cloud questions: ${it.message}") }
            .isSuccess && IosProAccountPlatform.apiToken().isNotBlank()
    }

    private fun utcToday(): String = NSDateFormatter().apply {
        dateFormat = "yyyy-MM-dd"
        locale = NSLocale(localeIdentifier = "en_US_POSIX")
        timeZone = NSTimeZone.timeZoneForSecondsFromGMT(0)
    }.stringFromDate(NSDate())
}

/**
 * The relay settings of a turn the on-device model can't run because iOS stopped its GPU work in the background
 * ([IosLocalModels] relay fallback): the account token always goes along, so without Pro the turn is one of the day's
 * free cloud questions (owner 2026-12-08). Pro accounts are counted as usual.
 */
internal object IosBackgroundFallbackRelaySettings : RelaySettings by IosRelaySettings {
    override val headers: Map<String, String>
        get() = buildMap {
            putAll(IosRelaySettings.headers)
            val token = IosProAccountPlatform.apiToken()
            if (token.isNotBlank()) put("Authorization", "Bearer $token")
        }
}
