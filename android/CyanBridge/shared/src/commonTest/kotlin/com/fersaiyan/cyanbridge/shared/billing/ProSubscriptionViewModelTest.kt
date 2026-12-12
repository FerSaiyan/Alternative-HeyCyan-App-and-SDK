package com.fersaiyan.cyanbridge.shared.billing

import com.fersaiyan.cyanbridge.shared.viewmodel.CloseScreen
import com.fersaiyan.cyanbridge.shared.viewmodel.ScreenEffect
import com.fersaiyan.cyanbridge.shared.ui.UiMessage
import com.fersaiyan.cyanbridge.shared.viewmodel.ShowMessage
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain

@OptIn(ExperimentalCoroutinesApi::class)
class ProSubscriptionViewModelTest {
    private val dispatcher = UnconfinedTestDispatcher()
    private val platform = FakeProAccountPlatform()
    private val billing = FakeStoreBilling()

    @BeforeTest
    fun setUp() = Dispatchers.setMain(dispatcher)

    @AfterTest
    fun tearDown() = Dispatchers.resetMain()

    private fun TestScope.viewModel(effects: MutableList<ScreenEffect>) =
        ProSubscriptionViewModel(platform, billing, dispatcher).also { vm ->
            backgroundScope.launch(dispatcher) { vm.effectFlow.toList(effects) }
        }

    @Test
    fun requestedPlanIsSelectedAndUnknownChoicesAreIgnored() = runTest(dispatcher) {
        val vm = viewModel(mutableListOf())

        assertTrue(vm.onCreate(ProSubscriptionLaunch(initialPlan = " MAX ")))
        assertEquals("max", vm.state.value.ui.selectedPlan)
        assertEquals("Not subscribed · No active subscription", vm.state.value.ui.status)

        vm.selectPlan("enterprise")
        assertEquals("max", vm.state.value.ui.selectedPlan)
        vm.selectPlan("free_trial")
        assertEquals("max", vm.state.value.ui.selectedPlan, "the card-free trial is no longer offered")
    }

    @Test
    fun storePurchaseActivatesThePlanAndOpensSettings() = runTest(dispatcher) {
        val effects = mutableListOf<ScreenEffect>()
        val vm = viewModel(effects)
        vm.onCreate(ProSubscriptionLaunch())
        billing.listener.onReady()
        billing.listener.onPurchasesUpdated(listOf(ProStorePurchase(purchased = true, plan = "standard", purchaseToken = "tok")))

        assertEquals(listOf("standard", "play_billing", "tok"), listOf(platform.entitlement.plan, platform.entitlement.provider, platform.entitlement.purchaseToken))
        assertTrue(platform.entitlement.isSubscribed)
        assertEquals(1, billing.acknowledged)
        assertTrue(ShowMessage(UiMessage("✓ Subscribed to Standard ($5.00 per month) · Switched provider to Pro Subscription", long = true)) in effects)
        assertEquals(listOf(ReportActivated, OpenProSettings(deferred = false)), effects.takeLast(2))
    }

    @Test
    fun storeTrialsReachTheScreenAndRefreshWhenItReturns() = runTest(dispatcher) {
        val grant = ProPlayOfferGrant("standard", "pro_standard", "pro-standard", "xmas", 2, Long.MAX_VALUE)
        val webTrial = ProWebTrial("cheap", 1, setOf(BillingProvider.ASAAS), endsAtMs = null)
        platform.checkoutOffers = ProCheckoutOffers(listOf(grant), listOf(webTrial, ProWebTrial("max", 1, setOf(BillingProvider.PADDLE), endsAtMs = 1L)))
        val vm = viewModel(mutableListOf())
        vm.onCreate(ProSubscriptionLaunch(initialPlan = "standard"))
        vm.onResume()
        assertEquals(0, billing.offerQueries, "no store query before billing is ready")

        val gift = ProStoreTrial(2, ProPeriodUnit.MONTH, "$5.00", ProPeriodUnit.MONTH, gift = true)
        billing.trials = mapOf("standard" to gift)
        billing.listener.onReady()
        assertEquals(mapOf("standard" to gift), vm.state.value.ui.playTrials)
        assertEquals(listOf(grant), billing.lastGrants, "the server's grants reach the store")

        vm.onResume()
        assertEquals(mapOf("cheap" to webTrial), vm.state.value.ui.webTrials, "ended web trials are dropped")
        billing.trials = emptyMap()
        vm.onResume()
        assertEquals(emptyMap(), vm.state.value.ui.playTrials)
    }

