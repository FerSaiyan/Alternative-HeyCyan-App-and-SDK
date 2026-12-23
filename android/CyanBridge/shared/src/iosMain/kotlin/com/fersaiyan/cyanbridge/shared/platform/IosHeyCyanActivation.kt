package com.fersaiyan.cyanbridge.shared.platform

import com.fersaiyan.cyanbridge.shared.ui.dialog.rememberSecondsLeft
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.unit.dp
import com.fersaiyan.cyanbridge.glasses.offlineauth.GlassesAuthTransport
import com.fersaiyan.cyanbridge.glasses.offlineauth.HeyCyanActivationAddress
import com.fersaiyan.cyanbridge.glasses.offlineauth.HeyCyanAuthProtocol
import com.fersaiyan.cyanbridge.glasses.offlineauth.HeyCyanGateController
import com.fersaiyan.cyanbridge.glasses.offlineauth.HeyCyanGateState
import com.fersaiyan.cyanbridge.glasses.offlineauth.HeyCyanOfflineAuthCoordinator
import com.fersaiyan.cyanbridge.glasses.offlineauth.HeyCyanSerialAuthTransport
import com.fersaiyan.cyanbridge.glasses.offlineauth.OfflineUnlockResult
import com.fersaiyan.cyanbridge.glasses.offlineauth.server.HeyCyanAuthHttp
import com.fersaiyan.cyanbridge.glasses.offlineauth.server.HeyCyanAuthHttpAnswer
import com.fersaiyan.cyanbridge.glasses.offlineauth.server.HeyCyanServerAuthClient
import com.fersaiyan.cyanbridge.glasses.offlineauth.server.HeyCyanServerAuthConfig
import com.fersaiyan.cyanbridge.glasses.offlineauth.server.HeyCyanServerGateUnlocker
import com.fersaiyan.cyanbridge.glasses.offlineauth.server.HeyCyanSignatureCodec
import com.fersaiyan.cyanbridge.glasses.offlineauth.server.HeyCyanTicketCache
import com.fersaiyan.cyanbridge.shared.ble.VendorCommandRefusals
import com.fersaiyan.cyanbridge.shared.ble.VendorGlassesBridge
import com.fersaiyan.cyanbridge.shared.ble.awaitClassicMac
import com.fersaiyan.cyanbridge.shared.ble.awaitSerialFrame
import com.fersaiyan.cyanbridge.shared.diagnostics.DiagnosticEvents
import com.fersaiyan.cyanbridge.shared.diagnostics.DiagnosticSubsystem
import com.fersaiyan.cyanbridge.shared.generated.resources.*
import com.fersaiyan.cyanbridge.shared.memoryvault.crypto.VaultCrypto
import com.fersaiyan.cyanbridge.shared.prefs.AppPrefs
import com.fersaiyan.cyanbridge.shared.ui.dialog.AppDialogAction
import com.fersaiyan.cyanbridge.shared.ui.dialog.AppDialogs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.getString
import org.jetbrains.compose.resources.stringResource
import platform.Foundation.NSBundle

/**
 * Activation of glasses that refuse photos, video and Wi-Fi until a server ticket and a press of their front button
 * (Android: HeyCyanGateTrigger with HeyCyanGatePrompt). The protocol is shared ([HeyCyanGateController]); this adds the
 * iPhone's Bluetooth writes, the build's server settings and the dialogs. Main thread only.
 */
