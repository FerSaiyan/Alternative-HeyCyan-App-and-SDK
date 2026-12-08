package com.fersaiyan.cyanbridge.ai.speaker

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class VoiceprintStoreTest {
    private val info = EnrollmentInfo("pt-BR", "bluetooth_hfp", 3, 10L, 20L)

    @Test fun phrasesStayPendingUntilCompleteWhichReplacesTheOldProfile() {
        val files = MemoryVoiceprintFiles()
        val store = VoiceprintStore(files)
        val pcm = shortArrayOf(0, 1, -1, Short.MAX_VALUE, Short.MIN_VALUE)
        repeat(3) { store.savePendingPhrase(it, pcm) }
        assertFalse(store.isEnrolled())
        assertFailsWith<IllegalArgumentException> { store.complete(info.copy(phraseCount = 4)) }

        store.saveTemplate(SpeakerTemplate("old-model", floatArrayOf(1f), 1, 0.5f, 1L))
        store.complete(info)
        assertEquals(info, store.info())
        assertContentEquals(pcm, store.loadPhrase(2))
        assertNull(store.loadPendingPhrase(0))
        // A template of an earlier enrollment is gone.
        assertNull(store.loadTemplate("old-model"))

        // Abandoned re-enrollment: the committed profile stays.
        store.savePendingPhrase(0, shortArrayOf(9))
        store.discardPending()
        assertTrue(store.isEnrolled())
        assertContentEquals(pcm, store.loadPhrase(0))

        // A missing phrase means not enrolled; deleteAll removes every file.
        store.appendObservation("1,voice,m,0.5,0.6,2,1000,wearer")
        files.delete("phrase-1.pcm")
        assertNull(store.info())
        store.deleteAll()
        assertTrue(files.files.isEmpty())
    }

    @Test fun templatesRoundTripPerModelAndRejectBadIds() {
        val store = VoiceprintStore(MemoryVoiceprintFiles())
        val t = SpeakerTemplate(SpeakerModelSpecs.NPU_ID, floatArrayOf(0.25f, -0.5f, 1e-7f), 7, Float.NaN, 1_700_000_000_000L)
        store.saveTemplate(t)
        val back = store.loadTemplate(SpeakerModelSpecs.NPU_ID)!!
        assertEquals(t.modelId, back.modelId)
        assertContentEquals(t.vector, back.vector)
        assertEquals(7, back.windows)
        assertTrue(back.minLeaveOneOut.isNaN())
        assertEquals(t.createdAtMs, back.createdAtMs)
        assertNull(store.loadTemplate(SpeakerModelSpecs.DEFAULT.id))
        assertFailsWith<IllegalArgumentException> { store.loadTemplate("../x") }
    }

    @Test fun observationLogKeepsTheNewestRows() {
        val files = MemoryVoiceprintFiles()
        val store = VoiceprintStore(files)
        repeat(7) { store.appendObservation("$it,voice", limit = 5) }
        val lines = files.files.getValue(VoiceprintStore.OBSERVATIONS).decodeToString().trim().lines()
        assertEquals(listOf(VoiceprintStore.OBSERVATION_HEADER, "2,voice", "3,voice", "4,voice", "5,voice", "6,voice"), lines)
    }

    @Test fun sharedSpecsKeepAndroidsThresholdsAndWindowChoice() {
        SpeakerModelSpecs.all.forEach { assertTrue(it.blockBelow < it.wearerAt, it.id) }
        assertEquals(SpeakerModelSpecs.WESPEAKER_INT8, SpeakerModelSpecs.DEFAULT)
        assertEquals(0.21f, SpeakerModelSpecs.DEFAULT.blockBelow)
        assertEquals(0.20f, SpeakerModelSpecs.GPU.blockBelow)
        assertEquals(SpeakerModelSpecs.NPU_ID, SpeakerModelSpecs.GPU.id)
        assertEquals(SpeakerModelSpecs.GPU_FBANK_FRAMES * SpeakerModelSpecs.GPU_FBANK_MELS, SpeakerModelSpecs.GPU_FRONT_END.dims)
        val spec = SpeakerModelSpecs.DEFAULT
        assertEquals(SpeakerVerdict.NOT_WEARER, SpeakerGatePolicy.verdict(spec, spec.blockBelow - 0.01f))
        assertEquals(SpeakerVerdict.UNCERTAIN, SpeakerGatePolicy.verdict(spec, spec.blockBelow))
        assertEquals(SpeakerVerdict.WEARER, SpeakerGatePolicy.verdict(spec, spec.wearerAt))
        assertEquals(listOf(0, 1), SpeakerGatePolicy.spread(listOf(0, 1)))
        assertEquals(listOf(0, 5, 9), SpeakerGatePolicy.spread((0..9).toList()))
        assertEquals(listOf(0, 2, 4), SpeakerGatePolicy.spread((0..4).toList()))
        assertEquals("Não é a sua voz.", VoiceFilterCues.notWearer("pt-BR"))
        assertEquals("Not your voice.", VoiceFilterCues.notWearer("en_US"))
    }
}
