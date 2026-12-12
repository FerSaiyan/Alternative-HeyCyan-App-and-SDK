package com.fersaiyan.cyanbridge.localmodels.readiness

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.fersaiyan.cyanbridge.localmodels.settings.LocalComputeBackend
import com.fersaiyan.cyanbridge.localmodels.settings.LocalModelSettingsRepository
import com.fersaiyan.cyanbridge.localmodels.storage.InstalledLocalModel
import com.fersaiyan.cyanbridge.shared.prefs.AgentPrefs.LocalModelRegistry
import com.fersaiyan.cyanbridge.shared.prefs.get
import com.fersaiyan.cyanbridge.shared.prefs.set
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Android 10 (no exit reasons): every death with the marker set counts. */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [29], application = android.app.Application::class)
class PreparationDeathGuardTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val model = InstalledLocalModel(
        "gemma-test", null, "Gemma", "gemma.litertlm", "/data/gemma.litertlm", 1L, null, null, null, null, null, 0L,
    )

    private fun backend() = LocalModelSettingsRepository.getForModel(context, model.id).computeBackend

    private fun diedDuringPreparation() {
        LocalModelRegistry.preparing[model.id][context] = InterruptedPreparation.Marker(pid = 1, "GPU", "v43|GPU").encode()
        PreparationDeathGuard.checkAfterRestart(context, model)
    }

    @Test fun twoDeathsOnTheGpuMoveTheModelToTheCpuUntilTryGpuAgain() {
        val settings = LocalModelSettingsRepository.getForModel(context, model.id)
        LocalModelSettingsRepository.saveForModel(context, model.id, settings.copy(computeBackend = LocalComputeBackend.GPU, computeBackendExplicit = false))

        diedDuringPreparation()
        assertEquals(LocalComputeBackend.GPU, backend())
        assertNull("the marker is consumed", LocalModelRegistry.preparing[model.id][context])

        diedDuringPreparation()
        assertEquals(LocalComputeBackend.CPU, backend())
        assertTrue(PreparationDeathGuard.movedToCpu(context, model.id))

        PreparationDeathGuard.retryGpu(context, model.id)
        assertEquals(LocalComputeBackend.GPU, backend())
        assertFalse(LocalModelSettingsRepository.getForModel(context, model.id).computeBackendExplicit)
        assertFalse(PreparationDeathGuard.movedToCpu(context, model.id))
        assertNull(LocalModelRegistry.preparationDeaths[model.id][context])
    }
}
