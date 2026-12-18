package com.fersaiyan.cyanbridge.devices.njy

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Network
import android.net.wifi.WpsInfo
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pManager
import android.os.Looper
import android.util.Log
import androidx.core.content.ContextCompat
import com.fersaiyan.cyanbridge.network.GlassesNetworkSessionCoordinator
import com.fersaiyan.cyanbridge.network.WifiP2pChannelGroupDriver
import com.fersaiyan.cyanbridge.shared.network.session.GlassesLinkClaim
import com.fersaiyan.cyanbridge.shared.network.session.GlassesLinkClient
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException

/**
 * Wi-Fi Direct link to Microwear W AI glasses. The glasses announce themselves under the name the app sent over
 * BLE and own the group (192.168.6.1), so the phone joins as a client. The link is claimed from
 * [GlassesNetworkSessionCoordinator], which confirms the group removal on [close].
 */
internal class NjyP2pTransport(context: Context) {
    private val context = context.applicationContext
    private val manager = context.getSystemService(Context.WIFI_P2P_SERVICE) as? WifiP2pManager
    private val routes = GlassesNetworkSessionCoordinator.routes(context)
    private var channel: WifiP2pManager.Channel? = null
    private var linkClaim: GlassesLinkClaim? = null
    private var receiver: BroadcastReceiver? = null

    /**
     * Joins the group of the peer named [peerName] and returns the network to reach its HTTP server, or null when
     * Android does not list the group as a network (seen on a Galaxy S24 Ultra joining as a client): the group
     * subnet is then reachable through the default routing.
     */
    @SuppressLint("MissingPermission") // The media sync asks for the Wi-Fi Direct permissions before it starts.
    suspend fun connect(peerName: String): Network? = withContext(Dispatchers.Main) {
        val manager = manager ?: throw IOException("Wi-Fi Direct is not available on this phone")
        val claim = GlassesNetworkSessionCoordinator.claimVendorLink(context, GlassesLinkClient.NJY_WIFI_DIRECT)
            ?: throw IOException("The glasses Wi-Fi link is still owned by another session")
        linkClaim = claim

        val current = manager.initialize(context, Looper.getMainLooper(), null)
            ?: throw IOException("Wi-Fi Direct channel initialization failed")
        channel = current

        val groupInterface = CompletableDeferred<String>()
        var connectIssued = false

        fun checkGroup() {
            if (channel !== current || !connectIssued) return

            manager.requestGroupInfo(current) { group ->
                if (channel !== current || group == null) return@requestGroupInfo

                val members = listOfNotNull(group.owner) + group.clientList
                if (members.none { peerName.equals(it.deviceName, ignoreCase = true) }) return@requestGroupInfo

                val interfaceName = group.`interface`?.takeIf(String::isNotBlank) ?: return@requestGroupInfo
                GlassesNetworkSessionCoordinator.core.markGroupFormed(claim)
                groupInterface.complete(interfaceName)
            }
        }

        fun connectToPeer() {
            if (channel !== current || connectIssued) return

            manager.requestPeers(current) { peers ->
                if (channel !== current || connectIssued) return@requestPeers

                val glasses = peers.deviceList.firstOrNull { peerName.equals(it.deviceName, ignoreCase = true) }
                    ?: return@requestPeers
                connectIssued = true
                Log.i(TAG, "Joining ${glasses.deviceName}")

                val config = WifiP2pConfig().apply {
                    deviceAddress = glasses.deviceAddress
                    wps.setup = WpsInfo.PBC
                    groupOwnerIntent = WifiP2pConfig.GROUP_OWNER_INTENT_MIN
                }
                manager.connect(current, config, object : WifiP2pManager.ActionListener {
                    override fun onSuccess() = checkGroup()

                    override fun onFailure(reason: Int) {
                        groupInterface.completeExceptionally(IOException("Wi-Fi Direct connect failed (reason $reason)"))
                    }
                })
            }
        }

        val listener = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                when (intent?.action) {
                    WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION -> connectToPeer()
                    WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION -> checkGroup()
                }
            }
        }
        receiver = listener
        ContextCompat.registerReceiver(
            context,
            listener,
            IntentFilter().apply {
                addAction(WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION)
                addAction(WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION)
            },
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )

        val interfaceName = withTimeout(GROUP_TIMEOUT_MS) {
            coroutineScope {
                val discovery = launch {
                    while (true) {
                        if (!connectIssued) discoverPeers(manager, current, groupInterface, ::connectToPeer)
                        checkGroup()
                        delay(DISCOVERY_RETRY_MS)
                    }
                }

                try {
                    groupInterface.await()
                } finally {
                    discovery.cancel()
                }
            }
        }

        awaitRoute(interfaceName)
    }

    @SuppressLint("MissingPermission")
    private fun discoverPeers(
        manager: WifiP2pManager,
        channel: WifiP2pManager.Channel,
        groupInterface: CompletableDeferred<String>,
        onDiscoveryStarted: () -> Unit,
    ) {
        manager.discoverPeers(channel, object : WifiP2pManager.ActionListener {
            override fun onSuccess() = onDiscoveryStarted()

            override fun onFailure(reason: Int) {
                // BUSY usually means a discovery is already running; keep waiting for peers.
                if (reason == WifiP2pManager.BUSY) return

                groupInterface.completeExceptionally(IOException("Wi-Fi Direct discovery failed (reason $reason)"))
            }
        })
    }

    private suspend fun awaitRoute(interfaceName: String): Network? {
        val network = withTimeoutOrNull(ROUTE_TIMEOUT_MS) {
            var listed = routes.findNetworkByInterface(interfaceName)

            while (listed == null) {
                delay(ROUTE_POLL_MS)
                listed = routes.findNetworkByInterface(interfaceName)
            }

            listed
        }
        if (network == null) Log.i(TAG, "Android lists no network for $interfaceName, using the default routing")

        return network
    }

    @SuppressLint("MissingPermission")
    suspend fun close() = withContext(Dispatchers.Main) {
        receiver?.let { runCatching { context.unregisterReceiver(it) } }
        receiver = null

        val claim = linkClaim
        linkClaim = null
        val current = channel
        channel = null // Late Android callbacks of this attempt are ignored from here on.

        if (current == null || manager == null) {
            claim?.let { GlassesNetworkSessionCoordinator.releaseVendorLink(context, it, driver = null) }
            return@withContext
        }

        manager.stopPeerDiscovery(current, null)
        manager.cancelConnect(current, null)
        if (claim == null) {
            current.close()
            return@withContext
        }

        val removed = GlassesNetworkSessionCoordinator.releaseVendorLinkAndAwait(
            context,
            claim,
            WifiP2pChannelGroupDriver(context, manager, current),
        )
        if (!removed) Log.w(TAG, "Wi-Fi Direct group removal was not confirmed; the session keeps retrying")
    }

    private companion object {
        const val TAG = "NjyP2p"
        const val GROUP_TIMEOUT_MS = 60_000L
        const val DISCOVERY_RETRY_MS = 2_000L
        const val ROUTE_TIMEOUT_MS = 3_000L
        const val ROUTE_POLL_MS = 250L
    }
}
