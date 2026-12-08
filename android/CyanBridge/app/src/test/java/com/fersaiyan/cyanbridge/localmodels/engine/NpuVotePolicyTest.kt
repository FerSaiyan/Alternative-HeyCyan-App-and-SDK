package com.fersaiyan.cyanbridge.localmodels.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class NpuVotePolicyTest {
    @Test
    fun everyAppNpuModelAsksForTheSameVoteAsLiteRtLm() {
        // LiteRT-LM hard-codes BURST; the first NPU model in the process sets the vote for all of them.
        assertEquals(NpuVote.BURST, NpuVotePolicy.APP)
        assertEquals(NpuVote.BURST, NpuVotePolicy.requested(LiteRtNpuSupport.Vendor.QUALCOMM))
    }

    @Test
    fun onlyQualcommGetsAVote() {
        for (vendor in LiteRtNpuSupport.Vendor.values().filter { it != LiteRtNpuSupport.Vendor.QUALCOMM }) {
            assertNull(vendor.name, NpuVotePolicy.requested(vendor))
        }
        assertNull(NpuVotePolicy.requested(null))
        assertEquals(NpuVote.DEFAULT, NpuVotePolicy.requested(LiteRtNpuSupport.Vendor.QUALCOMM, NpuVote.DEFAULT))
        assertEquals(NpuVote.HIGH_PERFORMANCE, NpuVotePolicy.requested(LiteRtNpuSupport.Vendor.QUALCOMM, NpuVote.HIGH_PERFORMANCE))
    }
}
