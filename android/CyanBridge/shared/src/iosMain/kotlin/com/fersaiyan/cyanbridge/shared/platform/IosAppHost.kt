package com.fersaiyan.cyanbridge.shared.platform

import platform.Foundation.NSThread

/**
 * The app's one [IosAppController]. iOS can start the app in the background without a view (a glasses event after it
 * had ended the app, an App Intent), so the controller belongs to the process and the Compose view attaches to it.
 * Main thread only.
 */
internal object IosAppHost {
    private var created: IosAppController? = null
    private var creating = false

    /** The controller, made on first use. */
    fun controller(): IosAppController {
        check(NSThread.isMainThread) { "The app controller belongs to the main thread" }
        created?.let { return it }
        check(!creating) { "The app controller was asked for while it is being made" }
        creating = true
        // Which curated LiteRT-LM packages this build runs, before onboarding picks a starter model (Android: MyApplication).
        IosModelCatalog.registerRuntimeVersion()
        // Android 2.6.0 MyApplication: local first, Gemini Live on request (once).
        IosLocalFirstMigration.runOnce()
        return IosAppController().also {
            created = it
            it.initializeServices()
        }
    }

    /** Setup is done and iOS already allows Bluetooth: starting it shows no prompt. */
    private val canStartBluetooth: Boolean
        get() = iosOnboardingFlow().isCompleted && IosOnboardingPermissions.bluetooth() == IosPermissionState.ALLOWED

    /** [controller] with Bluetooth on its way, for work without a view; before setup is done nothing starts. */
    fun startWithoutView(reason: String): IosAppController? {
        if (!canStartBluetooth) return null
        PlatformLogger.i("IosAppHost", "Started without a view: $reason")
        return controller().also { it.bleManager.activate() }
    }
}

/** The Swift app delegate calls this before launch ends: iOS takes the handlers of background tasks only until then. */
fun registerBackgroundTasks() = IosDailySummary.registerOvernightTask()

/**
 * The Swift app delegate calls this when iOS launches the app in the background for the glasses: Bluetooth must be up
 * again at once, or iOS drops the link it kept. The voice profile bridge and the SDK bridges are registered before.
 */
fun restoreGlassesAfterRelaunch() {
    IosAppHost.startWithoutView("glasses event")
}
