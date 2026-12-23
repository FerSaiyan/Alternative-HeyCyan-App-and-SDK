package com.fersaiyan.cyanbridge.glasses

import android.app.Activity
import android.util.Log
import com.fersaiyan.cyanbridge.devices.DeviceProfileStore
import com.fersaiyan.cyanbridge.shared.devices.BleDeviceClassifier
import com.fersaiyan.cyanbridge.shared.devices.DeviceClass
import com.fersaiyan.cyanbridge.shared.devices.MissingHeyCyanService
import com.fersaiyan.cyanbridge.ui.AutoPairManager
import com.fersaiyan.cyanbridge.ui.dialog.ExpressiveDialogs
import com.fersaiyan.cyanbridge.ui.nav.AppRoute
import com.oudmon.ble.base.bluetooth.BleBaseControl
import com.oudmon.ble.base.bluetooth.BleOperateManager

/**
 * Glasses set up as HeyCyan that do not have HeyCyan's Bluetooth service: they connect, but every HeyCyan command is
 * dropped, so a media sync can only time out (37 failed syncs and no success on 15 installs, 12 to 22 December 2026).
 * Pairing asks about this, but the user can keep HeyCyan, and older profiles never had the check.
 */
object HeyCyanServiceCheck {
    private const val TAG = "HeyCyanServiceCheck"

    /** Pairing screen extra: connect the saved glasses as this [DeviceClass] name. */
    const val EXTRA_CONNECT_AS = "com.fersaiyan.cyanbridge.pairing.CONNECT_AS"

    /** The connected glasses' missing service, or null when it is there or the services are not known yet. */
    fun missing(): MissingHeyCyanService? {
        val services = runCatching {
            val control = BleBaseControl.getInstance() ?: return null
            control.getmDeviceAddress()?.let(control::getGatt)?.services?.map { it.uuid.toString() }
        }.getOrNull()
        return BleDeviceClassifier.missingHeyCyanService(services)?.also {
            Log.w(TAG, "No HeyCyan service on these glasses; looks like ${it.family ?: "an unknown family"}: $services")
        }
    }

    /** Says why the sync cannot work and, for glasses CyanBridge knows, offers to set them up as what they are. */
    fun explain(activity: Activity, missing: MissingHeyCyanService) {
        val family = missing.family
        if (family == null) {
            ExpressiveDialogs.alert(
                activity,
                title = "These aren't HeyCyan glasses",
                message = "${missing.reason}\n\nCyanBridge doesn't recognise their model yet, so media sync won't work with them.",
                confirm = ExpressiveDialogs.Action("OK") {},
            )
            return
        }
        ExpressiveDialogs.alert(
            activity,
            title = "These look like ${family.displayName()} glasses",
            message = "${missing.reason}\n\nSwitch to ${family.displayName()} to sync them.",
            confirm = ExpressiveDialogs.Action("Switch to ${family.displayName()}") { switchTo(activity, family) },
            dismiss = ExpressiveDialogs.Action("Not now"),
        )
    }

    /** Drops the HeyCyan link, then connects the same glasses the way pairing does for [family]. */
    private fun switchTo(activity: Activity, family: DeviceClass) {
        val profile = DeviceProfileStore.loadLastSelected(activity) ?: return
        Log.i(TAG, "Switching ${profile.macAddress} from HeyCyan to $family")
        AutoPairManager.setAutoReconnectSuppressed(true, reason = "switching glasses family")
        runCatching { BleOperateManager.getInstance().disconnect() }
        activity.startActivity(AppRoute.DEVICE_BIND.intent(activity).putExtra(EXTRA_CONNECT_AS, family.name))
    }
}
