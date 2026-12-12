package com.fersaiyan.cyanbridge.shared.localmodels

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The phone_speed_db.json matcher: chip, then model name, then similar phones. Rows are filtered only on the bench's
 * internal flag (Google Tensor NPU rows); Pixel GPU/CPU rows ship and match like any phone.
 */
class PhoneSpeedDbTest {
    private val gemma = "gemma4-e2b-it-litert"

    private val json = """
        {"version":1,"generated":"2026-12-10","rows":[
         {"model":"SM-F956B","soc_manufacturer":"QTI","soc_model":"SM8650","ram_tier_gb":12,"backend_default":"GPU","model_id":"$gemma","prepare_s":43.3,"voice_s":1.3,"photo_s":3.9,"photo_attached_voice_s":1.8,"internal":false},
         {"model":"SM-S928U1","soc_manufacturer":"QTI","soc_model":"SM8650","ram_tier_gb":12,"backend_default":"GPU","model_id":"$gemma","prepare_s":42.5,"voice_s":1.4,"photo_s":4.0,"photo_attached_voice_s":null,"internal":false},
         {"model":"SM-S921N","soc_manufacturer":"Samsung","soc_model":"s5e9945","ram_tier_gb":8,"backend_default":"GPU","model_id":"$gemma","prepare_s":26.6,"voice_s":1.7,"photo_s":5.5,"internal":false},
         {"model":"SM-A356U1","soc_manufacturer":"Samsung","soc_model":"s5e8835","ram_tier_gb":6,"backend_default":"CPU","model_id":"$gemma","prepare_s":40.9,"voice_s":3.1,"photo_s":12.6,"internal":false},
         {"model":"SM-A146U1","soc_manufacturer":"Mediatek","soc_model":"MT6833V/NZA","ram_tier_gb":4,"backend_default":"CPU","model_id":"$gemma","prepare_s":48.3,"voice_s":3.7,"photo_s":24.0,"internal":false},
         {"model":"moto g05","soc_manufacturer":"Mediatek","soc_model":"MT6769V/CB","ram_tier_gb":4,"backend_default":"CPU","model_id":"$gemma","prepare_s":50.8,"voice_s":5.8,"photo_s":40.5,"internal":false},
         {"model":"Pixel 9","soc_manufacturer":"Google","soc_model":"Tensor G4","ram_tier_gb":12,"backend_default":"GPU","model_id":"$gemma","prepare_s":30.0,"voice_s":1.2,"photo_s":3.5,"internal":false},
         {"model":"Pixel 9","soc_manufacturer":"Google","soc_model":"Tensor G4","ram_tier_gb":12,"backend_default":"NPU","model_id":"$gemma","prepare_s":20.0,"voice_s":0.9,"photo_s":2.5,"internal":true},
         {"model":"SM-F956B","soc_manufacturer":"QTI","soc_model":"SM8650","ram_tier_gb":12,"backend_default":"GPU","model_id":"qwen3.5-0.8b-litert","prepare_s":92.0,"voice_s":3.1,"photo_s":5.9,"internal":false}
        ],"extra_field":"ignored"}
    """.trimIndent()

    private val rows = PhoneSpeedDb.parse(json)

    private fun device(
        soc: Pair<String, String>? = null,
        model: String? = null,
        ram: Double = 0.0,
        backend: String? = null,
    ) = PhoneSpeedDevice(soc?.first, soc?.second, model, ram, backend)

    @Test
    fun internalRowsAreDroppedWhenRead() {
        assertEquals(8, rows.size)
        assertTrue(rows.none { it.internal })
        // The Pixel's GPU row ships and matches by chip; its internal NPU row is gone, so the NPU has no estimate.
        val gpu = PhoneSpeedDb.match(rows, device(soc = "Google" to "Tensor G4", model = "Pixel 9", ram = 12.0, backend = "GPU"), gemma)!!
        assertEquals(PhoneSpeedMatchKind.SOC, gpu.kind)
        assertEquals(1.2, gpu.row.voiceS)
        assertEquals("GPU", gpu.row.backendDefault)
        val npu = PhoneSpeedDb.match(rows, device(soc = "Google" to "Tensor G4", model = "Pixel 9", ram = 12.0, backend = "NPU_EXPERIMENTAL"), gemma)!!
        assertEquals("GPU", npu.row.backendDefault)
    }

    @Test
    fun internalRowsNeverMatchEvenIfPassedIn() {
        val internalOnly = listOf(PhoneSpeedRow(model = "Pixel 9", socManufacturer = "Google", socModel = "Tensor G4", ramTierGb = 12.0, backendDefault = "NPU", modelId = gemma, voiceS = 0.9, internal = true))
        assertNull(PhoneSpeedDb.match(internalOnly, device(soc = "Google" to "Tensor G4", model = "Pixel 9", ram = 12.0, backend = "NPU_EXPERIMENTAL"), gemma))
    }