internal class IosHeyCyanActivation(
    private val scope: CoroutineScope,
    private val vendor: () -> VendorGlassesBridge?,
    private val bluetoothName: () -> String?,
) {
    private var transport: HeyCyanSerialAuthTransport? = null
    private var closePrompt: (() -> Unit)? = null
    private var closeResult: (() -> Unit)? = null
    private var checksRunning = 0

    /** Why the last run had no server ticket step. */
    private var missing: MissingStep? = null

    private enum class MissingStep(val message: StringResource) {
        SERVER(Res.string.ios_heycyan_unavailable_message),
        ADDRESS(Res.string.ios_heycyan_no_address_message),
    }

    private val controller = HeyCyanGateController {
        HeyCyanOfflineAuthCoordinator(
            isEnabled = { true },
            transportFactory = { prompt ->
                HeyCyanSerialAuthTransport(
                    connected = { vendor() != null },
                    write = { frame -> vendor()?.awaitSerialFrame(frame) == true },
                    promptFrontButton = prompt,
                ).also { transport = it }
            },
            serverDeviceAuthFactory = ::serverStep,
        )
    }

    /** Once per connection, when the glasses already answered a command. Runs the activation only if they ask for it. */
    suspend fun onConnected(): OfflineUnlockResult {
        controller.onConnectionReset()
        return running { controller.onHeyCyanConnected(prompt = ::showPrompt, onResult = ::report) }.also(::log)
    }

    fun onDisconnected() {
        controller.onConnectionReset()
        transport = null
        closePrompt?.invoke()
        closePrompt = null
    }

    /** Every serial frame of the glasses; true when it was a refusal. */
    fun onFrame(opcode: Int, payload: ByteArray): Boolean {
        transport?.onFrame(opcode, payload)
        val refused = HeyCyanAuthProtocol.refusedCommand(opcode, payload) ?: return false
        VendorCommandRefusals.onRefused()
        // Counted before the coroutine starts, so a caller that just got its refusal waits for this run.
        checksRunning++
        scope.launch {
            log(controller.onGatedNak(cmdId = refused, prompt = ::showPrompt, onResult = ::report))
        }.invokeOnCompletion { checksRunning-- }
        return true
    }

    /** A tap that needs the glasses may ask for the front button again after a missed press. */
    fun onUserAction() = controller.allowRetryAfterMissedPress()

    /** After a refusal: waits for the activation it started; true when the glasses accept commands now. */
    suspend fun awaitActivated(): Boolean {
        withTimeoutOrNull(ACTIVATION_TIMEOUT_MS) { while (checksRunning > 0) delay(200) }
        return HeyCyanGateState.lastUnlockResult in ACTIVATED
    }

    /** The result that makes a media sync pointless on this connection, or null. */
    fun syncBlockedBy(): OfflineUnlockResult? =
        HeyCyanGateState.lastUnlockResult?.takeIf { it in HeyCyanGateController.SYNC_BLOCKING_RESULTS }

    /** Why the glasses refused: the activation's own outcome, else the general activation step. */
    suspend fun refusalMessage(): String =
        HeyCyanGateState.lastUnlockResult?.takeIf { it !in ACTIVATED }?.let(::textFor)?.second?.let { getString(it) }
            ?: getString(Res.string.ios_heycyan_refused)

    fun explain(result: OfflineUnlockResult) = report(result)

    private suspend fun <T> running(block: suspend () -> T): T {
        checksRunning++
        try {
            return block()
        } finally {
            checksRunning--
        }
    }

    private fun log(result: OfflineUnlockResult) {
        if (result == OfflineUnlockResult.IN_PROGRESS) return
        DiagnosticEvents.info(
            DiagnosticSubsystem.BLE,
            "glasses activation",
            HeyCyanGateState.diagnostics() + mapOf("result" to result.name) +
                (missing?.let { mapOf("missing" to it.name) } ?: emptyMap()),
        )
    }

    // ── Server ticket ──

    private suspend fun serverStep(transport: GlassesAuthTransport): (suspend () -> OfflineUnlockResult)? {
        missing = null
        val config = IosHeyCyanAuthConfig.load()
        if (!AppPrefs.DeviceProfile.serverTicketAuthEnabled.get() || !config.isProvisioned) {
            missing = MissingStep.SERVER
            return null
        }
        return step@{
            // iOS is not given the glasses' Bluetooth LE address the ticket is made for, only the address they report
            // over Bluetooth ([HeyCyanActivationAddress] explains the trust order and the name cross-check).
            val address = HeyCyanActivationAddress.resolve(
                candidates = listOf(HeyCyanActivationAddress.Candidate("bt_report", vendor()?.awaitClassicMac())),
                bleName = bluetoothName(),
            ) ?: run {
                missing = MissingStep.ADDRESS
                return@step OfflineUnlockResult.ACTIVATION_UNAVAILABLE
            }
            // Support report: the source and the last-four name check, with the address masked.
            DiagnosticEvents.info(
                DiagnosticSubsystem.BLE,
                "glasses activation address",
                buildMap {
                    put("addr_source", address.source)
                    put("addr", HeyCyanActivationAddress.masked(address.mac))
                    address.nameConfirmed?.let { put("addr_name_match", if (it) "yes" else "no") }
                },
            )
            PlatformLogger.i(TAG, "Activation address source ${address.source}; name check ${address.nameConfirmed ?: "unavailable"}")
            HeyCyanServerGateUnlocker(
                transport = transport,
                api = HeyCyanServerAuthClient(config, IosHeyCyanAuthConfig.http, IosHeyCyanAuthCrypto, Dispatchers.Default),
                cache = HeyCyanTicketCache(IosHeyCyanAuthConfig.tickets),
                config = config,
                log = { PlatformLogger.i(TAG, "server ticket: $it") },
                clockPayload = {
                    val now = platformCurrentTimeMillis()
                    HeyCyanAuthProtocol.clockRecord(now, platformUtcOffsetMinutes(now))
                },
            ).unlock(address.mac).toOfflineResult()
        }
    }

    // ── Dialogs ──

    private fun showPrompt() {
        closePrompt?.invoke()
        closeResult?.invoke()
        val startedAt = platformElapsedRealtimeMillis()
        scope.launch {
            val title = getString(Res.string.ios_heycyan_activate_title)
            val cancel = getString(Res.string.action_cancel)
            if (checksRunning == 0) return@launch
            closePrompt = AppDialogs.alert(
                title = title,
                dismiss = AppDialogAction(cancel),
                cancelable = false,
                body = { FrontButtonCountdown(startedAt) },
            )
        }
    }

    private fun report(result: OfflineUnlockResult) {
        val (title, message) = textFor(result) ?: return closePromptNow()
        // Activated glasses are unlocked again on every connection: only say so when the user pressed the button for it.
        if (result in ACTIVATED && closePrompt == null) return
        scope.launch {
            val titleText = getString(title)
            val messageText = getString(message)
            val ok = getString(Res.string.ios_heycyan_ok)
            closePromptNow()
            closeResult?.invoke()
            closeResult = AppDialogs.alert(title = titleText, message = messageText, confirm = AppDialogAction(ok))
        }
    }

    private fun closePromptNow() {
        closePrompt?.invoke()
        closePrompt = null
    }

    private fun textFor(result: OfflineUnlockResult): Pair<StringResource, StringResource>? = when (result) {
        OfflineUnlockResult.SUCCESS, OfflineUnlockResult.ALREADY_UNLOCKED ->
            Res.string.ios_heycyan_activated_title to Res.string.ios_heycyan_activated_message
        OfflineUnlockResult.BIND_REJECTED -> Res.string.ios_heycyan_button_title to Res.string.ios_heycyan_button_message
        OfflineUnlockResult.BOUND_TO_OTHER -> Res.string.ios_heycyan_other_title to Res.string.ios_heycyan_other_message
        OfflineUnlockResult.AUTH_FAILED -> Res.string.ios_heycyan_failed_title to Res.string.ios_heycyan_failed_message
        OfflineUnlockResult.ACTIVATION_UNAVAILABLE ->
            Res.string.ios_heycyan_unavailable_title to (missing ?: MissingStep.SERVER).message
        OfflineUnlockResult.NOT_CONNECTED, OfflineUnlockResult.TRANSPORT_ERROR ->
            Res.string.ios_heycyan_connection_title to Res.string.ios_heycyan_connection_message
        OfflineUnlockResult.NOT_REQUIRED, OfflineUnlockResult.DISABLED, OfflineUnlockResult.IN_PROGRESS -> null
    }

    private companion object {
        const val TAG = "HeyCyanGate"

        /** The front-button window is 20 s; the rest is the exchange with the server and the glasses. */
        const val ACTIVATION_TIMEOUT_MS = 60_000L
        val ACTIVATED = setOf(OfflineUnlockResult.SUCCESS, OfflineUnlockResult.ALREADY_UNLOCKED, OfflineUnlockResult.NOT_REQUIRED)
    }
}

