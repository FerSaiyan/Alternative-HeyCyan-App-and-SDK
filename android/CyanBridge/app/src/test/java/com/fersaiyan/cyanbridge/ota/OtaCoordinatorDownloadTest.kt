package com.fersaiyan.cyanbridge.ota

import android.Manifest
import android.app.Application
import android.os.Looper
import androidx.appcompat.app.AppCompatActivity
import com.fersaiyan.cyanbridge.glasses.GlassesSession
import com.fersaiyan.cyanbridge.glasses.GlassesSessionCoordinator
import com.fersaiyan.cyanbridge.glasses.GlassesSessionLease
import com.fersaiyan.cyanbridge.shared.glasses.GlassesDashboardUiState
import com.fersaiyan.cyanbridge.shared.glasses.GlassesUpdateHub
import com.fersaiyan.cyanbridge.shared.glasses.GlassesUpdateProblem
import com.fersaiyan.cyanbridge.shared.glasses.GlassesUpdateStep
import java.io.File
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

/** An offered update's download, which outlives the screen that started it. */
@RunWith(RobolectricTestRunner::class)
class OtaCoordinatorDownloadTest {
    private class Host : OtaCoordinator.Host {
        override var dashboardState = GlassesDashboardUiState()
        override var otaSessionLease: GlassesSessionLease? = null
        override val glassesTeardownScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        override fun rejectHeyCyanOnlyFeature(feature: String) = false
        override fun isGlassesCommandBlocked(source: String) = false
        override fun ensureGlassesTransportPermissions(feature: String, onGranted: () -> Unit) = onGranted()
        override fun acquireExclusiveGlassesSession(session: GlassesSession) = GlassesSessionCoordinator.tryAcquireLease(session)
        override fun releaseExclusiveGlassesSession(lease: GlassesSessionLease?) {
            lease?.let { GlassesSessionCoordinator.release(it) }
        }
        override fun launchPersonalFirmwarePicker() = Unit
    }

    /** What the server sends: percent of the image, or -1 for a download that failed. */
    private val pieces = LinkedBlockingQueue<Int>()
    private var finished: Pair<OtaState, OtaFailureStage?>? = null

    private fun screen(): OtaCoordinator {
        val activity = Robolectric.buildActivity(AppCompatActivity::class.java)
            .apply { get().setTheme(androidx.appcompat.R.style.Theme_AppCompat) }.setup().get()
        shadowOf(activity.applicationContext as Application).grantPermissions(
            Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_ADVERTISE,
            Manifest.permission.NEARBY_WIFI_DEVICES, Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION,
        )
        return OtaCoordinator(activity, { OtaManager.shared(activity) }, Host())
    }

    private fun OtaCoordinator.start() = startChipUpdate(
        CyanBridgeLineChip.CAMERA, "target", "",
        download = { progress ->
            while (true) {
                val percent = pieces.poll(10, TimeUnit.SECONDS) ?: error("the test sent nothing")
                if (percent < 0) break
                progress(percent.toLong(), 100L)
            }
            null as File?
        },
        onFinished = { state, stage -> finished = state to stage },
    )

    /** Until [done]; the download runs on another thread. */
    private fun await(what: String, done: () -> Boolean) {
        repeat(1_000) {
            shadowOf(Looper.getMainLooper()).idle()
            if (done()) return
            Thread.sleep(5)
        }
        throw AssertionError("$what: ${GlassesUpdateHub.update.value}")
    }

    private val card get() = GlassesUpdateHub.update.value

    @After
    fun clear() {
        pieces += -1
        GlassesUpdateHub.publish(null)
        GlassesSessionCoordinator.clearForDisconnectedDevice()
    }

    @Test
    fun `turning the screen keeps the download and the next screen can cancel it`() {
        val first = screen()
        assertTrue(first.start())
        assertEquals(GlassesUpdateStep.DOWNLOADING, card?.step)
        pieces += 10
        await("the first piece") { card?.percent == 10 }
        first.onActivityDestroyed()
        pieces += 20
        await("a piece after the turn") { card?.percent == 20 }

        val second = screen()
        assertTrue("one update at a time", !second.start())
        second.cancelFromDashboard()
        pieces += 30
        await("cancelled") { card == null && GlassesSessionCoordinator.currentSession() == null }
        assertNull(finished)
    }

    @Test
    fun `glasses that leave during the download end it with the reason`() {
        val screen = screen()
        screen.start()
        screen.onGlassesLostWhilePreparing()
        pieces += 10
        await("released") { GlassesSessionCoordinator.currentSession() == null }
        assertEquals(GlassesUpdateStep.FAILED, card?.step)
        assertEquals(GlassesUpdateProblem.BLUETOOTH, card?.problem)
    }

    @Test
    fun `a failed download says so`() {
        screen().start()
        pieces += -1
        await("finished") { finished != null }
        assertEquals(OtaState.FAILED to OtaFailureStage.DOWNLOAD, finished)
        assertEquals(GlassesUpdateProblem.DOWNLOAD, card?.problem)
    }
}
