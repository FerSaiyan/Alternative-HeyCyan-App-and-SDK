package com.fersaiyan.cyanbridge.shared.glasses.guide

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class GlassesGuidePolicyTest {

    @Test
    fun layoutIdsAreAlwaysTwoHexDigits() {
        assertEquals("0x09", GuideLayout.format(0x09))
        assertEquals("0x02", GuideLayout.format(2))
        assertEquals("0x00", GuideLayout.format(0))
        assertEquals("0x16", GuideLayout.format(0x16))
        assertEquals("0x22", GuideLayout.format(0x22))
        assertEquals("0x0a", GuideLayout.format(0x0A))
        assertEquals("0xff", GuideLayout.format(0xFF))
        assertNull(GuideLayout.format(null))
        assertNull(GuideLayout.format(-1))
        assertNull(GuideLayout.format(0x100))
    }

    @Test
    fun layoutTextIsNormalizedLikeTheServer() {
        for (raw in listOf("0x9", "9", "0x09", "v0x9", "V0X9", " 0x09 ")) assertEquals("0x09", GuideLayout.normalize(raw), raw)
        assertEquals("0x16", GuideLayout.normalize("16"))
        assertEquals("0x0a", GuideLayout.normalize("0xA"))
        for (bad in listOf(null, "", "0x", "0x100", "zz", "0x1g")) assertNull(GuideLayout.normalize(bad), bad)
    }

    @Test
    fun appLanguagesMapToGuideLocales() {
        assertEquals("pt-BR", GuideLocale.of("pt-BR"))
        assertEquals("pt-BR", GuideLocale.of("pt_BR"))
        assertEquals("pt-BR", GuideLocale.of("pt"))
        assertEquals("zh-CN", GuideLocale.of("zh-Hans-CN"))
        assertEquals("zh-CN", GuideLocale.of("zh"))
        assertEquals("de", GuideLocale.of("de-AT"))
        assertEquals("ko", GuideLocale.of("ko"))
        assertEquals("en", GuideLocale.of("ja"))
        assertEquals("en", GuideLocale.of(""))
        assertEquals("en", GuideLocale.of(null))
        for (locale in GuideLocale.SUPPORTED) assertEquals(locale, GuideLocale.of(locale))
    }

    @Test
    fun requestKeyBuildsTheQuery() {
        val key = GuideRequestKey.of(0x09, "  A02S_V2.0 ", "A02S_2.00.20_261015", "pt_BR")
        assertEquals(GuideRequestKey("0x09", "A02S_V2.0", "A02S_2.00.20_261015", "pt-BR"), key)
        assertEquals(
            listOf("layout" to "0x09", "hw" to "A02S_V2.0", "fw" to "A02S_2.00.20_261015", "locale" to "pt-BR"),
            key.queryParameters(),
        )
        // Unknown layout and missing strings are left out; the locale is always sent.
        assertEquals(listOf("locale" to "en"), GuideRequestKey.of(null, null, " ", "en").queryParameters())
        assertEquals(64, GuideRequestKey.of(1, "x".repeat(200), "", "en").hardware.length)
    }

    private val key = GuideRequestKey("0x16", "A02W93_V1.2", "1.20.00_260411", "en")
    private val day = 24L * 60L * 60L * 1000L
    private val now = 1_800_000_000_000L

    @Test
    fun nothingCachedMeansFetch() {
        assertEquals(GuideFetchDecision.Fetch, GuideCachePolicy.decide(null, key, now))
    }

    @Test
    fun aFreshCacheIsUsedForAWeek() {
        val meta = GuideCacheMeta(key, "\"gg1-abc\"", checkedAtMs = now)
        assertEquals(GuideFetchDecision.UseCache, GuideCachePolicy.decide(meta, key, now))
        assertEquals(GuideFetchDecision.UseCache, GuideCachePolicy.decide(meta, key, now + 7 * day - 1))
        assertEquals(GuideFetchDecision.Revalidate("\"gg1-abc\""), GuideCachePolicy.decide(meta, key, now + 7 * day))
        // A clock that moved back re-checks instead of trusting the cache forever.
        assertEquals(GuideFetchDecision.Revalidate("\"gg1-abc\""), GuideCachePolicy.decide(meta, key, now - 1))
    }

    @Test
    fun anUnreachableLoopServerEndsThePass() {
        val pass = GuideLoopPass()
        assertEquals(listOf(true, true, false), listOf(null, null, null).map(pass::goOn))
        // A missing file is an answer: the others are still tried.
        assertEquals(listOf(true, true, true, true, true), listOf(null, null, false, null, null).map(GuideLoopPass()::goOn))
    }

    @Test
    fun newFirmwareOrLanguageFetchesWithoutTheOldEtag() {
        val meta = GuideCacheMeta(key, "\"gg1-abc\"", checkedAtMs = now)
        assertEquals(GuideFetchDecision.Fetch, GuideCachePolicy.decide(meta, key.copy(firmware = "1.21.00_260601"), now))
        assertEquals(GuideFetchDecision.Fetch, GuideCachePolicy.decide(meta, key.copy(locale = "pt-BR"), now))
        assertEquals(GuideFetchDecision.Fetch, GuideCachePolicy.decide(meta, key.copy(hardware = "A02W93_V1.3"), now))
        assertEquals(GuideFetchDecision.Fetch, GuideCachePolicy.decide(meta, key.copy(layout = "0x09"), now))
    }

    @Test
    fun aMissedLayoutReplyKeepsTheCachedLayout() {
        val meta = GuideCacheMeta(key, "e", now)
        val withoutLayout = key.copy(layout = null)
        assertEquals(key, GuideCachePolicy.withKnownLayout(withoutLayout, meta))
        assertEquals(GuideFetchDecision.UseCache, GuideCachePolicy.decide(meta, GuideCachePolicy.withKnownLayout(withoutLayout, meta), now))
        // Other firmware: the cached layout is not borrowed.
        val other = withoutLayout.copy(firmware = "2.00.00")
        assertEquals(other, GuideCachePolicy.withKnownLayout(other, meta))
        assertEquals(key, GuideCachePolicy.withKnownLayout(key, null))
    }

    private fun gesture(id: String, action: String) = GuideGesture(
        id = id, control = "c", gesture = "g", action = action, caption = id, gestureLabel = "", spoken = "",
        practiceEvent = null, assets = GuideAssets(),
    )

    private fun guide(vararg modes: Pair<String, List<GuideGesture>>) = GlassesControlsGuide(
        manifestVersion = "v",
        resolved = GuideResolved("0x16", "A02W93", GuideMatch.EXACT, GuideConfidence.VERIFIED),
        locale = "en",
        assetVariant = GuideAssetVariant.CAPTIONED,
        controls = emptyList(),
        modes = modes.map { (id, list) -> GuideMode(id, id, list.map { it.id }) },
        gestures = modes.flatMap { it.second }.associateBy { it.id },
        warnings = emptyList(),
    )

    @Test
    fun essentialsArePhotoAiVolumeAndPlayInThatOrder() {
        val w = guide(
            "normal" to listOf(
                gesture("upper_click_photo", "photo"),
                gesture("upper_double_video", "video"),
                gesture("lower_click_ai", "ai"),
                gesture("lower_double_ai_photo", "ai_photo"),
                gesture("touch_long_assistant", "phone_assistant"),
            ),
            "music" to listOf(gesture("touch_double_play", "play"), gesture("touch_triple_next", "next")),
            "busy" to listOf(gesture("upper_click_stop", "stop")),
            "any" to listOf(gesture("upper_hold5_off", "off"), gesture("touch_swipe_volume", "volume")),
        )
        assertEquals(
            listOf("upper_click_photo", "lower_click_ai", "touch_swipe_volume", "touch_double_play"),
            GuideEssentials.pick(w).map { it.id },
        )
    }

    @Test
    fun essentialsUseThePhoneAssistantWithoutAnAiButtonAndSkipWhatIsMissing() {
        val noTouch = guide(
            "normal" to listOf(gesture("main_click_photo", "photo"), gesture("main_hold_assistant", "phone_assistant")),
        )
        assertEquals(listOf("main_click_photo", "main_hold_assistant"), GuideEssentials.pick(noTouch).map { it.id })
        assertEquals(emptyList(), GuideEssentials.pick(guide("any" to listOf(gesture("upper_hold5_off", "off")))))
        // An AI photo question is not "take a photo".
        assertNull(GuideEssentials.classify(gesture("lower_double_ai_photo", "ai_photo")))
        assertNull(GuideEssentials.classify(gesture("upper_click_stop", "stop")))
    }

    private val ready = WalkthroughSignals(
        alreadyOffered = false,
        guideReady = true,
        onboardingCompleted = true,
        onboardingOnScreen = false,
        firmwareOfferActive = false,
        otherPopupShowing = false,
        appInForeground = true,
        glassesBusy = false,
    )

    @Test
    fun theWalkthroughIsOfferedOncePerGlasses() {
        assertEquals(WalkthroughDecision.OFFER, WalkthroughPolicy.decide(ready))
        assertEquals(WalkthroughDecision.SKIP, WalkthroughPolicy.decide(ready.copy(alreadyOffered = true)))
        assertEquals(WalkthroughDecision.SKIP, WalkthroughPolicy.decide(ready.copy(guideReady = false)))
        assertEquals("AA_BB_CC_DD_EE_FF", WalkthroughPolicy.offerKey("aa:bb:cc:dd:ee:ff"))
        assertEquals(WalkthroughPolicy.offerKey("AA:BB:CC:DD:EE:FF"), WalkthroughPolicy.offerKey(" aa:bb:cc:dd:ee:ff "))
    }

    @Test
    fun theWalkthroughWaitsForSetupTheFirmwareOfferAndAQuietScreen() {
        assertEquals(WalkthroughDecision.WAIT, WalkthroughPolicy.decide(ready.copy(onboardingCompleted = false)))
        assertEquals(WalkthroughDecision.WAIT, WalkthroughPolicy.decide(ready.copy(onboardingOnScreen = true)))
        assertEquals(WalkthroughDecision.WAIT, WalkthroughPolicy.decide(ready.copy(firmwareOfferActive = true)))
        assertEquals(WalkthroughDecision.WAIT, WalkthroughPolicy.decide(ready.copy(otherPopupShowing = true)))
        assertEquals(WalkthroughDecision.WAIT, WalkthroughPolicy.decide(ready.copy(appInForeground = false)))
        assertEquals(WalkthroughDecision.WAIT, WalkthroughPolicy.decide(ready.copy(glassesBusy = true)))
        // Already offered wins over waiting: nothing is shown later either.
        assertEquals(
            WalkthroughDecision.SKIP,
            WalkthroughPolicy.decide(ready.copy(alreadyOffered = true, firmwareOfferActive = true)),
        )
    }
}
