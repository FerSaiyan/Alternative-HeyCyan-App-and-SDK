package com.fersaiyan.cyanbridge.ai.live

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class GeminiLiveDirectRouteTest {
    @Test
    fun `direct config targets Google with the key and no relay settings`() {
        val config = GeminiLiveDirectRoute.config(apiKey = " my-key ", model = "", nowMs = 1_000L)

        assertEquals(GeminiLiveDirectRoute.WEBSOCKET_URL, config.websocketUrl)
        assertEquals("my-key", config.apiKey)
        assertEquals(GeminiLiveOwnKeyPrefs.DEFAULT_MODEL, config.model)
        assertEquals(GeminiLiveDirectRoute.RESERVATION_ID, config.reservationId)
        assertNull(config.authorizationHeader)
        assertNull(config.setupJson)
        assertFalse(config.freeTier)
        assertFalse(config.economy)
        assertTrue(config.expiresAtMs > 1_000L + 60 * 60 * 1_000L)
    }

    @Test(expected = IllegalArgumentException::class)
    fun `direct config requires a key`() {
        GeminiLiveDirectRoute.config(apiKey = "  ", model = "")
    }

    @Test
    fun `key travels in a header, never in the URL`() {
        val request = GeminiLiveProtocol.buildConnectRequest(
            GeminiLiveDirectRoute.config(apiKey = "secret-key", model = ""),
            "vid",
        ) { "pt-BR" }

        assertEquals("secret-key", request.header("x-goog-api-key"))
        assertNull(request.header("Authorization"))
        assertFalse(request.url.toString().contains("secret-key"))
        assertNull(request.url.queryParameter("vision_session_id"))
    }

    @Test
    fun `client builds the full setup for the chosen model`() {
        val setup = GeminiLiveProtocol.buildSetup(
            config = GeminiLiveDirectRoute.config(apiKey = "k", model = "gemini-custom-live"),
            sessionResumptionHandle = null,
            language = "pt",
            imagePrompt = "",
            systemPrompt = "",
            storedSystemPrompt = { "" },
        )

        assertFalse(setup.serverProvided)
        val json = JSONObject(setup.json).getJSONObject("setup")
        assertEquals("models/gemini-custom-live", json.getString("model"))
        assertTrue(json.has("contextWindowCompression"))
    }

    @Test
    fun `model names are normalized`() {
        assertEquals(GeminiLiveOwnKeyPrefs.DEFAULT_MODEL, GeminiLiveOwnKeyPrefs.normalizeModel("  "))
        assertEquals("models/gemini-x", GeminiLiveOwnKeyPrefs.normalizeModel("gemini-x"))
        assertEquals("models/gemini-x", GeminiLiveOwnKeyPrefs.normalizeModel("models/gemini-x"))
    }
}
