package com.fersaiyan.cyanbridge.glasses.guide

import android.content.Context
import android.util.Log
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import com.fersaiyan.cyanbridge.MainActivity
import com.fersaiyan.cyanbridge.R
import com.fersaiyan.cyanbridge.glasses.GlassesDeviceInfoReader
import com.fersaiyan.cyanbridge.glasses.offlineauth.HeyCyanGateState
import com.fersaiyan.cyanbridge.glasses.offlineauth.HeyCyanGateTrigger
import com.fersaiyan.cyanbridge.ota.customFirmwareHost
import com.fersaiyan.cyanbridge.shared.glasses.guide.GuideRequestKey
import com.fersaiyan.cyanbridge.shared.glasses.guide.WalkthroughDecision
import com.fersaiyan.cyanbridge.shared.glasses.guide.WalkthroughPolicy
import com.fersaiyan.cyanbridge.shared.glasses.guide.WalkthroughSignals
import com.fersaiyan.cyanbridge.shared.prefs.AppPrefs
import com.fersaiyan.cyanbridge.shared.prefs.get
import com.fersaiyan.cyanbridge.shared.prefs.set
import com.fersaiyan.cyanbridge.ui.dialog.ExpressiveDialogs
import com.fersaiyan.cyanbridge.ui.guide.GlassesControlsDestination
import com.fersaiyan.cyanbridge.ui.nav.AppRoute
import com.oudmon.ble.base.bluetooth.BleOperateManager
import com.oudmon.ble.base.bluetooth.DeviceManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * The controls guide for the connected HeyCyan glasses: after each connection's authorization settles
 * it refreshes the cached guide (new firmware, other language, weekly re-check) and then offers the
 * short walkthrough once per pair of glasses. The firmware update offer goes first; the walkthrough
 * waits until that offer is decided, closed, and any update has finished.
 */
internal object GlassesControlsGuideService {
    private const val TAG = "GlassesGuide"
    private const val POLL_MS = 2_000L
    private const val VERSIONS_WAIT_MS = 6_000L

    private val refreshLock = Mutex()

    @Volatile
    private var generation = 0L

    @Volatile
    private var connectionJob: Job? = null

    @Volatile
    private var offerHandle: ExpressiveDialogs.Handle? = null

    /** Called once per HeyCyan connection, after the connect-time authorization finished. */
    fun onHeyCyanConnected(activity: AppCompatActivity) {
        val token = ++generation
        connectionJob?.cancel()
        connectionJob = activity.lifecycleScope.launch {
            val mac = currentMac(activity) ?: return@launch
            val cached = withContext(Dispatchers.IO) { refreshConnected(activity, mac) }
            if (cached == null) {
                Log.i(TAG, "no controls guide for these glasses on this connection")
                return@launch
            }
            offerWalkthrough(activity, token, mac, guideReady = cached.guide.isWalkthroughReady)
        }
    }

    fun onHeyCyanDisconnected() {
        generation++
        connectionJob?.cancel()
        connectionJob = null
        // Closed by the disconnect, not by the person: the offer stays due for the next connection.
        val handle = offerHandle
        offerHandle = null
        handle?.let { runCatching { it.dismiss() } }
    }

    /** The glasses whose guide the controls screen shows: the connected pair, else the last one. */
    fun currentMac(context: Context): String? =
        runCatching { DeviceManager.getInstance().deviceAddress }.getOrNull()?.trim()?.takeIf { it.isNotEmpty() }
            ?: AppPrefs.DeviceProfile.lastMac[context]?.trim()?.takeIf { it.isNotEmpty() }

    fun isConnected(): Boolean = runCatching { BleOperateManager.getInstance().isConnected }.getOrDefault(false)

