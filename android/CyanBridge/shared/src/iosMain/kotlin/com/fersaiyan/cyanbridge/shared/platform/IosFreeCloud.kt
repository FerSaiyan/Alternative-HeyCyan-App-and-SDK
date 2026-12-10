package com.fersaiyan.cyanbridge.shared.platform

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.fersaiyan.cyanbridge.localmodels.catalog.LocalModelCatalogEntry
import com.fersaiyan.cyanbridge.shared.ai.FreeCloudFollowup
import com.fersaiyan.cyanbridge.shared.ai.RelayErrorClassifier
import com.fersaiyan.cyanbridge.shared.ai.RelaySettings
import com.fersaiyan.cyanbridge.shared.localmodels.FreeCloudFallback
import com.fersaiyan.cyanbridge.shared.localmodels.FreeCloudLoadDeferral
import com.fersaiyan.cyanbridge.shared.localmodels.FreeCloudQuestions
import com.fersaiyan.cyanbridge.shared.prefs.AppPrefs
import com.fersaiyan.cyanbridge.shared.settings.AgentProviderType
import com.fersaiyan.cyanbridge.shared.ui.live.FreeCloudOfferDialog
import com.fersaiyan.cyanbridge.shared.ui.live.FreeCloudOfferModel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import platform.Foundation.NSDate
import platform.Foundation.NSDateFormatter
import platform.Foundation.NSLocale
import platform.Foundation.NSNumber
import platform.Foundation.NSNumberFormatter
import platform.Foundation.NSNumberFormatterDecimalStyle
import platform.Foundation.NSTimeZone
import platform.Foundation.localTimeZone
import platform.Foundation.timeZoneForSecondsFromGMT

/**
 * Free cloud questions on iOS (Android 2.6.1 app ai/router/FreeCloudRoute, owner decision 2026-12-07/08): without a
 * usable on-device model and without a paid plan, glasses voice and camera questions go to the CyanBridge relay on the
 * account's free daily allowance (FreeCloudFallback.DAILY_FREE_QUESTIONS, counted by the server; follow-ups in the same
 * conversation are free, shared/ai/FreeCloudFollowup). They use the relay's cheap router ("auto"), never the Pro choice.
 * iOS has no weak-phone screen, so only "no usable model" ([FreeCloudFallback.applies]) turns it on.
 *
 * When the relay refuses a question with its daily limit (402 free_cloud_daily_limit) the glasses say so in the app
 * language ([onDailyLimit]) and Android's download/trial offer appears ([IosFreeCloudOffer]), as it does with the first
 * free question of a day.
 */
internal object IosFreeCloud {
    private const val TAG = "FreeCloud"

    /** The relay's cheap router; free cloud questions never ask for the Pro model choice. */
    const val MODEL = "auto"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var lastLimitOfferAtMs = 0L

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

    /**
     * A free cloud question is being recorded or photographed (Android GlassesQuestions.warmRelayForQuestion): the relay
     * account the questions are counted on is created on first use, the relay prepares meanwhile, and the day's offer
     * appears with the first question ([IosFreeCloudOffer.onFreeQuestion]).
     */
    fun onQuestionStarting() {
        PlatformLogger.i(TAG, "Free cloud question (limit reached today=${limitReachedToday()})")
        scope.launch { if (ensureAccount()) IosRelayPrepare.start() }
        IosFreeCloudOffer.onFreeQuestion()
    }

    /**
     * The relay refused a free question: remembered for the rest of the UTC day (Android FreeCloudRoute.onDailyLimit), and
     * the download/trial offer appears (at most every [FreeCloudQuestions.LIMIT_OFFER_DEBOUNCE_MS]). Returns what the
     * glasses say: the relay's own sentence ([relaySentence], already in the user's language), else the app's
     * ([IosSpokenTexts.freeCloudDailyLimit], Android R.string.relay_free_cloud_daily_limit).
     */
    fun onDailyLimit(relaySentence: String = "", texts: IosSpokenTexts = IosSpokenTexts(platformLanguageTag())): String {
        AppPrefs.Main.freeCloudLimitDay.set(utcToday())
        PlatformLogger.i(TAG, "Free cloud daily limit reached for ${utcToday()}")
        val now = platformCurrentTimeMillis()
        if (FreeCloudQuestions.limitOfferDue(now, lastLimitOfferAtMs)) {
            lastLimitOfferAtMs = now
            scope.launch { IosFreeCloudOffer.onLimitReached() }
        }
        return relaySentence.ifBlank { texts.freeCloudDailyLimit }
    }

    /**
     * A relay request failed with [error] (an exception message or an "Error: …" reply): the sentence the glasses say
     * when it is the free daily limit ([onDailyLimit]), null for any other failure.
     */
    fun limitSentence(error: String?, texts: IosSpokenTexts = IosSpokenTexts(platformLanguageTag())): String? {
        val classified = RelayErrorClassifier.classify(error?.removePrefix("Error:"))
        if (classified.kind != RelayErrorClassifier.Kind.FREE_CLOUD_DAILY_LIMIT) return null
        return onDailyLimit(classified.argument, texts)
    }

    /**
     * A request continues the open conversation (a `[camera]` answer, a photo follow-up, a follow-up heard after an
     * answer): the relay does not count it as a new free question ([FreeCloudFollowup]).
     */
    fun markNextContinues() = FreeCloudFollowup.markNextContinues(platformCurrentTimeMillis())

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

    private fun utcToday(): String = day(NSTimeZone.timeZoneForSecondsFromGMT(0))

    /** yyyy-MM-dd of the local day: the offer appears once a day (Android LocalDate.now()). */
    fun localToday(): String = day(NSTimeZone.localTimeZone)