    @Test
    fun chipMatchesFirstCaseInsensitive() {
        val m = PhoneSpeedDb.match(rows, device(soc = "qti" to "sm8650", model = "SM-S928B", ram = 12.0, backend = "GPU"), gemma)!!
        assertEquals(PhoneSpeedMatchKind.SOC, m.kind)
        // Two phones share the chip, neither is this model: the slower one.
        assertEquals("SM-S928U1", m.row.model)
    }

    @Test
    fun chipMatchPrefersTheSameModelName() {
        val m = PhoneSpeedDb.match(rows, device(soc = "QTI" to "SM8650", model = "SM-F956B", ram = 12.0, backend = "GPU"), gemma)!!
        assertEquals("SM-F956B", m.row.model)
        assertEquals(1.3, m.row.voiceS)
    }

    @Test
    fun chipMatchIsPerModelId() {
        val m = PhoneSpeedDb.match(rows, device(soc = "QTI" to "SM8650", model = "SM-F956B", ram = 12.0, backend = "GPU"), "qwen3.5-0.8b-litert")!!
        assertEquals(3.1, m.row.voiceS)
        assertNull(PhoneSpeedDb.match(rows, device(soc = "QTI" to "SM8650", ram = 12.0, backend = "GPU"), "unknown-model"))
    }

    @Test
    fun chipVariantsMatchByBaseCodeBeforeTheModelName() {
        // Same base code, other package suffix: MT6769V/CZ -> the MT6769V/CB row.
        val variant = PhoneSpeedDb.match(rows, device(soc = "Mediatek" to "MT6769V/CZ", model = "moto g15", ram = 4.0, backend = "CPU"), gemma)!!
        assertEquals(PhoneSpeedMatchKind.SOC_FAMILY, variant.kind)
        assertEquals("moto g05", variant.row.model)
        assertEquals("MT6769", PhoneSpeedDb.chipFamily("mt6769v/cb"))
        assertEquals("MT6833GP", PhoneSpeedDb.chipFamily("MT6833GP"))
        assertEquals("S5E8835", PhoneSpeedDb.chipFamily("s5e8835"))
        assertNull(PhoneSpeedDb.chipFamily("unknown"))
    }

    /** The website's table: measured rows plus one predicted row per chip and RAM tier (extra fields ignored). */
    private val website = PhoneSpeedDb.parse(
        """{"version":1,"generated":"2026-12-11","rows":[
         {"model":"moto g05","soc_manufacturer":"Mediatek","soc_model":"MT6769V/CB","ram_tier_gb":4,"backend_default":"CPU","model_id":"$gemma","voice_s":5.8,"photo_s":40.5,"basis":"measured"},
         {"model":"","soc_manufacturer":"Mediatek","soc_model":"MT6769V/CB","ram_tier_gb":4,"backend_default":"CPU","model_id":"$gemma","voice_s":9.0,"photo_s":50,"basis":"predicted"},
         {"model":"","chip":"Dimensity 6080","soc_manufacturer":"Mediatek","soc_model":"MT6833","ram_tier_gb":4,"backend_default":"CPU","model_id":"$gemma","voice_s":3.8,"photo_s":25,"basis":"predicted","imputed_scores":true},
         {"model":"","chip":"Dimensity 6020","soc_manufacturer":"Mediatek","soc_model":"MT6833GP","ram_tier_gb":4,"backend_default":"CPU","model_id":"$gemma","voice_s":4.5,"photo_s":28,"basis":"predicted","extrapolated":true},
         {"model":"","chip":"Helio G99","soc_manufacturer":"Mediatek","soc_model":"MT6789","ram_tier_gb":4,"backend_default":"CPU","model_id":"$gemma","voice_s":4.9,"photo_s":30,"basis":"predicted","vision_backend":"CPU"},
         {"model":"","chip":"Helio A22","soc_manufacturer":"Mediatek","soc_model":"MT6762","ram_tier_gb":4,"backend_default":"CPU","model_id":"$gemma","voice_s":18.6,"photo_s":90,"basis":"predicted","gpu_known_bad":true}
        ]}""",
    )

