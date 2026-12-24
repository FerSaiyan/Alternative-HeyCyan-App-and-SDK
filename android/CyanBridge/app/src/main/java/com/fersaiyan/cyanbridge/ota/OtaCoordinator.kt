package com.fersaiyan.cyanbridge.ota

import com.fersaiyan.cyanbridge.R
import com.fersaiyan.cyanbridge.shared.glasses.GlassesUpdateHub
import com.fersaiyan.cyanbridge.shared.glasses.GlassesUpdateProblem
import com.fersaiyan.cyanbridge.shared.glasses.GlassesUpdateStep
import com.fersaiyan.cyanbridge.shared.glasses.GlassesUpdateUiState
import com.fersaiyan.cyanbridge.ui.nav.AppRoute
import android.content.Intent
import android.media.AudioManager
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Log
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.fersaiyan.cyanbridge.BuildConfig
import com.fersaiyan.cyanbridge.MainActivity
import com.fersaiyan.cyanbridge.agent.ProSubscriptionDestination
import com.fersaiyan.cyanbridge.agent.ProSubscriptionServerPrefs
import com.fersaiyan.cyanbridge.ai.live.GeminiLiveForegroundService
import com.fersaiyan.cyanbridge.analytics.ProductAnalyticsLifecycle
import com.fersaiyan.cyanbridge.audio.AudioSessionCoordinator
import com.fersaiyan.cyanbridge.glasses.GlassesDeviceInfoReader
import com.fersaiyan.cyanbridge.glasses.GlassesSession
import com.fersaiyan.cyanbridge.glasses.GlassesSessionCoordinator
import com.fersaiyan.cyanbridge.glasses.GlassesSessionLease
import com.fersaiyan.cyanbridge.glasses.GlassesWifiChipInfo
import com.fersaiyan.cyanbridge.glasses.offlineauth.OfflineUnlockResult
import com.fersaiyan.cyanbridge.media.autocapture.AutoAudioCaptureService
import com.fersaiyan.cyanbridge.plugins.walkingaid.WalkingAidService
import com.fersaiyan.cyanbridge.shared.audio.AudioSessionKind
import com.fersaiyan.cyanbridge.shared.audio.AudioSessionState
import com.fersaiyan.cyanbridge.shared.glasses.FirmwarePatchRequestUiState
import com.fersaiyan.cyanbridge.shared.glasses.GlassesDashboardUiState
import com.fersaiyan.cyanbridge.shared.glasses.OtaChips
import com.fersaiyan.cyanbridge.shared.glasses.OtaFirmwareSource
import com.fersaiyan.cyanbridge.shared.glasses.OtaSectionUiState
import com.fersaiyan.cyanbridge.shared.prefs.AppPrefs
import com.fersaiyan.cyanbridge.shared.prefs.MediaPrefs
import com.fersaiyan.cyanbridge.shared.prefs.get
import com.fersaiyan.cyanbridge.ui.debug.DebugLogSupport
import com.fersaiyan.cyanbridge.ui.dialog.ExpressiveDialogs
import com.fersaiyan.cyanbridge.ui.hasBluetooth
import com.fersaiyan.cyanbridge.ui.hasWifiP2pPermission
import com.oudmon.ble.base.bluetooth.BleOperateManager
import com.oudmon.ble.base.bluetooth.DeviceManager
import com.oudmon.ble.base.communication.LargeDataHandler
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Glasses firmware update flows (personal files, catalog artifacts, patch requests) and the
 * debug OTA probes. Owns the preparation phase before [OtaManager] takes over and mirrors the
 * OTA state into the dashboard.
 */
