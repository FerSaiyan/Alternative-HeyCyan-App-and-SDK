package com.fersaiyan.cyanbridge.ui

import android.app.Application
import android.app.ActivityManager
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Process
import androidx.localbroadcastmanager.content.LocalBroadcastManager
import androidx.core.content.ContextCompat
import com.oudmon.ble.base.bluetooth.BleAction
import com.oudmon.ble.base.bluetooth.BleBaseControl
import com.oudmon.ble.base.bluetooth.BleOperateManager
import com.oudmon.ble.base.communication.LargeDataHandler
import com.fersaiyan.cyanbridge.agent.LocalAgentPrefs
import com.fersaiyan.cyanbridge.ai.router.AiProviderPrefs
import com.fersaiyan.cyanbridge.ai.router.AiProviderType
import com.fersaiyan.cyanbridge.analytics.ProductAnalyticsLifecycle
import com.fersaiyan.cyanbridge.localmodels.storage.LocalModelStorageRepository
import com.fersaiyan.cyanbridge.localagent.daily.DailyFactsReminderScheduler
import com.fersaiyan.cyanbridge.localagent.daily.NightlyEnrichmentScheduler
import com.fersaiyan.cyanbridge.plugins.autodiary.AutoDiaryService
import com.fersaiyan.cyanbridge.plugins.localagent.LocalAgentPlugin
import com.fersaiyan.cyanbridge.plugins.PluginVoicePermissions
import com.fersaiyan.cyanbridge.plugins.visualdiary.VisualDiaryPreferences
import com.fersaiyan.cyanbridge.plugins.visualdiary.VisualDiaryService
import com.fersaiyan.cyanbridge.memoryvault.MemoryVaultBootstrap
import com.fersaiyan.cyanbridge.devices.DeviceProfileStore
import com.fersaiyan.cyanbridge.media.autocapture.AutoAudioCapturePrefs
import com.fersaiyan.cyanbridge.media.autocapture.AutoAudioCaptureService
import com.fersaiyan.cyanbridge.localmodels.remote.RemoteOpenAiPrefs
import com.fersaiyan.cyanbridge.studiobridge.StudioApprovalHandler
import com.fersaiyan.cyanbridge.studiobridge.StudioBridgeClient
import com.fersaiyan.cyanbridge.studiobridge.StudioBridgeForegroundService
import com.fersaiyan.cyanbridge.ui.localization.AppLanguagePreferences
import com.fersaiyan.cyanbridge.shared.platform.CyanBridgeServices
import com.fersaiyan.cyanbridge.shared.platform.initPlatformPreferences
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * @Author: Hzy
 * @CreateDate: 2021/6/25 11:50
 *
 * "Programs should be written for other people to read,
 * and only incidentally for machines to execute"
 */
class MyApplication : Application(){

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var studioApprovalHandler: StudioApprovalHandler? = null

    var hardwareVersion: String = ""
    var firmwareVersion:String =""

