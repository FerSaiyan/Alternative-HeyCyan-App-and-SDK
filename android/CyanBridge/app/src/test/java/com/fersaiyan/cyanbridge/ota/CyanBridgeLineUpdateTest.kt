package com.fersaiyan.cyanbridge.ota

import android.net.wifi.WifiManager
import android.os.Looper
import androidx.appcompat.app.AppCompatActivity
import com.fersaiyan.cyanbridge.R
import com.fersaiyan.cyanbridge.glasses.offlineauth.OfflineUnlockResult
import com.fersaiyan.cyanbridge.shared.glasses.GlassesUpdateBatteryUiState
import com.fersaiyan.cyanbridge.shared.glasses.GlassesUpdateHub
import com.fersaiyan.cyanbridge.shared.glasses.GlassesUpdateProblem
import com.fersaiyan.cyanbridge.shared.glasses.GlassesUpdateStep
import com.fersaiyan.cyanbridge.shared.glasses.GlassesUpdateUiState
import com.fersaiyan.cyanbridge.shared.prefs.AppPrefs
import com.fersaiyan.cyanbridge.shared.prefs.get
import com.fersaiyan.cyanbridge.ui.dialog.ExpressiveDialogs
import java.io.File
import java.time.Duration
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

/** The offers from connection to result; the server, the glasses, the installer and the popup are faked. The test moves the clock. */
@RunWith(RobolectricTestRunner::class)
class CyanBridgeLineUpdateTest {
    private val stock = "WIFIAM01G1_1.00.28_2603031800"
    private val ours = "WIFIAM01G1_1.00.91_2603031800"

    private val requests = mutableListOf<CyanBridgeLineChip>()
    private var downloads = 0
    private var bluetoothOffer = false
    private var cameraTarget: String? = ours
    private val source = object : CyanBridgeLineSource {
        override fun check(chip: CyanBridgeLineChip, installed: FirmwareIdentity): CyanBridgeLineLookup {
            requests += chip
            val target = if (chip == CyanBridgeLineChip.CAMERA) cameraTarget else "AM01G1_2".takeIf { bluetoothOffer }
            return if (target == null) CyanBridgeLineLookup.NotAvailable
            else CyanBridgeLineLookup.Available(CyanBridgeLineOffer(installed.hardwareVersion, installed.firmwareVersion, target, "image", "0".repeat(64), 1L))
        }

        override fun download(chip: CyanBridgeLineChip, installed: FirmwareIdentity, outputDir: File, onProgress: DownloadProgress): File {
            downloads++
            return File(outputDir, "image")
        }
    }

    private class Popup(val title: String, val confirm: ExpressiveDialogs.Action, val dismiss: ExpressiveDialogs.Action?, val close: () -> Unit)

    private val popups = mutableListOf<Popup>()
    private val glasses = object : OfferGlasses {
        var camera = stock
        var percent: Int? = 80
        override fun isConnected() = true
        override fun address() = "AA:BB:CC:DD:EE:FF"
        override suspend fun versions() = mapOf(
            CyanBridgeLineChip.BLUETOOTH to FirmwareIdentity("AM01G1_V9.2", "AM01G1_1"),
            CyanBridgeLineChip.CAMERA to FirmwareIdentity("WIFIAM01G1_V9.2", camera),
        )
        override suspend fun battery() = percent?.let { HeyCyanFirmwareBattery.Reading(it, charging = false) }
        override fun reportedBattery() = percent
    }

    private class Install(val chip: CyanBridgeLineChip, val target: String, val file: File?, val finish: (OtaState, OtaFailureStage?) -> Unit)

    private val installs = mutableListOf<Install>()
    private var busy = false
    private var screenFree = true
    private val updates = object : ChipUpdates {
        override fun isGlassesBusy() = busy
        override fun isScreenFree() = screenFree
        override fun whenPermitted(chip: CyanBridgeLineChip, start: () -> Unit) = start()
        override fun startChipUpdate(
            chip: CyanBridgeLineChip, target: String, downloadingLabel: String, download: suspend (DownloadProgress) -> File?,
            onFinished: (OtaState, OtaFailureStage?) -> Unit,
        ): Boolean {
            installs += Install(chip, target, runBlocking { download { _, _ -> } }, onFinished)
            return true
        }
    }

    private lateinit var activity: AppCompatActivity
    private lateinit var offers: CyanBridgeLineUpdate

