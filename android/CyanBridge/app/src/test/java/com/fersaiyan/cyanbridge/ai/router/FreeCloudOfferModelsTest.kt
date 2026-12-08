package com.fersaiyan.cyanbridge.ai.router

import com.fersaiyan.cyanbridge.localmodels.catalog.LocalModelCatalogRepository
import com.fersaiyan.cyanbridge.localmodels.device.DeviceSnapshot
import com.fersaiyan.cyanbridge.shared.localmodels.FreeCloudFallback
import com.fersaiyan.cyanbridge.shared.ui.onboarding.starterModelChoices
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Owner 2026-12-08: Gemma 4 E2B is the model offered and recommended from the 4 GB tier; Qwen 0.8B only when Gemma can't run. */
class FreeCloudOfferModelsTest {
    private val gib = 1024L * 1024L * 1024L

    /** A 4 GB phone (3.81 GB reported, the 4 GB tier) with [freeGib] free storage. */
    private fun fourGigabytePhone(freeGib: Double) =
        DeviceSnapshot("arm64-v8a", listOf("arm64-v8a"), 3_810_000_000L, (freeGib * gib).toLong(), 8)

    @Test
    fun aFourGigabytePhoneIsOfferedGemmaOnly() {
        val offered = FreeCloudOffer.offeredModels(fourGigabytePhone(freeGib = 20.0)).map { it.id }
        assertEquals(listOf(FreeCloudFallback.GEMMA_E2B_ID), offered)
        // Onboarding and the "no local model" dialog recommend the same model on that phone.
        assertEquals(FreeCloudFallback.GEMMA_E2B_ID, LocalModelCatalogRepository.recommendedStarterForRam(4.0)?.id)
        val recommended = starterModelChoices(4.0).filter { it.title.endsWith("Recommended") }.map { it.id }
        assertEquals(listOf(FreeCloudFallback.GEMMA_E2B_ID), recommended)
        assertTrue(starterModelChoices(4.0).first { it.id == FreeCloudFallback.GEMMA_E2B_ID }.enabled)
    }

    @Test
    fun qwenIsOfferedOnlyWhenGemmaCannotRun() {
        // Room for Qwen (1.5 GB) but not for Gemma (4.5 GB).
        assertEquals(listOf(FreeCloudFallback.QWEN_08B_ID), FreeCloudOffer.offeredModels(fourGigabytePhone(freeGib = 3.0)).map { it.id })
        // Neither fits: only the trial is offered.
        assertEquals(emptyList<String>(), FreeCloudOffer.offeredModels(fourGigabytePhone(freeGib = 0.5)).map { it.id })
        // The rule itself.
        assertEquals(listOf(FreeCloudFallback.GEMMA_E2B_ID), FreeCloudFallback.offeredModelIds { true })
        assertEquals(listOf(FreeCloudFallback.QWEN_08B_ID), FreeCloudFallback.offeredModelIds { it == FreeCloudFallback.QWEN_08B_ID })
        assertEquals(emptyList<String>(), FreeCloudFallback.offeredModelIds { false })
    }
}