    private fun day(zone: NSTimeZone): String = NSDateFormatter().apply {
        dateFormat = "yyyy-MM-dd"
        locale = NSLocale(localeIdentifier = "en_US_POSIX")
        timeZone = zone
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

/**
 * The free cloud offer on iOS (Android: app ai/router/FreeCloudOffer): download Gemma 4 E2B (Qwen 0.8B only on an
 * iPhone that can't run Gemma) to answer on the phone for free, or start the 30-day free trial. Shown with the first
 * free cloud question of each day and when the day's free questions run out, only without a usable local model.
 * Android shows a dialog when the app is in front and otherwise a silent notification; iOS shows the same dialog
 * ([FreeCloudOfferDialog], Android's texts) when the app is in front, and otherwise when it comes to the front
 * ([showPending]).
 */
internal object IosFreeCloudOffer {
    private const val TAG = "FreeCloudOffer"
    private const val PENDING_DAILY = "daily"
    private const val PENDING_LIMIT = "limit"

    private class Offer(val limitReached: Boolean, val models: List<FreeCloudOfferModel>)

    private var offer by mutableStateOf<Offer?>(null)

    /** The trial choice opened Settings ▸ Subscription over the app. */
    var subscriptionOpen by mutableStateOf(false)
        private set

    val isShowing: Boolean get() = offer != null

    private fun offerApplies(): Boolean = runCatching { FreeCloudFallback.showsOffer(IosLocalModelReadiness.current()) }.getOrDefault(false)

    /** A free cloud question started: the offer, once a day. */
    fun onFreeQuestion() {
        val today = IosFreeCloud.localToday()
        val due = runCatching {
            FreeCloudQuestions.offerDueOnFreeQuestion(IosLocalModelReadiness.current(), AppPrefs.Main.freeCloudOfferDay.get(), today)
        }.getOrDefault(false)
        if (!due) return
        AppPrefs.Main.freeCloudOfferDay.set(today)
        present(limitReached = false)
    }

    /** The relay refused a question: today's free questions are used up (the glasses already said so). */
    fun onLimitReached() {
        if (!offerApplies()) return
        AppPrefs.Main.freeCloudOfferDay.set(IosFreeCloud.localToday())
        present(limitReached = true)
    }

    private fun present(limitReached: Boolean) {
        PlatformLogger.i(TAG, "Free cloud offer (limit reached=$limitReached, background=${IosBackgroundExecution.isInBackground})")
        if (IosBackgroundExecution.isInBackground) {
            // The question usually comes from the glasses with the iPhone in a pocket: shown when the app comes back.
            AppPrefs.Main.freeCloudOfferPending.set(if (limitReached) PENDING_LIMIT else PENDING_DAILY)
            return
        }
        show(limitReached)
    }

    /** The app came to the front: an offer that waited shows now (Android: the glasses screen opened). */
    fun showPending() {
        val pending = AppPrefs.Main.freeCloudOfferPending.get()
        if (pending.isEmpty()) return
        AppPrefs.Main.freeCloudOfferPending.set("")
        // A model may have been installed, or a plan started, since.
        if (!IosFreeCloud.isActive || !offerApplies()) return
        show(limitReached = pending == PENDING_LIMIT)
    }

    private fun show(limitReached: Boolean) {
        offer = Offer(limitReached, offeredModels())
    }

    /** Gemma 4 E2B when this iPhone can run it, else Qwen 0.8B when it can (FreeCloudFallback.offeredModelIds). */
    private fun offeredModels(): List<FreeCloudOfferModel> {
        fun entry(id: String): LocalModelCatalogEntry? = IosModelCatalog.curated.firstOrNull { it.id == id }
        return FreeCloudFallback.offeredModelIds { id -> entry(id)?.let(::runsHere) == true }
            .mapNotNull { id -> entry(id)?.let { FreeCloudOfferModel(it.id, gigabytes(it.sizeBytes)) } }
    }

    /** Android assesses without the download's free-space headroom: the RAM decides (unknown RAM counts as enough). */
    private fun runsHere(entry: LocalModelCatalogEntry): Boolean {
        val ram = IosDeviceCapability.ramGb
        return !entry.sourceUrl.isNullOrBlank() && (ram <= 0.0 || ram >= entry.minRamGb)
    }

    private fun gigabytes(bytes: Long): String {
        val formatter = NSNumberFormatter()
        formatter.numberStyle = NSNumberFormatterDecimalStyle
        formatter.minimumFractionDigits = 1u
        formatter.maximumFractionDigits = 1u
        formatter.locale = NSLocale(localeIdentifier = platformLanguageTag().replace('-', '_'))
        return formatter.stringFromNumber(NSNumber(double = bytes / 1_000_000_000.0)) ?: "${(bytes / 100_000_000L) / 10.0}"
    }

    fun closeSubscription() {
        subscriptionOpen = false
    }

    /** Shown over the app; never over another dialog ([otherDialogShown]). */
    @Composable
    fun Dialog(otherDialogShown: Boolean) {
        val current = offer ?: return
        if (otherDialogShown) return
        FreeCloudOfferDialog(
            limitReached = current.limitReached,
            models = current.models,
            onDownload = { model ->
                offer = null
                PlatformLogger.i(TAG, "Free cloud offer: download ${model.id}")
                // Android StarterModelDownload.start: questions use Local Models, then the download starts.
                AppPrefs.SharedSettings.providerType.set(AgentProviderType.LOCAL_AGENT.name)
                IosLocalModels.downloadStarter(model.id)
            },
            onTrial = {
                offer = null
                PlatformLogger.i(TAG, "Free cloud offer: trial")
                subscriptionOpen = true
            },
            onLater = {
                offer = null
                PlatformLogger.i(TAG, "Free cloud offer: later")
            },
        )
    }
}
