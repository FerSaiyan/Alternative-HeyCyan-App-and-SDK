package com.fersaiyan.cyanbridge.localmodels.catalog

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LocalModelCatalogTest {
    @Test
    fun curatedCatalogUsesStableUniqueAndValidEntries() {
        val models = LocalModelCatalogRepository.curatedModels

        assertEquals(models.size, models.map(LocalModelCatalogEntry::id).toSet().size)
        assertEquals("gemma4-e2b-it-npu", models.last().id)
        assertTrue(models.all { entry ->
            val hasDownloadSource = entry.sourceUrl?.startsWith("https://") == true
            val isDisabledComingSoonPlaceholder =
                entry.comingSoon && !entry.enabled && entry.sourceUrl == null
            // Per-SoC NPU entries get their URL and checksum when resolved for a phone.
            val hasPerSocSources = entry.npuVariants.isNotEmpty() && entry.npuOnly &&
                entry.npuVariants.all { set -> set.files.values.all { it.sha256?.length == 64 && it.sizeBytes > 0 } }

            entry.id.isNotBlank() &&
                entry.expectedFilename.isNotBlank() &&
                (hasDownloadSource || isDisabledComingSoonPlaceholder || hasPerSocSources) &&
                entry.sizeBytes > 0 &&
                entry.contextSizeDefault > 0 &&
                entry.minRamGb > 0.0 &&
                entry.minStorageGb > 0.0
        })
    }

    @Test
    fun everyEntryMatchesItsRuntimeFileFormat() {
        LocalModelCatalogRepository.curatedModels.forEach { entry ->
            assertEquals("local", entry.providerType)
            if (entry.engine == "litert") {
                assertEquals("litertlm", entry.format)
                assertTrue(entry.expectedFilename.endsWith(".litertlm"))
            } else {
                assertEquals("llama", entry.engine)
                assertEquals("gguf", entry.format)
                assertTrue(entry.expectedFilename.endsWith(".gguf"))
            }
            assertTrue(entry.contextSizeDefault >= 2048, entry.id)
        }
    }

    @Test
    fun lookupRejectsBlankIdsAndFindsCurrentQwenStarter() {
        assertNull(LocalModelCatalogRepository.findById(null))
        assertNull(LocalModelCatalogRepository.findById("  "))
        val qwen = LocalModelCatalogRepository.findById("qwen3.5-0.8b-q4")
        assertEquals("qwen3.5-0.8b-q4", qwen?.id)
        assertEquals("qwen", qwen?.family)
        assertEquals("Qwen3.5-0.8B-Q4_0.gguf", qwen?.expectedFilename)
        assertEquals(0.35, qwen?.minStorageGb)
        assertTrue(LocalModelCatalogRepository.curatedModels.none { it.id.startsWith("qwen2.5") })
    }

    @Test
    fun ramFloorsAndStarterRecommendationsMatchSupportedDevices() {
        assertEquals(4.0, LocalModelCatalogRepository.findById("gemma4-e2b-it-litert")?.minRamGb)
        assertEquals(8.0, LocalModelCatalogRepository.findById("gemma4-e4b-it-litert")?.minRamGb)
        assertEquals(4.0, LocalModelCatalogRepository.findById("qwen3.5-0.8b-q4")?.minRamGb)

        assertEquals("gemma4-e2b-it-litert", LocalModelCatalogRepository.recommendedStarterForRam(8.0)?.id)
        assertEquals("gemma4-e2b-it-litert", LocalModelCatalogRepository.recommendedStarterForRam(6.0)?.id)
        // 4 GB phones: Gemma 4 E2B on the CPU, the only starter that understands audio (owner, 2026-12-07).
        assertEquals("gemma4-e2b-it-litert", LocalModelCatalogRepository.recommendedStarterForRam(4.0)?.id)
        assertNull(LocalModelCatalogRepository.recommendedStarterForRam(3.0))
    }

    @Test
    fun qwenLiteRtPackagesReplaceTheGgufOnlyOnLiteRtLm020AndLater() {
        val saved = LocalModelCatalogRepository.liteRtLmVersion
        try {
            for (old in listOf(null, "0.19.1")) {
                LocalModelCatalogRepository.liteRtLmVersion = old
                val ids = LocalModelCatalogRepository.availableModels.map { it.id }
                assertTrue("qwen3.5-0.8b-q4" in ids, "GGUF listed on $old")
                assertTrue("qwen3.5-0.8b-litert" !in ids && "qwen3.5-2b-litert" !in ids, "LiteRT Qwen hidden on $old")
                assertEquals("gemma4-e2b-it-litert", LocalModelCatalogRepository.recommendedStarterForRam(4.0)?.id)
            }
            LocalModelCatalogRepository.liteRtLmVersion = "0.20.0"
            val ids = LocalModelCatalogRepository.availableModels.map { it.id }
            assertTrue("qwen3.5-0.8b-litert" in ids && "qwen3.5-2b-litert" in ids)
            assertTrue("qwen3.5-0.8b-q4" !in ids, "the GGUF is replaced")
            assertEquals("gemma4-e2b-it-litert", LocalModelCatalogRepository.recommendedStarterForRam(4.0)?.id)
            // Installed GGUFs still resolve.
            assertEquals("qwen3.5-0.8b-q4", LocalModelCatalogRepository.findById("qwen3.5-0.8b-q4")?.id)
            val qwen = LocalModelCatalogRepository.findById("qwen3.5-0.8b-litert")!!
            assertTrue(qwen.sourceUrl!!.contains("/resolve/7c656dc9") && qwen.sha256?.length == 64)
        } finally {
            LocalModelCatalogRepository.liteRtLmVersion = saved
        }
    }

    @Test
    fun liteRtLmVersionsCompareNumerically() {
        assertTrue(LocalModelCatalogRepository.versionAtLeast("0.20.0", "0.20.0"))
        assertTrue(LocalModelCatalogRepository.versionAtLeast("0.21.1", "0.20.0"))
        assertTrue(LocalModelCatalogRepository.versionAtLeast("1.0", "0.20.0"))
        assertTrue(!LocalModelCatalogRepository.versionAtLeast("0.19.1", "0.20.0"))
        assertTrue(!LocalModelCatalogRepository.versionAtLeast("0.9.9", "0.20.0"))
    }
}