    @Before
    fun setUp() {
        activity = Robolectric.buildActivity(AppCompatActivity::class.java).apply { get().setTheme(androidx.appcompat.R.style.Theme_AppCompat) }.setup().get()
        @Suppress("DEPRECATION")
        activity.getSystemService(WifiManager::class.java).isWifiEnabled = true
        offers = CyanBridgeLineUpdate(activity, updates, source, glasses, io = Dispatchers.Main.immediate, popup = { title, _, confirm, dismiss, onDismiss ->
            var open = true
            val close = { if (open) { open = false; onDismiss() } }
            popups += Popup(title, confirm, dismiss, close)
            ExpressiveDialogs.Handle(close) { open }
        })
    }

    @After
    fun tearDown() {
        GlassesUpdateHub.publish(null)
        GlassesUpdateHub.stopWaitingForBattery()
    }

    private fun connect() {
        offers.onDisconnected()
        idle()
        offers.onAuthorizationSettled(OfflineUnlockResult.SUCCESS)
        idle()
    }

    private fun idle(seconds: Long = 10) = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(seconds))

    private fun tap(popup: Popup, action: ExpressiveDialogs.Action) {
        popup.close()
        action.onClick()
        idle()
    }

    private val cameraTitle get() = activity.getString(R.string.fw_camera_offer_title)
    private val bluetoothTitle get() = activity.getString(R.string.fw_offer_title)
    private fun titles() = popups.map { it.title }.also { popups.clear() }

    @Test
    fun `the Bluetooth offer goes first and the camera waits for a later connection`() {
        bluetoothOffer = true
        connect()
        assertEquals(listOf(bluetoothTitle), popups.map { it.title })
        assertEquals(listOf(CyanBridgeLineChip.BLUETOOTH), requests)
        tap(popups.single(), popups.single().dismiss!!)
        idle(60)
        assertEquals("not on the same connection", listOf(bluetoothTitle), titles())

        connect()
        assertEquals("the Bluetooth offer is put off", listOf(cameraTitle), titles())
        assertEquals(CyanBridgeLineChip.CAMERA, requests.last())
    }

    @Test
    fun `nothing appears until the server has an image for these glasses`() {
        cameraTarget = null
        glasses.percent = 30
        repeat(2) { connect() }
        assertEquals("the server is asked on every connection", 2, requests.count { it == CyanBridgeLineChip.CAMERA })
        assertEquals(emptyList<String>(), titles())
        assertNull("and no card about the battery either", GlassesUpdateHub.battery.value)

        glasses.percent = 80
        cameraTarget = ours
        connect()
        assertEquals(listOf(cameraTitle), titles())
    }

    @Test
    fun `later, back and a new version`() {
        connect()
        popups.single().close() // Back.
        assertEquals(listOf(cameraTitle), titles())
        connect()
        assertEquals("put off for a day", emptyList<String>(), titles())

        glasses.camera = ours
        cameraTarget = "WIFIAM01G1_1.00.91_2612231200"
        connect()
        assertEquals("the next build of ours is another question", listOf(cameraTitle), titles())
    }

    @Test
    fun `closing the popup because the glasses left is no answer`() {
        connect()
        connect()
        assertEquals(listOf(cameraTitle, cameraTitle), titles())
    }

    @Test
    fun `never while the glasses are used`() {
        busy = true
        connect()
        assertEquals(emptyList<String>(), titles())
        busy = false
        idle()
        assertEquals(listOf(cameraTitle), titles())
    }

    @Test
    fun `after setup and every other popup`() {
        for (bluetooth in listOf(false, true)) {
            bluetoothOffer = bluetooth
            screenFree = false
            connect()
            idle(1_500)
            assertEquals("setup or another popup is open", emptyList<String>(), titles())

            screenFree = true
            idle(3)
            assertEquals("the next popup may follow at once", emptyList<String>(), titles())
            screenFree = false
            idle()
            assertEquals(emptyList<String>(), titles())

            screenFree = true
            idle()
            assertEquals(listOf(if (bluetooth) bluetoothTitle else cameraTitle), titles())
        }
    }

    @Test
    fun `yes installs the camera chip alone and tells the result`() {
        connect()
        tap(popups.single(), popups.single().confirm)
        val install = installs.single()
        assertEquals(CyanBridgeLineChip.CAMERA, install.chip)
        assertEquals(ours, install.target)
        assertEquals("image", install.file!!.name)
        titles()
        install.finish(OtaState.COMPLETE, null)
        idle()
        assertEquals(listOf(activity.getString(R.string.fw_offer_done_title)), titles())
    }

    @Test
    fun `an update that could not be read back is settled by the next connection`() {
        for ((installed, title) in listOf(ours to R.string.fw_offer_done_title, "WIFIAM01G1_1.00.91_2603031801" to R.string.fw_offer_failed_title)) {
            glasses.camera = stock
            cameraTarget = ours
            connect()
            tap(popups.single(), popups.single().confirm)
            titles()
            installs.last().finish(OtaState.FAILED, OtaFailureStage.CONFIRM)
            idle()
            assertEquals(listOf(activity.getString(R.string.fw_offer_sent_title)), popups.map { it.title })
            popups.single().close()
            titles()
            glasses.camera = installed
            cameraTarget = null
            connect()
            assertEquals(installed, listOf(activity.getString(title)), popups.map { it.title })
            popups.single().close()
            titles()
        }
    }

    @Test
    fun `too little battery at the tap refuses and nothing is downloaded`() {
        connect()
        glasses.percent = 49
        tap(popups.single(), popups.single().confirm)
        assertEquals(listOf(cameraTitle, activity.getString(R.string.fw_offer_battery_title)), popups.map { it.title })
        assertTrue(installs.isEmpty())
        assertEquals(0, downloads)
        assertEquals("the offer waits in its card", 49, GlassesUpdateHub.battery.value?.percent)

        popups.last().close()
        titles()
        glasses.percent = null
        idle(2)
        assertEquals(GlassesUpdateBatteryUiState(null), GlassesUpdateHub.battery.value)
        glasses.percent = 50
        idle()
        assertEquals(listOf(cameraTitle), titles())
    }

    @Test
    fun `an unknown battery at the tap refuses too`() {
        connect()
        glasses.percent = null
        tap(popups.single(), popups.single().confirm)
        assertEquals(listOf(cameraTitle, activity.getString(R.string.fw_offer_battery_title)), titles())
        assertEquals(0, downloads)
    }

    @Test
    fun `the last check refuses and the offer comes back`() {
        connect()
        tap(popups.single(), popups.single().confirm)
        titles()
        glasses.percent = 49
        GlassesUpdateHub.publish(GlassesUpdateUiState(GlassesUpdateStep.FAILED, problem = GlassesUpdateProblem.BATTERY))
        installs.single().finish(OtaState.FAILED, OtaFailureStage.BATTERY)
        idle()
        assertEquals(listOf(activity.getString(R.string.fw_offer_battery_title)), popups.map { it.title })
        assertNull(GlassesUpdateHub.update.value)
        assertEquals(49, GlassesUpdateHub.battery.value?.percent)
    }

    @Test
    fun `a card until the battery allows it`() {
        glasses.percent = null
        connect()
        assertEquals(GlassesUpdateBatteryUiState(null), GlassesUpdateHub.battery.value)
        for (percent in listOf(34, 49)) {
            glasses.percent = percent
            idle(2)
            assertEquals(percent, GlassesUpdateHub.battery.value?.percent)
        }
        assertEquals(emptyList<String>(), titles())
        glasses.percent = 50
        idle()
        assertNull(GlassesUpdateHub.battery.value)
        assertEquals(listOf(cameraTitle), titles())
    }

    @Test
    fun `later on the battery card`() {
        for ((bluetooth, hours) in listOf(false to 24L, true to 72L)) {
            bluetoothOffer = bluetooth
            glasses.percent = 34
            connect()
            GlassesUpdateHub.later()
            assertNull(GlassesUpdateHub.battery.value)
            glasses.percent = 80
            idle(150)
            assertEquals(emptyList<String>(), titles())
            val key = CyanBridgeLinePolicy.snoozeKey(glasses.address(), if (bluetooth) "AM01G1_1" else stock)
            val until = AppPrefs.DeviceProfile.firmwareOfferSnoozedUntil[key][activity]
            val inHours = (until - System.currentTimeMillis()) / 3_600_000.0
            assertTrue("$inHours h", inHours in hours - 1.0..hours.toDouble())
        }
    }

    @Test
    fun `the battery card goes with the glasses`() {
        glasses.percent = 34
        connect()
        offers.onDisconnected()
        idle()
        assertNull(GlassesUpdateHub.battery.value)
    }

    @Test
    fun `the next screen takes over an open offer`() {
        connect()
        assertEquals(OfflineUnlockResult.SUCCESS, offers.openOffer)
        tap(popups.single(), popups.single().dismiss!!)
        assertNull(offers.openOffer)

        glasses.camera = "WIFIAM01G1_1.00.29_2609010000"
        glasses.percent = 34
        connect()
        assertEquals(OfflineUnlockResult.SUCCESS, offers.openOffer)
        cameraTarget = null
        connect()
        assertNull("nothing to offer", offers.openOffer)
    }

    @Test
    fun `another version at the tap is not overwritten`() {
        connect()
        glasses.camera = "WIFIAM01G1_1.00.29_2609010000"
        cameraTarget = null
        tap(popups.single(), popups.single().confirm)
        assertTrue(installs.isEmpty())
    }
}
