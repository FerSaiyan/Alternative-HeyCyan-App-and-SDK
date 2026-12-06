package com.fersaiyan.cyanbridge.ai.speaker

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import kotlin.test.Test
import kotlin.test.assertContentEquals

/** The common template codec writes exactly what Android's VoiceEnrollmentStore writes with DataOutputStream. */
class VoiceprintTemplateFormatTest {
    @Test fun matchesDataOutputStream() {
        val t = SpeakerTemplate(SpeakerModelSpecs.DEFAULT.id, floatArrayOf(0.1f, -2f, Float.MIN_VALUE), 5, 0.42f, 1_733_000_000_123L)
        val expected = ByteArrayOutputStream().also { bytes ->
            DataOutputStream(bytes).apply {
                writeInt(1)
                writeUTF(t.modelId)
                writeInt(t.windows)
                writeFloat(t.minLeaveOneOut)
                writeLong(t.createdAtMs)
                writeInt(t.vector.size)
                t.vector.forEach { writeFloat(it) }
                flush()
            }
        }.toByteArray()
        assertContentEquals(expected, VoiceprintStore.encodeTemplate(t))
    }
}
