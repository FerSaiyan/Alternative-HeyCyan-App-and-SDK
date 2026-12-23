package com.fersaiyan.cyanbridge.localagent.dailysummary

import android.app.Application
import com.fersaiyan.cyanbridge.shared.ai.BackgroundTextRoute
import com.fersaiyan.cyanbridge.shared.ai.BackgroundTextSkipped
import com.fersaiyan.cyanbridge.shared.ai.VoiceQueryDetails
import com.fersaiyan.cyanbridge.shared.ai.VoiceQueryTelemetry
import com.fersaiyan.cyanbridge.shared.dailyfacts.LocalAgentMemoryLayout
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The shared summary on both phones: with screen captures (Android) and with the day's notes (iPhone). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class DailySummaryEngineTest {
    private class Host(
        var route: BackgroundTextRoute,
        override val usesLocalProvider: Boolean,
        private val notes: List<String>? = null,
        private val captures: List<String> = emptyList(),
    ) : DailySummaryHost {
        val files = mutableMapOf<String, String>()
        val local = mutableListOf<String>()
        val cloud = mutableListOf<String>()
        override fun providerHint() = "test"
        override fun route() = route
        override fun ensureSeedFiles() = Unit
        override fun exists(path: String) = path in files
        override fun read(path: String) = files[path].orEmpty()
        override fun write(path: String, text: String) { files[path] = text }
        override fun readScreenCaptureLines(date: String, maxLines: Int) = captures
        override fun appendDraftFacts(date: String, facts: List<String>) = Unit
        override fun bulletPrompt() = ""
        override fun maxTokensPerBullet() = 0
        override suspend fun localReply(prompt: String, maxTokens: Int?, onToken: (String) -> Unit): String {
            local += prompt
            return "# Daily Summary\n\nI met Ana."
        }
        override suspend fun cloudReply(prompt: String): Result<VoiceQueryDetails> {
            cloud += prompt
            return Result.success(VoiceQueryDetails("# Daily Summary\n\nI met Ana.", VoiceQueryTelemetry(1, 1, 1.0, 1.0, 1)))
        }
        override fun dayNotes(date: String) = notes
    }

    private fun run(host: Host, date: String) = runBlocking { DailySummaryEngine(host) { it.hashCode().toString() }.generateAndStore(date) }

    @Test
    fun theIphoneWritesFromTheDaysNotesAndAgainFromAllOfThem() {
        val host = Host(BackgroundTextRoute.LOCAL, usesLocalProvider = true, notes = listOf("Coffee with Ana"))
        repeat(2) { assertTrue(run(host, "2026-01-02").isSuccess) }
        assertEquals("# Daily Summary\n\nI met Ana.\n", host.files[LocalAgentMemoryLayout.dailySummary("2026-01-02")])
        assertEquals(2, host.local.size)
        assertTrue(host.local.all { "- Coffee with Ana" in it && "SCREEN ACTIVITY" !in it })
        assertTrue(host.cloud.isEmpty())
    }

    @Test
    fun aDayWithNothingSavedAsksNoModel() {
        val host = Host(BackgroundTextRoute.LOCAL, usesLocalProvider = true, notes = emptyList())
        assertTrue(run(host, "2026-01-03").exceptionOrNull() is DailySummaryNothingSaved)
        assertTrue(host.local.isEmpty() && host.cloud.isEmpty())
        assertFalse(LocalAgentMemoryLayout.dailySummary("2026-01-03") in host.files)
    }

    @Test
    fun withoutPermissionOrModelNothingIsSentAnywhere() {
        val host = Host(BackgroundTextRoute.SKIP, usesLocalProvider = false, notes = listOf("Coffee with Ana"))
        assertTrue(run(host, "2026-01-04").exceptionOrNull() is BackgroundTextSkipped)
        assertTrue(host.local.isEmpty() && host.cloud.isEmpty())
    }

    @Test
    fun androidStillWritesFromTheScreenCaptures() {
        val capture = """{"ts_ms":1767330000000,"package":"com.example","text":"Dinner reservation confirmed for eight people on Friday evening"}"""
        val host = Host(BackgroundTextRoute.CLOUD, usesLocalProvider = false, captures = listOf(capture))
        assertTrue(run(host, "2026-01-05").isSuccess)
        assertTrue("SCREEN ACTIVITY" in host.cloud.single() && "Dinner reservation" in host.cloud.single())
        assertTrue(host.local.isEmpty())
    }
}
