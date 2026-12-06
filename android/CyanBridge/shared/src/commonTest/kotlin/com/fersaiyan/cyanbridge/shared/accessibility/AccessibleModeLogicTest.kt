package com.fersaiyan.cyanbridge.shared.accessibility

import com.fersaiyan.cyanbridge.shared.assistant.AssistantAnswer
import com.fersaiyan.cyanbridge.shared.assistant.AssistantAnswerLog
import com.fersaiyan.cyanbridge.shared.assistant.spokenText
import com.fersaiyan.cyanbridge.shared.devices.DeviceClass
import com.fersaiyan.cyanbridge.shared.devices.GlassesFinder
import com.fersaiyan.cyanbridge.shared.devices.GlassesFinder.ConnectStep
import com.fersaiyan.cyanbridge.shared.devices.ScannedDevice
import com.fersaiyan.cyanbridge.shared.glasses.GlassesDashboardUiState
import com.fersaiyan.cyanbridge.shared.platform.createPlatformPreferences
import com.fersaiyan.cyanbridge.shared.ui.accessible.AssistantNotice
import com.fersaiyan.cyanbridge.shared.ui.accessible.GlassesLink
import com.fersaiyan.cyanbridge.shared.ui.accessible.assistantNotice
import com.fersaiyan.cyanbridge.shared.ui.accessible.glassesLink
import com.fersaiyan.cyanbridge.shared.ui.accessible.hasKnownGlasses
import com.fersaiyan.cyanbridge.shared.ui.localmodels.ProcessorKind
import com.fersaiyan.cyanbridge.shared.ui.localmodels.deviceRamGb
import com.fersaiyan.cyanbridge.shared.ui.localmodels.processorKind
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The logic behind accessible mode: the setup question, the answer list and the glasses search. */
class AccessibleModeLogicTest {
    private fun prefs(name: String) = createPlatformPreferences("accessible_mode_test_$name").also { it.clear() }

    @Test
    fun setupAsksEveryoneOnceThenOnlyScreenReaderUsers() {
        val fresh = prefs("ask")
        assertTrue(UsagePurposePreferences.shouldAsk(fresh, setupCompleted = false, screenReaderRunning = false))
        assertTrue(UsagePurposePreferences.shouldAsk(fresh, setupCompleted = false, screenReaderRunning = true))
        // Users who finished setup in an older version are not stopped, unless a screen reader is on.
        assertFalse(UsagePurposePreferences.shouldAsk(fresh, setupCompleted = true, screenReaderRunning = false))
        assertTrue(UsagePurposePreferences.shouldAsk(fresh, setupCompleted = true, screenReaderRunning = true))

        UsagePurposePreferences.choose(fresh, UsagePurpose.STANDARD)
        assertFalse(UsagePurposePreferences.shouldAsk(fresh, setupCompleted = false, screenReaderRunning = true))
        assertFalse(UsagePurposePreferences.shouldAsk(fresh, setupCompleted = true, screenReaderRunning = true))
    }

    @Test
    fun eachPurposeSetsVisionAssistance() {
        val expected = mapOf(
            UsagePurpose.BLIND to true,
            UsagePurpose.LOW_VISION to true,
            UsagePurpose.STANDARD to false,
            UsagePurpose.NOT_SAID to false,
        )
        expected.forEach { (purpose, enabled) ->
            val store = prefs("purpose_${purpose.name}")
            UsagePurposePreferences.choose(store, purpose)
            assertEquals(purpose, UsagePurposePreferences.purpose(store))
            assertEquals(enabled, VisionAssistancePreferences.isEnabled(store), purpose.name)
        }
    }

    @Test
    fun initialSelectionNeverChoosesForASightedUser() {
        val store = prefs("initial")
        assertNull(UsagePurposePreferences.initialSelection(store, screenReaderRunning = false))
        assertEquals(UsagePurpose.BLIND, UsagePurposePreferences.initialSelection(store, screenReaderRunning = true))
        UsagePurposePreferences.choose(store, UsagePurpose.LOW_VISION)
        assertEquals(UsagePurpose.LOW_VISION, UsagePurposePreferences.initialSelection(store, screenReaderRunning = true))
        assertNull(UsagePurpose.fromRaw("SOMETHING_ELSE"))
    }

    @Test
    fun answersAreNewestFirstMergedAndCapped() {
        val first = AssistantAnswer("A red door.", question = "What is this?", aboutPhoto = true, timestamp = 1_000)
        val second = AssistantAnswer("It is sunny.", timestamp = 120_000)
        var list = AssistantAnswerLog.withAnswer(emptyList(), first)
        list = AssistantAnswerLog.withAnswer(list, second)
        assertEquals(listOf("It is sunny.", "A red door."), list.map { it.answer })

        // The same answer shown and then spoken: one entry, which keeps the question it lacked.
        val spokenAgain = AssistantAnswer("It is sunny.", question = "Weather?", timestamp = 125_000)
        list = AssistantAnswerLog.withAnswer(list, spokenAgain)
        assertEquals(2, list.size)
        assertEquals("Weather?", list.first().question)

        // Asked again much later: a new entry.
        list = AssistantAnswerLog.withAnswer(list, spokenAgain.copy(timestamp = 600_000))
        assertEquals(3, list.size)

        val capped = (1..40).fold(emptyList<AssistantAnswer>()) { acc, i ->
            AssistantAnswerLog.withAnswer(acc, AssistantAnswer("answer $i", timestamp = i * 100_000L), max = 30)
        }
        assertEquals(30, capped.size)
        assertEquals("answer 40", capped.first().answer)
    }

