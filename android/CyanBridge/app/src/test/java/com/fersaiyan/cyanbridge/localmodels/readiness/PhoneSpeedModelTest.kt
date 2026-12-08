package com.fersaiyan.cyanbridge.localmodels.readiness

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PhoneSpeedModelTest {
    private fun probe(
        prefillTokPerS: Double,
        decodeTokPerS: Double,
        audioMs: Long? = null,
        photoMs: Long? = null,
        family: String = "gemma",
        visionBackend: String? = "CPU",
        hearsAudio: Boolean = true,
        recurrent: Boolean = false,
    ) = SpeedProbeResult(
        modelId = "m", family = family, textBackend = "CPU", visionBackend = visionBackend, hearsAudio = hearsAudio, recurrent = recurrent,
        promptTokens = 120, prefillMs = (120_000 / prefillTokPerS).toLong(),
        decodeTokens = 8, decodeMs = (8_000 / decodeTokPerS).toLong(),
        audioClipMs = if (audioMs != null) 2_000 else null, audioMs = audioMs,
        imageTokens = if (visionBackend != null) 280 else null, photoMs = photoMs,
        fingerprint = "v1|0.20.0+patched|CPU|mtp=AUTO|awc=false|hv=false", atMs = 1,
    )

    @Test fun encodeDecodeRoundTrip() {
        val r = probe(150.0, 12.0, audioMs = 900, photoMs = 4_000).copy(visionLoadMs = 1_200, stopped = "question; x=y")
        val back = SpeedProbeResult.decode(r.encode())
        assertNotNull(back)
        assertEquals(r, back)
        assertNull(SpeedProbeResult.decode("v=2;model=x"))
        assertNull(SpeedProbeResult.decode(null))
        assertNull(SpeedProbeResult.decode("garbage"))
    }

    @Test fun ratesFromTimings() {
        val r = probe(200.0, 10.0)
        assertEquals(200.0, r.prefillTokPerS, 1.0)
        assertEquals(10.0, r.decodeTokPerS, 0.1)
    }

    @Test fun cpuPhotoStepPredictedFromPrefillRate() {
        // Gemma CPU encoder ~1450 prefill-token equivalents + 280 visual tokens at 57 tok/s: ~30 s (moto g05).
        val ms = PhoneSpeedModel.predictedCpuPhotoStepMs("gemma", 280, 57.0)!!
        assertTrue(ms in 28_000L..32_000L)
        assertNull(PhoneSpeedModel.predictedCpuPhotoStepMs("gemma", 280, 0.0))
    }

    @Test fun fastPhone() {
        val v = PhoneSpeedModel.verdict(probe(800.0, 30.0, audioMs = 300, photoMs = 900, visionBackend = "GPU"))
        assertEquals(PhoneSpeedClass.FAST, v.speedClass)
        assertTrue(v.photoMeasured)
    }

    @Test fun slowPhotosWhenOnlyPhotosAreSlow() {
        val v = PhoneSpeedModel.verdict(probe(60.0, 9.0, audioMs = 1_000))
        assertTrue(v.voiceMs <= PhoneSpeedModel.TOO_SLOW_VOICE_MS)
        assertFalse(v.photoMeasured)
        assertEquals(PhoneSpeedClass.SLOW_PHOTOS, v.speedClass)
    }

    @Test fun tooSlowWhenVoiceIsSlow() {
        val v = PhoneSpeedModel.verdict(probe(30.0, 3.0, audioMs = 4_000))
        assertEquals(PhoneSpeedClass.TOO_SLOW, v.speedClass)
    }

    @Test fun textModelUsesSpeechToTextAndPrefillsItsSystemTurnWhenRecurrent() {
        val primed = probe(300.0, 20.0, family = "qwen", hearsAudio = false)
        val recurrent = primed.copy(recurrent = true)
        val a = PhoneSpeedModel.predictedVoiceMs(primed)
        val b = PhoneSpeedModel.predictedVoiceMs(recurrent)
        assertTrue(a >= PhoneSpeedModel.STT_MS)
        assertEquals((PhoneSpeedModel.SYSTEM_TURN_TOKENS * 1000.0 / 300.0), (b - a).toDouble(), 5.0)
    }

    @Test fun noVisionMeansNoPhotoPrediction() {
        val v = PhoneSpeedModel.verdict(probe(800.0, 30.0, audioMs = 300, visionBackend = null))
        assertNull(v.photoMs)
        assertEquals(PhoneSpeedClass.FAST, v.speedClass)
    }

    @Test fun marginalPrefillRateAndTurnOverhead() {
        // One-word prompt: 25 tokens in 300 ms; probe prompt: 125 tokens in 500 ms -> 100 tokens / 200 ms = 500 tok/s,
        // fixed cost 300 - 25 / 500 s = 250 ms.
        val r = probe(250.0, 30.0).copy(baseTokens = 25, basePrefillMs = 300, promptTokens = 125, prefillMs = 500)
        assertEquals(500.0, r.prefillTokPerS, 0.01)
        assertEquals(250L, r.turnOverheadMs)
        assertEquals(r, SpeedProbeResult.decode(r.encode()))
        // Without the one-word step: the average rate, no separate fixed cost.
        val single = r.copy(baseTokens = 0, basePrefillMs = 0)
        assertEquals(250.0, single.prefillTokPerS, 0.01)
        assertEquals(0L, single.turnOverheadMs)
    }

    @Test fun hybridPhotoStepUsesTheGpuEncoderEstimate() {
        val ms = PhoneSpeedModel.predictedPhotoStepMs("gemma", gpuEncoder = true, imageTokens = 280, prefillTokPerS = 70.0)!!
        assertEquals(PhoneSpeedModel.HYBRID_GPU_ENCODER_MS + 4_000L, ms)
        val r = probe(70.0, 11.0, audioMs = 1_700, visionBackend = "GPU")
        assertFalse(PhoneSpeedModel.verdict(r).photoMeasured)
    }

    /**
     * Probes recorded on Device Run phones (2026-12-08, CompareTimelineTest probe-only sessions q4probe4_*; the A35 and
     * g05 rows with the full 280 visual tokens instead of their tier default then) and the class each must get, next to
     * the questions measured on the same phones (end of speech -> first phrase, S2 voice / S4 [camera] photo, 280 tokens).
     */
    @Test fun devicePhonesGetTheirMeasuredClass() {
        val fp = "fp=x;at=1"
        val cases = listOf(
            // Fold6 (SM8650, GPU): measured 1.3 / 4.0 s.
            "v=1;model=g;family=gemma;text=GPU;vision=GPU;audio=true;recurrent=false;pt=302;pms=320;dt=8;dms=198;aclip=2000;ams=330;it=280;ims=986;vload=5302;probe=7726;$fp;bt=95;bms=346" to PhoneSpeedClass.FAST,
            // Galaxy S24 Ultra (SM8650, GPU): 1.3 / 3.9 s.
            "v=1;model=g;family=gemma;text=GPU;vision=GPU;audio=true;recurrent=false;pt=302;pms=318;dt=8;dms=197;aclip=2000;ams=368;it=280;ims=1016;vload=5701;probe=8127;$fp;bt=95;bms=309" to PhoneSpeedClass.FAST,
            // Galaxy S24 (Exynos 2400, GPU): 1.7 / 5.5 s.
            "v=1;model=g;family=gemma;text=GPU;vision=GPU;audio=true;recurrent=false;pt=302;pms=737;dt=8;dms=366;aclip=2000;ams=525;it=280;ims=2016;vload=3601;probe=8189;$fp;bt=95;bms=552" to PhoneSpeedClass.FAST,
            // Galaxy A35 (6 GB, CPU text + GPU vision, photo predicted): 3.1 / 12.6 s.
            "v=1;model=g;family=gemma;text=CPU;vision=GPU;audio=true;recurrent=false;pt=95;pms=1172;dt=8;dms=626;aclip=2000;ams=1521;it=280;vload=6215;probe=9572;$fp" to PhoneSpeedClass.OK,
            // Galaxy A14 5G (4 GB, CPU, photo predicted): 3.7 / 24.0 s (probe of the q4_g_a14 bench session).
            "v=1;model=g;family=gemma;text=CPU;vision=CPU;audio=true;recurrent=false;pt=95;pms=1461;dt=8;dms=733;aclip=2000;ams=1747;it=280;probe=4000;$fp" to PhoneSpeedClass.SLOW_PHOTOS,
            // moto g05 (4 GB, CPU, photo predicted): 5.8 / 40.5 s.
            "v=1;model=g;family=gemma;text=CPU;vision=CPU;audio=true;recurrent=false;pt=95;pms=2218;dt=8;dms=1076;aclip=2000;ams=2886;it=280;probe=6251;$fp" to PhoneSpeedClass.TOO_SLOW,
            // Qwen3.5 0.8B (text-only, recurrent): 22-123 s on the A35 / A14 / g05 with Parakeet.
            "v=1;model=q;family=qwen;text=CPU;vision=GPU;audio=false;recurrent=true;pt=98;pms=2626;dt=8;dms=728;it=280;vload=3537;probe=6930;$fp" to PhoneSpeedClass.TOO_SLOW,
            "v=1;model=q;family=qwen;text=CPU;vision=CPU;audio=false;recurrent=true;pt=98;pms=3142;dt=8;dms=993;it=280;probe=4264;$fp" to PhoneSpeedClass.TOO_SLOW,
            "v=1;model=q;family=qwen;text=CPU;vision=CPU;audio=false;recurrent=true;pt=98;pms=5915;dt=8;dms=1221;it=280;probe=7254;$fp" to PhoneSpeedClass.TOO_SLOW,
        )
        for ((encoded, expected) in cases) {
            val r = checkNotNull(SpeedProbeResult.decode(encoded)) { encoded }
            val v = PhoneSpeedModel.verdict(r)
            assertEquals("$encoded -> voice ${v.voiceMs} photo ${v.photoMs}", expected, v.speedClass)
        }
    }

    @Test fun classKeys() {
        assertEquals(PhoneSpeedClass.SLOW_PHOTOS, PhoneSpeedClass.fromKey("slow_photos"))
        assertNull(PhoneSpeedClass.fromKey("nope"))
    }
}
