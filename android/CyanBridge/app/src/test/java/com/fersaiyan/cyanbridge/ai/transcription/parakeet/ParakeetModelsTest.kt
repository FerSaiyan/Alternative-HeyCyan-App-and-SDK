package com.fersaiyan.cyanbridge.ai.transcription.parakeet

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.fersaiyan.cyanbridge.shared.prefs.AgentPrefs.ParakeetTranscription
import com.fersaiyan.cyanbridge.shared.prefs.get
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class ParakeetModelsTest {
    private lateinit var context: Context

    @Before fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        ParakeetModels.clearFallback(context)
    }

    @Test fun `an NPU open the process did not survive sends the phone to the CPU for good`() {
        ParakeetModels.markOpening(context, ParakeetModels.Encoder.NPU) // ...and the process was killed here
        assertEquals(ParakeetModels.Encoder.CPU, ParakeetModels.plan(context).encoder)
        assertNull(ParakeetTranscription.openingEncoder[context])
        assertEquals("CPU", ParakeetTranscription.encoderFallback[context])
    }

    @Test fun `a finished open leaves no mark`() {
        ParakeetModels.markOpening(context, ParakeetModels.Encoder.NPU)
        ParakeetModels.markOpening(context, null)
        ParakeetModels.plan(context)
        assertNull(ParakeetTranscription.encoderFallback[context])
    }

    @Test fun `phones without an NPU build use the CPU file`() {
        val plan = ParakeetModels.plan(context)
        assertEquals(ParakeetModels.Encoder.CPU, plan.encoder)
        assertEquals(ParakeetModels.CPU, plan.encoderFile)
    }
}