@Composable
private fun FrontButtonCountdown(startedAt: Long) {
    val remaining = rememberSecondsLeft(startedAt, HeyCyanAuthProtocol.BIND_BUTTON_WINDOW_MS)
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(stringResource(Res.string.ios_heycyan_activate_press), style = MaterialTheme.typography.bodyLarge)
        Text(stringResource(Res.string.ios_heycyan_activate_waiting, remaining), style = MaterialTheme.typography.bodyMedium)
    }
}

/**
 * The activation server's settings (Android: BuildConfig.HEYCYAN_AUTH_*). They come from Info.plist, which takes them
 * from the build settings of the same names; empty in the repository, so other builds cannot activate glasses.
 */
internal object IosHeyCyanAuthConfig {
    fun load(): HeyCyanServerAuthConfig {
        val base = value("HeyCyanAuthBaseURL")
        val appId = value("HeyCyanAuthAppID")
        return HeyCyanServerAuthConfig(
            baseUrl = base,
            altBaseUrl = value("HeyCyanAuthAltBaseURL"),
            appId = appId,
            accountToken = if (base.isNotBlank() && appId.isNotBlank()) installToken() else "",
        )
    }

    private fun value(key: String): String =
        (NSBundle.mainBundle.objectForInfoDictionaryKey(key) as? String)?.trim()?.takeUnless { it.startsWith("$(") }.orEmpty()

    /** This install's own identity at the server, made once (Android: HeyCyanServerAuthConfigProvider.deviceToken). */
    private fun installToken(): String {
        val stored = AppPrefs.DeviceProfile.serverAuthDeviceToken
        stored.get().takeIf { it.isNotBlank() }?.let { return it }
        return HeyCyanSignatureCodec.encodeHex(VaultCrypto.randomBytes(16)).also { stored.set(it) }
    }

    val tickets = object : HeyCyanTicketCache.Store {
        override fun read(mac: String): String? = AppPrefs.DeviceProfile.serverAuthTicket[mac].get()
        override fun write(mac: String, value: String) = AppPrefs.DeviceProfile.serverAuthTicket[mac].set(value)
        override fun remove(mac: String) = AppPrefs.DeviceProfile.serverAuthTicket[mac].set(null)
    }

    val http = HeyCyanAuthHttp { url, body, headers ->
        val answer = PlatformHttpClient().post(url, body.decodeToString(), headers)
        HeyCyanAuthHttpAnswer(answer.statusCode, answer.body)
    }
}
