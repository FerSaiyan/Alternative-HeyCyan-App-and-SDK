package com.fersaiyan.cyanbridge.plugins

import android.content.Context
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.fersaiyan.cyanbridge.R
import com.fersaiyan.cyanbridge.shared.plugins.NativePluginIds
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
class PluginSessionsTest {
    private lateinit var context: Context
    private val id = NativePluginIds.LIVE_CAPTION_RELAY
    private var stops = 0

    @Before fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        PluginSessions.end(id)
        PluginSessions.setKeepRunning(context, id, false, R.string.plugin_voice_name_captions) { stops++ }
    }

    @After fun tearDown() = PluginSessions.end(id)

    @Test fun `by default a session stops itself after 15 minutes`() {
        val now = System.currentTimeMillis()
        val session = PluginSessions.begin(context, id, R.string.plugin_voice_name_captions, nowMs = now) { stops++ }
        assertEquals(now + 15 * 60_000L, session.stopsAtMs)

        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMinutes(14))
        assertEquals(0, stops)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMinutes(2))
        assertEquals(1, stops)
        assertNull(PluginSessions.current(id))
    }

    @Test fun `keep running has no auto-stop, and turning it off mid-session schedules one from the start`() {
        PluginSessions.setKeepRunning(context, id, true, R.string.plugin_voice_name_captions) { stops++ }
        // Started 20 minutes ago (the wall clock does not follow the test looper).
        val now = System.currentTimeMillis() - 20 * 60_000L
        assertNull(PluginSessions.begin(context, id, R.string.plugin_voice_name_captions, nowMs = now) { stops++ }.stopsAtMs)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMinutes(20))
        assertEquals(0, stops)

        PluginSessions.setKeepRunning(context, id, false, R.string.plugin_voice_name_captions) { stops++ }
        assertEquals(now + 15 * 60_000L, PluginSessions.current(id)?.stopsAtMs)
        shadowOf(Looper.getMainLooper()).idle() // already past the limit: stops at once
        assertEquals(1, stops)
    }

    @Test fun `ending a session cancels its auto-stop`() {
        PluginSessions.begin(context, id, R.string.plugin_voice_name_captions) { stops++ }
        PluginSessions.end(id)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMinutes(20))
        assertEquals(0, stops)
    }
}
