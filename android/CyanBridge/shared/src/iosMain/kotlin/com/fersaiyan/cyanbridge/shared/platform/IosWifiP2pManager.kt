package com.fersaiyan.cyanbridge.shared.platform

import kotlin.native.Platform
import com.fersaiyan.cyanbridge.shared.generated.resources.Res
import com.fersaiyan.cyanbridge.shared.generated.resources.i18n_ios_wifi_join_failed
import com.fersaiyan.cyanbridge.shared.generated.resources.i18n_ios_wifi_join_not_connected
import org.jetbrains.compose.resources.getString
import kotlinx.coroutines.withTimeoutOrNull
import com.fersaiyan.cyanbridge.shared.network.P2pConnectionState
import com.fersaiyan.cyanbridge.shared.network.P2pPeer
import com.fersaiyan.cyanbridge.shared.network.WifiP2pManager
import kotlin.coroutines.resume
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.suspendCancellableCoroutine
import platform.NetworkExtension.NEHotspotConfiguration
import platform.NetworkExtension.NEHotspotConfigurationManager
import platform.NetworkExtension.NEHotspotNetwork

// ── iOS local Wi-Fi manager using NEHotspotConfiguration ──

/**
 * iOS local Wi-Fi manager using NEHotspotConfiguration.
 * iOS does not support Android-style Wi-Fi Direct peer discovery. This adapter
 * joins a glasses-owned hotspot and relies on the BLE-reported device IP.
 */
internal class IosWifiP2pManager : WifiP2pManager {
    private val _isAvailable = MutableStateFlow(true)
    override val isAvailable: StateFlow<Boolean> = _isAvailable.asStateFlow()
    override val supportsTrueWifiDirect: Boolean = false

    private val _connectionState = MutableStateFlow(P2pConnectionState.IDLE)
    override val connectionState: Flow<P2pConnectionState> = _connectionState.asStateFlow()

    private val _glassesIpAddress = MutableStateFlow<String?>(null)
    override val glassesIpAddress: StateFlow<String?> = _glassesIpAddress.asStateFlow()
    private var connectedSsid: String? = null

    override fun discoverPeers(): Flow<P2pPeer> = flow {
        PlatformLogger.i(TAG, "Wi-Fi discovery on iOS uses NEHotspotConfiguration")
        // iOS doesn't support Wi-Fi Direct peer discovery like Android.
        // The glasses expose a Wi-Fi hotspot that the phone joins via NEHotspotConfiguration.
        // Discovery is handled by BLE scanning instead.
    }

    override fun stopDiscovery() {
        PlatformLogger.i(TAG, "Stopping Wi-Fi discovery")
    }

    override suspend fun connect(peerAddress: String) {
        val separator = peerAddress.indexOf('|')
        val ssid = if (separator >= 0) peerAddress.substring(0, separator) else peerAddress
        val passphrase = if (separator >= 0) peerAddress.substring(separator + 1) else ""
        connectToHotspot(ssid, passphrase)
    }

    suspend fun connectToHotspot(ssidValue: String, passphrase: String) {
        val ssid = ssidValue.trim()
        require(ssid.isNotEmpty()) { "An iOS hotspot SSID is required" }
        PlatformLogger.i(TAG, "Preparing to join Wi-Fi hotspot: $ssid")
        _connectionState.value = P2pConnectionState.CONNECTING
        if (glassesNetworkReady) {
            _connectionState.value = P2pConnectionState.CONNECTED
            return
        }
        try {
            if (currentNetworkSsid() == ssid) {
                connectedSsid = ssid
                _connectionState.value = P2pConnectionState.CONNECTED
                PlatformLogger.i(TAG, "Already connected to Wi-Fi hotspot: $ssid")
                return
            }

            val configuration = if (passphrase.isBlank()) {
                NEHotspotConfiguration(sSID = ssid)
            } else {
                NEHotspotConfiguration(sSID = ssid, passphrase = passphrase, isWEP = false)
            }
            // Saved (not join-once) so iOS asks "Join Wi-Fi network?" only the first time; leaving is done
            // by turning the glasses' access point off (see disconnect).
            configuration.joinOnce = false
            val applyError = applyConfiguration(configuration)
            if (applyError != null) {
                PlatformLogger.w(TAG, "iOS hotspot configuration was not accepted: $applyError")
            }

            if (!waitForCurrentNetwork(ssid)) {
                throw IllegalStateException(
                    if (applyError == null) {
                        getString(Res.string.i18n_ios_wifi_join_not_connected, ssid)
                    } else {
                        getString(Res.string.i18n_ios_wifi_join_failed, ssid, applyError)
                    },
                )
            }
            connectedSsid = ssid
            _connectionState.value = P2pConnectionState.CONNECTED
            PlatformLogger.i(TAG, "Wi-Fi hotspot connected: $ssid")
        } catch (error: Exception) {
            _connectionState.value = P2pConnectionState.ERROR
            PlatformLogger.e(TAG, "Wi-Fi hotspot connection failed", error)
            throw error
        }
    }

