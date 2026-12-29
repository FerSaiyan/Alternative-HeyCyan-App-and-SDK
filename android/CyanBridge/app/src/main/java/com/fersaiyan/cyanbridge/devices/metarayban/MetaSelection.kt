package com.fersaiyan.cyanbridge.devices.metarayban

import android.content.Context
import android.util.Log
import com.fersaiyan.cyanbridge.devices.DeviceProfileStore
import com.fersaiyan.cyanbridge.devices.eyevue.EyevueManager
import com.fersaiyan.cyanbridge.devices.mentra.MentraLiveManager
import com.fersaiyan.cyanbridge.shared.devices.DeviceClass
import com.fersaiyan.cyanbridge.shared.devices.DeviceProfile
import com.fersaiyan.cyanbridge.shared.devices.PairingScanCheck
import com.fersaiyan.cyanbridge.shared.glasses.PrefsMetaRegistrationStore

/**
 * Makes Meta the selected glasses. Glasses already saved are replaced only once Meta AI has registered CyanBridge:
 * at least five support reports are from users whose other glasses stopped connecting after an unfinished Meta setup.
 */
internal object MetaSelection {
    private const val TAG = "MetaSelection"

    /** The id of the Meta profile: DAT glasses have no address of their own. */
    const val PROFILE_ID = "META_DAT"

    /** Meta setup opens. True when Meta is the selected family now, false when that waits for the registration. */
    fun onSetupOpened(context: Context, registered: Boolean): Boolean {
        val replaced = PairingScanCheck.savedGlassesBeforeMetaSetup(DeviceProfileStore.loadLastSelected(context), PROFILE_ID)
        if (replaced != null && !registered) {
            Log.i(TAG, "$replaced glasses stay selected until Meta AI has registered CyanBridge")
            PrefsMetaRegistrationStore().selectWhenRegistered = true
            return false
        }
        select(context)
        return true
    }

    /** DAT reports REGISTERED (also at every start, so a setup finished in the background counts). */
    fun onRegistered(context: Context) {
        if (PrefsMetaRegistrationStore().selectWhenRegistered) select(context)
    }

    /** The user picked other glasses instead. */
    fun onOtherGlassesSelected() {
        PrefsMetaRegistrationStore().selectWhenRegistered = false
    }

    private fun select(context: Context) {
        PrefsMetaRegistrationStore().selectWhenRegistered = false
        // Nothing else closes these links, and they keep the old glasses busy.
        MentraLiveManager.releaseIfStarted("selected ${DeviceClass.META_RAYBAN}")
        EyevueManager.instanceOrNull()?.takeIf { it.state.value.deviceAddress != null }?.disconnect()
        DeviceProfileStore.saveLastSelected(
            context,
            DeviceProfile(
                macAddress = PROFILE_ID,
                advertisedName = "Meta glasses",
                detectedClass = DeviceClass.META_RAYBAN,
                selectedClass = DeviceClass.META_RAYBAN,
                userOverridden = false,
            ),
        )
        Log.i(TAG, "Meta glasses selected")
    }
}
