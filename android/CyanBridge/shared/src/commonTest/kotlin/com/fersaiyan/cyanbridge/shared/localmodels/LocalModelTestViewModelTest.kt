package com.fersaiyan.cyanbridge.shared.localmodels

import com.fersaiyan.cyanbridge.localmodels.benchmark.LocalModelBenchmarkMeasurement
import com.fersaiyan.cyanbridge.localmodels.benchmark.LocalModelBenchmarkProgress
import com.fersaiyan.cyanbridge.localmodels.benchmark.LocalModelBenchmarkResult
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain

@OptIn(ExperimentalCoroutinesApi::class)
class LocalModelTestViewModelTest {
    private val dispatcher = UnconfinedTestDispatcher()

    @BeforeTest
    fun setUp() = Dispatchers.setMain(dispatcher)

    @AfterTest
    fun tearDown() = Dispatchers.resetMain()

    @Test
    fun missingModelCannotStart() = runTest(dispatcher) {
        val vm = LocalModelTestViewModel(FakeRunner(target = null))
        vm.start()
        assertEquals("Unable to start", vm.state.value.phase)
        assertEquals("Select an installed model before running the test.", vm.state.value.error)
    }

    @Test
    fun baselineRatesAreMeasuredOrHidden() {
        // (generated, elapsed, prompt, firstToken) -> (prefill, decode)
        val cases = listOf(
            LocalModelBaseline(11, 1_100, null, promptTokens = 20, firstTokenMs = 100) to (200.0 to 10.0),
            LocalModelBaseline(0, 1, "skipped", promptTokens = 8) to (null to null), // no generation ran
            LocalModelBaseline(1, 1, null, promptTokens = 8, firstTokenMs = 1) to (null to null), // a 1 ms span is not a rate
            LocalModelBaseline(10, 1000, null) to (null to null), // no streamed token
        )
        cases.forEach { (run, expected) ->
            assertEquals(expected.first, run.prefillTokensPerSecond, "prefill $run")
            assertEquals(expected.second, run.decodeTokensPerSecond, "decode $run")
        }
    }

    @Test
    fun liteRtComparisonEndsWithARecommendation() = runTest(dispatcher) {
        val runner = FakeRunner(LocalModelTestTarget("Gemma", "LiteRT", "GPU", liteRt = true))
        val vm = LocalModelTestViewModel(runner)
        vm.start()

        val state = vm.state.value
        assertEquals("Test complete", state.phase)
        assertEquals("Automatic will enable MTP for this model and backend on this device.", state.recommendation)
        assertEquals("MTP recommended (+50.0% decode speed)", runner.summary)
    }

    @Test
    fun cpuComparisonSaysMtpIsNotUsed() = runTest(dispatcher) {
        val reason = "MTP is not used on CPU, so only the MTP-off speed was measured."
        val result = LocalModelBenchmarkResult(true, measurement(false, 10.0), null, recommendMtp = false, mtpSkippedReason = reason)
        val runner = FakeRunner(LocalModelTestTarget("Gemma", "LiteRT", "CPU", liteRt = true), result)
        val vm = LocalModelTestViewModel(runner)
        vm.start()

        assertEquals(reason, vm.state.value.recommendation)
        assertEquals("MTP not used", runner.summary)
    }
}

private fun measurement(mtp: Boolean, decode: Double) = LocalModelBenchmarkMeasurement(mtp, 10, 20, 30, 40, 50.0, decode)

private class FakeRunner(
    private val target: LocalModelTestTarget?,
    private val result: LocalModelBenchmarkResult =
        LocalModelBenchmarkResult(true, measurement(false, 10.0), measurement(true, 15.0), recommendMtp = true),
) : LocalModelTestRunner {
    var summary = ""
    override fun target() = target
    override suspend fun releaseActiveModel() = Unit
    override suspend fun runComparison(onProgress: (LocalModelBenchmarkProgress) -> Unit) {
        onProgress(LocalModelBenchmarkProgress.CapabilityReady(mtpSupported = true))
        onProgress(
            LocalModelBenchmarkProgress.Finished(result),
        )
    }

    override suspend fun runBaseline() = LocalModelBaseline(10, 1000, null)
    override fun saveSummary(summary: String) {
        this.summary = summary
    }
}
