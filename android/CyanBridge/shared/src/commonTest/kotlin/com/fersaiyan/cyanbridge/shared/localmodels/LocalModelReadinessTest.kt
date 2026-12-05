package com.fersaiyan.cyanbridge.shared.localmodels

import com.fersaiyan.cyanbridge.shared.localmodels.LocalModelReadiness.Companion.resolve
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class LocalModelReadinessTest {
    @Test
    fun resolvesEachState() {
        val failed = LocalModelReadiness.Failed("HTTP 500", retryable = true)
        val cases = listOf(
            LocalModelReadinessInputs() to LocalModelReadiness.NotSelected,
            LocalModelReadinessInputs(remoteBackend = true, deviceSupported = false) to LocalModelReadiness.Ready,
            LocalModelReadinessInputs(service = ModelServicePhase.Downloading("m", 42)) to LocalModelReadiness.Downloading(42),
            LocalModelReadinessInputs(service = ModelServicePhase.Downloading("m", null)) to LocalModelReadiness.Downloading(null),
            LocalModelReadinessInputs(service = ModelServicePhase.Verifying("m")) to LocalModelReadiness.Verifying,
            // First preparation of the downloaded model: wait.
            LocalModelReadinessInputs(selectedModelId = "m", service = ModelServicePhase.Preparing("m")) to LocalModelReadiness.Preparing,
            // Prepared before (the app update re-prepares in the background): answer.
            LocalModelReadinessInputs(selectedModelId = "m", selectedPrepared = true, service = ModelServicePhase.Preparing("m"))
                to LocalModelReadiness.Ready,
            // Never blocks forever: no preparation running means ready.
            LocalModelReadinessInputs(selectedModelId = "m") to LocalModelReadiness.Ready,
            // An installed model answers while another one downloads.
            LocalModelReadinessInputs(selectedModelId = "m", selectedPrepared = true, service = ModelServicePhase.Downloading("n", 5))
                to LocalModelReadiness.Ready,
            LocalModelReadinessInputs(deviceSupported = false) to LocalModelReadiness.Unsupported,
            LocalModelReadinessInputs(selectedModelId = "imported", deviceSupported = false) to LocalModelReadiness.Ready,
            LocalModelReadinessInputs(interruptedDownload = true)
                to LocalModelReadiness.Failed(LocalModelReadiness.INTERRUPTED, retryable = true),
            LocalModelReadinessInputs(lastFailure = failed) to failed,
        )
        cases.forEach { (inputs, expected) -> assertEquals(expected, resolve(inputs), inputs.toString()) }
    }

    @Test
    fun cuesSpeakTheWaitInTheAppLanguage() {
        assertNull(LocalModelReadinessCues.spoken(LocalModelReadiness.Ready, "en"))
        assertEquals(
            "Your local AI model is still downloading, about 42 percent. Please try again in a few minutes.",
            LocalModelReadinessCues.spoken(LocalModelReadiness.Downloading(42), "en-US"),
        )
        assertEquals(
            "Seu modelo de IA local ainda está sendo baixado, cerca de 42 por cento. Tente de novo em alguns minutos.",
            LocalModelReadinessCues.spoken(LocalModelReadiness.Downloading(42), "pt-BR"),
        )
    }
}
