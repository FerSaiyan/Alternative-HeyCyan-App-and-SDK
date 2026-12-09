package com.fersaiyan.cyanbridge.shared.ui.onboarding

import androidx.compose.ui.unit.dp
import kotlin.test.Test
import kotlin.test.assertEquals

/** The voice enrollment wave: full on tall phones, smaller on short ones (iPhone 16e setup), none when cramped. */
class VoiceWaveSizeTest {
    @Test
    fun tallScreensKeepTheFullWave() {
        assertEquals(VoiceWaveSize.FULL, voiceWaveSize(520.dp, 1f))
        assertEquals(VoiceWaveSize.FULL, voiceWaveSize(700.dp, 1.3f))
    }

    @Test
    fun shortScreensGetASmallerWave() {
        // About what an iPhone 16e leaves during setup.
        assertEquals(VoiceWaveSize.SMALL, voiceWaveSize(503.dp, 1f))
        assertEquals(VoiceWaveSize.SMALL, voiceWaveSize(420.dp, 1f))
    }

    @Test
    fun crampedScreensAndLargeFontsHideIt() {
        assertEquals(VoiceWaveSize.HIDDEN, voiceWaveSize(419.dp, 1f))
        assertEquals(VoiceWaveSize.HIDDEN, voiceWaveSize(800.dp, 1.31f))
    }
}