    @Test
    fun predictedRowsMatchByChipOnly() {
        assertEquals(6, website.size)
        fun chip(soc: String, ram: Double = 4.0) = PhoneSpeedDb.match(website, device(soc = "MediaTek" to soc, ram = ram, backend = "CPU"), gemma)!!
        // Same chip with a measured and a predicted row: the measured one.
        assertEquals(5.8, chip("MT6769V/CB").row.voiceS)
        assertFalse(chip("MT6769V/CB").row.predicted)
        // Base code: MT6789V/CD -> MT6789; MT6833GP keeps its own row, MT6833V/NZA takes MT6833's.
        assertEquals(PhoneSpeedMatchKind.SOC_FAMILY, chip("MT6789V/CD").kind)
        assertEquals(4.9, chip("MT6789V/CD").row.voiceS)
        assertTrue(chip("MT6789V/CD").row.predicted)
        assertEquals(4.5, chip("MT6833GP").row.voiceS)
        assertEquals(3.8, chip("MT6833V/NZA").row.voiceS)
        // Unknown chip: similar phones are measured ones only (not Helio A22's 18.6 s).
        val unknown = PhoneSpeedDb.match(website, device(soc = "Unisoc" to "T606", model = "Other", ram = 4.0, backend = "CPU"), gemma)!!
        assertEquals(PhoneSpeedMatchKind.SIMILAR, unknown.kind)
        assertEquals("moto g05", unknown.row.model)
        // The website's older shape (no rows) reads as empty: the caller keeps the bundled file.
        assertTrue(PhoneSpeedDb.parse("""{"version":1,"chips":[{"match":["SM8650"]}]}""").isEmpty())
    }

    @Test
    fun modelNameWhenTheChipIsUnknown() {
        // Below API 31 there is no SOC_MODEL; some phones report "unknown".
        val noSoc = PhoneSpeedDb.match(rows, device(model = "moto g05", ram = 4.0, backend = "CPU"), gemma)!!
        assertEquals(PhoneSpeedMatchKind.MODEL, noSoc.kind)
        assertEquals(5.8, noSoc.row.voiceS)
        val unknownSoc = PhoneSpeedDb.match(rows, device(soc = "Mediatek" to "unknown", model = "SM-A146U1", ram = 4.0, backend = "CPU"), gemma)!!
        assertEquals(PhoneSpeedMatchKind.MODEL, unknownSoc.kind)
    }

    @Test
    fun sameModelNameOnAnotherChipMatchesByChipFirst() {
        // An A14 5G with an Exynos chip is not the MediaTek one: the model-name match still applies after the chip misses.
        val m = PhoneSpeedDb.match(rows, device(soc = "Samsung" to "s5e8535", model = "SM-A146U1", ram = 4.0, backend = "CPU"), gemma)!!
        assertEquals(PhoneSpeedMatchKind.MODEL, m.kind)
    }

    @Test
    fun similarPhonesBySameRamTierAndBackendTakeTheSlowest() {
        val m = PhoneSpeedDb.match(rows, device(soc = "Mediatek" to "MT6789", model = "Some Phone", ram = 4.0, backend = "CPU"), gemma)!!
        assertEquals(PhoneSpeedMatchKind.SIMILAR, m.kind)
        assertEquals("moto g05", m.row.model)
    }

    @Test
    fun similarPhonesFallBackToTheNearestLowerTier() {
        // 8 GB on the CPU: no 8 GB CPU row, the 6 GB one is the nearest below.
        val m = PhoneSpeedDb.match(rows, device(model = "Other", ram = 8.0, backend = "CPU"), gemma)!!
        assertEquals(PhoneSpeedMatchKind.SIMILAR, m.kind)
        assertEquals("SM-A356U1", m.row.model)
        // NPU_EXPERIMENTAL is the NPU class: no NPU rows, no estimate.
        assertNull(PhoneSpeedDb.match(rows, device(model = "Other", ram = 12.0, backend = "NPU_EXPERIMENTAL"), gemma))
    }

    @Test
    fun noFallbackWithoutRamOrBackendOrBelowEveryTier() {
        assertNull(PhoneSpeedDb.match(rows, device(model = "Other", ram = 0.0, backend = "CPU"), gemma))
        assertNull(PhoneSpeedDb.match(rows, device(model = "Other", ram = 6.0, backend = null), gemma))
        assertNull(PhoneSpeedDb.match(rows, device(model = "Other", ram = 3.0, backend = "CPU"), gemma))
    }

    @Test
    fun typicalPreparationIsTheSlowestPhoneWithTheBackend() {
        assertEquals(50.8, PhoneSpeedDb.typicalPrepareSeconds(rows, gemma, "CPU"))
        assertEquals(43.3, PhoneSpeedDb.typicalPrepareSeconds(rows, gemma, "GPU"))
        // No NPU rows: any phone.
        assertEquals(50.8, PhoneSpeedDb.typicalPrepareSeconds(rows, gemma, "NPU_EXPERIMENTAL"))
        assertNull(PhoneSpeedDb.typicalPrepareSeconds(rows, "unknown-model", "GPU"))
    }

    @Test
    fun brokenFileReadsAsEmpty() {
        assertTrue(PhoneSpeedDb.parse("not json").isEmpty())
        assertTrue(PhoneSpeedDb.parse("""{"version":1}""").isEmpty())
    }
}
