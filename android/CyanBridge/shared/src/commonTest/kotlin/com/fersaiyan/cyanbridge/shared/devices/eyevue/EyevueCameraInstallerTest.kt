package com.fersaiyan.cyanbridge.shared.devices.eyevue

import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** The camera-chip update's transport steps against a scripted link. */
class EyevueCameraInstallerTest {
    private class FakeLink(
        var ssid: String? = "DH-wI-00",
        var join: Result<Unit> = Result.success(Unit),
        /** Bytes the network accepts before the upload ends; null = all. */
        var failAfter: Long? = null,
        var answer: UploadOutcome = UploadOutcome.Answered,
        var result: Boolean? = true,
        var cancelAtPercent: Int? = null,
    ) : EyevueCameraLink {
        val calls = mutableListOf<String>()
        var cancel = false

        override suspend fun enterUpdateMode(timeoutMs: Long): String? = ssid.also { calls += "enter" }

        override suspend fun joinNetwork(ssid: String): Result<Unit> = join.also { calls += "join $ssid" }

        override suspend fun upload(image: ByteArray, cancelRequested: () -> Boolean, onProgress: (Long, Long) -> Unit): UploadOutcome {
            calls += "upload"
            val total = image.size.toLong()
            var sent = 0L
            while (sent < total) {
                if (cancelRequested()) return UploadOutcome.Cancelled
                sent = minOf(total, sent + total / 20)
                failAfter?.let { if (sent > it) return UploadOutcome.Failed("connection reset") }
                onProgress(sent, total)
                if (cancelAtPercent != null && sent * 100 / total >= cancelAtPercent!!) cancel = true
            }
            return answer
        }

        override suspend fun awaitResult(timeoutMs: Long): Boolean? = result.also { calls += "result" }

        override suspend fun reportCameraVersion(version: String) {
            calls += "version $version"
        }

        override suspend fun endUpdateMode() {
            calls += "end"
        }

        override suspend fun leaveNetwork() {
            calls += "leave"
        }
    }

    private val image = ByteArray(2_000) { it.toByte() }

    private suspend fun run(link: FakeLink, versionAfter: String? = "1.3.6"): Pair<EyevueCameraResult, List<EyevueCameraProgress>> {
        val progress = mutableListOf<EyevueCameraProgress>()
        val result = EyevueCameraInstaller(link).install(image, versionAfter, { link.cancel }) { progress += it }
        return result to progress
    }

    @Test
    fun successRunsTheVendorSequenceAndStoresTheVersion() = runTest {
        val link = FakeLink()
        val (result, progress) = run(link)

        assertEquals(EyevueCameraResult.Installed, result)
        assertEquals(listOf("enter", "join DH-wI-00", "upload", "result", "version 1.3.6", "leave"), link.calls)
        assertEquals(
            listOf(
                EyevueCameraStage.STARTING_WIFI, EyevueCameraStage.JOINING_WIFI, EyevueCameraStage.SENDING,
                EyevueCameraStage.WRITING, EyevueCameraStage.FINISHING,
            ),
            progress.map { it.stage }.distinct(),
        )
        val sending = progress.filter { it.stage == EyevueCameraStage.SENDING }
        assertEquals(100, sending.last().percent)
        assertTrue(sending.dropLast(1).all { it.cancelable } && !sending.last().cancelable)
        assertTrue(progress.filter { it.stage == EyevueCameraStage.WRITING || it.stage == EyevueCameraStage.FINISHING }.none { it.cancelable })
    }

    @Test
    fun noAnswerAfterTheLastByteStillWaitsForTheBluetoothResult() = runTest {
        val link = FakeLink(answer = UploadOutcome.SentNoReply)
        assertEquals(EyevueCameraResult.Installed, run(link, versionAfter = null).first)
        assertEquals(listOf("enter", "join DH-wI-00", "upload", "result", "leave"), link.calls)
    }

    @Test
    fun failuresBeforeTheLastByteLeaveTheCameraUnchangedAndEndTheUpdateMode() = runTest {
        val cases = mapOf(
            FakeLink(ssid = null) to EyevueCameraStage.STARTING_WIFI,
            FakeLink(join = Result.failure(IllegalStateException("group not formed"))) to EyevueCameraStage.JOINING_WIFI,
            FakeLink(failAfter = 900) to EyevueCameraStage.SENDING,
        )
        cases.forEach { (link, stage) ->
            val failed = assertIs<EyevueCameraResult.Failed>(run(link).first)
            assertEquals(stage, failed.stage)
            assertEquals(CameraFirmwareState.UNCHANGED, failed.state)
            assertEquals(listOf("end", "leave"), link.calls.takeLast(2), "$stage: ${link.calls}")
            assertTrue("result" !in link.calls)
        }
    }

