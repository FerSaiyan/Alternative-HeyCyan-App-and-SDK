package com.fersaiyan.cyanbridge.ui

import com.fersaiyan.cyanbridge.shared.devices.GlassesProtocolDetector
import com.fersaiyan.cyanbridge.shared.devices.PairingAction
import com.fersaiyan.cyanbridge.shared.devices.PairingScanCheck
import com.fersaiyan.cyanbridge.shared.devices.ScanCheckAction
import com.fersaiyan.cyanbridge.shared.devices.ScanEvidenceStrength
import com.fersaiyan.cyanbridge.shared.ui.glasses.MetaPairingTexts
import com.fersaiyan.cyanbridge.devices.metarayban.MetaRaybanManager
import com.fersaiyan.cyanbridge.devices.metarayban.MetaSelection
import androidx.activity.result.contract.ActivityResultContracts
import com.fersaiyan.cyanbridge.ui.nav.AppRoute
import com.fersaiyan.cyanbridge.ui.nav.NavScreen
import com.fersaiyan.cyanbridge.shared.devices.tunebuds.TuneBudsProtocol
import com.fersaiyan.cyanbridge.shared.devices.BleDeviceClassifier
import com.fersaiyan.cyanbridge.shared.devices.DeviceProfile
import com.fersaiyan.cyanbridge.shared.devices.ScannedDevice as SharedScannedDevice
import com.fersaiyan.cyanbridge.shared.devices.mentra.Ar99Advertisement
import com.fersaiyan.cyanbridge.shared.devices.mentra.MentraSdkModel

import android.annotation.SuppressLint
import com.fersaiyan.cyanbridge.R
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.le.ScanResult
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.widget.Toast
import androidx.lifecycle.lifecycleScope
import com.fersaiyan.cyanbridge.shared.devices.DeviceClass
import com.fersaiyan.cyanbridge.devices.DeviceClassifier
import com.fersaiyan.cyanbridge.devices.DeviceProfileStore
import com.fersaiyan.cyanbridge.glasses.HeyCyanServiceCheck
import com.fersaiyan.cyanbridge.devices.eyevue.EyevueManager
import com.fersaiyan.cyanbridge.devices.mentra.MentraLiveManager
import com.fersaiyan.cyanbridge.devices.meizumyvu.MeizuMyvuManager
import com.fersaiyan.cyanbridge.devices.memomind.MemoMindManager
import com.fersaiyan.cyanbridge.devices.moyoung.MoyoungW620Manager
import com.fersaiyan.cyanbridge.devices.tunebuds.TuneBudsManager
import com.fersaiyan.cyanbridge.devices.ScannedDevice
import com.fersaiyan.cyanbridge.devices.mergeRowFor
import com.fersaiyan.cyanbridge.shared.ui.DeviceBindConnection
import com.fersaiyan.cyanbridge.shared.ui.DeviceBindScreen
import com.fersaiyan.cyanbridge.shared.ui.DeviceBindViewModel
import com.fersaiyan.cyanbridge.ui.dialog.ExpressiveDialogs
import com.hjq.permissions.OnPermissionCallback
import com.hjq.permissions.XXPermissions
import com.oudmon.ble.base.bluetooth.BleOperateManager
import com.oudmon.ble.base.communication.LargeDataHandler
import com.oudmon.ble.base.communication.utils.ByteUtil
import com.oudmon.ble.base.scan.BleScannerHelper
import com.oudmon.ble.base.scan.ScanRecord
import com.oudmon.ble.base.scan.ScanWrapperCallback
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import org.greenrobot.eventbus.EventBus
import org.greenrobot.eventbus.Subscribe
import org.greenrobot.eventbus.ThreadMode

