package com.fersaiyan.cyanbridge.shared.platform

import platform.AVFAudio.AVAudioSessionPortBluetoothHFP
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** The glasses listed twice in Settings ▸ Bluetooth: which HFP input is their microphone. */
class GlassesHfpInputTest {
    private val stale = AudioPort("11:22:33:44:55:66-tsco", "M02_3300", GlassesHfpInput.HFP)
    private val live = AudioPort("AA:BB:CC:DD:EE:FF-tsco", "M02_3300", GlassesHfpInput.HFP)
    private val phone = AudioPort("Built-In Microphone", "iPhone Microphone", "MicrophoneBuiltIn", "Bottom")

    @Test
    fun theConstantIsIosPortType() {
        assertEquals(AVAudioSessionPortBluetoothHFP, GlassesHfpInput.HFP)
    }

    @Test
    fun theInputAlreadyInTheRouteWins() {
        val choice = GlassesHfpInput.choose(listOf(phone, stale, live), routeInputs = listOf(live), routeOutputs = emptyList())
        assertEquals(live, choice?.port)
        assertEquals("already the route's input", choice?.reason)
    }

    @Test
    fun elseTheOneOfTheSameDeviceAsTheBluetoothOutput() {
        val a2dp = AudioPort("aa:bb:cc:dd:ee:ff-tacl", "M02_3300", "BluetoothA2DPOutput")
        val choice = GlassesHfpInput.choose(listOf(live, stale), routeInputs = listOf(phone), routeOutputs = listOf(a2dp))
        assertEquals(live, choice?.port)
    }

    @Test
    fun elseTheLastListed() {
        assertEquals(live, GlassesHfpInput.choose(listOf(stale, live), emptyList(), emptyList())?.port)
        assertEquals("the only HFP input", GlassesHfpInput.choose(listOf(phone, stale), emptyList(), emptyList())?.reason)
    }

    @Test
    fun aSilentInputIsSkippedAndWithoutAnotherThereIsNoChoice() {
        val choice = GlassesHfpInput.choose(listOf(stale, live), routeInputs = listOf(live), routeOutputs = emptyList(), excluding = setOf(live.uid))
        assertEquals(stale, choice?.port)
        assertNull(GlassesHfpInput.choose(listOf(phone, live), emptyList(), emptyList(), excluding = setOf(live.uid)))
        assertNull(GlassesHfpInput.choose(listOf(phone), emptyList(), emptyList()))
    }
}