internal class OtaCoordinator(
    private val activity: AppCompatActivity,
    private val otaManagerProvider: () -> OtaManager,
    private val host: Host,
) : ChipUpdates {
    interface Host {
        var dashboardState: GlassesDashboardUiState
        var otaSessionLease: GlassesSessionLease?
        val glassesTeardownScope: CoroutineScope
        fun rejectHeyCyanOnlyFeature(feature: String): Boolean
        fun isGlassesCommandBlocked(source: String): Boolean
        fun ensureGlassesTransportPermissions(feature: String, onGranted: () -> Unit)
        fun acquireExclusiveGlassesSession(session: GlassesSession): GlassesSessionLease?
        fun releaseExclusiveGlassesSession(lease: GlassesSessionLease?)
        fun launchPersonalFirmwarePicker()
    }

    private val otaManager: OtaManager get() = otaManagerProvider()

    init {
        // The Pro customization card installs custom HeyCyan firmware through this coordinator.
        customFirmwareHost = java.lang.ref.WeakReference(this)
    }
    private val bleReadiness = OtaBleReadiness()
    private val cyanBridgeLine = CyanBridgeLineUpdate(activity, this)
    var otaPreparationJob: Job? = null
    private var pendingPersonalFirmwareTarget: OtaTarget? = null

    /** What the running file selection updates; with one chip the update starts after its single file. */
    private var personalFirmwareChips = OtaChips.BOTH
    private var stagedPersonalWifiFirmware: File? = null

    private var otaExpectedDeviceAddress: String?
        get() = bleReadiness.otaExpectedDeviceAddress
        set(value) {
            bleReadiness.otaExpectedDeviceAddress = value
        }

    private var dashboardState: GlassesDashboardUiState
        get() = host.dashboardState
        set(value) {
            host.dashboardState = value
        }

    private var otaSessionLease: GlassesSessionLease?
        get() = host.otaSessionLease
        set(value) {
            host.otaSessionLease = value
        }

    fun dumpOtaServerInfo() {
        if (host.rejectHeyCyanOnlyFeature("HeyCyan OTA")) return
        if (!BleOperateManager.getInstance().isConnected) {
            Log.e("OTAProbe", "Bluetooth not connected. Please connect to glasses first.")
            Toast.makeText(
                activity,
                "Bluetooth not connected. Please connect to glasses first.",
                Toast.LENGTH_LONG
            ).show()
            return
        }

        LargeDataHandler.getInstance().syncDeviceInfo { _, response ->
            if (response == null) {
                Log.e("OTAProbe", "syncDeviceInfo returned null response")
                activity.runOnUiThread {
                    Toast.makeText(
                        activity,
                        "Failed to read device info for OTA",
                        Toast.LENGTH_SHORT
                    ).show()
                }
                return@syncDeviceInfo
            }

            val wifiHw = response.wifiHardwareVersion ?: ""
            val wifiFw = response.wifiFirmwareVersion ?: ""
            com.fersaiyan.cyanbridge.glasses.GlassesWifiChipInfo.record(wifiHw, wifiFw)
            val btFw = response.firmwareVersion ?: ""
            val hw = response.hardwareVersion ?: ""

            // OTA binary URL used by the official app's debug/down path.
            val otaBinaryUrl =
                "https://qcwxfactory.oss-cn-beijing.aliyuncs.com/bin/glasses/${wifiHw}.swu"

            // Try to download the OTA file directly into the app's files dir
            // so you can pull it with `adb` for inspection.
            val otaDir = File(activity.getExternalFilesDir(null), "ota")
            if (!otaDir.exists()) {
                otaDir.mkdirs()
            }
            val outFile = File(otaDir, "${wifiHw}.swu")

            CoroutineScope(Dispatchers.IO).launch {
                try {
                    Log.i(
                        "OTAProbe",
                        "Attempting OTA binary download to: ${outFile.absolutePath}"
                    )
                    val url = URL(otaBinaryUrl)
                    val conn = url.openConnection() as HttpURLConnection
                    conn.requestMethod = "GET"
                    conn.connectTimeout = 15000
                    conn.readTimeout = 60000

                    if (conn.responseCode == HttpURLConnection.HTTP_OK) {
                        conn.inputStream.use { input ->
                            FileOutputStream(outFile).use { output ->
                                val buffer = ByteArray(8 * 1024)
                                while (true) {
                                    val read = input.read(buffer)
                                    if (read <= 0) break
                                    output.write(buffer, 0, read)
                                }
                                output.flush()
                            }
                        }
                        Log.i(
                            "OTAProbe",
                            "OTA binary download completed: ${outFile.absolutePath} (size=${outFile.length()} bytes)"
                        )
                    } else {
                        Log.e(
                            "OTAProbe",
                            "OTA binary download failed, HTTP ${conn.responseCode}"
                        )
                    }
                    conn.disconnect()
                } catch (e: Exception) {
                    Log.e(
                        "OTAProbe",
                        "Exception while downloading OTA binary: ${e.message}",
                        e
                    )
                }
            }

            Log.i("OTAProbe", "==== OTA SERVER INFO START ====")
            Log.i("OTAProbe", "Device hardware version     : $hw")
            Log.i("OTAProbe", "WiFi hardware version       : $wifiHw")
            Log.i("OTAProbe", "WiFi firmware version       : $wifiFw")
            Log.i("OTAProbe", "Bluetooth firmware version  : $btFw")
            Log.i(
                "OTAProbe",
                "OTA metadata API (global)   : https://www.qlifesnap.com/glasses/app-update/last-ota"
            )
            Log.i(
                "OTAProbe",
                "OTA metadata API (China)    : https://www.qlifesnap.com/glasses/app-update/last-ota/china"
            )
            Log.i("OTAProbe", "OTA binary URL candidate    : $otaBinaryUrl")

            val lastOtaJsonTemplate = """
                {
                  "appId": <APP_ID>,
                  "uid": <USER_ID>,
                  "hardwareVersion": "$wifiHw",
                  "romVersion": "$wifiFw",
                  "os": 1,
                  "mac": "<PHONE_OR_BT_MAC>",
                  "country": "<COUNTRY_CODE>",
                  "dev": 2
                }
            """.trimIndent()

            Log.i("OTAProbe", "Sample LastOtaRequest JSON (fill in placeholders):")
            Log.i("OTAProbe", lastOtaJsonTemplate)
            Log.i(
                "OTAProbe",
                "Sample curl (metadata): curl -X POST 'https://www.qlifesnap.com/glasses/app-update/last-ota' -H 'Content-Type: application/json' -d '<JSON_ABOVE>'"
            )
            Log.i(
                "OTAProbe",
                "Sample curl (binary)  : curl -o '${wifiHw}.swu' '$otaBinaryUrl'"
            )
            Log.i("OTAProbe", "==== OTA SERVER INFO END ====")

            activity.runOnUiThread {
                Toast.makeText(
                    activity,
                    "OTA server info dumped to logcat (tag: OTAProbe)",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    /**
     * Minimal wrapper around LargeDataHandler.writeIpToSoc so we can observe
     * how the glasses behave when asked to fetch an OTA image from an HTTP
     * server under our control.
     *
     * This does not start any HTTP server on the phone; you must run one
     * yourself and point TEST_PULL_OTA_URL at it.
     */
    fun testPullModeOta() {
        if (host.rejectHeyCyanOnlyFeature("HeyCyan pull-mode OTA")) return
        if (!BuildConfig.DEBUG) {
            Log.w("PullOtaTest", "Pull-mode OTA testing is disabled outside debug builds")
            Toast.makeText(activity, "Pull-mode OTA testing is available only in debug builds.", Toast.LENGTH_LONG).show()
            return
        }
        if (host.isGlassesCommandBlocked("pull-mode OTA test")) return
        if (!BleOperateManager.getInstance().isConnected) {
            Log.e("PullOtaTest", "Bluetooth not connected. Please connect to glasses first.")
            Toast.makeText(
                activity,
                "Bluetooth not connected. Please connect to glasses first.",
                Toast.LENGTH_LONG
            ).show()
            return
        }

        val url = TEST_PULL_OTA_URL
        if (url.isBlank()) {
            Log.e("PullOtaTest", "TEST_PULL_OTA_URL is blank; edit MainActivity to set it.")
            Toast.makeText(
                activity,
                "TEST_PULL_OTA_URL is blank. Edit MainActivity first.",
                Toast.LENGTH_LONG
            ).show()
            return
        }

        val pullOtaLease = host.acquireExclusiveGlassesSession(GlassesSession.OTA) ?: return
        Log.i("PullOtaTest", "Calling writeIpToSoc with URL: $url")
        try {
            host.glassesTeardownScope.launch {
                val refusal = HeyCyanFirmwareBattery.refusal()
                if (refusal != null) {
                    Toast.makeText(activity, refusal, Toast.LENGTH_LONG).show()
                } else {
                    LargeDataHandler.getInstance().writeIpToSoc(url) { cmdType, response ->
                        Log.i(
                            "PullOtaTest",
                            "writeIpToSoc callback: cmdType=$cmdType, response=$response"
                        )
                    }
                    // Keep the exclusive BLE slot for the response window. The callback is diagnostic
                    // only, so a late vendor response cannot release a later OTA session.
                    delay(PULL_OTA_TEST_LEASE_MS)
                }
                host.releaseExclusiveGlassesSession(pullOtaLease)
            }
        } catch (e: Exception) {
            host.releaseExclusiveGlassesSession(pullOtaLease)
            Log.e("PullOtaTest", "writeIpToSoc failed", e)
        }
    }

    fun observeOtaState() {
        openOffer?.let {
            openOffer = null
            cyanBridgeLine.onAuthorizationSettled(it)
        }
        activity.lifecycleScope.launch {
            otaManager.uiState.collect { ota ->
                val preparationActive = otaPreparationJob?.isActive == true
                val sessionActive = otaManager.isActive || otaSessionLease != null
                dashboardState = dashboardState.copy(
                    ota = otaSectionUiState(ota, preparationActive, sessionActive),
                )
            }
        }
    }

    fun requestOtaFirmware(source: OtaFirmwareSource, chips: OtaChips = OtaChips.BOTH) {
        if (host.rejectHeyCyanOnlyFeature("HeyCyan OTA")) return
        if (!hasBluetooth(activity) || !hasWifiP2pPermission(activity)) {
            host.ensureGlassesTransportPermissions("Wi-Fi OTA") {
                requestOtaFirmware(source, chips)
            }
            return
        }
        if (otaManager.isActive || otaPreparationJob?.isActive == true || otaSessionLease != null) {
            Log.w("Ota", "OTA is already preparing or running")
            return
        }
        if (AutoAudioCaptureService.isRunning()) {
            Toast.makeText(activity, "Stop auto audio capture before starting a firmware update.", Toast.LENGTH_LONG).show()
            return
        }

        when (source) {
            OtaFirmwareSource.PERSONAL_FILE -> {
                val otaLease = host.acquireExclusiveGlassesSession(GlassesSession.OTA) ?: return
                otaSessionLease = otaLease
                stagedPersonalWifiFirmware = null
                personalFirmwareChips = chips
                pendingPersonalFirmwareTarget = if (chips == OtaChips.BLUETOOTH) OtaTarget.JIELI_BLE else OtaTarget.V821_WIFI
                dashboardState = dashboardState.copy(
                    ota = dashboardState.ota.copy(
                        stateLabel = "Selecting firmware",
                        detail = when (chips) {
                            OtaChips.CAMERA -> "Select the camera chip .swu file."
                            OtaChips.BLUETOOTH -> "Select the Bluetooth chip .bin file."
                            OtaChips.BOTH -> "Select the camera chip .swu file first; the Bluetooth .bin picker follows."
                        },
                        progress = null,
                        canStart = false,
                        canCancel = true,
                    ),
                )
                try {
                    host.launchPersonalFirmwarePicker()
                } catch (error: Exception) {
                    finishPersonalFirmwareSelection("Could not open the firmware picker: ${error.message}")
                }
            }
            OtaFirmwareSource.STEALTH_CATALOG,
            OtaFirmwareSource.DEBUG_CATALOG,
            -> startCatalogOta(source)
        }
    }

    /**
     * Installs a customer's custom HeyCyan firmware (from the Pro customization card) through the
     * same combined OTA as personal files; [wifiFile] null = Bluetooth only (the build leaves the Wi-Fi chip as it is).
     * Returns null when the OTA started, else why not.
     */
    fun startCustomFirmware(wifiFile: File?, bleFile: File): String? {
        if (host.rejectHeyCyanOnlyFeature("HeyCyan OTA")) return "Select your HeyCyan glasses first."
        // Wi-Fi Direct carries only the .swu stage; a Bluetooth-only build needs Bluetooth alone.
        if (!hasBluetooth(activity) || (wifiFile != null && !hasWifiP2pPermission(activity))) {
            return "Allow Bluetooth and Wi-Fi Direct access (start a firmware update from the Glasses dashboard once), then try again."
        }
        if (otaManager.isActive || otaPreparationJob?.isActive == true || otaSessionLease != null) {
            return "A firmware update is already running."
        }
        if (AutoAudioCaptureService.isRunning()) return "Stop auto audio capture before starting a firmware update."
        val otaLease = host.acquireExclusiveGlassesSession(GlassesSession.OTA) ?: return "The glasses are busy. Try again in a moment."
        otaSessionLease = otaLease
        startCombinedOtaWithLease(wifiFile, bleFile, OtaFirmwareSource.PERSONAL_FILE, otaLease)
        return null
    }

    /** The connect-time HeyCyan authorization finished; a qualifying unit may be offered an update. */
    fun onHeyCyanAuthorizationSettled(result: OfflineUnlockResult) =
        cyanBridgeLine.onAuthorizationSettled(result)

    fun onHeyCyanDisconnected() = cyanBridgeLine.onDisconnected()

    /** The firmware update offer is pending, on screen, or reporting its result; it goes before other popups. */
    internal fun isFirmwareOfferActive(): Boolean = cyanBridgeLine.isOfferActive()

    /** True while an update, media sync, live preview, recording, voice question, call, Live or Walking Aid uses the glasses. */
    override fun isGlassesBusy(): Boolean =
        otaManager.isActive || otaPreparationJob?.isActive == true || otaSessionLease != null ||
            GlassesSessionCoordinator.currentSession() != null ||
            AutoAudioCaptureService.isRunning() ||
            MediaPrefs.GlassesMedia.videoRecording[activity] ||
            GeminiLiveForegroundService.sessionRunning || WalkingAidService.isRunning() ||
            // A phone or app call, ringing or running.
            activity.getSystemService(AudioManager::class.java)?.mode != AudioManager.MODE_NORMAL ||
            AudioSessionCoordinator.snapshot().any {
                it.kind in BUSY_AUDIO_KINDS && it.state != AudioSessionState.ENDED
            }

    /** Any popup, also one added later, takes the window focus. */
    override fun isScreenFree(): Boolean =
        AppPrefs.Main.onboardingCompleted[activity] && (activity as? MainActivity)?.navigator?.isRootVisible != false &&
            activity.hasWindowFocus() && !ProductAnalyticsLifecycle.acquisitionPromptShowing(activity)

    override fun whenPermitted(chip: CyanBridgeLineChip, start: () -> Unit) {
        // Wi-Fi Direct carries the camera chip's image.
        if (chip == CyanBridgeLineChip.CAMERA) host.ensureGlassesTransportPermissions("Wi-Fi OTA", start) else start()
    }

    /**
     * Runs [download] while holding the OTA lease (the dashboard shows [downloadingLabel] and can
     * cancel), then installs the image on [chip] alone. [onFinished] gets the final state (COMPLETE or
     * FAILED; nothing after a cancel); a camera update is COMPLETE only once the glasses report [target].
     * Returns false when the update could not start.
     */
    override fun startChipUpdate(
        chip: CyanBridgeLineChip,
        target: String,
        downloadingLabel: String,
        download: suspend (DownloadProgress) -> File?,
        /** The final state, and for [OtaState.FAILED] where it stopped. */
        onFinished: (OtaState, OtaFailureStage?) -> Unit,
    ): Boolean {
        val camera = chip == CyanBridgeLineChip.CAMERA
        if (!hasBluetooth(activity) || (camera && !hasWifiP2pPermission(activity)) || isGlassesBusy()) return false
        val otaLease = host.acquireExclusiveGlassesSession(GlassesSession.OTA) ?: return false
        otaSessionLease = otaLease
        // From the download on: Android refuses to start the service once the user went to another app.
        val downloading = Any()
        var ended = FirmwareUpdateResult.CANCELLED
        FirmwareUpdateService.begin(activity, downloading)
        fun show(card: GlassesUpdateUiState) {
            GlassesUpdateHub.publish(card)
            FirmwareUpdateService.progress(activity, downloading, card.percent, card.step)
        }
        show(GlassesUpdateUiState(GlassesUpdateStep.DOWNLOADING, canCancel = true))
        glassesLostWhileDownloading = false
        // Not the activity's scope: turning the screen must not break the download off either. Undispatched, so that
        // the cleanup below also runs when it is cancelled right away.
        val job = host.glassesTeardownScope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                dashboardState = dashboardState.copy(
                    ota = dashboardState.ota.copy(
                        stateLabel = downloadingLabel,
                        detail = "",
                        progress = null,
                        canStart = false,
                        canCancel = true,
                    ),
                )
                var shown = -1
                val file = withContext(Dispatchers.IO) {
                    download { done, total ->
                        ensureActive()
                        val percent = (done * 100 / total.coerceAtLeast(1)).toInt().coerceIn(0, 100)
                        if (percent != shown) {
                            shown = percent
                            show(GlassesUpdateUiState(GlassesUpdateStep.DOWNLOADING, percent, done, total, canCancel = true))
                        }
                    }
                }
                withContext(Dispatchers.Main) {
                    if (file == null) {
                        ended = FirmwareUpdateResult.FAILED
                        GlassesUpdateHub.publish(GlassesUpdateUiState(GlassesUpdateStep.FAILED, problem = GlassesUpdateProblem.DOWNLOAD))
                        onFinished(OtaState.FAILED, OtaFailureStage.DOWNLOAD)
                    } else {
                        startCombinedOtaWithLease(
                            wifiFile = file.takeIf { camera },
                            bleFile = file.takeUnless { camera },
                            source = OtaFirmwareSource.PERSONAL_FILE,
                            otaLease = otaLease,
                            expectedCameraVersion = target.takeIf { camera },
                        ) { state ->
                            file.delete()
                            onFinished(state, if (state == OtaState.FAILED) otaManager.failureStage else null)
                        }
                    }
                }
            } catch (e: CancellationException) {
                if (glassesLostWhileDownloading) ended = FirmwareUpdateResult.FAILED
                throw e
            } catch (e: Exception) {
                Log.e("Ota", "$chip update preparation failed", e)
                ended = FirmwareUpdateResult.FAILED
                GlassesUpdateHub.publish(GlassesUpdateUiState(GlassesUpdateStep.FAILED, problem = GlassesUpdateProblem.DOWNLOAD))
                withContext(Dispatchers.Main) { onFinished(OtaState.FAILED, OtaFailureStage.DOWNLOAD) }
            } finally {
                // Nothing to end once the update itself took over.
                FirmwareUpdateService.end(activity, downloading, ended)
                if (!otaManager.isActive) {
                    withContext(NonCancellable + Dispatchers.Main) {
                        // Cancelled: nothing of it stays on the screen.
                        if (GlassesUpdateHub.update.value?.step == GlassesUpdateStep.DOWNLOADING) GlassesUpdateHub.publish(null)
                        host.releaseExclusiveGlassesSession(otaLease)
                        resetOtaDashboardToIdle()
                    }
                }
            }
        }
        chipDownload = job
        otaPreparationJob = job
        return true
    }

    /** The Bluetooth link broke while an update was being prepared; one that already runs is [OtaManager]'s. */
    fun onGlassesLostWhilePreparing() {
        // The download may be another screen's.
        chipDownload?.takeIf { it.isActive }?.let { download ->
            glassesLostWhileDownloading = true
            download.cancel()
            GlassesUpdateHub.publish(GlassesUpdateUiState(GlassesUpdateStep.FAILED, problem = GlassesUpdateProblem.BLUETOOTH))
        }
        otaPreparationJob?.cancel()
        otaPreparationJob = null
    }

    /**
     * True once the glasses report [target], build stamp included. Their Bluetooth chip may repeat the old camera
     * version for a while after the update.
     */
    private suspend fun awaitCameraVersion(target: String): Boolean {
        repeat(CAMERA_VERSION_READS) { attempt ->
            if (isExactFirmwareBaseMatch(target, GlassesWifiChipInfo.firmwareVersion.orEmpty())) return true
            Log.w("Ota", "Camera chip still reports another version (read ${attempt + 1}/$CAMERA_VERSION_READS)")
            delay(CAMERA_VERSION_RETRY_MS)
            GlassesDeviceInfoReader.readGlassesDeviceInfo()
        }
        return isExactFirmwareBaseMatch(target, GlassesWifiChipInfo.firmwareVersion.orEmpty())
    }

    /** Result of the personal firmware document picker registered by the activity. */
    fun onPersonalFirmwareDocumentPicked(uri: Uri?) {
        val target = pendingPersonalFirmwareTarget
        pendingPersonalFirmwareTarget = null
        if (target == null) return
        if (uri == null) {
            abortPersonalFirmwareSelection("Update not started: no firmware file was selected.")
        } else {
            stagePersonalFirmware(uri, target)
        }
    }

    /** Dashboard "Cancel" for both the preparation phase and a running OTA session. */
    fun cancelFromDashboard() {
        val managerWasActive = otaManager.isActive
        if (managerWasActive && !otaManager.cancel()) {
            // The buttons are gone by then; this answers a tap that came just too late.
            Toast.makeText(activity, R.string.fw_update_step_installing, Toast.LENGTH_LONG).show()
            return
        }
        otaPreparationJob?.cancel()
        otaPreparationJob = null
        chipDownload?.cancel()
        pendingPersonalFirmwareTarget = null
        stagedPersonalWifiFirmware?.takeIf { it.exists() }?.delete()
        stagedPersonalWifiFirmware = null
        if (!managerWasActive) {
            host.releaseExclusiveGlassesSession(otaSessionLease)
            resetOtaDashboardToIdle()
        }
    }

    fun onActivityDestroyed() {
        openOffer = cyanBridgeLine.openOffer
        if (chipDownload?.isActive == true) return
        otaPreparationJob?.cancel()
        otaPreparationJob = null
        pendingPersonalFirmwareTarget = null
        // Closing or turning the screen must not break an update off: it goes on (FirmwareUpdateService keeps the app
        // running) and the next screen shows it. Only "Cancel" stops it.
        if (otaManager.isActive) return
        stagedPersonalWifiFirmware?.takeIf { it.exists() }?.delete()
        stagedPersonalWifiFirmware = null
        host.releaseExclusiveGlassesSession(otaSessionLease)
    }

    private fun stagePersonalFirmware(uri: Uri, target: OtaTarget) {
        if (otaManager.isActive || otaSessionLease == null) return
        runCatching {
            activity.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        otaPreparationJob = activity.lifecycleScope.launch(Dispatchers.IO) {
            try {
                withContext(Dispatchers.Main) {
                    dashboardState = dashboardState.copy(
                        ota = dashboardState.ota.copy(
                            stateLabel = "Staging firmware",
                            detail = "Copying the selected ${target.expectedFirmwareExtension()} into private app storage...",
                            canStart = false,
                            canCancel = true,
                        ),
                    )
                }
                val firmwareFile = copyPersonalFirmware(uri, target)
                withContext(Dispatchers.Main) {
                    if (personalFirmwareChips != OtaChips.BOTH) {
                        startCombinedOtaWithLease(
                            wifiFile = firmwareFile.takeIf { target == OtaTarget.V821_WIFI },
                            bleFile = firmwareFile.takeIf { target == OtaTarget.JIELI_BLE },
                            source = OtaFirmwareSource.PERSONAL_FILE,
                            otaLease = requireNotNull(otaSessionLease),
                        )
                    } else if (target == OtaTarget.V821_WIFI) {
                        stagedPersonalWifiFirmware = firmwareFile
                        pendingPersonalFirmwareTarget = OtaTarget.JIELI_BLE
                        dashboardState = dashboardState.copy(
                            ota = dashboardState.ota.copy(
                                stateLabel = "Selecting firmware",
                                detail = "Wi-Fi SWU staged. Select the companion Bluetooth/JieLi .bin file.",
                                canStart = false,
                                canCancel = true,
                            ),
                        )
                        try {
                            host.launchPersonalFirmwarePicker()
                        } catch (error: Exception) {
                            finishPersonalFirmwareSelection("Could not open the BLE firmware picker: ${error.message}")
                        }
                    } else {
                        val wifiFile = stagedPersonalWifiFirmware
                            ?: throw IllegalStateException("The Wi-Fi firmware file was not staged")
                        stagedPersonalWifiFirmware = null
                        startCombinedOtaWithLease(
                            wifiFile = wifiFile,
                            bleFile = firmwareFile,
                            source = OtaFirmwareSource.PERSONAL_FILE,
                            otaLease = requireNotNull(otaSessionLease),
                        )
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e("Ota", "Could not import personal firmware", e)
                withContext(Dispatchers.Main) {
                    finishPersonalFirmwareSelection(
                        "Could not stage the selected firmware: ${e.message ?: "unknown error"}",
                    )
                }
            }
        }
    }

    private fun finishPersonalFirmwareSelection(message: String? = null) {
        pendingPersonalFirmwareTarget = null
        stagedPersonalWifiFirmware?.takeIf { it.exists() }?.delete()
        stagedPersonalWifiFirmware = null
        if (!otaManager.isActive) {
            host.releaseExclusiveGlassesSession(otaSessionLease)
        }
        resetOtaDashboardToIdle()
        message?.let {
            Toast.makeText(activity, it, Toast.LENGTH_LONG).show()
        }
    }

    private fun abortPersonalFirmwareSelection(message: String) {
        finishPersonalFirmwareSelection(message)
    }

    private fun copyPersonalFirmware(uri: Uri, target: OtaTarget): File {
        val displayName = personalFirmwareDisplayName(uri)
            ?: throw IllegalArgumentException("The selected document has no filename")
        if (!target.isExpectedFirmwareFilename(displayName)) {
            throw IllegalArgumentException("Select a ${target.expectedFirmwareExtension()} file for this target")
        }

        val otaDir = File(activity.filesDir, "ota/personal")
        if (!otaDir.exists() && !otaDir.mkdirs()) {
            throw IllegalStateException("Could not create private OTA storage")
        }
        val targetName = target.name.lowercase()
        val outputFile = File(
            otaDir,
            "personal_${targetName}_${System.currentTimeMillis()}${target.expectedFirmwareExtension()}",
        )
        val stagingFile = File(otaDir, ".${outputFile.name}.partial")
        try {
            activity.contentResolver.openInputStream(uri)?.use { input ->
                FileOutputStream(stagingFile).use { output -> input.copyTo(output) }
            } ?: throw IllegalArgumentException("The selected document cannot be read")

            if (stagingFile.length() <= 0L) {
                throw IllegalArgumentException("The selected firmware file is empty")
            }
            if (!stagingFile.renameTo(outputFile)) {
                throw IllegalStateException("Could not finalize the selected firmware file")
            }
            return outputFile
        } finally {
            if (stagingFile.exists()) stagingFile.delete()
        }
    }

    private fun personalFirmwareDisplayName(uri: Uri): String? {
        val displayName = runCatching {
            activity.contentResolver.query(
                uri,
                arrayOf(OpenableColumns.DISPLAY_NAME),
                null,
                null,
                null,
            )?.use { cursor ->
                val column = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (column >= 0 && cursor.moveToFirst()) cursor.getString(column) else null
            }
        }.getOrNull()
        return displayName?.trim()?.takeIf { it.isNotEmpty() }
            ?: uri.lastPathSegment?.substringAfterLast('/')?.trim()?.takeIf { it.isNotEmpty() }
    }

    fun resetOtaDashboardToIdle() {
        dashboardState = dashboardState.copy(
            ota = dashboardState.ota.copy(
                stateLabel = "Idle",
                detail = "",
                progress = null,
                canStart = true,
                canCancel = false,
            ),
        )
    }

    private fun startCombinedOtaWithLease(
        wifiFile: File?,
        bleFile: File?,
        source: OtaFirmwareSource,
        otaLease: GlassesSessionLease,
        expectedCameraVersion: String? = null,
        onFinished: ((OtaState) -> Unit)? = null,
    ) {
        if (AutoAudioCaptureService.isRunning()) {
            Toast.makeText(activity, "Stop auto audio capture before starting a firmware update.", Toast.LENGTH_LONG).show()
            GlassesUpdateHub.publish(null)
            host.releaseExclusiveGlassesSession(otaLease)
            resetOtaDashboardToIdle()
            return
        }
        Log.i(
            "Ota",
            "Starting combined ${source.name} OTA: wifi=${wifiFile?.let { "${it.name} (${it.length()} bytes)" } ?: "unchanged"}, " +
                "ble=${bleFile?.let { "${it.name} (${it.length()} bytes)" } ?: "unchanged"}",
        )
        otaExpectedDeviceAddress = runCatching { DeviceManager.getInstance().deviceAddress }
            .getOrNull()
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
        otaManager.startCombinedOta(
            wifiFirmwareFile = wifiFile,
            bleFirmwareFile = bleFile,
            awaitFreshBleReadiness = { stage ->
                bleReadiness.awaitFreshBleReadiness(stage) && (expectedCameraVersion == null || awaitCameraVersion(expectedCameraVersion))
            },
            batteryRefusal = HeyCyanFirmwareBattery::refusal,
        ) {
            // Read before the manager resets a cancelled session's state.
            val finalState = otaManager.uiState.value.state
            host.releaseExclusiveGlassesSession(otaLease)
            otaExpectedDeviceAddress = null
            activity.runOnUiThread {
                onFinished?.invoke(finalState)
                dashboardState = dashboardState.copy(
                    ota = dashboardState.ota.copy(
                        canStart = true,
                        canCancel = false,
                    ),
                )
            }
        }
    }

    /** Downloads a catalog artifact only after the shared OTA session lease is held. */
    private fun startCatalogOta(source: OtaFirmwareSource) {
        val otaLease = host.acquireExclusiveGlassesSession(GlassesSession.OTA) ?: return
        otaSessionLease = otaLease
        otaPreparationJob = activity.lifecycleScope.launch(Dispatchers.IO) {
            try {
                withContext(Dispatchers.Main) {
                    dashboardState = dashboardState.copy(
                        ota = dashboardState.ota.copy(
                            stateLabel = "Checking firmware versions",
                            detail = "Reading Wi-Fi and Bluetooth identifiers once before resolving both artifacts...",
                            canStart = false,
                            canCancel = true,
                        ),
                    )
                }

                val deviceInfo = GlassesDeviceInfoReader.readGlassesDeviceInfo()
                if (deviceInfo == null) {
                    throw IllegalStateException("Could not read glasses info. Is Bluetooth connected?")
                }

                val wifiHardwareVersion = deviceInfo.wifiHardwareVersion.orEmpty().trim()
                val wifiFirmwareVersion = deviceInfo.wifiFirmwareVersion.orEmpty().trim()
                val bleHardwareVersion = deviceInfo.hardwareVersion.orEmpty().trim()
                val bleFirmwareVersion = deviceInfo.firmwareVersion.orEmpty().trim()
                val installedFirmwareVersions = InstalledFirmwareVersions(
                    wifiHardwareVersion = wifiHardwareVersion,
                    wifiFirmwareVersion = wifiFirmwareVersion,
                    bleHardwareVersion = bleHardwareVersion,
                    bleFirmwareVersion = bleFirmwareVersion,
                )
                if (!installedFirmwareVersions.isComplete()) {
                    throw IllegalStateException("Could not read all Wi-Fi and Bluetooth firmware identifiers")
                }

                val client = FirmwareClient(activity)
                withContext(Dispatchers.Main) {
                    dashboardState = dashboardState.copy(
                        ota = dashboardState.ota.copy(
                            stateLabel = "Resolving Wi-Fi artifact",
                            detail = "Requesting the exact-base Wi-Fi .swu artifact (1/2)...",
                        ),
                    )
                }
                GlassesUpdateHub.publish(GlassesUpdateUiState(GlassesUpdateStep.DOWNLOADING, canCancel = true))
                val otaDir = File(activity.filesDir, "ota/catalog")
                val wifiResult = try {
                    client.fetchAndDownload(
                        deviceVersions = installedFirmwareVersions,
                        outputDir = otaDir,
                        target = OtaTarget.V821_WIFI,
                        source = source,
                    )
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    FirmwareResult.Error("Wi-Fi artifact request failed: ${error.message}")
                }

                if (wifiResult !is FirmwareResult.Ready) {
                    showCatalogResolutionFailure(
                        result = wifiResult,
                        source = source,
                        target = OtaTarget.V821_WIFI,
                        deviceInfo = deviceInfo,
                    )
                    return@launch
                }

                withContext(Dispatchers.Main) {
                    dashboardState = dashboardState.copy(
                        ota = dashboardState.ota.copy(
                            stateLabel = "Resolving BLE artifact",
                            detail = "Requesting the exact-base Bluetooth/JieLi .bin artifact (2/2)...",
                        ),
                    )
                }
                val bleResult = try {
                    client.fetchAndDownload(
                        deviceVersions = installedFirmwareVersions,
                        outputDir = otaDir,
                        target = OtaTarget.JIELI_BLE,
                        source = source,
                    )
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    FirmwareResult.Error("BLE artifact request failed: ${error.message}")
                }

                if (bleResult !is FirmwareResult.Ready) {
                    showCatalogResolutionFailure(
                        result = bleResult,
                        source = source,
                        target = OtaTarget.JIELI_BLE,
                        deviceInfo = deviceInfo,
                    )
                    return@launch
                }

                withContext(Dispatchers.Main) {
                    startCombinedOtaWithLease(
                        wifiFile = wifiResult.file,
                        bleFile = bleResult.file,
                        source = source,
                        otaLease = otaLease,
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e("Ota", "Catalog OTA preparation failed", e)
                withContext(Dispatchers.Main) {
                    Toast.makeText(
                        activity,
                        "Firmware preparation failed: ${e.message}",
                        Toast.LENGTH_LONG,
                    ).show()
                }
            } finally {
                // What went wrong is already in a message of its own.
                if (GlassesUpdateHub.update.value?.step == GlassesUpdateStep.DOWNLOADING) GlassesUpdateHub.publish(null)
                if (!otaManager.isActive) {
                    withContext(Dispatchers.Main) {
                        host.releaseExclusiveGlassesSession(otaLease)
                        dashboardState = dashboardState.copy(
                            ota = dashboardState.ota.copy(
                                stateLabel = "Idle",
                                detail = "",
                                progress = null,
                                canStart = true,
                                canCancel = false,
                            ),
                        )
                    }
                }
            }
        }
    }

    private suspend fun showCatalogResolutionFailure(
        result: FirmwareResult,
        source: OtaFirmwareSource,
        target: OtaTarget,
        deviceInfo: com.oudmon.ble.base.communication.bigData.resp.DeviceInfoResponse,
    ) {
        withContext(Dispatchers.Main) {
            when (result) {
                is FirmwareResult.NotAvailable -> {
                    val targetHardwareVersion = when (target) {
                        OtaTarget.V821_WIFI -> deviceInfo.wifiHardwareVersion.orEmpty()
                        OtaTarget.JIELI_BLE -> deviceInfo.hardwareVersion.orEmpty()
                    }
                    val targetFirmwareVersion = when (target) {
                        OtaTarget.V821_WIFI -> deviceInfo.wifiFirmwareVersion.orEmpty()
                        OtaTarget.JIELI_BLE -> deviceInfo.firmwareVersion.orEmpty()
                    }
                    dashboardState = dashboardState.copy(
                        ota = dashboardState.ota.copy(
                            stateLabel = "Firmware set unavailable",
                            detail = "The ${target.expectedFirmwareExtension()} artifact was not resolved; no component will be flashed.",
                        ),
                        firmwarePatchRequest = FirmwarePatchRequestUiState(
                            source = source,
                            target = target.toOtaTargetSelection(),
                            targetHardwareVersion = targetHardwareVersion.ifBlank { "unknown" },
                            targetFirmwareVersion = targetFirmwareVersion.ifBlank { "unknown" },
                            wifiHardwareVersion = deviceInfo.wifiHardwareVersion.orEmpty().ifBlank { "unknown" },
                            wifiFirmwareVersion = deviceInfo.wifiFirmwareVersion.orEmpty().ifBlank { "unknown" },
                            bleHardwareVersion = deviceInfo.hardwareVersion.orEmpty().ifBlank { "unknown" },
                            bleFirmwareVersion = deviceInfo.firmwareVersion.orEmpty().ifBlank { "unknown" },
                            relayMessage = result.message,
                            suggestedContactEmail = ProSubscriptionServerPrefs.getAccountEmail(activity),
                        ),
                    )
                }

                is FirmwareResult.AccessibilityVerificationRequired -> ExpressiveDialogs.alert(
                    activity = activity,
                    title = "Recording light firmware",
                    message = "This firmware is only for blind and low-vision users. Request it from Glasses customization in the " +
                        "Pro settings; after a person approves it, the firmware is emailed to you.",
                    confirm = ExpressiveDialogs.Action("OK"),
                )

                is FirmwareResult.DebugAccessRequired -> {
                    ExpressiveDialogs.alert(
                        activity = activity,
                        title = "Debug Firmware Access Required",
                        message = result.message,
                        confirm = ExpressiveDialogs.Action("OK"),
                    )
                }

                is FirmwareResult.SubscriptionRequired -> {
                    val copy = firmwareSubscriptionGateCopy(result.currentPlan)
                    ExpressiveDialogs.alert(
                        activity = activity,
                        title = copy.title,
                        message = copy.message,
                        dismiss = ExpressiveDialogs.Action("Not now"),
                        confirm = ExpressiveDialogs.Action(copy.actionLabel) {
                            activity.startActivity(
                                AppRoute.PRO_SUBSCRIPTION.intent(activity).apply {
                                    putExtra(ProSubscriptionDestination.EXTRA_INITIAL_PLAN, "standard")
                                    putExtra(ProSubscriptionDestination.EXTRA_CHANGE_PLAN, true)
                                },
                            )
                        },
                    )
                }

                is FirmwareResult.Error -> {
                    Toast.makeText(
                        activity,
                        "Firmware resolution failed: ${result.message}",
                        Toast.LENGTH_LONG,
                    ).show()
                }

                is FirmwareResult.Ready -> Unit
            }
        }
    }

    fun submitFirmwarePatchRequest(
        request: FirmwarePatchRequestUiState,
        contactEmail: String,
    ) {
        Toast.makeText(activity, "Collecting firmware diagnostics...", Toast.LENGTH_SHORT).show()
        activity.lifecycleScope.launch(Dispatchers.IO) {
            val result = DebugLogSupport.sendFirmwarePatchRequest(
                context = activity,
                contactEmail = contactEmail,
                request = DebugLogSupport.FirmwarePatchRequest(
                    source = request.source.label,
                    target = request.target.label,
                    targetHardwareVersion = request.targetHardwareVersion,
                    targetFirmwareVersion = request.targetFirmwareVersion,
                    wifiHardwareVersion = request.wifiHardwareVersion,
                    wifiFirmwareVersion = request.wifiFirmwareVersion,
                    bleHardwareVersion = request.bleHardwareVersion,
                    bleFirmwareVersion = request.bleFirmwareVersion,
                    relayMessage = request.relayMessage,
                ),
                relayBaseUrl = firmwareRelayBaseUrl(activity),
            )
            withContext(Dispatchers.Main) {
                result.onSuccess { logId ->
                    dashboardState = dashboardState.copy(firmwarePatchRequest = null)
                    Toast.makeText(
                        activity,
                        "Patch request sent. Reference: $logId",
                        Toast.LENGTH_LONG,
                    ).show()
                }.onFailure { error ->
                    Log.e("Ota", "Could not send firmware patch request", error)
                    dashboardState.firmwarePatchRequest?.let { activeRequest ->
                        dashboardState = dashboardState.copy(
                            firmwarePatchRequest = activeRequest.copy(
                                isSubmitting = false,
                                submissionError = "Could not send the request. Check your connection and try again.",
                            ),
                        )
                    }
                    Toast.makeText(
                        activity,
                        "Could not send patch request: ${error.message}",
                        Toast.LENGTH_LONG,
                    ).show()
                }
            }
        }
    }

    companion object {
        /** [CyanBridgeLineUpdate.openOffer] of a screen that is gone, for the next one. */
        private var openOffer: OfflineUnlockResult? = null

        /** The running download of [startChipUpdate]; like the update it outlives the screen that started it. */
        @Volatile
        private var chipDownload: Job? = null

        @Volatile
        private var glassesLostWhileDownloading = false

        private const val PULL_OTA_TEST_LEASE_MS = 10_000L
        private const val CAMERA_VERSION_READS = 6
        private const val CAMERA_VERSION_RETRY_MS = 5_000L

        private val BUSY_AUDIO_KINDS = setOf(
            AudioSessionKind.VOICE_COMMAND,
            AudioSessionKind.CONVERSATION,
            AudioSessionKind.RECORDING,
        )

        // Edit this URL before using the pull-mode OTA test button.
        // In the official app, the phone runs an HTTP server on its own
        // Wi‑Fi Direct address and the glasses fetch the file from there.
        // For experiments you can point this at a simple `python -m http.server`
        // instance on the phone or on a reachable host.
        private const val TEST_PULL_OTA_URL =
            "http://192.168.49.1:8080/dummy.swu"
    }
}

/** Maps the [OtaManager] state onto the dashboard OTA section. */
internal fun otaSectionUiState(
    ota: OtaUiState,
    preparationActive: Boolean,
    sessionActive: Boolean,
): OtaSectionUiState {
    val terminal = ota.state == OtaState.IDLE ||
        ota.state == OtaState.COMPLETE ||
        ota.state == OtaState.FAILED
    return OtaSectionUiState(
        stateLabel = ota.state.name.replace("_", " ").lowercase()
            .replaceFirstChar { it.uppercase() },
        detail = ota.detail.ifBlank { ota.error.orEmpty() },
        progress = ota.progress,
        canStart = terminal && !preparationActive && !sessionActive,
        canCancel = (preparationActive || sessionActive) &&
            (ota.canCancel || ota.state == OtaState.IDLE || ota.state == OtaState.FAILED),
    )
}

internal fun OtaTarget.toOtaTargetSelection(): com.fersaiyan.cyanbridge.shared.glasses.OtaTargetSelection = when (this) {
    OtaTarget.V821_WIFI -> com.fersaiyan.cyanbridge.shared.glasses.OtaTargetSelection.V821_WIFI
    OtaTarget.JIELI_BLE -> com.fersaiyan.cyanbridge.shared.glasses.OtaTargetSelection.JIELI_BLE
}

/**
 * The live coordinator, for [startCustomFirmware] calls from the Pro customization card and the
 * HeyCyan connection hooks.
 */
@Volatile
internal var customFirmwareHost: java.lang.ref.WeakReference<OtaCoordinator>? = null
