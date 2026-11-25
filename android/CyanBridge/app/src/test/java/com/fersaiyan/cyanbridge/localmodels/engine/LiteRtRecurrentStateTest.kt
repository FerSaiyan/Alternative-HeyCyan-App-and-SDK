package com.fersaiyan.cyanbridge.localmodels.engine

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LiteRtRecurrentStateTest {
    @Test
    fun qwen35AndLfm2PackagesGetNoCloneCache() {
        assertTrue(LiteRtRecurrentState.isRecurrent("/data/models/Qwen3.5-0.8B-VL_int8.litertlm"))
        assertTrue(LiteRtRecurrentState.isRecurrent("/m/qwen3_5-2b.litertlm"))
        assertTrue(LiteRtRecurrentState.isRecurrent("/m/LFM2.5-1.2B-int4.litertlm"))
        assertFalse(LiteRtRecurrentState.isRecurrent("/m/gemma-4-E2B-it.litertlm"))
        assertFalse(LiteRtRecurrentState.isRecurrent("/m/Qwen3-1.7B.litertlm"))
        assertFalse(LiteRtRecurrentState.isRecurrent(null))
    }
}