    override fun onCreate() {
        super.onCreate()
        application = this
        instance = this
        CONTEXT = applicationContext
        // Which curated LiteRT-LM packages this build can run (Qwen3.5 needs 0.20.0+).
        com.fersaiyan.cyanbridge.localmodels.catalog.LocalModelCatalogRepository.liteRtLmVersion = com.fersaiyan.cyanbridge.BuildConfig.LITERT_LM_VERSION
        if (isLocalModelBenchmarkWorkerProcess()) return
        // The encrypted preference files open once per process (Keystore + Tink); open them here, off the main thread.
        appScope.launch {
            com.fersaiyan.cyanbridge.shared.prefs.SecurePreferences.warm(this@MyApplication, com.fersaiyan.cyanbridge.shared.prefs.AllPrefs.files)
        }
        // Support reports: keep a crash's stack and recent events (chains to the existing handler).
        com.fersaiyan.cyanbridge.diagnostics.CrashRecorder.install(this)
        com.fersaiyan.cyanbridge.shared.diagnostics.DiagnosticEvents.info(
            com.fersaiyan.cyanbridge.shared.diagnostics.DiagnosticSubsystem.APP, "process started",
            mapOf("family" to DeviceProfileStore.selectedClass(this).name),
        )
        com.fersaiyan.cyanbridge.audio.MeetingCapturePrefs.clearAfterProcessDeath(this)
        com.fersaiyan.cyanbridge.shared.glasses.guide.GlassesWakePhrase.selected = {
            val eyevue = com.fersaiyan.cyanbridge.devices.eyevue.EyevueManager.instanceOrNull()?.state?.value
            com.fersaiyan.cyanbridge.shared.glasses.guide.GlassesWakePhrase.of(
                DeviceProfileStore.selectedClass(this),
                com.fersaiyan.cyanbridge.shared.devices.GlassesIdentity.eyevueModelCode(eyevue?.project, eyevue?.customer),
            )
        }
        com.fersaiyan.cyanbridge.shared.display.GlassesNotifications.access =
            com.fersaiyan.cyanbridge.bridge.notifications.NotificationForwarderService.Access(this)
        AppLanguagePreferences.applyStoredLocale(this)
        // 2.6.0: a saved Pro choice without a plan becomes Local, before anything routes a request.
        com.fersaiyan.cyanbridge.agent.LocalFirstMigration.runOnce(this)
        ProductAnalyticsLifecycle.register(this)
        // Test flag (perf/model-residency, off by default): keep the local model loaded while a question is likely.
        com.fersaiyan.cyanbridge.localmodels.residency.ModelResidency.install(this)
        // A preparation deferred because another model was loaded runs once that one is unloaded (app visible).
        com.fersaiyan.cyanbridge.localmodels.session.LocalChatSessionManager.modelUnloadedListener = {
            com.fersaiyan.cyanbridge.localmodels.readiness.LocalModelReadinessMonitor.onModelUnloaded(this)
        }
        // The glasses dashboard's model download / optimization strip follows the download service.
        com.fersaiyan.cyanbridge.localmodels.download.ModelSetupProgressFeed.install(this, appScope)
        initBle()

        // Keep the BLE control channel connected while the app process is alive.
        // This matches user expectations from the official HeyCyan companion app.
        AutoPairManager.start(this)

        // Local Agent: ensure daily reminder schedule matches current prefs.
        DailyFactsReminderScheduler.scheduleIfEnabled(
            context = this,
            enabled = LocalAgentPrefs.isDailyFactsReminderEnabled(this),
        )
        runCatching { NightlyEnrichmentScheduler.schedule(this) }
        // An app update can bring a newer QAIRT (new skel directory); fetch the NPU library before the model is next used.
        appScope.launch { com.fersaiyan.cyanbridge.localmodels.engine.NpuRuntimePrefetch.schedule(this@MyApplication, "app start") }
        LocalAgentPlugin.syncNativePluginState(this)

        // Auto audio capture (glasses recording loop)
        if (AutoAudioCapturePrefs.isEnabled(this) &&
            !DeviceProfileStore.isEyevueSelected(this) &&
            !DeviceProfileStore.isTuneBudsSelected(this) &&
            !AutoAudioCaptureService.isRunning()
        ) {
            AutoAudioCaptureService.start(this)
        }

        // Off the main thread: it opens and writes the database (Play ANR 2.6.1). Its users initialize it themselves.
        appScope.launch { runCatching { MemoryVaultBootstrap.ensureInitialized(this@MyApplication) } }

        if (AutoDiaryService.isEnabled(this) && !AutoDiaryService.isRunning()) {
            AutoDiaryService.startIfEnabled(this)
        }

        if (VisualDiaryPreferences.isEnabled(this) && !VisualDiaryService.isRunning()) {
            VisualDiaryService.startIfEnabled(this)
        }

        maybePreloadLocalModel()

        // Initialize KMP shared services
        runCatching { initPlatformPreferences(this) }
        runCatching { initSharedServices() }
        // LibVLC 3.7 scans fonts on its first video output; do it now, not in the first preview.
        com.fersaiyan.cyanbridge.media.rtsp.VlcFontCache.prewarmInBackground(this)

    }

