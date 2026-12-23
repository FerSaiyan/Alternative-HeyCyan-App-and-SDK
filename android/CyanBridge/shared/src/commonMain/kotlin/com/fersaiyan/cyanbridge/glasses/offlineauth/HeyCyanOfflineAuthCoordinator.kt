package com.fersaiyan.cyanbridge.glasses.offlineauth

import com.fersaiyan.cyanbridge.glasses.offlineauth.server.HeyCyanServerAuthConfig
import com.fersaiyan.cyanbridge.shared.platform.PlatformLogger
import com.fersaiyan.cyanbridge.shared.prefs.AppPrefs

/**
 * Additive entry point for the HeyCyan gate unlock. Two strategies, picked per unit:
 *
 *  - **Server-ticket** (current A02S/M02S gate units): when HeyCyan has provisioned CyanBridge's app
 *    id ([HeyCyanServerAuthConfig.isProvisioned]), a HeyCyan-server-signed RSA ticket is presented
 *    (cmd-0x72) to open the command gate, then this controller is linked with the bind command (front
 *    button when nothing is registered yet). No key is forged on the phone; the token comes from
 *    HeyCyan's own signing server.
 *  - **Legacy symmetric**: the device's own symmetric handshake + local front-button bind, no server.
 *    Current units that report device-auth required ignore it, so it is off in the app; without a
 *    provisioned server path such units get [OfflineUnlockResult.ACTIVATION_UNAVAILABLE].
 *
 * Both run only when the glasses themselves report device-auth/bind required (cmd-47 reply payload byte 8), so
 * ordinary units are undisturbed. The server path is inert until provisioned, so default behavior is
 * unchanged.
 */
class HeyCyanOfflineAuthCoordinator(
    /** Overridable for tests; defaults to the opt-in preference. */
    private val isEnabled: () -> Boolean = { AppPrefs.DeviceProfile.offlineNativeAuthEnabled.get() },
    /** The platform's link to the glasses; it calls the given prompt when the front-button window opens. */
    private val transportFactory: (onPromptFrontButton: () -> Unit) -> GlassesAuthTransport,
    private val symmetricAuth: HeyCyanSymmetricAuth = HeyCyanSymmetricAuth(),
    /**
     * Builds the server-ticket device-auth step for the given transport, or null when the server path
     * is not active (not provisioned, disabled, or no known device MAC).
     */
    private val serverDeviceAuthFactory: suspend (GlassesAuthTransport) -> (suspend () -> OfflineUnlockResult)? = { null },
    /** See [HeyCyanOfflineAuthStateMachine]; off in the app, on only in tests of the legacy handshake. */
    private val legacyDeviceAuthAllowed: Boolean = false,
) {
    /**
     * Runs the offline unlock if enabled. [onPromptFrontButton] is invoked (on the caller's context)
     * when the ~20 s front-button bind window opens, so the UI can tell the owner to press the
     * glasses' front button. Returns the terminal [OfflineUnlockResult].
     */
    suspend fun attemptOfflineUnlock(onPromptFrontButton: () -> Unit = {}): OfflineUnlockResult {
        val transport = transportFactory(onPromptFrontButton)
        val serverDeviceAuth = serverDeviceAuthFactory(transport)
        if (!isEnabled() && serverDeviceAuth == null) {
            PlatformLogger.i(TAG, "offline auth disabled and server path inactive; not attempting")
            return OfflineUnlockResult.DISABLED
        }
        val machine = HeyCyanOfflineAuthStateMachine(
            transport,
            symmetricAuth,
            serverDeviceAuth = serverDeviceAuth,
            legacyDeviceAuthAllowed = legacyDeviceAuthAllowed,
        )
        val result = machine.unlock()
        HeyCyanGateState.recordRun(machine.lastCapabilityByte, machine.deviceAuthOk, machine.bindOk, result)
        machine.lastLayoutId?.let(HeyCyanGateState::recordLayout)
        PlatformLogger.i(TAG, "offline unlock result=$result (server=${serverDeviceAuth != null}) steps=${machine.steps}")
        return result
    }

    companion object {
        const val TAG = "HeyCyanOfflineAuth"
    }
}
