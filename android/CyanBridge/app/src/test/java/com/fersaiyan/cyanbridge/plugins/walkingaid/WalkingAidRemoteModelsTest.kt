package com.fersaiyan.cyanbridge.plugins.walkingaid

import com.fersaiyan.cyanbridge.localmodels.engine.LiteRtNpuSupport.Vendor
import com.fersaiyan.cyanbridge.localmodels.engine.NpuDType
import com.fersaiyan.cyanbridge.plugins.walkingaid.WalkingAidRemoteModels.Device
import com.fersaiyan.cyanbridge.plugins.walkingaid.WalkingAidRemoteModels.Source
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.security.MessageDigest

/** Picking the Walking Aid model files from the HF manifest at download time (WalkingAidRemoteModels). */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34])
class WalkingAidRemoteModelsTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val yolox = WalkingAidModelCatalog.YOLOX_ID
    private val commit = "0123456789abcdef0123456789abcdef01234567"
    private val builtIn = WalkingAidYoloxModels.builtInRelease()

    private fun sha(c: Char) = c.toString().repeat(64)

    private fun npu(vendor: String, soc: String, sha: Char, dtype: String = "float32", requires: String = "{}") = """
        {"vendor": "$vendor", "soc": "$soc", "path": "$vendor/$soc/yolox_v2_${soc}_apply_plugin.tflite",
         "sha256": "${sha(sha)}", "bytes": 9000000, "requires": $requires,
         "inputs": [{"name": "in", "shape": [1, 416, 416, 3], "dtype": "$dtype", "scale": 3.0e-5, "zero_point": 0}],
         "outputs": [{"name": "boxes", "shape": [1, 3549, 4], "dtype": "$dtype"},
                     {"name": "scores", "shape": [1, 3549, 40], "dtype": "$dtype"}]}"""

    private fun manifest(contract: Int = 1, fallbackPath: String = "cpu_gpu/ANY/yolox_v2_fp16w.tflite", vararg builds: String) = """
        {"schema": 1, "models": {"$yolox": {"contract": $contract,
          "fallback": {"path": "$fallbackPath", "sha256": "${sha('f')}", "bytes": 18000000},
          "npu": [${builds.joinToString(",")}]}}}"""

    private val full = manifest(1, "cpu_gpu/ANY/yolox_v2_fp16w.tflite",
        npu("qualcomm", "SM8650", 'a', "int16", """{"litert": "2.4.0", "qairt": "2.52.0.261104"}"""),
        npu("mediatek", "MT6989", 'b'),
        npu("google_tensor", "Tensor_G5", 'c'),
        npu("intel_openvino", "LNL", 'd'))

    @Test
    fun picksThisSocsNpuBuildElseTheGpuCpuFile() {
        val m = WalkingAidRemoteModels.parse(full, commit)
        val mtk = WalkingAidRemoteModels.choose(yolox, m, builtIn, Device(Vendor.MEDIATEK, "MT6989", npuUsable = true))
        assertEquals(Source.MANIFEST, mtk.release.source)
        assertEquals("https://huggingface.co/Fertroll10/cyanbridge-npu-models/resolve/$commit/cpu_gpu/ANY/yolox_v2_fp16w.tflite",
            mtk.release.fallbackUrl)
        val build = mtk.npu!!
        assertEquals(sha('b'), build.sha256)
        assertEquals("yolox_v2_MT6989.tflite", build.localName)
        assertTrue(build.url.contains("/resolve/$commit/mediatek/MT6989/"))
        assertEquals(listOf(NpuDType.FLOAT32), build.inputs.map { it.dtype })

        val qc = WalkingAidRemoteModels.choose(yolox, m, builtIn, Device(Vendor.QUALCOMM, "sm8650", true, "2.4.0", "2.52.0.261104115025"))
        assertEquals(NpuDType.INT16, qc.npu!!.inputs.single().dtype)
        assertEquals(3.0e-5f, qc.npu!!.inputs.single().scale)
        // A SoC without a build, an unusable NPU, or a vendor this app does not know: GPU/CPU file of the same commit.
        listOf(Device(Vendor.QUALCOMM, "SM8350", true), Device(Vendor.MEDIATEK, "MT6989", npuUsable = false), Device(null, null, false))
            .forEach { device ->
                val c = WalkingAidRemoteModels.choose(yolox, m, builtIn, device)
                assertNull(c.npu)
                assertEquals(commit, c.release.revision)
            }
        assertEquals(3, m.getValue(yolox).npu.size) // the Intel entry is skipped, not an error
    }

    @Test
    fun runtimeRequirementsNewerThanTheAppAreSkipped() {
        val m = WalkingAidRemoteModels.parse(manifest(1, "cpu_gpu/ANY/y.tflite", npu("qualcomm", "SM8650", 'a', "int16", """{"qairt": "2.53.0"}""")), commit)
        assertNull(WalkingAidRemoteModels.choose(yolox, m, builtIn, Device(Vendor.QUALCOMM, "SM8650", true, "2.4.0", "2.52.0.261104115025")).npu)
        assertTrue(WalkingAidRemoteModels.atLeast("2.52.0.261104115025", "2.52.0.261104"))
        assertTrue(!WalkingAidRemoteModels.atLeast("2.3.0", "2.4.0"))
        // Unknown app runtime (debug build with bundled libraries): not blocked.
        assertEquals(sha('a'), WalkingAidRemoteModels.choose(yolox, m, builtIn, Device(Vendor.QUALCOMM, "SM8650", true)).npu!!.sha256)
    }

    @Test
    fun builtInReleaseWhenTheManifestIsMissingBrokenOrForAnotherContract() {
        val device = Device(Vendor.QUALCOMM, "SM8650", true)
        val offline = WalkingAidRemoteModels.choose(yolox, null, builtIn, device)
        assertEquals(Source.BUILT_IN, offline.release.source)
        assertEquals(WalkingAidYoloxModels.REVISION, offline.release.revision)
        assertEquals(WalkingAidYoloxModels.CPU_GPU.sha256, offline.release.fallback.sha256)
        assertEquals("yolox_s_walking_416_w8a16_Qualcomm_SM8650.tflite", offline.npu!!.localName)

        val newerGraph = WalkingAidRemoteModels.parse(manifest(contract = 2), commit)
        assertEquals(Source.BUILT_IN, WalkingAidRemoteModels.choose(yolox, newerGraph, builtIn, device).release.source)
        assertEquals(Source.BUILT_IN, WalkingAidRemoteModels.choose(yolox, emptyMap(), builtIn, device).release.source)

        // Broken manifests are rejected as a whole (fetch() then returns null -> built-in release).
        listOf(
            "not json",
            """{"schema": 2, "models": {}}""",
            manifest(fallbackPath = "../../etc/passwd.tflite"),
            manifest(1, "cpu_gpu/ANY/y.tflite", npu("qualcomm", "SM8650", 'a').replace(sha('a'), "abc")),
        ).forEach { json -> assertThrows(Exception::class.java) { WalkingAidRemoteModels.parse(json, commit) } }
        // Files are only ever pinned to a full commit id, never to a branch.
        assertThrows(IllegalArgumentException::class.java) { WalkingAidRemoteModels.commitOf("main") }
        assertThrows(IllegalArgumentException::class.java) { WalkingAidRemoteModels.commitOf(null) }
        assertEquals(commit, WalkingAidRemoteModels.commitOf(commit.uppercase()))
    }

    @Test
    fun sizeOrSha256MismatchIsRejected() {
        val bytes = ByteArray(4096) { it.toByte() }
        val file = tmp.newFile("m.tflite").apply { writeBytes(bytes) }
        val good = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        WalkingAidModelInstaller.verify(file, good, 4096L, "m")
        assertThrows(IllegalStateException::class.java) { WalkingAidModelInstaller.verify(file, good, 4097L, "m") }
        assertThrows(IllegalStateException::class.java) { WalkingAidModelInstaller.verify(file, sha('0'), 4096L, "m") }
    }

    @Test
    fun installRecordKeepsTheBuildItsWeightsCameWith() {
        val choice = WalkingAidRemoteModels.choose(yolox, WalkingAidRemoteModels.parse(full, commit), builtIn,
            Device(Vendor.GOOGLE_TENSOR, "Tensor_G5", true))
        val record = WalkingAidInstallRecords.Record(yolox, commit, Source.MANIFEST, choice.release.fallback,
            WalkingAidYoloxModels.CPU_GPU.localName, choice.npu, 1L)
        val back = WalkingAidInstallRecords.fromJson(WalkingAidInstallRecords.toJson(record).toString())
        assertEquals(record.copy(npu = null), back.copy(npu = null))
        assertEquals(choice.npu!!.url, back.npu!!.url)
        assertEquals(choice.npu!!.outputs.map { it.shape.toList() }, back.npu!!.outputs.map { it.shape.toList() })
        assertEquals(back.npu, WalkingAidInstallRecords.npuFor(back, Vendor.GOOGLE_TENSOR, "tensor_g5"))
        assertNull(WalkingAidInstallRecords.npuFor(back, Vendor.GOOGLE_TENSOR, "Tensor_G6"))
    }
}