    /**
     * Refreshes the guide of the connected glasses (call off the main thread). Uses the BLE versions an
     * earlier connect-time read left, else reads them. Returns the guide to show, cached or fresh.
     */
    suspend fun refreshConnected(context: Context, mac: String): CachedGlassesGuide? = refreshLock.withLock {
        val repository = GlassesGuideRepository(context)
        if (!isConnected()) return@withLock repository.load(mac)
        val versions = awaitBleVersions() ?: run {
            Log.i(TAG, "no device info; showing the cached guide")
            return@withLock repository.load(mac)
        }
        val request = GuideRequestKey.of(
            layoutId = HeyCyanGateState.layoutId,
            hardware = versions.first,
            firmware = versions.second,
            locale = context.getString(R.string.controls_guide_locale),
        )
        repository.refresh(mac, request)
    }

    private suspend fun awaitBleVersions(): Pair<String, String>? {
        GlassesDeviceInfoReader.lastBleVersions?.let { return it }
        // The connect-time device-info read usually lands within a few seconds; ask ourselves after that.
        var waited = 0L
        while (waited < VERSIONS_WAIT_MS) {
            delay(500)
            waited += 500
            GlassesDeviceInfoReader.lastBleVersions?.let { return it }
        }
        GlassesDeviceInfoReader.readGlassesDeviceInfo()
        GlassesDeviceInfoReader.lastBleVersions?.let { return it }
        delay(3_000)
        GlassesDeviceInfoReader.readGlassesDeviceInfo()
        return GlassesDeviceInfoReader.lastBleVersions
    }

    private suspend fun offerWalkthrough(activity: AppCompatActivity, token: Long, mac: String, guideReady: Boolean) {
        val key = WalkthroughPolicy.offerKey(mac)
        val offered = AppPrefs.DeviceProfile.controlsGuideOffered[key]
        while (token == generation && isConnected()) {
            val top = runCatching { (activity as? MainActivity)?.navigator?.top?.route }.getOrNull()
            if (top == AppRoute.GLASSES_CONTROLS) {
                // The person opened the guide already: nothing to offer for these glasses.
                offered[activity] = true
                return
            }
            val ota = customFirmwareHost?.get()
            val decision = WalkthroughPolicy.decide(
                WalkthroughSignals(
                    alreadyOffered = offered[activity],
                    guideReady = guideReady,
                    onboardingCompleted = AppPrefs.Main.onboardingCompleted[activity],
                    onboardingOnScreen = top in ONBOARDING_ROUTES,
                    firmwareOfferActive = ota?.isFirmwareOfferActive() == true,
                    otherPopupShowing = HeyCyanGateTrigger.isShowingPopup(),
                    appInForeground = activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED),
                    glassesBusy = ota?.isGlassesBusy() == true,
                ),
            )
            when (decision) {
                WalkthroughDecision.SKIP -> return
                WalkthroughDecision.WAIT -> delay(POLL_MS)
                WalkthroughDecision.OFFER -> {
                    showOffer(activity, mac)
                    return
                }
            }
        }
    }

    private fun showOffer(activity: AppCompatActivity, mac: String) {
        val offered = AppPrefs.DeviceProfile.controlsGuideOffered[WalkthroughPolicy.offerKey(mac)]
        // Answered either way (or dismissed with Back), it is not offered again for these glasses.
        var handle: ExpressiveDialogs.Handle? = null
        handle = ExpressiveDialogs.alert(
            activity = activity,
            title = activity.getString(R.string.controls_guide_offer_title),
            message = activity.getString(R.string.controls_guide_offer_body),
            confirm = ExpressiveDialogs.Action(activity.getString(R.string.controls_guide_offer_start)) {
                activity.startActivity(GlassesControlsDestination.tourIntent(activity))
            },
            dismiss = ExpressiveDialogs.Action(activity.getString(R.string.controls_guide_not_now)),
            onDismiss = {
                if (offerHandle === handle) {
                    offered[activity] = true
                    offerHandle = null
                }
            },
        )
        offerHandle = handle
    }

    private val ONBOARDING_ROUTES = setOf(
        AppRoute.WELCOME,
        AppRoute.BATTERY_GUIDE,
        AppRoute.ONBOARDING_FEATURE,
        AppRoute.DEVICE_BIND,
        AppRoute.META_PAIRING,
        AppRoute.VOICE_ENROLLMENT,
    )
}