    @Test
    fun cheapWithItsPlayTrialIsPreselectedUntilAPlanIsChosen() = runTest(dispatcher) {
        val vm = viewModel(mutableListOf())
        vm.onCreate(ProSubscriptionLaunch())
        assertEquals("standard", vm.state.value.ui.selectedPlan, "the non-trial default until the store answers")

        billing.purchasable = setOf("cheap", "standard")
        billing.trials = mapOf("cheap" to ProStoreTrial(1, ProPeriodUnit.MONTH, "$1.00", ProPeriodUnit.MONTH))
        billing.listener.onReady()
        assertEquals("cheap", vm.state.value.ui.selectedPlan)

        val chosen = viewModel(mutableListOf())
        chosen.onCreate(ProSubscriptionLaunch(initialPlan = "max"))
        billing.listener.onReady()
        assertEquals("max", chosen.state.value.ui.selectedPlan, "a chosen plan stays")
    }

    @Test
    fun withoutAPlayTrialOrAStoreTheDefaultPlanStays() = runTest(dispatcher) {
        val nothing = viewModel(mutableListOf())
        billing.purchasable = emptySet()
        nothing.onCreate(ProSubscriptionLaunch())
        billing.listener.onReady()
        assertEquals("standard", nothing.state.value.ui.selectedPlan)

        val noStore = ProSubscriptionViewModel(platform, null, dispatcher)
        noStore.onCreate(ProSubscriptionLaunch())
        assertEquals("standard", noStore.state.value.ui.selectedPlan)

        val restored = ProSubscriptionViewModel(platform, null, dispatcher)
        restored.restoreCheckedPlan("free_trial")
        restored.onCreate(ProSubscriptionLaunch())
        assertEquals("standard", restored.state.value.ui.selectedPlan, "a kept card-free trial selection falls back")
    }

    @Test
    fun missingStorePurchaseClearsOnlyAPlayEntitlement() = runTest(dispatcher) {
        val effects = mutableListOf<ScreenEffect>()
        platform.entitlement.apply { isSubscribed = true; provider = "play_billing"; expiresAt = 1L }
        val vm = viewModel(effects)
        vm.onCreate(ProSubscriptionLaunch())
        billing.listener.onReady()

        assertFalse(platform.entitlement.isSubscribed)
        assertEquals("play_purchase_missing", platform.entitlement.provider)
        assertTrue(ShowMessage(UiMessage("No active Play subscription found for this account.", long = true)) in effects)
    }