    @Test
    fun answersSurviveStorageAndBadDataIsIgnored() {
        val answers = listOf(AssistantAnswer("Two cups.", "How many?", aboutPhoto = true, timestamp = 42))
        assertEquals(answers, AssistantAnswerLog.decode(AssistantAnswerLog.encode(answers)))
        assertEquals(emptyList(), AssistantAnswerLog.decode("not json"))
        assertEquals(emptyList(), AssistantAnswerLog.decode(null))
    }

    @Test
    fun markdownIsNotReadAloud() {
        assertEquals("Bold and code", spokenText("**Bold** and `code`"))
        assertEquals("Title", spokenText("## Title"))
    }

    private fun device(mac: String, name: String?, type: DeviceClass, rssi: Int = -50, chosen: DeviceClass? = null) =
        ScannedDevice(mac, name, rssi, type, chosen, userOverridden = chosen != null)

    @Test
    fun searchListsGlassesFirstInAFixedOrder() {
        val devices = listOf(
            device("03", "M02_3300", DeviceClass.HEY_CYAN, rssi = -40),
            device("01", "AirPods", DeviceClass.GENERIC_AUDIO),
            device("02", "Mentra Live", DeviceClass.MENTRA_LIVE, rssi = -80),
            device("04", null, DeviceClass.UNKNOWN),
            device("05", "Galaxy Watch", DeviceClass.UNKNOWN),
            // A device the user said is HeyCyan counts as glasses.
            device("06", "Mystery", DeviceClass.UNKNOWN, chosen = DeviceClass.HEY_CYAN),
        )
        val (glasses, others) = GlassesFinder.split(devices)
        assertEquals(listOf("M02_3300", "Mentra Live", "Mystery"), glasses.map { it.advertisedName })
        assertEquals(listOf("AirPods", "Galaxy Watch", null), others.map { it.advertisedName })
        // Signal changes do not reorder the list.
        val again = GlassesFinder.split(devices.map { it.copy(rssi = -100 - it.rssi) }.reversed()).first
        assertEquals(glasses.map { it.macAddress }, again.map { it.macAddress })
    }

    @Test
    fun oneTapConnectsKnownGlassesAndAsksOnlyForUnknownDevices() {
        assertEquals(ConnectStep.Protocol(DeviceClass.HEY_CYAN), GlassesFinder.connectStep(device("1", "M02_3300", DeviceClass.HEY_CYAN)))
        assertEquals(ConnectStep.Protocol(DeviceClass.EYEVUE), GlassesFinder.connectStep(device("2", "EyeVue", DeviceClass.EYEVUE)))
        assertEquals(ConnectStep.AsDetected(DeviceClass.MENTRA_LIVE), GlassesFinder.connectStep(device("3", "Mentra", DeviceClass.MENTRA_LIVE)))
        assertEquals(ConnectStep.MetaPairing, GlassesFinder.connectStep(device("4", "Ray-Ban", DeviceClass.META_RAYBAN)))
        assertEquals(ConnectStep.AskType, GlassesFinder.connectStep(device("5", "Thing", DeviceClass.UNKNOWN)))
        assertEquals(ConnectStep.AskType, GlassesFinder.connectStep(device("6", "Buds", DeviceClass.GENERIC_AUDIO)))
    }

    @Test
    fun signalIsToldInWords() {
        assertEquals(GlassesFinder.Signal.STRONG, GlassesFinder.signal(-55))
        assertEquals(GlassesFinder.Signal.MEDIUM, GlassesFinder.signal(-70))
        assertEquals(GlassesFinder.Signal.WEAK, GlassesFinder.signal(-90))
    }

    @Test
    fun connectionLabelsAreUnderstood() {
        assertEquals(GlassesLink.CONNECTED, glassesLink("Connected"))
        assertEquals(GlassesLink.CONNECTING, glassesLink("Connecting…"))
        assertEquals(GlassesLink.CONNECTING, glassesLink("Connecting to M02_3300"))
        assertEquals(GlassesLink.DISCONNECTED, glassesLink("Disconnected"))
        assertEquals(GlassesLink.DISCONNECTED, glassesLink("Bluetooth unavailable"))
        assertFalse(hasKnownGlasses(GlassesDashboardUiState()))
        assertTrue(hasKnownGlasses(GlassesDashboardUiState(deviceClassLabel = "HeyCyan")))
    }

    @Test
    fun localModelsReadTheDeviceMemoryAndProcessorKinds() {
        assertEquals(4.0, deviceRamGb("iPhone · 4 GB RAM (simulated Pro Max)"))
        assertEquals(7.6, deviceRamGb("arm64-v8a • 7.6 GB RAM • 12.34 GB free"))
        assertNull(deviceRamGb(""))
        assertEquals(ProcessorKind.GPU, processorKind("GPU (Metal)"))
        assertEquals(ProcessorKind.GPU, processorKind("GPU"))
        assertEquals(ProcessorKind.CPU, processorKind("CPU"))
        assertEquals(ProcessorKind.NPU, processorKind("NPU"))
        assertEquals(ProcessorKind.OTHER, processorKind("Auto"))
    }

    @Test
    fun assistantFailuresBecomeShortNotices() {
        assertEquals(AssistantNotice.SIGN_IN, assistantNotice("AI request failed: authentication_required: Autenticação necessária."))
        assertEquals(AssistantNotice.NO_QUESTION, assistantNotice("No question heard. Tap Test voice and speak after \"Ask.\""))
        assertEquals(AssistantNotice.GLASSES_BUSY, assistantNotice("Image question was rejected by the glasses (they may be busy)"))
        assertEquals(AssistantNotice.NO_PHOTO, assistantNotice("No photo from the glasses"))
        assertEquals(AssistantNotice.ANSWER_FAILED, assistantNotice("AI request failed: timeout"))
        assertNull(assistantNotice("It is sunny."))
        assertNull(assistantNotice("(none)"))
    }
}
