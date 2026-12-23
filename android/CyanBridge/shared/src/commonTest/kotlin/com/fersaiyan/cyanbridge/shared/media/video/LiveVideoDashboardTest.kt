package com.fersaiyan.cyanbridge.shared.media.video

import com.fersaiyan.cyanbridge.bridge.core.GlassesConnectionControl
import com.fersaiyan.cyanbridge.shared.devices.GlassesFamilyProfile
import com.fersaiyan.cyanbridge.shared.devices.GlassesFamilyProfiles
import com.fersaiyan.cyanbridge.shared.glasses.GlassesDashboardUiState
import com.fersaiyan.cyanbridge.shared.glasses.GlassesDevice
import com.fersaiyan.cyanbridge.shared.glasses.LivePreviewUiState
import com.fersaiyan.cyanbridge.shared.glasses.withIosFamilyGating
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class LiveVideoDashboardTest {
    private class Device(override val profile: GlassesFamilyProfile, override val liveVideo: GlassesLiveVideoSource?) : GlassesDevice {
        override val connection = object : GlassesConnectionControl {
            override fun scan() = Unit
            override fun reconnect() = Unit
            override fun disconnect() = Unit
        }
    }

    private val source = object : GlassesLiveVideoSource {
        override suspend fun open(onStep: (LiveVideoStep) -> Unit) = LiveVideoEndpoint(listOf("rtsp://h/live"), LiveVideoStreamProfile())
        override suspend fun close() = Unit
    }

    @Test
    fun theSectionAndTheLiveVideoChoiceFollowTheGlasses() {
        val section = LivePreviewUiState(isAvailable = true, title = "Live video")
        val state = GlassesDashboardUiState()
        val eyevue = state.withIosFamilyGating(Device(GlassesFamilyProfiles.eyevue, source), section)
        assertEquals(section, eyevue.livePreview)
        assertFalse(eyevue.geminiLivePeriodicPhotos)
        // Changing to glasses without it hides both again.
        val other = eyevue.withIosFamilyGating(Device(GlassesFamilyProfiles.memoMind, null))
        assertFalse(other.livePreview.isAvailable)
        assertTrue(other.geminiLivePeriodicPhotos)
    }

    @Test
    fun aSidewaysCameraGivesAnUprightPictureBox() {
        val eyevue = LiveVideoState.Playing(640, 360, LiveVideoStreamProfile.EYEVUE)
        assertEquals(360f / 640f, LiveVideoPresentation.aspectRatio(eyevue))
        assertEquals(4f / 3f, LiveVideoPresentation.aspectRatio(LiveVideoState.Playing(1600, 1200, LiveVideoStreamProfile.HEYCYAN)))
        assertEquals(4f / 3f, LiveVideoPresentation.aspectRatio(LiveVideoState.Playing(0, 0, LiveVideoStreamProfile.EYEVUE)))
    }
}