    private fun isLocalModelBenchmarkWorkerProcess(): Boolean {
        val processName = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            getProcessName()
        } else {
            getSystemService(ActivityManager::class.java)
                ?.runningAppProcesses
                ?.firstOrNull { it.pid == Process.myPid() }
                ?.processName
        }
        return processName?.contains(":benchmark_mtp_") == true
    }

    /**
     * Start the Studio Bridge WebSocket connection for approval notifications.
     */
    fun startStudioBridge(): Boolean {
        if (!RemoteOpenAiPrefs.isBridgeConfigured(this)) return false
        if (!PluginVoicePermissions.hasRequiredPermissions(this)) return false

        // A settings refresh replaces both the socket and its TTS resources.
        stopStudioBridge()
        val handler = StudioApprovalHandler(applicationContext)
        handler.initialize()
        studioApprovalHandler = handler
        val foregroundStarted = runCatching {
            ContextCompat.startForegroundService(
                this,
                Intent(this, StudioBridgeForegroundService::class.java),
            )
        }.isSuccess
        if (!foregroundStarted) {
            handler.shutdown()
            studioApprovalHandler = null
            return false
        }
        StudioBridgeClient.start(applicationContext, handler)
        return true
    }

    /**
     * Stop the Studio Bridge WebSocket connection.
     */
    fun stopStudioBridge() {
        StudioBridgeClient.stop()
        stopService(Intent(this, StudioBridgeForegroundService::class.java))
        studioApprovalHandler?.shutdown()
        studioApprovalHandler = null
    }

    private fun maybePreloadLocalModel() {
        if (AiProviderPrefs.getProvider(this) != AiProviderType.LOCAL_MODELS) return

        appScope.launch {
            runCatching {
                LocalModelStorageRepository.cleanupMissingModels(this@MyApplication)
            }
        }
    }

    /**
     * Initialize KMP shared services with Android implementations.
     * This bridges the shared module's abstractions to the Android-specific implementations.
     */
    private fun initSharedServices() {
        if (CyanBridgeServices.isInitialized()) return

        // Create Android BLE manager wrapper
        val androidBleManager = com.fersaiyan.cyanbridge.shared.ble.AndroidBleManager(
            bleOperateManager = BleOperateManager.getInstance(),
            largeDataHandler = LargeDataHandler.getInstance(),
            deviceManager = com.oudmon.ble.base.bluetooth.DeviceManager.getInstance(),
        )

        // Create Android Wi-Fi P2P manager wrapper
        val androidWifiP2pManager = AndroidWifiP2pManagerWrapper()

        // Create Android repositories wrapping Room
        val chatRepo = AndroidChatRepositoryWrapper()
        val notesRepo = AndroidNotesRepositoryWrapper()
        val deviceRepo = AndroidDeviceProfileRepositoryWrapper()
        val vaultRepo = AndroidMemoryVaultRepositoryWrapper()
        val mediaRepo = AndroidMediaRecordRepositoryWrapper()

        // Create AI services
        val chatAi = AndroidChatAiService()
        val voiceAi = AndroidVoiceAiService()
        val imageAi = AndroidImageAiService()
        val modelRegistry = AndroidAiModelRegistry()

        CyanBridgeServices.initialize(
            bleManager = androidBleManager,
            wifiP2pManager = androidWifiP2pManager,
            chatRepository = chatRepo,
            notesRepository = notesRepo,
            deviceProfileRepository = deviceRepo,
            memoryVaultRepository = vaultRepo,
            mediaRecordRepository = mediaRepo,
            chatAiService = chatAi,
            voiceAiService = voiceAi,
            imageAiService = imageAi,
            aiModelRegistry = modelRegistry,
        )
    }

    private fun initBle() {
        initReceiver()
        val intentFilter = BleAction.getIntentFilter()
        val myBleReceiver = MyBluetoothReceiver()
        LocalBroadcastManager.getInstance(CONTEXT)
            .registerReceiver(myBleReceiver, intentFilter)
        BleBaseControl.getInstance(CONTEXT).setmContext(this)
    }

    private fun initReceiver() {
        LargeDataHandler.getInstance()
        BleOperateManager.getInstance(this)
        BleOperateManager.getInstance().setApplication(this)
        BleOperateManager.getInstance().init()
        // Only the actions BluetoothReceiver handles: the vendor filter (BleAction.getDeviceIntentFilter) also adds
        // SCREEN_ON/OFF, USER_PRESENT, TIME_TICK and others it ignores, each a main-thread dispatch (2.6.0 ANR on
        // SCREEN_OFF while the main thread was starved).
        val deviceFilter: IntentFilter = getDeviceIntentFilter()
        val deviceReceiver = BluetoothReceiver()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            registerReceiver(deviceReceiver, deviceFilter, RECEIVER_EXPORTED)
        } else {
            registerReceiver(deviceReceiver, deviceFilter)
        }

    }

    private fun getDeviceIntentFilter(): IntentFilter {
        val intentFilter = IntentFilter()
        intentFilter.addAction(BluetoothAdapter.ACTION_STATE_CHANGED)
        intentFilter.addAction(BluetoothDevice.ACTION_BOND_STATE_CHANGED)
        intentFilter.addAction(BluetoothDevice.ACTION_ACL_CONNECTED)
        intentFilter.addAction(BluetoothDevice.ACTION_ACL_DISCONNECTED)
        intentFilter.addAction(BluetoothDevice.ACTION_FOUND)
        return intentFilter
    }


    companion object {
        private var application: Application? = null
        private var _context: Context? = null
        var CONTEXT: Context
            get() {
                val ctx = _context
                if (ctx != null) return ctx
                val testCtx = runCatching {
                    val clazz = Class.forName("androidx.test.core.app.ApplicationProvider")
                    val method = clazz.getMethod("getApplicationContext")
                    method.invoke(null) as? Context
                }.getOrNull()
                return testCtx ?: throw IllegalStateException("Property CONTEXT should be initialized before being accessed.")
            }
            set(value) {
                _context = value
            }
        private lateinit var instance: MyApplication

        val database: com.fersaiyan.cyanbridge.data.local.AppDatabase by lazy {
            com.fersaiyan.cyanbridge.data.local.buildAppDatabase(CONTEXT)
        }

        val repository: com.fersaiyan.cyanbridge.data.repository.CyanBridgeRepository by lazy {
            com.fersaiyan.cyanbridge.data.repository.CyanBridgeRepository(database)
        }

        // Chapter 7: summarization + notes workflow
        val summarizationService: com.fersaiyan.cyanbridge.shared.notes.SummarizationService by lazy {
            com.fersaiyan.cyanbridge.ai.summarization.AiSummarizationService(CONTEXT)
        }

        val notesRepository: com.fersaiyan.cyanbridge.notes.NotesRepository by lazy {
            com.fersaiyan.cyanbridge.notes.RoomNotesRepository(
                noteDao = database.noteDao(),
                summarizationService = summarizationService,
                context = CONTEXT,
            )
        }

        fun getInstance(): MyApplication {
            return instance
        }
    }
}