    /**
     * Callers first take the glasses out of transfer mode, which turns their access point off; iOS then
     * returns to the previous network by itself. The saved configuration is kept so the next transfer
     * joins without the system prompt (removing it made iOS ask on every camera-button photo). Only when
     * the phone is still on the glasses' network after [LEAVE_HOTSPOT_TIMEOUT_MS] is it removed, so a
     * cloud AI request never waits behind a network without internet.
     */
    override suspend fun disconnect() {
        PlatformLogger.i(TAG, "Disconnecting from Wi-Fi hotspot")
        _connectionState.value = P2pConnectionState.DISCONNECTING
        connectedSsid?.let { ssid ->
            val left = withTimeoutOrNull(LEAVE_HOTSPOT_TIMEOUT_MS) {
                while (currentNetworkSsid() == ssid) delay(250L)
                true
            } ?: false
            if (!left) {
                PlatformLogger.w(TAG, "Still on $ssid after ${LEAVE_HOTSPOT_TIMEOUT_MS} ms; removing its configuration")
                NEHotspotConfigurationManager.sharedManager.removeConfigurationForSSID(ssid)
            }
        }
        connectedSsid = null
        _connectionState.value = P2pConnectionState.IDLE
    }

    override fun isConnected(): Boolean = _connectionState.value == P2pConnectionState.CONNECTED

    override fun setGlassesIpAddress(ip: String) {
        PlatformLogger.i(TAG, "Glasses IP address set: $ip")
        _glassesIpAddress.value = ip
    }

    override suspend fun bindToP2pNetwork(): Boolean {
        // iOS has no process-level equivalent of Android's bindProcessToNetwork().
        // If the SSID is known, verify it; otherwise the media.config request is
        // the end-to-end readiness probe for an already-connected network.
        val expectedSsid = connectedSsid ?: return true
        if (currentNetworkSsid() != expectedSsid) {
            _connectionState.value = P2pConnectionState.IDLE
            return false
        }
        return true
    }

    override fun cancelConnection() {
        _connectionState.value = P2pConnectionState.IDLE
    }

    suspend fun hasCurrentWifiConnection(): Boolean = currentNetworkSsid() != null

    /**
     * Asks iOS to join the glasses hotspot. Returns null when iOS accepted the
     * request, or the error text when it did not (for example, builds signed
     * without the Hotspot entitlement). Callers verify the link over HTTP, which
     * works without the Wi-Fi information entitlement.
     */
    suspend fun requestHotspotJoin(ssidValue: String, passphrase: String): String? {
        val ssid = ssidValue.trim()
        if (ssid.isEmpty()) return "Missing hotspot SSID"
        _connectionState.value = P2pConnectionState.CONNECTING
        joinDeclined = false
        if (glassesNetworkReady) return null
        val configuration = if (passphrase.isBlank()) {
            NEHotspotConfiguration(sSID = ssid)
        } else {
            NEHotspotConfiguration(sSID = ssid, passphrase = passphrase, isWEP = false)
        }
        // Saved (not join-once) so iOS asks "Join Wi-Fi network?" only the first time; leaving is done
            // by turning the glasses' access point off (see disconnect).
            configuration.joinOnce = false
        return applyConfiguration(configuration).also { error ->
            connectedSsid = if (error == null) ssid else null
        }
    }

    fun markConnected() {
        _connectionState.value = P2pConnectionState.CONNECTED
    }

    /**
     * Test phones only: simulators cannot join a Wi-Fi network, so the glasses' network is already there. Debug builds
     * started with `-glassesNetworkReady` skip the join; release builds never do.
     */
    @OptIn(kotlin.experimental.ExperimentalNativeApi::class)
    private val glassesNetworkReady: Boolean by lazy {
        Platform.isDebugBinary && "-glassesNetworkReady" in platform.Foundation.NSProcessInfo.processInfo.arguments
    }

    /** The user answered the last join question with Cancel. */
    var joinDeclined = false
        private set

    private suspend fun applyConfiguration(configuration: NEHotspotConfiguration): String? =
        suspendCancellableCoroutine { continuation ->
            NEHotspotConfigurationManager.sharedManager.applyConfiguration(configuration) { error ->
                if (continuation.isActive) {
                    joinDeclined = error?.code == NE_HOTSPOT_USER_DENIED
                    // Already on that network (saved configuration): not an error.
                    val alreadyAssociated = error?.code == NE_HOTSPOT_ALREADY_ASSOCIATED
                    continuation.resume(if (alreadyAssociated) null else error?.localizedDescription)
                }
            }
        }

    private suspend fun waitForCurrentNetwork(expectedSsid: String): Boolean {
        repeat(20) { attempt ->
            if (currentNetworkSsid() == expectedSsid) return true
            if (attempt < 19) delay(1_000L)
        }
        return false
    }

    private suspend fun currentNetworkSsid(): String? =
        suspendCancellableCoroutine { continuation ->
            NEHotspotNetwork.fetchCurrentWithCompletionHandler { network ->
                if (continuation.isActive) {
                    continuation.resume(network?.SSID)
                }
            }
        }

    companion object {
        private const val TAG = "IosWifiP2p"
    }
}

/** NEHotspotConfigurationError.alreadyAssociated. */
private const val NE_HOTSPOT_ALREADY_ASSOCIATED = 13L
private const val NE_HOTSPOT_USER_DENIED = 7L
private const val LEAVE_HOTSPOT_TIMEOUT_MS = 5_000L