class DeviceBindDestination : NavScreen() {
    /** The system "turn on Bluetooth" request (was onActivityResult with REQUEST_ENABLE_BLUETOOTH). */
    private val enableBluetooth = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        if (BluetoothUtils.isEnabledBluetooth(this)) startScan()
    }
    private var scanSize = 0
    private val scanTimeout = ScanTimeout()
    private val handler = Handler(Looper.getMainLooper())
    private val deviceList = mutableListOf<ScannedDevice>()
    private val bleScanCallback = BleCallback()

    /** Not retained across recreation: the scan records behind its devices live in [deviceList]. */
    private val viewModel = DeviceBindViewModel()

    /** Addresses the Mentra SDK scanner reported; their rows are Mentra Live whatever their name. */
    private val mentraSdkAddresses = mutableSetOf<String>()

    /** AR99 advertisements by row address; only the exact "AR99" project ID gets here. */
    private val ar99Advertisements = mutableMapOf<String, Ar99Advertisement>()
    private var mentraScanStarted = false
    private var initialScanStarted = false
    private var classicReceiverRegistered = false

    /**
     * Classic inquiry results: TuneBuds/MemoMind units that talk SPP and may not advertise over BLE.
     * Registered exported: the Bluetooth stack sends ACTION_FOUND as its own uid (1002), not as
     * the system, and Android 14+ drops that at a not-exported receiver ("Exported Denial").
     * The filter holds only [CLASSIC_DISCOVERY_ACTIONS] (protected, system-sent), and the intent is
     * still read defensively since any app can reach an exported receiver.
     */
    private val classicDiscoveryReceiver = object : BroadcastReceiver() {
        @SuppressLint("MissingPermission")
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action !in CLASSIC_DISCOVERY_ACTIONS) return
            if (!hasBluetooth(this@DeviceBindDestination)) return
            val device = runCatching {
                IntentCompat.getParcelableExtra(intent, BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
            }.getOrNull() ?: return
            val address = runCatching { device.address }.getOrNull()
                ?.takeIf(BluetoothAdapter::checkBluetoothAddress) ?: return
            if (runCatching { device.type }.getOrNull() == BluetoothDevice.DEVICE_TYPE_LE) return
            val name = runCatching { intent.getStringExtra(BluetoothDevice.EXTRA_NAME) ?: device.name }.getOrNull()
            if (!BleDeviceClassifier.isClassicGlassesName(name)) return
            val rssi = runCatching { intent.getShortExtra(BluetoothDevice.EXTRA_RSSI, 0).toInt() }.getOrDefault(0)
            upsertDevice(address, name, rssi, connectionAddress = address)
        }
    }
    private var lastDeviceListPublishAtMs = 0L

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        EventBus.getDefault().register(this)
        ContextCompat.registerReceiver(
            this,
            classicDiscoveryReceiver,
            IntentFilter().apply { CLASSIC_DISCOVERY_ACTIONS.forEach(::addAction) },
            ContextCompat.RECEIVER_EXPORTED,
        )
        classicReceiverRegistered = true
        setContent {
            DeviceBindScreen(
                devices = viewModel.devices,
                isScanning = viewModel.isScanning,
                connectingDevice = viewModel.connectingDevice,
                selectedClass = viewModel.selectedClass,
                onScan = ::startScan,
                onPairMetaGlasses = ::pairMetaGlassesFromButton,
                onSelectDevice = ::selectDevice,
                onSelectedClassChange = viewModel::selectDeviceClass,
                onConfirmConnection = { viewModel.confirmConnection(::canConnect)?.let(::connect) },
                onConfirmManualProtocol = { viewModel.confirmManualProtocol(it, ::canConnect)?.let(::connect) },
                onConfirmAqcProtocol = {
                    viewModel.confirmManualProtocol(DeviceClass.HEY_CYAN, ::canConnect, aqcMode = true)?.let(::connect)
                },
                onDismissConnection = viewModel::dismissConnection,
                onBack = ::finish,
            )
        }
    }

    override fun onResume() {
        super.onResume()
        if (!initialScanStarted) {
            initialScanStarted = true
            val connectAs = intent.getStringExtra(HeyCyanServiceCheck.EXTRA_CONNECT_AS)?.let { name -> DeviceClass.entries.firstOrNull { it.name == name } }
            if (connectAs == null || !connectSavedGlassesAs(connectAs)) startScan()
        }
    }

    /**
     * [HeyCyanServiceCheck.EXTRA_CONNECT_AS]: the saved glasses turned out to be another family, so they are connected as that
     * one without a scan. False when that is not possible; the normal scan follows, with [family] preselected.
     */
    private fun connectSavedGlassesAs(family: DeviceClass): Boolean {
        val saved = DeviceProfileStore.loadLastSelected(this) ?: return false
        DeviceProfileStore.setUserOverrideForMac(this, saved.macAddress, family)
        // These connect to a Classic address that only the scan finds; the saved one is the BLE address.
        if (family == DeviceClass.TUNEBUDS || family == DeviceClass.MEMOMIND || !hasBluetooth(this)) return false
        val device = ScannedDevice(saved.macAddress, saved.advertisedName, rssi = 0)
        deviceList += device
        lifecycleScope.launch {
            // The old family's link was just dropped: let the stack finish before the next connection.
            delay(SWITCH_SETTLE_MS)
            if (!isFinishing && !isDestroyed) connectNow(DeviceBindConnection(device.toShared(), family))
        }
        return true
    }

    /** A tapped row: the type dialog, or the check after "Identify my glasses". */
    private fun selectDevice(row: SharedScannedDevice) {
        val device = scannedDevice(row) ?: return
        if (!viewModel.identifyNext) {
            viewModel.selectDevice(device.toShared())
        } else if (canConnect()) {
            viewModel.identifyNext = false
            stopScan()
            lifecycleScope.launch { identify(device) }
        }
    }

    /** Finds the family of glasses the user does not know: the scan row first, then their Bluetooth services. */
    private suspend fun identify(device: ScannedDevice) {
        val evidence = scanEvidence(device)
        val certain = evidence.family?.takeIf { evidence.strength != ScanEvidenceStrength.NAME_HINT || it == DeviceClass.META_RAYBAN }
        val detection = if (certain == null && !isClassicOnly(device) && !protocolCheckRunning) {
            protocolCheckRunning = true
            try {
                com.fersaiyan.cyanbridge.devices.GattServiceProbe.probe(this, device.macAddress)?.detection
            } finally {
                protocolCheckRunning = false
            }
        } else {
            null
        }
        if (isFinishing || isDestroyed) return
        val family = certain ?: detection?.family ?: evidence.family
        com.fersaiyan.cyanbridge.shared.diagnostics.DiagnosticEvents.info(
            com.fersaiyan.cyanbridge.shared.diagnostics.DiagnosticSubsystem.BLE,
            "identify glasses",
            mapOf(
                "scan" to "${evidence.family?.name ?: "none"}/${evidence.strength.name}",
                "detected" to (detection?.family?.name ?: "none"),
                "result" to (family?.name ?: "unknown"),
            ),
        )
        // Nothing recognised: the user picks the type, as without the check.
        if (family == null) {
            viewModel.selectDevice(device.toShared())
            return
        }
        val aqc = detection?.aqc == true
        val label = if (aqc) "AQC" else if (family == DeviceClass.HEY_CYAN) "HeyCyan / AQC" else family.displayName()
        val texts = MetaPairingTexts.identified(device.advertisedName?.takeIf { it.isNotBlank() }, label)
        ExpressiveDialogs.alert(
            activity = activity,
            title = texts.title,
            message = texts.message,
            confirm = ExpressiveDialogs.Action(texts.connect) {
                if (family == DeviceClass.HEY_CYAN) DeviceProfileStore.setAqcMode(this, device.macAddress, aqc)
                connectNow(DeviceBindConnection(device.toShared(), family, aqcMode = aqc))
            },
            dismiss = ExpressiveDialogs.Action(texts.cancel),
        )
    }

    /**
     * The "Pair Meta glasses" button. Without Meta glasses paired with the phone it first offers to identify the
     * glasses: other brands end up here too, and Meta AI only answers them with an unspecified error.
     */
    private fun pairMetaGlassesFromButton() {
        val manager = MetaRaybanManager.getInstance(this)
        if (manager.isRegistered() || manager.metaGlassesBondedToPhone() != false) {
            warnThenOpenMetaPairing()
            return
        }
        Log.i(TAG, "Meta setup asked without Meta glasses paired with the phone; offering to identify the glasses")
        com.fersaiyan.cyanbridge.shared.diagnostics.DiagnosticEvents.info(
            com.fersaiyan.cyanbridge.shared.diagnostics.DiagnosticSubsystem.BLE, "meta setup without meta glasses", emptyMap(),
        )
        lifecycleScope.launch {
            val texts = MetaPairingTexts.nonePaired()
            val pick = MetaPairingTexts.pickGlasses()
            ExpressiveDialogs.alert(
                activity = activity,
                title = texts.title,
                message = texts.message,
                confirm = ExpressiveDialogs.Action(texts.identify) {
                    viewModel.identifyNext = true
                    startScan()
                    Toast.makeText(this@DeviceBindDestination, pick, Toast.LENGTH_LONG).show()
                },
                neutral = ExpressiveDialogs.Action(texts.proceed) { warnThenOpenMetaPairing() },
                dismiss = ExpressiveDialogs.Action(texts.cancel),
            )
        }
    }

    /** Other glasses already set up get a warning before they are replaced. */
    private fun warnThenOpenMetaPairing() {
        val saved = DeviceProfileStore.loadLastSelected(this)
        val family = PairingScanCheck.savedGlassesBeforeMetaSetup(saved, MetaSelection.PROFILE_ID)
        if (family == null) {
            openMetaPairing()
            return
        }
        val label = if (family == DeviceClass.HEY_CYAN) "HeyCyan / AQC" else family.displayName()
        val name = saved?.advertisedName?.takeIf { it.isNotBlank() }?.let { " \"$it\"" }.orEmpty()
        Log.i(TAG, "Meta setup asked while $family glasses are set up; asking first")
        com.fersaiyan.cyanbridge.shared.diagnostics.DiagnosticEvents.record(
            com.fersaiyan.cyanbridge.shared.diagnostics.DiagnosticLevel.INFO,
            com.fersaiyan.cyanbridge.shared.diagnostics.DiagnosticSubsystem.BLE,
            "meta setup over saved glasses",
            mapOf("saved" to family.name),
        )
        ExpressiveDialogs.alert(
            activity = activity,
            title = "Switch from $label to Meta Ray-Ban?",
            message = "CyanBridge is set up for your $label glasses$name. Meta Ray-Ban glasses pair through the Meta AI " +
                "app and are named \"Ray-Ban Meta…\" or \"Oakley Meta…\". If you switch, CyanBridge stops connecting to " +
                "your $label glasses until you select them again.",
            confirm = ExpressiveDialogs.Action("Keep $label") {
                Log.i(TAG, "Kept $family glasses instead of Meta setup")
                finish()
            },
            neutral = ExpressiveDialogs.Action("Set up Meta Ray-Ban") {
                Log.i(TAG, "Switching from $family glasses to Meta setup")
                openMetaPairing()
            },
            dismiss = ExpressiveDialogs.Action("Cancel"),
        )
    }

    /** Meta wearables are registered through DAT, never through the Oudmon Bluetooth connector. */
    private fun openMetaPairing() {
        stopScan()
        MetaSelection.onSetupOpened(this, registered = MetaRaybanManager.getInstance(this).isRegistered())
        startActivity(AppRoute.META_PAIRING.intent(this))
    }

    @Subscribe(threadMode = ThreadMode.MAIN)
    fun onMessageEvent(messageEvent: BluetoothEvent) {
        Log.i(TAG, "onMessageEvent: ${messageEvent.connect}")
        if (messageEvent.connect) finish()
    }

    @SuppressLint("MissingPermission")
    private fun startScan() {
        handler.removeCallbacks(scanTimeout)
        deviceList.clear()
        viewModel.onScanStarted()
        lastDeviceListPublishAtMs = 0L
        if (!hasBluetooth(this)) {
            viewModel.isScanning = false
            requestBluetoothPermission(activity, PermissionCallback())
            return
        }
        BleScannerHelper.getInstance().reSetCallback()
        if (!BluetoothUtils.isEnabledBluetooth(this)) {
            enableBluetooth.launch(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE))
            return
        }
        scanSize = 0
        viewModel.isScanning = true
        addBondedClassicGlasses()
        BleScannerHelper.getInstance().scanDevice(this, null, bleScanCallback)
        startClassicDiscovery()
        handler.postDelayed(scanTimeout, 15_000)
        mentraSdkAddresses.clear()
        ar99Advertisements.clear()
        mentraScanStarted = false
        // An existing Mentra SDK means Mentra glasses were used before: scan for Live right away,
        // unless that would drop the SDK's link to display glasses (one model at a time).
        if (MentraLiveManager.instanceOrNull() != null) startMentraScan()
    }

    private fun stopScan() {
        handler.removeCallbacks(scanTimeout)
        BleScannerHelper.getInstance().stopScan(this)
        cancelClassicDiscovery()
        MentraLiveManager.instanceOrNull()?.stopScan()
        viewModel.isScanning = false
    }

    /**
     * Adds the Mentra Bluetooth SDK scanner to this scan, so Mentra Live rows carry the SDK's own
     * device records. Started only once Mentra Live shows up (or was used before), because
     * creating the SDK starts its foreground service.
     */
    private fun startMentraScan() {
        if (mentraScanStarted) return
        if (MentraLiveManager.instanceOrNull()?.scanWouldDropLink(MentraSdkModel.LIVE) == true) return
        mentraScanStarted = true
        runCatching {
            MentraLiveManager.getInstance(this).startScan { devices ->
                runOnUiThread {
                    devices.forEach { device ->
                        val address = device.address?.takeIf { it.isNotBlank() } ?: device.id
                        mentraSdkAddresses += address.uppercase()
                        upsertDevice(address, device.name, device.rssi ?: 0)
                    }
                    publishDevices(force = true)
                }
            }
        }.onFailure { Log.w(TAG, "Mentra SDK scan did not start: ${it.message}") }
    }

    private fun scannedDevice(device: SharedScannedDevice): ScannedDevice? =
        deviceList.firstOrNull { it.macAddress.equals(device.macAddress, ignoreCase = true) }

    private fun canConnect(): Boolean {
        if (hasBluetooth(this)) return true
        Toast.makeText(this, "Bluetooth permission is required to connect", Toast.LENGTH_SHORT).show()
        requestBluetoothPermission(activity, PermissionCallback())
        return false
    }

    /**
     * Runs a pairing confirmed in [DeviceBindViewModel]. A consumer protocol (HeyCyan / EyeVue /
     * TuneBuds / MoYoung) is persisted as chosen (userOverridden = true) so re-pairing is not
     * required to change it, gets maximum capture defaults, and connects via its manager.
     */
    private fun connect(connection: DeviceBindConnection) {
        val device = scannedDevice(connection.device) ?: return
        // AQC is the HeyCyan protocol with hotspot media sync: saved as HeyCyan with the AQC mode on.
        if (connection.deviceClass == DeviceClass.HEY_CYAN) {
            DeviceProfileStore.setAqcMode(this, device.macAddress, connection.aqcMode)
        }
        stopScan()
        val evidence = scanEvidence(device)
        val check = PairingScanCheck.decide(connection.deviceClass, evidence)
        com.fersaiyan.cyanbridge.shared.diagnostics.DiagnosticEvents.info(
            com.fersaiyan.cyanbridge.shared.diagnostics.DiagnosticSubsystem.BLE,
            "pairing scan check",
            mapOf(
                "chosen" to connection.deviceClass.name + if (connection.aqcMode) "+AQC" else "",
                "evidence" to "${evidence.family?.name ?: "none"}/${evidence.strength.name}",
                "action" to check.action.name,
            ),
        )
        when (check.action) {
            ScanCheckAction.CONNECT -> connectNow(connection)
            ScanCheckAction.WARN -> warnLooksLikeOtherGlasses(connection, device, check.suggested ?: return)
            ScanCheckAction.PROBE ->
                if (isClassicOnly(device) || protocolCheckRunning) connectNow(connection) else checkProtocolThenConnect(connection, device)
        }
    }

    private fun scanEvidence(device: ScannedDevice) = PairingScanCheck.evidence(
        name = device.advertisedName,
        serviceUuids = device.serviceUuids.map { it.uuid.toString() },
        manufacturerCompanyIds = device.manufacturerCompanyIds,
        manufacturerData = device.manufacturerData,
        address = device.connectionAddress,
    )

    /** Classic-only rows have no LE link the GATT check could open. */
    @android.annotation.SuppressLint("MissingPermission")
    private fun isClassicOnly(device: ScannedDevice): Boolean = runCatching {
        getSystemService(android.bluetooth.BluetoothManager::class.java)?.adapter?.getRemoteDevice(device.macAddress)?.type ==
            android.bluetooth.BluetoothDevice.DEVICE_TYPE_CLASSIC
    }.getOrDefault(false)

    /**
     * The scan row looks like other glasses than the ones chosen (field: HeyCyan/AQC units chosen as Meta, "xk one Pro"
     * as MYVU). Instant and connection-free; the user can still keep the choice.
     */
    private fun warnLooksLikeOtherGlasses(connection: DeviceBindConnection, device: ScannedDevice, suggested: DeviceClass) {
        val chosen = connection.deviceClass
        val name = device.advertisedName?.takeIf { it.isNotBlank() } ?: "These glasses"
        val suggestedName = if (suggested == DeviceClass.HEY_CYAN) "HeyCyan / AQC" else suggested.displayName()
        val chosenHint = when (chosen) {
            DeviceClass.META_RAYBAN ->
                " Meta Ray-Ban glasses connect through the Meta AI app and are named \"Ray-Ban Meta…\" or \"Oakley Meta…\"."
            DeviceClass.MEIZU_MYVU -> " MYVU glasses are named \"MYVU…\" or \"Star Air…\"."
            else -> ""
        }
        ExpressiveDialogs.alert(
            activity = activity,
            title = "These glasses don't look like ${chosen.displayName()}",
            message = "\"$name\" looks like $suggestedName glasses.$chosenHint",
            confirm = ExpressiveDialogs.Action("Connect as $suggestedName") {
                val switched = connection.copy(deviceClass = suggested, aqcMode = false)
                if (suggested in DeviceBindViewModel.CONSUMER_PROTOCOLS) connect(switched) else connectNow(switched)
            },
            neutral = ExpressiveDialogs.Action("Keep ${chosen.displayName()}") { connectNow(connection) },
            dismiss = ExpressiveDialogs.Action("Cancel"),
        )
    }

    private var protocolCheckRunning = false

    /**
     * A short BLE connection lists the glasses' GATT services and reads their firmware strings
     * ([com.fersaiyan.cyanbridge.devices.GattServiceProbe]); [GlassesProtocolDetector] decides. HeyCyan chosen for AQC
     * firmware turns the AQC mode on without asking. Another family's services: the user is asked, defaulting to that
     * family. No known services: the user may connect anyway or cancel (Meta continues: its services are not ours to
     * know). A failed check connects as chosen; the connection's own firmware read still turns the AQC mode on.
     */
    private fun checkProtocolThenConnect(connection: DeviceBindConnection, device: ScannedDevice) {
        protocolCheckRunning = true
        Toast.makeText(this, "Checking the glasses' protocol…", Toast.LENGTH_SHORT).show()
        lifecycleScope.launch {
            val result = try {
                com.fersaiyan.cyanbridge.devices.GattServiceProbe.probe(this@DeviceBindDestination, device.macAddress)
            } finally {
                protocolCheckRunning = false
            }
            if (isFinishing || isDestroyed) return@launch
            val chosen = connection.deviceClass
            val detection = result?.detection
            val decision = GlassesProtocolDetector.decide(chosen, connection.aqcMode, detection)
            val detected = decision.family
            com.fersaiyan.cyanbridge.shared.diagnostics.DiagnosticEvents.info(
                com.fersaiyan.cyanbridge.shared.diagnostics.DiagnosticSubsystem.BLE,
                "pairing protocol check",
                mapOf(
                    "chosen" to chosen.name + if (connection.aqcMode) "+AQC" else "",
                    "detected" to (detection?.family?.name ?: if (result == null) "check failed" else "none") +
                        if (detection?.aqc == true) "+AQC" else "",
                    "source" to (detection?.source ?: ""),
                    "firmware" to (detection?.firmware ?: ""),
                    "action" to decision.action.name,
                    "attempts" to (result?.attempts?.toString() ?: ""),
                    "ms" to (result?.elapsedMs?.toString() ?: ""),
                    "services" to (result?.services?.joinToString(",") ?: ""),
                ),
            )
            when (decision.action) {
                PairingAction.CONNECT, PairingAction.CONNECT_UNVERIFIED -> connectNow(connection)
                PairingAction.CONNECT_WITH_AQC_SWITCHED -> {
                    DeviceProfileStore.setAqcMode(this@DeviceBindDestination, device.macAddress, true)
                    Toast.makeText(
                        this@DeviceBindDestination,
                        "AQC glasses (${detection?.firmware.orEmpty()}): AQC mode on, media sync over their hotspot.",
                        Toast.LENGTH_LONG,
                    ).show()
                    connectNow(connection.copy(aqcMode = true))
                }
                PairingAction.ASK_SWITCH_FAMILY -> {
                    val name = if (decision.aqc) "AQC" else detected.displayName()
                    ExpressiveDialogs.alert(
                        activity = activity,
                        title = "These glasses use the $name protocol",
                        message = "You chose ${chosen.displayName()}, but the glasses' Bluetooth services are " +
                            "$name's" + (detection?.firmware?.let { " (firmware $it)" } ?: "") +
                            ", so ${chosen.displayName()} commands would not reach them.",
                        confirm = ExpressiveDialogs.Action("Connect as $name") {
                            if (detected == DeviceClass.HEY_CYAN) {
                                DeviceProfileStore.setAqcMode(this@DeviceBindDestination, device.macAddress, decision.aqc)
                            }
                            connectNow(connection.copy(deviceClass = detected, aqcMode = decision.aqc))
                        },
                        neutral = ExpressiveDialogs.Action("Keep ${chosen.displayName()}") { connectNow(connection) },
                        dismiss = ExpressiveDialogs.Action("Cancel"),
                    )
                }
                PairingAction.ASK_UNKNOWN -> if (chosen == DeviceClass.META_RAYBAN) {
                    connectNow(connection)
                } else {
                    ExpressiveDialogs.alert(
                        activity = activity,
                        title = "CyanBridge does not recognise these glasses",
                        message = "Their Bluetooth services match none of the glasses CyanBridge supports (HeyCyan, " +
                            "AQC, EyeVue, TuneBuds, MoYoung, MYVU, MemoMind), so ${chosen.displayName()} commands will " +
                            "most likely be ignored and media sync will not start.",
                        confirm = ExpressiveDialogs.Action("Connect anyway") { connectNow(connection) },
                        dismiss = ExpressiveDialogs.Action("Cancel"),
                    )
                }
            }
        }
    }

    private fun connectNow(connection: DeviceBindConnection) {
        val device = scannedDevice(connection.device) ?: return
        AutoPairManager.setAutoReconnectSuppressed(false, reason = "user_manual_pair")
        val deviceClass = connection.deviceClass
        // DAT pairs through Meta AI; the other glasses' links and profile stay until it has registered (MetaSelection).
        if (deviceClass == DeviceClass.META_RAYBAN) {
            openMetaPairing()
            return
        }
        if (!MentraSdkModel.usesMentraSdk(deviceClass)) MentraLiveManager.releaseIfStarted("selected $deviceClass")
        // Other glasses chosen: close the EyeVue GATT link (nothing else would, and it keeps the glasses busy).
        if (deviceClass != DeviceClass.EYEVUE) EyevueManager.instanceOrNull()?.takeIf { it.state.value.deviceAddress != null }?.disconnect()
        if (deviceClass in DeviceBindViewModel.CONSUMER_PROTOCOLS) {
            saveSelectedProfile(device, deviceClass, userOverridden = true)
            // Apply device-specific maximum capture defaults (HeyCyan video/audio,
            // EyeVue recording duration). TuneBuds/MoYoung have no writable duration.
            lifecycleScope.launch { applyMaximumCaptureDefaults(deviceClass) }
        }
        when (deviceClass) {
            DeviceClass.HEY_CYAN -> {
                BleOperateManager.getInstance().connectDirectly(device.macAddress)
                val label = if (DeviceProfileStore.isAqcMode(this, device.macAddress)) "AQC (HeyCyan protocol)" else "HeyCyan"
                Toast.makeText(this@DeviceBindDestination, "Connecting as $label.", Toast.LENGTH_SHORT).show()
                // HeyCyan connection completion is observed via BluetoothEvent;
                // finish now to return to dashboard where AutoPair/status will follow.
                finish()
            }

            DeviceClass.EYEVUE -> {
                EyevueManager.getInstance(this).connect(device.macAddress, device.advertisedName)
                Toast.makeText(this@DeviceBindDestination, "Connecting to EyeVue.", Toast.LENGTH_SHORT).show()
                finish()
            }

            DeviceClass.TUNEBUDS -> {
                val tuneBuds = TuneBudsManager.getInstance(this)
                // The project id is only in the advertisement; keep it for the device info and customization.
                device.manufacturerData[TuneBudsProtocol.PROJECT_ADVERT_COMPANY_ID]
                    ?.let(TuneBudsProtocol::projectIdFromAdvert)
                    ?.let { projectId -> tuneBuds.rememberAdvertisedProjectId(projectId, device.connectionAddress, device.macAddress) }
                tuneBuds.connect(device.connectionAddress, device.advertisedName)
                Toast.makeText(this@DeviceBindDestination, "Connecting to TuneBuds.", Toast.LENGTH_SHORT).show()
                finish()
            }

            DeviceClass.MOYOUNG_W620 -> {
                MoyoungW620Manager.getInstance(this).connect(device.macAddress, device.advertisedName)
                Toast.makeText(this@DeviceBindDestination, "Connecting as MoYoung / W620.", Toast.LENGTH_SHORT).show()
                finish()
            }

            // The Mentra SDK bonds, connects and saves the glasses as its default device.
            DeviceClass.MENTRA_LIVE -> {
                saveSelectedProfile(device, DeviceClass.MENTRA_LIVE, userOverridden = true)
                runCatching { MentraLiveManager.getInstance(this).connect(device.connectionAddress, device.advertisedName) }
                    .onSuccess {
                        Toast.makeText(this, R.string.mentra_connecting, Toast.LENGTH_SHORT).show()
                        finish()
                    }
                    .onFailure { error ->
                        Log.w(TAG, "Mentra Live connect failed", error)
                        Toast.makeText(
                            this,
                            getString(R.string.mentra_connect_failed, error.message.orEmpty()),
                            Toast.LENGTH_LONG,
                        ).show()
                    }
            }

            DeviceClass.EVEN_G1,
            DeviceClass.EVEN_G2,
            DeviceClass.MENTRA_DISPLAY,
            DeviceClass.NIMO,
            DeviceClass.XINGYI_AR99,
            -> connectMentraDisplay(device, deviceClass)

            DeviceClass.MEIZU_MYVU -> {
                saveSelectedProfile(device, DeviceClass.MEIZU_MYVU, userOverridden = true)
                connectMeizuMyvu(device)
            }

            DeviceClass.MEMOMIND -> {
                saveSelectedProfile(device, DeviceClass.MEMOMIND, userOverridden = true)
                connectMemoMind(device)
            }

            DeviceClass.GENERIC_AUDIO -> {
                saveSelectedProfile(device, DeviceClass.GENERIC_AUDIO, userOverridden = true)
                Toast.makeText(this, "Audio device selected.", Toast.LENGTH_SHORT).show()
                finish()
            }

            // Should not happen; Meta returned above, and the pairing choices only expose the classes above.
            else -> Toast.makeText(this, "Unknown device type.", Toast.LENGTH_SHORT).show()
        }
    }

    /**
     * Display glasses pair through the Mentra SDK: it scans for the chosen model, connects the
     * row's glasses (both arms of G1/G2) and saves them as its default. AR99 is matched by the
     * address in its advertisement and refused without the exact project ID.
     */
    private fun connectMentraDisplay(device: ScannedDevice, deviceClass: DeviceClass) {
        val model = MentraSdkModel.forClass(deviceClass) ?: return
        val name = deviceClass.displayName()
        val address = if (model == MentraSdkModel.AR99) {
            ar99Advertisements[device.macAddress.uppercase()]?.bleAddress ?: run {
                Log.w(TAG, "AR99 refused: no AR99 project ID for ${device.macAddress}")
                Toast.makeText(this, getString(R.string.mentra_display_not_found, name), Toast.LENGTH_LONG).show()
                return
            }
        } else {
            device.connectionAddress
        }
        saveSelectedProfile(device, deviceClass, userOverridden = true)
        val appContext = applicationContext
        runCatching {
            MentraLiveManager.getInstance(this).connectDisplayGlasses(model, device.advertisedName, address) { failure ->
                val message = when (failure) {
                    MentraLiveManager.DisplayConnectFailure.SEVERAL_FOUND -> R.string.mentra_display_several_found
                    else -> R.string.mentra_display_not_found
                }
                Toast.makeText(appContext, appContext.getString(message, name), Toast.LENGTH_LONG).show()
            }
        }.onSuccess {
            Toast.makeText(this, getString(R.string.mentra_display_connecting, name), Toast.LENGTH_SHORT).show()
            finish()
        }.onFailure { error ->
            Log.w(TAG, "$name connect failed", error)
            Toast.makeText(this, getString(R.string.mentra_display_connect_failed, name, error.message.orEmpty()), Toast.LENGTH_LONG).show()
        }
    }

    /**
     * Remove duration choices from the UI and choose the highest known safe value automatically.
     * TuneBuds reports video/audio limits as capabilities and has no writable duration command in
     * its documented protocol, so its normal start commands already run up to those device limits.
     */
    private suspend fun applyMaximumCaptureDefaults(deviceClass: DeviceClass) {
        when (deviceClass) {
            DeviceClass.HEY_CYAN -> {
                setHeyCyanCaptureDuration(dataType = 0x02, seconds = HEY_CYAN_MAX_VIDEO_SECONDS)
                delay(150L)
                setHeyCyanCaptureDuration(dataType = 0x06, seconds = HEY_CYAN_MAX_AUDIO_SECONDS)
            }

            DeviceClass.EYEVUE -> {
                // The EyeVue app offers 1/3/5/7/10 minute choices; 10 min is max.
                EyevueManager.getInstance(this).setRecordingDuration(EYEVUE_MAX_RECORDING_SECONDS)
            }

            DeviceClass.TUNEBUDS -> {
                TuneBudsManager.getInstance(this).refreshStatus()
            }

            DeviceClass.MOYOUNG_W620 -> Unit

            else -> Unit
        }
    }

    private fun setHeyCyanCaptureDuration(dataType: Int, seconds: Int) {
        if (!BleOperateManager.getInstance().isConnected) return
        val command = byteArrayOf(
            0x02,
            dataType.toByte(),
            0x00,
            ByteUtil.loword(seconds).toByte(),
            ByteUtil.hiword(seconds).toByte(),
        )
        LargeDataHandler.getInstance().glassesControl(command) { _, response ->
            Log.i(TAG, "Applied HeyCyan maximum capture duration type=$dataType seconds=$seconds response=${response.dataType}")
        }
    }

    private fun saveSelectedProfile(
        device: ScannedDevice,
        deviceClass: DeviceClass,
        userOverridden: Boolean,
    ) {
        device.userSelectedClass = deviceClass
        DeviceProfileStore.saveLastSelected(
            this,
            DeviceProfile(
                macAddress = device.connectionAddress,
                advertisedName = device.advertisedName,
                detectedClass = deviceClass,
                selectedClass = deviceClass,
                userOverridden = userOverridden,
            ),
        )
    }

    @SuppressLint("MissingPermission")
    private fun connectMeizuMyvu(device: ScannedDevice) {
        val bonded = runCatching {
            BluetoothAdapter.getDefaultAdapter()
                ?.getRemoteDevice(device.macAddress)
                ?.bondState == BluetoothDevice.BOND_BONDED
        }.getOrDefault(false)
        if (!bonded) {
            ExpressiveDialogs.alert(
                activity,
                title = "Pair MYVU in Android first",
                message = "The upstream MYVU client expects a Classic Bluetooth bond before opening its RFCOMM relay. " +
                    "Pair the glasses in Android Bluetooth settings, then force-stop the official MYVU app because the glasses accept only one app connection at a time.",
                dismiss = ExpressiveDialogs.Action("Cancel"),
                neutral = ExpressiveDialogs.Action("Bluetooth settings") {
                    startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS))
                },
                confirm = ExpressiveDialogs.Action("Connect anyway") { startMeizuMyvuConnection(device.macAddress) },
            )
            return
        }
        startMeizuMyvuConnection(device.macAddress)
    }

    private fun startMeizuMyvuConnection(address: String) {
        MeizuMyvuManager.getInstance(this).connect(address, this, userInitiated = true)
        Toast.makeText(
            this,
            "Connecting to Meizu MYVU. Force-stop the official MYVU app while using CyanBridge.",
            Toast.LENGTH_LONG,
        ).show()
        finish()
    }

    /**
     * SPP glasses already bonded in Android (MemoMind, TuneBuds) may not advertise over BLE while
     * another app holds them, so bonded devices with such a name are listed too, by their Classic
     * address (the one the SPP link connects to).
     */
    @SuppressLint("MissingPermission")
    private fun addBondedClassicGlasses() {
        val bonded = runCatching { BluetoothAdapter.getDefaultAdapter()?.bondedDevices.orEmpty() }.getOrDefault(emptySet())
        bonded.filter { BleDeviceClassifier.isClassicGlassesName(it.name) }
            .forEach { upsertDevice(it.address, it.name, rssi = 0, connectionAddress = it.address) }
    }

    /** Classic inquiry next to the BLE scan; results arrive in [classicDiscoveryReceiver]. */
    @SuppressLint("MissingPermission")
    private fun startClassicDiscovery() {
        runCatching {
            val adapter = BluetoothAdapter.getDefaultAdapter() ?: return
            if (!adapter.isDiscovering) adapter.startDiscovery()
        }.onFailure { Log.w(TAG, "Classic discovery did not start: ${it.message}") }
    }

    /** Inquiry slows RFCOMM connects, so it stops with the scan (and before any connect). */
    @SuppressLint("MissingPermission")
    private fun cancelClassicDiscovery() {
        runCatching { BluetoothAdapter.getDefaultAdapter()?.takeIf { it.isDiscovering }?.cancelDiscovery() }
    }

    /** MemoMind talks Classic SPP, which needs an Android bond (the RFCOMM connect can also prompt). */
    @SuppressLint("MissingPermission")
    private fun connectMemoMind(device: ScannedDevice) {
        val bonded = runCatching {
            BluetoothAdapter.getDefaultAdapter()
                ?.getRemoteDevice(device.macAddress)
                ?.bondState == BluetoothDevice.BOND_BONDED
        }.getOrDefault(false)
        val start = {
            MemoMindManager.getInstance(this).connect(device.connectionAddress, device.advertisedName)
            Toast.makeText(this, R.string.memomind_connecting_toast, Toast.LENGTH_LONG).show()
            finish()
        }
        if (bonded) {
            start()
            return
        }
        ExpressiveDialogs.alert(
            activity,
            title = getString(R.string.memomind_pair_first_title),
            message = getString(R.string.memomind_pair_first_message),
            dismiss = ExpressiveDialogs.Action(getString(android.R.string.cancel)),
            neutral = ExpressiveDialogs.Action(getString(R.string.memomind_bluetooth_settings)) {
                startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS))
            },
            confirm = ExpressiveDialogs.Action(getString(R.string.memomind_connect_anyway)) { start() },
        )
    }

    private fun upsertDevice(
        mac: String,
        name: String?,
        rssi: Int,
        scanRecord: ScanRecord? = null,
        manufacturerCompanyIds: Set<Int> = emptySet(),
        connectionAddress: String? = null,
        manufacturerData: Map<Int, ByteArray> = emptyMap(),
    ) {
        // MYVU adverts carry no local name; their scan response holds "MYVU XXXX".
        val sanitizedName = name?.trim()?.takeIf { it.isNotEmpty() }
            ?: BleDeviceClassifier.nameFromManufacturerData(manufacturerData)
        // G1/G2: the SDK connects both arms from the left one, so the right arm gets no row.
        if (MentraSdkModel.isSecondaryArm(sanitizedName)) return
        // A TuneBuds BLE advert (connectionAddress = its Classic address) and the same unit found
        // bonded or by Classic inquiry share one row, which keeps both addresses.
        val rowsBefore = deviceList.size
        val existing = deviceList.mergeRowFor(mac, connectionAddress)
        if (existing != null) {
            val previousName = existing.advertisedName
            val previousClass = existing.detectedClass
            existing.rssi = rssi
            if (existing.advertisedName.isNullOrBlank() && sanitizedName != null) {
                existing.advertisedName = sanitizedName
            }
            DeviceClassifier.advertisedServices(scanRecord).takeIf { it.isNotEmpty() }?.let { existing.serviceUuids = it }
            if (manufacturerCompanyIds.isNotEmpty()) existing.manufacturerCompanyIds = existing.manufacturerCompanyIds + manufacturerCompanyIds
            if (manufacturerData.isNotEmpty()) existing.manufacturerData = existing.manufacturerData + manufacturerData
            existing.setDetectedClass(
                DeviceClassifier.guessDeviceClass(
                    existing.advertisedName,
                    existing.serviceUuids,
                    existing.manufacturerCompanyIds + manufacturerCompanyIds,
                    existing.connectionAddress,
                    existing.manufacturerData,
                ),
            )
            publishDevices(
                force = deviceList.size != rowsBefore ||
                    previousName != existing.advertisedName ||
                    previousClass != existing.detectedClass,
            )
            return
        }
        val detectedClass = DeviceClassifier.guessDeviceClass(
            sanitizedName,
            DeviceClassifier.advertisedServices(scanRecord),
            manufacturerCompanyIds,
            connectionAddress ?: mac,
            manufacturerData,
        )
        val isAr99 = mac.uppercase() in ar99Advertisements
        if (sanitizedName == null && detectedClass == DeviceClass.UNKNOWN && !isAr99) return

        val newDevice = ScannedDevice(
            macAddress = mac,
            advertisedName = sanitizedName ?: (if (isAr99) DeviceClass.XINGYI_AR99 else detectedClass).displayName(),
            rssi = rssi,
            serviceUuids = DeviceClassifier.advertisedServices(scanRecord),
        )
        connectionAddress?.let { newDevice.connectionAddress = it }
        newDevice.manufacturerCompanyIds = manufacturerCompanyIds
        newDevice.manufacturerData = manufacturerData
        DeviceProfileStore.getUserOverrideForMac(this, newDevice.connectionAddress)?.let { override ->
            if (override != newDevice.detectedClass) newDevice.userSelectedClass = override
        }
        scanSize++
        deviceList += newDevice
        if (newDevice.detectedClass == DeviceClass.MENTRA_LIVE) startMentraScan()
        publishDevices(force = true)
        if (scanSize > 30) BleScannerHelper.getInstance().stopScan(this)
    }

    /** Avoid repeatedly recreating scan rows while TalkBack is navigating them. */
    private fun publishDevices(force: Boolean = false) {
        val now = System.currentTimeMillis()
        if (!force && now - lastDeviceListPublishAtMs < DEVICE_LIST_PUBLISH_INTERVAL_MS) return
        lastDeviceListPublishAtMs = now
        // Meta is intentionally kept in the normal scan list now. Choosing the Meta type routes
        // to MetaPairingActivity instead of attempting a direct Bluetooth connection.
        viewModel.onDevicesChanged(deviceList.map { it.toShared() })
    }

    override fun onDestroy() {
        handler.removeCallbacks(scanTimeout)
        cancelClassicDiscovery()
        if (classicReceiverRegistered) {
            runCatching { unregisterReceiver(classicDiscoveryReceiver) }
            classicReceiverRegistered = false
        }
        MentraLiveManager.instanceOrNull()?.stopScan()
        if (EventBus.getDefault().isRegistered(this)) EventBus.getDefault().unregister(this)
        super.onDestroy()
    }



    private inner class ScanTimeout : Runnable {
        override fun run() {
            BleScannerHelper.getInstance().stopScan(this@DeviceBindDestination)
            cancelClassicDiscovery()
            viewModel.isScanning = false
        }
    }

    private inner class PermissionCallback : OnPermissionCallback {
        override fun onGranted(permissions: MutableList<String>, all: Boolean) {
            if (all) startScan()
        }

        override fun onDenied(permissions: MutableList<String>, never: Boolean) {
            super.onDenied(permissions, never)
            Toast.makeText(
                this@DeviceBindDestination,
                "Bluetooth permission is required to find and connect to glasses",
                Toast.LENGTH_LONG,
            ).show()
            if (never) XXPermissions.startPermissionActivity(this@DeviceBindDestination, permissions)
        }
    }

    private inner class BleCallback : ScanWrapperCallback {
        override fun onStart() {
            viewModel.isScanning = true
        }

        override fun onStop() {
            viewModel.isScanning = false
        }

        @SuppressLint("MissingPermission")
        override fun onLeScan(device: BluetoothDevice?, rssi: Int, scanRecord: ByteArray?) {
            if (!hasBluetooth(this@DeviceBindDestination)) return
            val bluetoothDevice = device ?: return
            val address = bluetoothDevice.address
            val name = runCatching { bluetoothDevice.name }.getOrNull()
            Ar99Advertisement.parse(scanRecord)?.let { ar99Advertisements[address.uppercase()] = it }
            upsertDevice(address, name, rssi)
        }

        override fun onScanFailed(errorCode: Int) {
            viewModel.isScanning = false
            Log.w(TAG, "Scan failed: $errorCode")
        }

        @SuppressLint("MissingPermission")
        override fun onParsedData(device: BluetoothDevice?, scanRecord: ScanRecord?) {
            if (!hasBluetooth(this@DeviceBindDestination)) return
            val bluetoothDevice = device ?: return
            val address = bluetoothDevice.address
            val name = runCatching { scanRecord?.deviceName ?: bluetoothDevice.name }.getOrNull()
            Ar99Advertisement.parse(scanRecord?.bytes)?.let { ar99Advertisements[address.uppercase()] = it }
            val rssi = deviceList.firstOrNull { it.hasAddress(address) }?.rssi ?: 0
            val manufacturerData = scanRecord?.manufacturerSpecificData
            val companyIds = buildSet {
                if (manufacturerData != null) {
                    for (index in 0 until manufacturerData.size()) add(manufacturerData.keyAt(index))
                }
            }
            val manufacturerDataByCompany = buildMap {
                if (manufacturerData != null) {
                    for (index in 0 until manufacturerData.size()) put(manufacturerData.keyAt(index), manufacturerData.valueAt(index))
                }
            }
            val tuneBudsData = companyIds.firstOrNull { it in TUNEBUDS_COMPANY_IDS }
                ?.let { companyId -> scanRecord?.getManufacturerSpecificData(companyId) }
            val classicAddress = tuneBudsData?.let { data ->
                runCatching { TuneBudsProtocol.deriveClassicAddress(data) }
                    .onFailure { Log.w(TAG, "Could not derive TuneBuds Classic Bluetooth address", it) }
                    .getOrNull()
            }
            upsertDevice(
                address,
                name,
                rssi,
                scanRecord,
                manufacturerCompanyIds = companyIds,
                connectionAddress = classicAddress,
                manufacturerData = manufacturerDataByCompany,
            )
        }

        override fun onBatchScanResults(results: MutableList<ScanResult>?) = Unit
    }

    private fun ScannedDevice.toShared(): SharedScannedDevice = SharedScannedDevice(
        macAddress = macAddress,
        advertisedName = advertisedName,
        rssi = rssi,
        detectedClass = when (macAddress.uppercase()) {
            in mentraSdkAddresses -> DeviceClass.MENTRA_LIVE
            in ar99Advertisements -> DeviceClass.XINGYI_AR99
            else -> detectedClass
        },
        selectedClass = userSelectedClass,
        userOverridden = userOverridden(),
    )

    private companion object {
        const val TAG = "DeviceBindActivity"
        const val DEVICE_LIST_PUBLISH_INTERVAL_MS = 1_000L
        const val SWITCH_SETTLE_MS = 1_500L
        const val HEY_CYAN_MAX_VIDEO_SECONDS = 720
        const val HEY_CYAN_MAX_AUDIO_SECONDS = 7_200
        const val EYEVUE_MAX_RECORDING_SECONDS = 600
        val TUNEBUDS_COMPANY_IDS = setOf(0x475A, 0x455A, 0x535A, 0x4D5A)
        val CLASSIC_DISCOVERY_ACTIONS = setOf(BluetoothDevice.ACTION_FOUND, BluetoothDevice.ACTION_NAME_CHANGED)
    }
}
