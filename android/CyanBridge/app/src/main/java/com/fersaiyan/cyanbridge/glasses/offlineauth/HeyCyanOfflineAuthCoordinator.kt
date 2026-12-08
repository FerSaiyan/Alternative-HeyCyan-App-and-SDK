package com.fersaiyan.cyanbridge.glasses.offlineauth

import android.util.Log
import com.fersaiyan.cyanbridge.glasses.offlineauth.server.HeyCyanServerAuthClient
import com.fersaiyan.cyanbridge.glasses.offlineauth.server.HeyCyanServerAuthConfigProvider
import com.fersaiyan.cyanbridge.glasses.offlineauth.server.HeyCyanServerGateUnlocker
import com.fersaiyan.cyanbridge.glasses.offlineauth.server.HeyCyanTicketCache
import com.fersaiyan.cyanbridge.glasses.offlineauth.server.PrefsTicketStore
import com.fersaiyan.cyanbridge.shared.prefs.AppPrefs

/**
 * Additive entry point for the HeyCyan gate unlock. Two strategies, picked per unit:
 *
 *  - **Server-ticket** (current A02S/M02S gate units): when HeyCyan has provisioned CyanBridge's app
 *    id ([HeyCyanServerAuthConfigProvider.isActive]), a HeyCyan-server-signed RSA ticket is presented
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
    /** Overridable for tests; defaults to the vendor-SDK-backed transport. */
    private val transportFactory: (onPromptFrontButton: () -> Unit) -> GlassesAuthTransport = { prompt ->
        SdkGlassesAuthTransport(prompt)
    },
    private val symmetricAuth: HeyCyanSymmetricAuth = HeyCyanSymmetricAuth(),
    /**
     * Builds the server-ticket device-auth step for the given transport, or null when the server path
     * is not active (not provisioned, disabled, or no known device MAC). Overridable for tests.
     */
    private val serverDeviceAuthFactory: (GlassesAuthTransport) -> (suspend () -> OfflineUnlockResult)? =
        ::defaultServerDeviceAuth,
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
            Log.i(TAG, "offline auth disabled and server path inactive; not attempting")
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
        Log.i(TAG, "offline unlock result=$result (server=${serverDeviceAuth != null}) steps=${machine.steps}")
        return result
    }

    companion object {
        const val TAG = "HeyCyanOfflineAuth"

        /** Default server-ticket step: active only when provisioned + enabled and a device MAC is known. */
        private fun defaultServerDeviceAuth(transport: GlassesAuthTransport): (suspend () -> OfflineUnlockResult)? {
            if (!HeyCyanServerAuthConfigProvider.isActive()) return null
            val mac = AppPrefs.DeviceProfile.lastMac.get()?.takeIf { it.isNotBlank() } ?: return null
            val config = HeyCyanServerAuthConfigProvider.fromBuildConfig()
            val unlocker = HeyCyanServerGateUnlocker(
                transport = transport,
                api = HeyCyanServerAuthClient(config),
                cache = HeyCyanTicketCache(PrefsTicketStore()),
                config = config,
                log = { Log.i(TAG, "server-gate: $it") },
                clockPayload = { com.oudmon.ble.base.communication.bigData.bean.SyncTime(1).subData },
            )
            return { unlocker.unlock(mac).toOfflineResult() }
        }
    }
}

/**
 * Vendor-SDK-backed transport: writes the on-wire auth frames (0xBC command transport for cmd-47/71;
 * FE-DC-BA RCSP for device-auth) as RAW bytes on the vendor characteristic pair via
 * [HeyCyanAuthRawChannel] and returns the UNWRAPPED inner reply payload to the state machine.
 *
 * Why not `glassesControl`: that vendor API always frames with cmd 0x41 and only surfaces the typed
 * [com.oudmon.ble.base.communication.bigData.resp.GlassModelControlResponse], so it can neither send
 * cmd-47/71 nor the FE-DC-BA frames, nor expose the raw bytes the auth flow reads (cap payload byte 8, the
 * RCSP challenge/auth-ok, the bind status). [HeyCyanAuthRawChannel] enqueues the fully-formed frame
 * verbatim to de5bf72a and reads the raw de5bf729 reply — staying on the SDK's own connection.
 */
internal class SdkGlassesAuthTransport(
    private val promptFrontButton: () -> Unit,
    private val channel: HeyCyanAuthRawChannel = HeyCyanAuthRawChannel,
    /** Short request/response commands (cap query, bind status, RCSP). */
    private val commandTimeoutMs: Long = 6_000L,
    /**
     * The bind-arm (mode-2) reply: some units confirm at once, server-ticket units answer only when the
     * front button is pressed or their window ends, so wait for the whole window.
     */
    private val bindArmTimeoutMs: Long = HeyCyanAuthProtocol.BIND_BUTTON_WINDOW_MS + 5_000L,
) : GlassesAuthTransport {

    override fun isConnected(): Boolean = channel.isConnected()

    override fun onPromptFrontButton() = promptFrontButton()

    override suspend fun send(frame: ByteArray): AuthResponse {
        return when (val head = frame.firstOrNull()?.toInt()?.and(0xFF)) {
            0xFE -> {
                // FE-DC-BA RCSP: reply is FE DC BA | type | ...; return [type, ...] (after the 3-byte header).
                val reply = channel.exchange(frame, commandTimeoutMs) { channel.isRcspReply(it) }
                AuthResponse(opcode = 0xFE, payload = reply.copyOfRange(HeyCyanAuthProtocol.RCSP_HEADER.size, reply.size))
            }
            HeyCyanAuthProtocol.BC_HEADER -> {
                val request = HeyCyanAuthProtocol.parseBcFrame(frame)
                    ?: error("malformed outbound 0xBC frame")
                val op = request.opcode
                val isBindArm = op == HeyCyanAuthProtocol.CMD_BIND &&
                    request.payload.firstOrNull()?.toInt()?.and(0xFF) == HeyCyanAuthProtocol.BIND_MODE_BIND
                val rigAuthTimeout = com.fersaiyan.cyanbridge.BuildConfig.HEYCYAN_AUTH_EXCHANGE_TIMEOUT_MS
                val timeout = when {
                    isBindArm -> bindArmTimeoutMs
                    op == 0x72 && rigAuthTimeout > 0 -> rigAuthTimeout
                    else -> commandTimeoutMs
                }
                val reply = channel.exchange(frame, timeout) { channel.isBcReply(it, op) }
                val parsed = HeyCyanAuthProtocol.parseBcFrame(reply)
                    ?: error("malformed 0xBC reply for op=0x%02X".format(op))
                AuthResponse(opcode = parsed.opcode, payload = parsed.payload)
            }
            else -> error("unknown auth frame header $head")
        }
    }
}
