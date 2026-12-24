package com.fersaiyan.cyanbridge.shared.customization

import com.fersaiyan.cyanbridge.shared.viewmodel.ScreenDialog
import com.fersaiyan.cyanbridge.shared.viewmodel.ScreenEffect
import com.fersaiyan.cyanbridge.shared.devices.GlassesIdentity
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.math.PI
import kotlin.math.sin
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class GlassesCustomizationViewModelTest {
    private val dispatcher = UnconfinedTestDispatcher()

    @BeforeTest
    fun setUp() = Dispatchers.setMain(dispatcher)

    @AfterTest
    fun tearDown() = Dispatchers.resetMain()

    private val glasses = GlassesFirmwareInfo(
        CustomizationFamily.HEYCYAN, "W610", "AC707N", "2.0.1", "V821_HW1", "1.2.3", unitMac = "A4:C1:38:0B:5E:7F",
    )

    /** One `PUT /jobs/{id}/assets/{slot}` the relay received. */
    private data class AssetPut(val path: String, val contentType: String, val headers: Map<String, String>, val size: Int)

    /** A relay that accepts everything and a glasses mic that returns a 1 s tone. */
    private class FakePlatform(var plan: String = "standard") : CustomizationPlatform {
        val calls = mutableListOf<String>()
        /** Every API path with its query string. */
        val paths = mutableListOf<String>()
        val bodies = mutableMapOf<String, String>()
        val puts = mutableListOf<AssetPut>()
        var createStatus = 201
        var createError = """{"error":"subscription_required","message":"Upgrade","currentPlan":"cheap"}"""
        var glasses: GlassesFirmwareInfo? = null
        var jobStatus = "draft"
        var apiDeployed = true
        var config = CONFIG
        /** What submit moves the job to: `queued`, or `awaiting_base_firmware` for an unknown base. */
        var submitStatus = "queued"

        override fun plan() = plan
        override suspend fun detectGlasses() = glasses?.let { GlassesDetection.Found(it) } ?: GlassesDetection.Missing("none")

        override suspend fun api(method: String, path: String, body: String?): HttpResult {
            calls += "$method ${path.substringBefore('?')}"
            paths += path
            body?.let { bodies["$method ${path.substringBefore('?')}"] = it }
            return when {
                !apiDeployed -> HttpResult(404, "<!DOCTYPE html><title>404: This page could not be found.</title>")
                path.startsWith("/api/customization/config") -> HttpResult(200, config)
                method == "GET" && path == "/api/customization/jobs" -> HttpResult(200, """{"jobs":[${job()}]}""")
                method == "POST" && path == "/api/customization/jobs" -> if (createStatus == 201) {
                    HttpResult(201, """{"job":${job()}}""")
                } else {
                    HttpResult(createStatus, createError)
                }
                path.endsWith("/submit") -> {
                    jobStatus = submitStatus
                    HttpResult(200, """{"job":${job()}}""")
                }
                else -> HttpResult(404, """{"error":"job_not_found","message":"no"}""")
            }
        }

        private fun job() = """{"id":"job123456789","status":"$jobStatus","status_message":"ok","device_family":"heycyan",
            "wake_phrase":"Hey Luna","tone_slots":["power_on"],"expected_assets":[],"gates":null,"artifact":null,"created_at":"2026-11-02"}"""

        override suspend fun apiBytes(method: String, path: String, contentType: String, headers: Map<String, String>, bytes: ByteArray): HttpResult {
            calls += "$method $path"
            puts += AssetPut(path, contentType, headers, bytes.size)
            jobStatus = "uploading"
            return HttpResult(200, """{"asset":{"slot":"${path.substringAfterLast('/')}"},"job":${job()}}""")
        }

        override fun sha256Hex(bytes: ByteArray) = "a".repeat(64)
        /** A 2 s WAV: far over the slot's firmware capacity, well under the server's 1 MiB tone cap. */
        override suspend fun readDocument(ref: String) = PickedDocument("chime.wav", "audio/wav", ByteArray(64_044) { 1 })

        override fun micCapture(family: CustomizationFamily) = object : GlassesMicCapture {
            override suspend fun record(maxMs: Long, stop: Deferred<Unit>, onPcm: (ByteArray) -> Unit): ByteArray {
                val pcm = tone(1_300)
                onPcm(pcm.copyOf(640))
                return pcm
            }
        }

        var wifiFileRequired = false
        val installs = mutableListOf<Pair<String, String?>>()
        override suspend fun installFirmware(ref: String, glasses: GlassesFirmwareInfo, progress: (String) -> Unit, wifiRef: String?): String {
            installs += ref to wifiRef
            if (wifiFileRequired && wifiRef == null) throw WifiFirmwareFileNeeded()
            return "Installed"
        }

        companion object {
            const val CONFIG = """{"enabled":true,"eligible":true,"ineligible_reason":null,"consent_version":"2026-11-17",
                "supported":true,"review_required":false,"review_max_days":30,"tone_slots":[{"id":"power_on","label":"Power on","max_bytes":2976,"format":"wts","max_duration_ms_est":3718}],
                "options_supported":{"disable_led_flash":true,"mute_shutter":false},
                "wake_word":{"supported":true,"languages":["en","pt"],"phonemes_note":null},
                "wake_languages":[{"code":"en","max_chars":32,"max_words":4,"min_letters":4},{"code":"pt","max_chars":32,"max_words":4,"min_letters":4}],
                "wake_samples":{"min":8,"max":12,"max_bytes":393216,"duration_ms":{"min":300,"max":10000}},
                "tones":{"slots":["power_on","wake_ack"],"max_bytes":1048576,"content_types":["audio/wav","audio/mpeg"]},
                "uploads":{"job_max_bytes":8388608}}"""

            /** 16 kHz PCM16 sine at -6 dBFS. */
            fun tone(ms: Int): ByteArray {
                val n = ms * 16
                return ByteArray(n * 2).also { out ->
                    for (i in 0 until n) {
                        val v = (16_000 * sin(2 * PI * 440 * i / 16_000.0)).toInt()
                        out[2 * i] = v.toByte()
                        out[2 * i + 1] = (v shr 8).toByte()
                    }
                }
            }
        }
    }

    @Test
    fun plansWithoutCustomizationAreLockedWithAnUpgradeButton() = runTest(dispatcher) {
        val effects = mutableListOf<ScreenEffect>()
        val vm = GlassesCustomizationViewModel(FakePlatform(plan = "cheap"), dispatcher)
        backgroundScope.launch(dispatcher) { vm.effectFlow.toList(effects) }

        vm.toggleExpanded()
        assertEquals(CustomizationPhase.LOCKED, vm.state.value.phase)
        vm.upgrade()
        assertEquals(listOf<ScreenEffect>(OpenCustomizationUpgrade), effects)
    }

    @Test
    fun recordedSamplesTonesAndOptionsAreUploadedAndSubmitted() = runTest(dispatcher) {
        val platform = FakePlatform().apply { glasses = this@GlassesCustomizationViewModelTest.glasses }
        val vm = GlassesCustomizationViewModel(platform, dispatcher)

        vm.toggleExpanded()
        val ready = vm.state.value
        assertEquals(CustomizationPhase.READY, ready.phase)
        assertEquals(listOf("power_on"), ready.tones.map { it.id })
        assertEquals("Plays up to about 3.7 s; longer sounds are shortened to fit.", ready.tones.single().hint)
        assertTrue(ready.showDisableLed && !ready.showMuteShutter)
        assertEquals(listOf("en", "pt"), ready.wakeLanguages)

        vm.setWakePhrase("Hey Luna")
        repeat(8) { vm.recordSample() }
        assertEquals(8, vm.state.value.samples.size)
        assertEquals(1_000L, vm.state.value.samples.first().durationMs) // 300 ms trimmed from each take
        vm.onTonePicked("power_on", "content://tone")
        vm.setDisableLed(true)
        vm.setAccessibilityAttested(true)
        vm.setAttestedCountry("Brazil")
        vm.setConsent(true)
        vm.submit()
        vm.acceptRisk("Experimental firmware\nYou agree.")

        val created = Json.parseToJsonElement(platform.bodies.getValue("POST /api/customization/jobs")).jsonObject
        assertEquals("heycyan", created["device_family"]!!.jsonPrimitive.content)
        assertEquals("A4:C1:38:0B:5E:7F", created["unitMac"]!!.jsonPrimitive.content)
        assertEquals("2.0.1", created["ble_firmware_version"]!!.jsonPrimitive.content)
        assertNull(created["device_model_code"], "no model code was reported, so none is sent")
        assertEquals("8", created["wake_sample_count"]!!.jsonPrimitive.content)
        assertEquals("true", created["options"]!!.jsonObject["disable_led_flash"]!!.jsonPrimitive.content)
        assertEquals("2026-11-17", created["consent"]!!.jsonObject["version"]!!.jsonPrimitive.content)
        // Exactly what the popup showed goes with the request, as proof of what the user accepted.
        val risk = created["experimental_firmware"]!!.jsonObject
        assertEquals("true", risk["accepted"]!!.jsonPrimitive.content)
        assertEquals(CustomizationJson.RISK_VERSION, risk["version"]!!.jsonPrimitive.content)
        assertEquals("Experimental firmware\nYou agree.", risk["text"]!!.jsonPrimitive.content)
        val accessibility = created["accessibility"]!!.jsonObject
        assertEquals("true", accessibility["attestation"]!!.jsonPrimitive.content)
        assertEquals("Brazil", accessibility["attested_country"]!!.jsonPrimitive.content)
        assertEquals(CustomizationJson.ACCESSIBILITY_CONSENT_VERSION, accessibility["consent_version"]!!.jsonPrimitive.content)
        // Each asset goes straight to the relay: PUT /jobs/{id}/assets/{slot}, raw bytes, sha + duration headers.
        val base = "/api/customization/jobs/job123456789/assets/"
        assertEquals((1..8).map { base + "wake_0$it" } + (base + "power_on"), platform.puts.map { it.path })
        assertEquals(
            AssetPut(base + "wake_01", "audio/wav", mapOf("X-Content-SHA256" to "a".repeat(64), "X-Duration-Ms" to "1000"), 44 + 32_000),
            platform.puts.first(),
        )
        // The slot's 2976-B firmware capacity is not an upload limit; tones carry no duration.
        assertEquals(AssetPut(base + "power_on", "audio/wav", mapOf("X-Content-SHA256" to "a".repeat(64)), 64_044), platform.puts.last())
        assertTrue(platform.calls.none { it.endsWith("/upload-urls") })
        assertTrue("POST /api/customization/jobs/job123456789/submit" in platform.calls)
        val after = vm.state.value
        assertEquals(emptyList(), after.samples)
        assertEquals("queued", after.jobs.single().status)
        assertTrue(after.progress!!.startsWith("Sent"))
    }

    @Test
    fun theReportedModelCodeSelectsTheConfigAndGoesWithTheRequest() = runTest(dispatcher) {
        val eyevue = GlassesFirmwareInfo(
            CustomizationFamily.EYEVUE, "S3_C1", "S3CY02", "1.3.6", null, "1.3.6", unitMac = "A4:C1:38:0B:5E:7F",
            identity = GlassesIdentity(deviceModelCode = "S3CY02", cameraVersion = "1.3.6"),
        )
        val platform = FakePlatform().apply { glasses = eyevue }
        val vm = GlassesCustomizationViewModel(platform, dispatcher)

        vm.toggleExpanded()
        val configPath = platform.paths.first { it.startsWith("/api/customization/config") }
        assertTrue("device_model_code=S3CY02" in configPath, configPath)
        assertTrue("device_family=eyevue" in configPath, configPath)

        vm.onTonePicked("power_on", "content://tone")
        vm.setConsent(true)
        vm.submit()
        vm.acceptRisk("Experimental firmware\nYou agree.")
        val created = Json.parseToJsonElement(platform.bodies.getValue("POST /api/customization/jobs")).jsonObject
        assertEquals("S3CY02", created["device_model_code"]!!.jsonPrimitive.content)
        assertEquals("1.3.6", created["camera_version"]!!.jsonPrimitive.content)
    }

    @Test
    fun lightAndSoundOptionsNeedTheAccessibilityDeclarationAndWaitForAPerson() = runTest(dispatcher) {
        val platform = FakePlatform().apply {
            glasses = this@GlassesCustomizationViewModelTest.glasses
            submitStatus = "awaiting_accessibility_verification"
        }
        val vm = GlassesCustomizationViewModel(platform, dispatcher)
        vm.toggleExpanded()
        vm.setDisableLed(true)
        vm.setConsent(true)
        assertTrue(vm.state.value.capturesCue)
        assertFalse(vm.state.value.canSubmit, "the declaration is required while the light or sound option is on")
        vm.submit()
        assertTrue(platform.calls.none { it.startsWith("POST ") }, "nothing may be sent without the declaration: ${platform.calls}")

        vm.setAccessibilityAttested(true)
        vm.setAttestedCountry("Brazil")
        vm.submit()
        vm.acceptRisk("Experimental firmware\nYou agree.")
        val after = vm.state.value
        assertFalse(after.accessibilityAttested, "the declaration is per request")
        val job = after.jobs.single()
        assertEquals("Waiting for accessibility check", job.statusLabel)
        assertEquals("job123456789", job.requestCode)
        assertTrue(job.active)
        val expected = "Email proof of your visual impairment to suporte_tech@cyanbridgelabs.com with your request code job123456789. " +
            "A person checks it before anything is built."
        assertEquals(expected, job.message)
        assertEquals("Sent. Request code: job123456789. $expected", after.progress)

        // The user types or picks the country; without one nothing is sent.
        val noCountry = FakePlatform().apply { glasses = this@GlassesCustomizationViewModelTest.glasses }
        val vm2 = GlassesCustomizationViewModel(noCountry, dispatcher)
        vm2.toggleExpanded()
        vm2.setDisableLed(true)
        vm2.setAccessibilityAttested(true)
        vm2.setConsent(true)
        assertFalse(vm2.state.value.canSubmit)
        vm2.submit()
        assertTrue(noCountry.calls.none { it.startsWith("POST ") })
        assertEquals(listOf("Brazil", "Brunei"), CountryNames.matching("br"))
        assertEquals(emptyList(), CountryNames.matching("brazil"))
    }

    @Test
    fun aBundleWithoutItsWifiFileAsksForTheSeparateSwuAndInstallsBoth() = runTest(dispatcher) {
        val effects = mutableListOf<ScreenEffect>()
        val platform = FakePlatform().apply { glasses = this@GlassesCustomizationViewModelTest.glasses; wifiFileRequired = true }
        val vm = GlassesCustomizationViewModel(platform, dispatcher)
        backgroundScope.launch(dispatcher) { vm.effectFlow.toList(effects) }

        vm.onFirmwarePicked("content://bundle.zip")
        assertEquals(GlassesCustomizationViewModel.WIFI_FILE_NEEDED, vm.state.value.installStatus)
        effects.filterIsInstance<ScreenDialog>().single().positive!!.onClick!!.invoke()
        assertTrue(PickCustomWifiFirmware in effects)

        vm.onWifiFirmwarePicked("content://led.swu")
        assertEquals(listOf("content://bundle.zip" to null, "content://bundle.zip" to "content://led.swu"), platform.installs)
        assertEquals("Installed", vm.state.value.installStatus)
    }

    @Test
    fun withoutTheUnitMacNothingIsSentAndTheCardSaysWhy() = runTest(dispatcher) {
        val platform = FakePlatform().apply { glasses = this@GlassesCustomizationViewModelTest.glasses.copy(unitMac = null) }
        val vm = GlassesCustomizationViewModel(platform, dispatcher)

        vm.toggleExpanded()
        assertEquals(CustomizationPhase.READY, vm.state.value.phase)
        vm.setDisableLed(true)
        vm.setAccessibilityAttested(true)
        vm.setAttestedCountry("Brazil")
        vm.setConsent(true)
        vm.submit()

        assertTrue(platform.calls.none { it.startsWith("POST ") }, "no job may be created: ${platform.calls}")
        assertEquals(GlassesCustomizationViewModel.UNIT_MAC_MISSING, vm.state.value.progress)
        assertFalse(vm.state.value.busy)
        assertFalse(vm.state.value.riskNotice, "a request that cannot be sent does not ask for the risks")
    }

    @Test
    fun nothingIsSentBeforeTheExperimentalFirmwareRisksAreAccepted() = runTest(dispatcher) {
        val platform = FakePlatform().apply { glasses = this@GlassesCustomizationViewModelTest.glasses }
        val vm = GlassesCustomizationViewModel(platform, dispatcher)
        fun sent() = platform.calls.filter { it.startsWith("POST ") || it.startsWith("PUT ") } + platform.puts.map { it.path }
        vm.toggleExpanded()

        vm.setConsent(true)
        vm.onTonePicked("power_on", "content://tone")
        vm.acceptRisk("Experimental firmware\nYou agree.")
        assertEquals(emptyList(), sent(), "accepting counts only while the popup is open")

        vm.submit()
        assertTrue(vm.state.value.riskNotice)
        assertEquals(emptyList(), sent())

        vm.dismissRisk()
        assertFalse(vm.state.value.riskNotice)
        assertEquals(emptyList(), sent())
        assertTrue(vm.state.value.canSubmit, "the request is kept, ready to send")

        vm.submit()
        vm.acceptRisk("Experimental firmware\nYou agree.")
        assertFalse(vm.state.value.riskNotice)
        assertTrue("POST /api/customization/jobs/job123456789/submit" in platform.calls)

        // Asked again for the next request.
        vm.onTonePicked("power_on", "content://tone")
        vm.setConsent(true)
        vm.submit()
        assertTrue(vm.state.value.riskNotice)
    }

    @Test
    fun aRefusedUnitMacFromTheServerIsExplained() = runTest(dispatcher) {
        val platform = FakePlatform().apply {
            glasses = this@GlassesCustomizationViewModelTest.glasses
            createStatus = 400
            createError = """{"error":"unit_mac_invalid","message":"unitMac must be a Bluetooth address","field":"unitMac"}"""
        }
        val vm = GlassesCustomizationViewModel(platform, dispatcher)

        vm.toggleExpanded()
        vm.setDisableLed(true)
        vm.setAccessibilityAttested(true)
        vm.setAttestedCountry("Brazil")
        vm.setConsent(true)
        vm.submit()
        vm.acceptRisk("Experimental firmware\nYou agree.")

        assertEquals(GlassesCustomizationViewModel.UNIT_MAC_MISSING, vm.state.value.progress)
    }

    @Test
    fun subscriptionRequiredFromTheServerLocksTheCardAndOffersTheUpgrade() = runTest(dispatcher) {
        val effects = mutableListOf<ScreenEffect>()
        val platform = FakePlatform().apply {
            glasses = this@GlassesCustomizationViewModelTest.glasses
            createStatus = 403
        }
        val vm = GlassesCustomizationViewModel(platform, dispatcher)
        backgroundScope.launch(dispatcher) { vm.effectFlow.toList(effects) }
        vm.toggleExpanded()
        vm.setDisableLed(true)
        vm.setAccessibilityAttested(true)
        vm.setAttestedCountry("Brazil")
        vm.setConsent(true)
        vm.submit()
        vm.acceptRisk("Experimental firmware\nYou agree.")

        assertEquals(CustomizationPhase.LOCKED, vm.state.value.phase)
        val dialog = effects.filterIsInstance<ScreenDialog>().single()
        assertEquals("Glasses customization: Standard or Max Required", dialog.title)
        dialog.positive!!.onClick!!.invoke()
        assertEquals(OpenCustomizationUpgrade, effects.last())
    }

    @Test
    fun aRelayWithoutTheCustomizationApiSaysTheServiceIsNotOpen() = runTest(dispatcher) {
        val vm = GlassesCustomizationViewModel(FakePlatform().apply { apiDeployed = false }, dispatcher)
        vm.toggleExpanded()

        assertEquals(CustomizationJson.SERVICE_NOT_OPEN, vm.state.value.statusText)
    }

    @Test
    fun anUnknownBaseFirmwareIsSentForReviewAndOnlyRefusedWithoutReview() = runTest(dispatcher) {
        val platform = FakePlatform().apply {
            glasses = this@GlassesCustomizationViewModelTest.glasses
            config = FakePlatform.CONFIG.replace("\"supported\":true,\"review_required\":false", "\"supported\":false,\"review_required\":true")
            submitStatus = "awaiting_base_firmware"
        }
        val vm = GlassesCustomizationViewModel(platform, dispatcher)
        vm.toggleExpanded()
        val ready = vm.state.value
        assertEquals(CustomizationPhase.READY, ready.phase)
        assertEquals(
            "We don't have your firmware version (HeyCyan W610 · BLE 2.0.1 · Wi-Fi 1.2.3) yet. You can still send your request: " +
                "we will review the version and email you, usually within a few days. Your recordings are kept for at most 30 days while we review.",
            ready.reviewNotice,
        )

        vm.setDisableLed(true)
        vm.setAccessibilityAttested(true)
        vm.setAttestedCountry("Brazil")
        vm.setConsent(true)
        vm.submit()
        vm.acceptRisk("Experimental firmware\nYou agree.")
        val after = vm.state.value
        assertTrue(after.progress!!.contains("we will review it and email you"), after.progress)
        assertEquals("Waiting for firmware version review", after.jobs.single().statusLabel)
        assertEquals("job123456789", after.jobs.single().requestCode)
        assertTrue(after.jobs.single().active)

        platform.config = FakePlatform.CONFIG.replace("\"supported\":true,\"review_required\":false", "\"supported\":false,\"review_required\":false")
        vm.refresh()
        assertEquals(CustomizationPhase.UNSUPPORTED, vm.state.value.phase)
        assertNull(vm.state.value.reviewNotice)
    }

    @Test
    fun reviewOutcomesAreShownInTheBuildRow() {
        fun row(fields: String) = GlassesCustomizationViewModel.jobUi(
            CustomizationJson.parseJobEnvelope(
                """{"job":{"id":"job123456789","device_family":"heycyan","ble_firmware_version":"2.0.1","wifi_firmware_version":"1.2.3",$fields}}""",
            ),
        )
        val declined = row(
            """"status":"declined","status_message":"Declined: this model cannot be customized yet. Your recordings were deleted.",
            "base_firmware_status":"declined","base_ble_firmware_version":null,"decline_reason":"this model cannot be customized yet"""",
        )
        assertEquals(listOf("Declined", "Declined: this model cannot be customized yet. Your recordings were deleted."), listOf(declined.statusLabel, declined.message))
        assertTrue(!declined.active && declined.baseNote == null)
        // Without a status_message the reason still reaches the user.
        assertEquals("Reason: Too old. Your recordings were deleted.", row(""""status":"declined","decline_reason":"Too old"""").message)

        val mapped = row(
            """"status":"emailed","status_message":"Emailed","base_firmware_status":"mapped",
            "base_ble_firmware_version":"2.0.4","base_wifi_firmware_version":"1.2.5","review_expires_at":null""",
        )
        assertEquals("Built on firmware 2.0.4 (an update from your 2.0.1). Installing it updates your glasses to that version.", mapped.baseNote)
        assertNull(row(""""status":"queued","base_firmware_status":"catalog","base_ble_firmware_version":"2.0.1"""").baseNote)
    }
}