    @Test
    fun restoreWithoutSubscriptionOffersToSendLogs() = runTest(dispatcher) {
        val effects = mutableListOf<ScreenEffect>()
        val vm = viewModel(effects)
        vm.onCreate(ProSubscriptionLaunch())
        platform.verifiedEmail = "me@example.com"

        vm.restoreExistingSubscription()
        val prompt = effects.filterIsInstance<PromptAccountEmail>().single()
        assertEquals("Restore Pro access", prompt.title)
        prompt.onAccepted(prompt.accept(" ME@example.com ")!!)

        assertEquals("me@example.com", vm.state.value.restoreNotFoundEmail)
        assertEquals("Email verified, but no active Pro subscription was found for this account.", vm.state.value.ui.status)
        vm.sendRestoreFailureLogs()
        assertEquals(null, vm.state.value.restoreNotFoundEmail)
        assertTrue(ShowMessage(UiMessage("Logs sent to the developer. Reference: log-1", long = true)) in effects)
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class ProSubscriptionSettingsViewModelTest {
    private val dispatcher = UnconfinedTestDispatcher()
    private val platform = FakeProAccountPlatform().apply {
        entitlement.isSubscribed = true
        entitlement.plan = "standard"
        entitlement.provider = "server_verified"
    }
    private val settings = FakeSettingsStore()

    @BeforeTest
    fun setUp() = Dispatchers.setMain(dispatcher)

    @AfterTest
    fun tearDown() = Dispatchers.resetMain()

    @Test
    fun modelChoiceIsSavedAndCancellingClosesTheScreen() = runTest(dispatcher) {
        val effects = mutableListOf<ScreenEffect>()
        val vm = ProSubscriptionSettingsViewModel(platform, settings, dispatcher)
        backgroundScope.launch(dispatcher) { vm.effectFlow.toList(effects) }
        vm.visible = true
        assertTrue(vm.start())
        assertEquals("Status: Active", vm.state.value.ui.planStatus)

        vm.selectRequestsModel("MiMo V2.6 Flash (1x)")
        assertEquals("xiaomi/mimo-v2.6-flash", settings.requestsModel)
        assertEquals("Quota (xiaomi/mimo-v2.6-flash): 0 left", vm.state.value.ui.quotaStatus)

        vm.cancelSubscription()
        assertFalse(platform.entitlement.isSubscribed)
        assertEquals(listOf(ShowMessage(UiMessage("Cancelled", long = true)), CloseScreen), effects.takeLast(2))
    }

    @Test
    fun memoryForCloudIsOffByDefaultAndSaved() = runTest(dispatcher) {
        val vm = ProSubscriptionSettingsViewModel(platform, settings, dispatcher)
        vm.visible = true
        assertTrue(vm.start())
        assertFalse(vm.state.value.ui.memoryForCloud)

        vm.setMemoryForCloud(true)
        assertTrue(settings.memoryForCloud)
        assertTrue(vm.state.value.ui.memoryForCloud)

        vm.setMemoryForCloud(false)
        assertFalse(settings.memoryForCloud)
        assertFalse(vm.state.value.ui.memoryForCloud)
    }

    @Test
    fun olderServersOfferOnlyAudioModelsAndLiveIsNeverAModel() = runTest(dispatcher) {
        platform.catalog = ProModelCatalog(
            models = listOf(
                ProModelOption("openrouter/free", "Cheap models router (1x)", supportsVision = true, supportsAudio = true),
                ProModelOption("google/gemini-3.8-live", "Gemini 3.8 Live (36x)", supportsVision = true, supportsAudio = true),
                ProModelOption("google/gemma-4-26b-a4b-it", "Gemma 4 26B Vision (1x)", supportsVision = true),
                ProModelOption("deepseek/deepseek-v4.1-flash", "DeepSeek V4.1 Flash (1x)", supportsVision = false),
                ProModelOption("xiaomi/mimo-v2.6-flash", "MiMo V2.6 Flash (1x)", supportsVision = true, supportsAudio = true),
            ),
            liveModes = listOf(ProLiveMode("economy", "Economy · 7×", "", 7), ProLiveMode("private", "Private · 9×", "", 9)),
        )
        // A text-only model an older build saved stays the current choice.
        settings.requestsModel = "google/gemma-4-26b-a4b-it"
        settings.liveEconomy = false
        val vm = ProSubscriptionSettingsViewModel(platform, settings, dispatcher)
        vm.visible = true
        assertTrue(vm.start())

        val ui = vm.state.value.ui
        assertEquals(
            listOf("Cheap models router (1x) · Vision", "MiMo V2.6 Flash (1x) · Vision", "Gemma 4 26B Vision (1x)"),
            ui.modelOptions,
        )
        assertEquals("Gemma 4 26B Vision (1x)", ui.requestsModel)
        assertEquals(listOf("Economy · 7×", "Private · 9×"), ui.liveModeOptions)
        assertEquals("Private · 9×", ui.liveMode)
        assertEquals("", ui.modelPickerNote)

        vm.selectLiveMode("Economy · 7×")
        assertTrue(settings.liveEconomy)
        assertEquals("Economy · 7×", vm.state.value.ui.liveMode)
        // The Live mode does not touch the Non-live model.
        assertEquals("google/gemma-4-26b-a4b-it", settings.requestsModel)
    }

    @Test
    fun serversWithThePickerNoteOfferEveryNonLiveModel() = runTest(dispatcher) {
        platform.catalog = ProModelCatalog(
            models = listOf(
                ProModelOption("openrouter/free", "Cheap models router (1x)", supportsVision = true, supportsAudio = true),
                ProModelOption("~google/gemini-flash-latest", "Gemini 3.8 Flash (6x)", supportsVision = true, supportsAudio = true),
                ProModelOption("~deepseek/deepseek-flash-latest", "DeepSeek V4 Flash (1x) (slower)", supportsVision = true),
                ProModelOption("google/gemini-3.8-live", "Gemini 3.8 Live (36x)", supportsVision = true, supportsAudio = true),
            ),
            liveModes = emptyList(),
            modelPickerNote = "Models marked (slower) can't hear audio directly.",
        )
        settings.requestsModel = "auto"
        val vm = ProSubscriptionSettingsViewModel(platform, settings, dispatcher)
        vm.visible = true
        assertTrue(vm.start())

        val ui = vm.state.value.ui
        assertEquals(
            listOf("Cheap models router (1x) · Vision", "Gemini 3.8 Flash (6x) · Vision", "DeepSeek V4 Flash (1x) · Vision (slower)"),
            ui.modelOptions,
        )
        // "auto" is the cheap router, the first entry.
        assertEquals("Cheap models router (1x) · Vision", ui.requestsModel)
        assertEquals("Models marked (slower) can't hear audio directly.", ui.modelPickerNote)
        // No server Live modes: the built-in ones stay.
        assertEquals(listOf("Economy", "Private"), ui.liveModeOptions)

        vm.selectRequestsModel("DeepSeek V4 Flash (1x) · Vision (slower)")
        assertEquals("~deepseek/deepseek-flash-latest", settings.requestsModel)
    }
}

private class FakeSettingsStore : ProSettingsStore {
    override fun loadToggles() = ProSettingsToggles(true, true, true, true, 1, 0)
    override fun saveToggles(toggles: ProSettingsToggles) = Unit
    override var requestsModel = "openrouter/free"
    override var systemPrompt = ""
    override fun resetSystemPrompt() = Unit
    override var memoryForCloud = false
    override var liveEconomy = false
    override fun defaultLiveModes() = listOf(ProLiveMode("economy", "Economy", ""), ProLiveMode("private", "Private", ""))
}

private class FakeEntitlement : ProEntitlementStore {
    override var isSubscribed = false
    override var plan = "none"
    override var expiresAt = 0L
    override var purchaseToken = ""
    override var provider = "mock"
    override var lastVerifiedAt = 0L

    override fun clear(provider: String, clearPurchaseToken: Boolean) {
        isSubscribed = false
        plan = "none"
        expiresAt = 0L
        this.provider = provider
        if (clearPurchaseToken) purchaseToken = ""
    }
}

private class FakeStoreBilling : ProStoreBilling {
    lateinit var listener: ProStoreBilling.Listener
    var purchases = emptyList<ProStorePurchase>()
    var acknowledged = 0

    override fun start(listener: ProStoreBilling.Listener) {
        this.listener = listener
    }

    var trials = emptyMap<String, ProStoreTrial>()
    var offerQueries = 0

    var purchasable = setOf("standard")
    var lastGrants = emptyList<ProPlayOfferGrant>()

    override fun queryOffers(
        grants: List<ProPlayOfferGrant>,
        onResult: (Map<String, String>, Set<String>, Map<String, ProStoreTrial>) -> Unit,
    ) {
        offerQueries++
        lastGrants = grants
        onResult(mapOf("standard" to "$5.00 per month"), purchasable, trials)
    }

    override fun queryActivePurchases(onResult: (List<ProStorePurchase>) -> Unit) = onResult(purchases)
    override fun acknowledge(purchase: ProStorePurchase) {
        acknowledged++
    }

    override fun canPurchase(plan: String) = plan == "standard"
    override fun launchPurchase(host: Any, plan: String) = Unit
    override fun destroy() = Unit
}

private class FakeProAccountPlatform : ProAccountPlatform {
    override val entitlement = FakeEntitlement()
    var verifiedEmail = ""
    private var email = ""

    override fun localStatus() = ProEntitlementStatus(
        active = entitlement.isActiveLocally(),
        plan = entitlement.plan,
        expiresAtMs = entitlement.expiresAt,
        message = if (entitlement.isSubscribed) "Subscription active (local status)" else "No active subscription",
    )

    override fun verifyNow(strict: Boolean?, applyActivationRouting: Boolean) = localStatus()
    override fun forceStrictVerification() = false
    override fun applyActivationRouting() = "Switched provider to Pro Subscription"
    override fun hasVerifyUrl() = false
    override fun isWebCheckoutEnabled() = true
    override fun relayConfigured() = true
    override fun relayUnavailableHint(error: Throwable): String? = null
    override fun accountEmail() = email
    override fun setAccountEmail(email: String) {
        this.email = email
    }

    override fun normalizeAccountEmail(raw: String) = raw.trim().lowercase()
    override fun isValidAccountEmail(email: String) = "@" in email
    override fun isAccountEmailVerified(email: String) = email == verifiedEmail
    override fun setVerifiedAccountEmail(email: String) {
        verifiedEmail = email
    }

    override fun apiToken() = ""
    override fun fetchAccount() = Result.success(ProAccount("token", verifiedEmail, true, "none", "inactive"))
    override fun requestEmailVerification(email: String) = Result.success(ProEmailVerification(false, "Code sent", null))
    override fun verifyEmailCode(code: String) = Result.success(Unit)
    override fun cancelSubscription() = Result.success(ProCancelResult(false, "none", 0L, "Cancelled"))
    override fun createWebCheckout(plan: String, provider: BillingProvider, changePlan: Boolean) = Result.success("https://pay")
    var checkoutOffers = ProCheckoutOffers()
    override fun fetchCheckoutOffers() = checkoutOffers
    override suspend fun sendRestoreFailureLogs(email: String) = Result.success("log-1")
    override fun createDonation(amount: String, email: String) = ProDonation("https://invoice", "https://status", amount)
    override fun checkDonation(donation: ProDonation) = ProDonationStatus(false, "Donation pending.")
    override fun pendingDonation(): ProDonation? = null
    override fun isAwaitingDonationReturn() = false
    override fun setAwaitingDonationReturn(awaiting: Boolean) = Unit
    override fun clearDonation() = Unit
    override fun fetchQuota(model: String) = Result.success(ProQuota(0, 0, 0, 0L, model))
    var catalog = ProModelCatalog(emptyList(), emptyList())
    override fun fetchModelCatalog() = Result.success(catalog)
    override fun registerBetaCloudInterest() = Result.success(ProBetaSignup("Thanks", null))
}