    @Test
    fun aFailedOrMissingResultIsReportedWithoutSwitchingTheCameraOff() = runTest {
        val written = FakeLink(result = false)
        val failed = assertIs<EyevueCameraResult.Failed>(run(written).first)
        assertEquals(CameraFirmwareState.WRITE_FAILED, failed.state)
        assertTrue(failed.message.contains("install the same file again"))
        // The glasses switch the camera chip off after their result; ending the mode here could cut a write.
        assertEquals(listOf("enter", "join DH-wI-00", "upload", "result", "leave"), written.calls)

        val silent = FakeLink(result = null)
        val unknown = assertIs<EyevueCameraResult.Failed>(run(silent).first)
        assertEquals(CameraFirmwareState.UNKNOWN, unknown.state)
        assertTrue(unknown.message.contains("two minutes"))
        assertTrue("end" !in silent.calls && "version 1.3.6" !in silent.calls)
    }

    @Test
    fun cancelWorksUntilTheLastByteOnly() = runTest {
        val early = FakeLink().apply { cancel = true }
        assertEquals(EyevueCameraResult.Cancelled, run(early).first)
        assertEquals(listOf("leave"), early.calls)

        val midUpload = FakeLink(cancelAtPercent = 40)
        assertEquals(EyevueCameraResult.Cancelled, run(midUpload).first)
        assertEquals(listOf("enter", "join DH-wI-00", "upload", "end", "leave"), midUpload.calls)

        // A cancel request that comes with the last byte is too late: the glasses already write the image.
        val late = FakeLink(cancelAtPercent = 100)
        assertEquals(EyevueCameraResult.Installed, run(late).first)
    }

    @Test
    fun bundleSequenceStopsAtTheFirstFailureAndSaysWhatIsInstalled() = runTest {
        val order = listOf(EyevueBundlePart.CAMERA, EyevueBundlePart.BLUETOOTH)
        val ran = mutableListOf<EyevueBundlePart>()
        val partial = EyevueBundleSequence.run(order) { part ->
            ran += part
            if (part == EyevueBundlePart.CAMERA) EyevuePartOutcome.Done("Camera done.") else EyevuePartOutcome.Failed("battery too low.")
        }
        assertEquals(order, ran)
        assertEquals(EyevueBundlePart.BLUETOOTH, partial.failedPart)
        assertEquals(
            "Camera part installed. The Bluetooth part did not install: battery too low. Install the same file again to finish.",
            partial.message,
        )

        val first = mutableListOf<EyevueBundlePart>()
        val stopped = EyevueBundleSequence.run(order) { part -> first += part; EyevuePartOutcome.Failed("no Wi-Fi.") }
        assertEquals(listOf(EyevueBundlePart.CAMERA), first)
        assertTrue(stopped.message.startsWith("The camera part did not install: no Wi-Fi."))

        val done = EyevueBundleSequence.run(order) { EyevuePartOutcome.Done("${it.wire} ok.") }
        assertTrue(done.success)
        assertEquals("wifi ok. ble ok.", done.message)

        val cancelled = EyevueBundleSequence.run(order) { EyevuePartOutcome.Cancelled }
        assertTrue(cancelled.cancelled && !cancelled.success)
    }
}

class EyevueCameraResultLatchTest {
    private fun notice(value: Int) = EyevueFrame(EyevueCameraUpdateProtocol.CMD_CAMERA_UPDATE_RESULT, byteArrayOf(value.toByte()))

    @Test
    fun theUpdateModeNoticeIsNotTakenForAResult() = runTest {
        val latch = EyevueCameraResultLatch()
        // Entering the update mode: the glasses send 1 before anything was uploaded.
        assertTrue(latch.onFrame(notice(1)))
        latch.arm()
        assertEquals(null, latch.await(10))
        assertTrue(!latch.onFrame(EyevueFrame(EyevueProtocol.CMD_RECEIVE_WIFI_INFO, byteArrayOf(0x41))))
        latch.onFrame(notice(0))
        assertEquals(false, latch.await(10))
        latch.arm()
        latch.onFrame(notice(1))
        assertEquals(true, latch.await(10))
        latch.disarm()
        latch.onFrame(notice(0))
        assertEquals(null, latch.await(10))
    }
}
