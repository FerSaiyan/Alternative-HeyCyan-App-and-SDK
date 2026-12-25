package com.fersaiyan.cyanbridge.ui.main.glasses

import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.lifecycle.lifecycleScope
import com.fersaiyan.cyanbridge.R
import com.fersaiyan.cyanbridge.glasses.BackgroundGlassesCommandPermit
import com.fersaiyan.cyanbridge.glasses.GlassesSessionCoordinator
import com.fersaiyan.cyanbridge.glasses.offlineauth.HeyCyanGateTrigger
import com.fersaiyan.cyanbridge.shared.devices.DeviceClass
import com.fersaiyan.cyanbridge.shared.prefs.MediaPrefs
import com.fersaiyan.cyanbridge.shared.prefs.get
import com.fersaiyan.cyanbridge.shared.prefs.set
import com.fersaiyan.cyanbridge.shared.prefs.store
import com.fersaiyan.cyanbridge.ui.dialog.ExpressiveAlert
import com.fersaiyan.cyanbridge.ui.dialog.ExpressiveDialogs
import com.fersaiyan.cyanbridge.ui.main.GlassesSessionGuard
import com.oudmon.ble.base.bluetooth.BleOperateManager
import com.oudmon.ble.base.bluetooth.DeviceManager
import com.oudmon.ble.base.communication.ILargeDataResponse
import com.oudmon.ble.base.communication.LargeDataHandler
import com.oudmon.ble.base.communication.bigData.resp.VolumeControlResponse
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull

internal class HeyCyanVolumeController(
    private val activity: AppCompatActivity,
    private val glasses: AndroidGlassesDevices,
    private val guard: GlassesSessionGuard,
) {
    // SKY A1 firmware ignores the 0x51 system-volume write (verified unlocked on-device; the official app
    // never writes it either) and the vendor gesture guide has no prompt-volume control, so the only
    // prompt-sound lever is LargeDataHandler.speakSoundSwitch (0x52 [0x02, 0x02=on / 0x01=off]).
    // 0x52 is write-only (the vendor protocol has no read-back), so the last commanded state is
    // persisted per device address and reused as the toggle's starting point across sessions.
    private var activeDialog: ExpressiveDialogs.Handle? = null
    private val opening = AtomicBoolean(false)

    fun open() {
        if (activeDialog?.isOpen == true || opening.get()) return
        val address = DeviceManager.getInstance().deviceAddress
        if (address.isNullOrBlank() || !connectedTo(address)) {
            toast(R.string.heyc_volume_disconnected)
            return
        }
        HeyCyanGateTrigger.syncBlockedBy()?.let { blocked ->
            HeyCyanGateTrigger.explain(activity, blocked)
            return
        }
        if (!opening.compareAndSet(false, true)) return
        val job = activity.lifecycleScope.launch {
            val initial = withVolumeCommand(address, toastOnReadFailure = false) {
                toast(R.string.heyc_volume_reading)
                read(failureMessage = null)
            }
            val snapshot = when (initial) {
                is VolumeCommandResult.Success -> initial.value
                VolumeCommandResult.ReadFailed -> {
                    // 0x51 can be NAKed (e.g. the gate re-locked after idle) while the 0x52 voice-prompt
                    // switch still works, so offer at least the prompt control instead of dead-ending
                    // — unless the glasses disconnected, are busy, or a gate popup is already active.
                    val connected = connectedTo(address)
                    val gateBlocked = HeyCyanGateTrigger.syncBlockedBy() != null
                    val gatePopupOpen = HeyCyanGateTrigger.isShowingPopup()
                    if (shouldOfferPromptOnlyDialog(
                            readFailed = true,
                            connected = connected,
                            gateBlocked = gateBlocked,
                            gatePopupOpen = gatePopupOpen,
                        )
                    ) {
                        promptOnlyDialog(address)
                    } else if (!connected) {
                        toast(R.string.heyc_volume_disconnected)
                    }
                    return@launch
                }
                VolumeCommandResult.Disconnected,
                VolumeCommandResult.Busy,
                -> return@launch
            }
            // Let other glasses operations run while the user is choosing levels.
            val chosen = choose(address, snapshot) ?: return@launch
            withVolumeCommand(address) { permit ->
                val fresh = read(R.string.heyc_volume_read_failed) ?: return@withVolumeCommand null
                if (!stillConnected(address, permit)) return@withVolumeCommand null
                val (systemChosen, callChosen) = chosen
                if (fresh.system == systemChosen && fresh.call == callChosen) {
                    toast(R.string.heyc_volume_unchanged)
                    return@withVolumeCommand null
                }
                val updated = fresh.withLevels(systemChosen, callChosen) ?: run {
                    toast(R.string.heyc_volume_range_changed)
                    return@withVolumeCommand null
                }
                LargeDataHandler.getInstance().setVolumeControl(
                    updated.musicMin, updated.musicMax, updated.music,
                    updated.callMin, updated.callMax, updated.call,
                    updated.systemMin, updated.systemMax, updated.system, updated.mode,
                )
                // Give the glasses' BLE firmware a beat to apply the write before reading back.
                delay(WRITE_SETTLE_DELAY_MS)
                if (!stillConnected(address, permit)) return@withVolumeCommand null
                val reported = read(R.string.heyc_volume_readback_failed) ?: return@withVolumeCommand null
                if (!stillConnected(address, permit)) return@withVolumeCommand null
                val report = mutableListOf<String>()
                if (systemChosen != fresh.system) {
                    if (reported.appliedSystemLevel(systemChosen)) {
                        report += activity.getString(
                            R.string.heyc_volume_reported,
                            systemChosen,
                            reported.system,
                            reported.systemMax,
                        )
                    } else {
                        // SKY A1 firmware treats the BLE system-volume field as read-only; only fall back
                        // to the phone's media stream when the glasses themselves are the active A2DP
                        // media output, so earbuds or phone-speaker volume is never altered by surprise.
                        val audio = activity.getSystemService(AudioManager::class.java)
                        val phoneMax = audio?.getStreamMaxVolume(AudioManager.STREAM_MUSIC) ?: 0
                        val phoneTarget = scaleGlassesLevelToPhone(
                            systemChosen, fresh.systemMin, fresh.systemMax, phoneMax,
                        )
                        val adjustedPhone = audio != null &&
                            phoneMax > 0 &&
                            isGlassesActiveMediaOutput(audio, address) &&
                            runCatching { audio.setStreamVolume(AudioManager.STREAM_MUSIC, phoneTarget, 0) }
                                .onFailure { android.util.Log.w("VolumeControl", "Failed to adjust phone media stream", it) }
                                .isSuccess
                        report += if (adjustedPhone) {
                            activity.getString(R.string.heyc_volume_adjusted_phone, phoneTarget, phoneMax)
                        } else {
                            activity.getString(R.string.heyc_volume_ignored, reported.system, reported.systemMax)
                        }
                    }
                }
                if (callChosen != fresh.call) {
                    // Call writes go straight to the glasses (verified writable on SKY A1); no phone
                    // stream mirrors them outside an active call, so there is no fallback here.
                    report += if (reported.appliedCallLevel(callChosen)) {
                        activity.getString(R.string.heyc_volume_call_ok, reported.call, reported.callMax)
                    } else {
                        activity.getString(R.string.heyc_volume_call_ignored, reported.call, reported.callMax)
                    }
                }
                if (report.isNotEmpty()) {
                    Toast.makeText(activity, report.joinToString("\n"), Toast.LENGTH_LONG).show()
                }
                Unit
            }
        }
        job.invokeOnCompletion { opening.set(false) }
    }

    private fun connectedTo(address: String) =
        BleOperateManager.getInstance().isConnected &&
            DeviceManager.getInstance().deviceAddress.equals(address, ignoreCase = true) &&
            glasses.selectedProfile().deviceClass == DeviceClass.HEY_CYAN

    private fun stillConnected(address: String, permit: BackgroundGlassesCommandPermit): Boolean {
        if (GlassesSessionCoordinator.isBackgroundCommandActive(permit) && connectedTo(address)) return true
        toast(R.string.heyc_volume_disconnected)
        return false
    }

    private fun isGlassesActiveMediaOutput(audio: AudioManager, address: String): Boolean {
        val devices = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val attrs = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                .build()
            audio.getAudioDevicesForAttributes(attrs)
        } else {
            audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS).toList()
        }
        return isGlassesA2dpOutput(
            devices = devices.map { it.type to it.address },
            a2dpType = AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
            glassesAddress = address,
        )
    }

    private suspend fun <T : Any> withVolumeCommand(
        address: String,
        toastOnReadFailure: Boolean = true,
        command: suspend (BackgroundGlassesCommandPermit) -> T?,
    ): VolumeCommandResult<T> {
        if (!connectedTo(address)) {
            toast(R.string.heyc_volume_disconnected)
            return VolumeCommandResult.Disconnected
        }
        val permit = guard.acquireBackgroundGlassesCommand("volume control") ?: run {
            toast(R.string.heyc_volume_busy)
            return VolumeCommandResult.Busy
        }
        try {
            val result = command(permit)
            if (!stillConnected(address, permit)) return VolumeCommandResult.Disconnected
            return if (result != null) {
                VolumeCommandResult.Success(result)
            } else {
                VolumeCommandResult.ReadFailed
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            android.util.Log.w("VolumeControl", "Glasses volume command failed", e)
            if (!connectedTo(address)) {
                toast(R.string.heyc_volume_disconnected)
                return VolumeCommandResult.Disconnected
            }
            if (toastOnReadFailure) toast(R.string.heyc_volume_read_failed)
            return VolumeCommandResult.ReadFailed
        } finally {
            // 0x51 uses its own respMap slot (separate from 0x41 glassesControl); releasing here
            // ensures a firmware that ignores 0x51 cannot wedge camera, AI button or media sync.
            GlassesSessionCoordinator.releaseBackgroundCommand(permit)
        }
    }

    private suspend fun read(failureMessage: Int?): HeyCyanVolume? =
        withTimeoutOrNull(GlassesSessionGuard.ONE_SHOT_BLE_COMMAND_TIMEOUT_MS) {
            suspendCancellableCoroutine<HeyCyanVolume?> { continuation ->
                val awaitingResponse = AtomicBoolean(true)
                val callback = object : ILargeDataResponse<VolumeControlResponse> {
                    override fun parseData(cmdType: Int, response: VolumeControlResponse?) {
                        if (awaitingResponse.compareAndSet(true, false)) {
                            LargeDataHandler.getInstance().respMap.remove(
                                LargeDataHandler.ACTION_VOLUME_CONTROL.toInt(),
                                this,
                            )
                            if (continuation.isActive) {
                                continuation.resume(response?.volumeSnapshot()?.takeIf { it.valid() })
                            }
                        }
                    }
                }
                continuation.invokeOnCancellation {
                    awaitingResponse.set(false)
                    LargeDataHandler.getInstance().respMap.remove(
                        LargeDataHandler.ACTION_VOLUME_CONTROL.toInt(),
                        callback,
                    )
                }
                LargeDataHandler.getInstance().getVolumeControl(callback)
            }
        }.also { if (it == null && failureMessage != null) toast(failureMessage) }

    private suspend fun choose(address: String, volume: HeyCyanVolume): Pair<Int, Int>? =
        suspendCancellableCoroutine { continuation ->
            var handle: ExpressiveDialogs.Handle? = null
            handle = ExpressiveDialogs.show(activity, onDismiss = {
                if (activeDialog === handle) activeDialog = null
                if (continuation.isActive) continuation.resume(null)
            }) { close ->
                var selected by remember { mutableIntStateOf(volume.system) }
                var selectedCall by remember { mutableIntStateOf(volume.call) }
                ExpressiveAlert(
                    title = activity.getString(R.string.heyc_volume_title),
                    message = activity.getString(
                        R.string.heyc_volume_info,
                        volume.music, volume.musicMax,
                        volume.call, volume.callMax,
                        volume.system, volume.systemMax,
                        volume.mode,
                    ),
                    confirm = if ((volume.adjustable || volume.callAdjustable) &&
                        (selected != volume.system || selectedCall != volume.call)
                    ) {
                        ExpressiveDialogs.Action(activity.getString(R.string.heyc_volume_apply), dismissOnClick = false) {
                            if (continuation.isActive) continuation.resume(selected to selectedCall)
                            close()
                        }
                    } else null,
                    dismiss = ExpressiveDialogs.Action(activity.getString(R.string.heyc_volume_close)),
                    neutral = ExpressiveDialogs.Action(
                        activity.getString(R.string.heyc_volume_prompt_toggle),
                        dismissOnClick = false,
                    ) { togglePromptSound(address) },
                    cancelable = true,
                    close = close,
                    body = {
                        Column {
                            Text(activity.getString(R.string.heyc_volume_system, selected, volume.systemMax))
                            if (!volume.adjustable) {
                                Text(activity.getString(R.string.heyc_volume_fixed))
                            } else {
                                Slider(
                                    value = selected.toFloat(),
                                    onValueChange = { selected = it.roundToInt() },
                                    valueRange = volume.systemMin.toFloat()..volume.systemMax.toFloat(),
                                    steps = (volume.systemMax - volume.systemMin - 1).coerceAtLeast(0),
                                )
                            }
                            Text(activity.getString(R.string.heyc_volume_call, selectedCall, volume.callMax))
                            if (!volume.callAdjustable) {
                                Text(activity.getString(R.string.heyc_volume_call_fixed))
                            } else {
                                Slider(
                                    value = selectedCall.toFloat(),
                                    onValueChange = { selectedCall = it.roundToInt() },
                                    valueRange = volume.callMin.toFloat()..volume.callMax.toFloat(),
                                    steps = (volume.callMax - volume.callMin - 1).coerceAtLeast(0),
                                )
                            }
                        }
                    },
                )
            }
            if (handle == null) {
                continuation.resume(null)
            } else {
                activeDialog = handle
                continuation.invokeOnCancellation {
                    activity.runOnUiThread {
                        handle.dismiss()
                        if (activeDialog === handle) activeDialog = null
                    }
                }
            }
        }

    private fun togglePromptSound(address: String) {
        if (!connectedTo(address)) {
            toast(R.string.heyc_volume_disconnected)
            return
        }
        HeyCyanGateTrigger.syncBlockedBy()?.let { blocked ->
            HeyCyanGateTrigger.explain(activity, blocked)
            return
        }
        val prefs = MediaPrefs.HeyCyanPromptSound.store(activity)
        val promptSoundPref = MediaPrefs.HeyCyanPromptSound.on[address.lowercase()]
        val next = !prefs[promptSoundPref]
        runCatching { LargeDataHandler.getInstance().speakSoundSwitch(next) }
            .onFailure {
                android.util.Log.w("VolumeControl", "speakSoundSwitch failed", it)
                toast(R.string.heyc_volume_disconnected)
            }
            .onSuccess {
                prefs[promptSoundPref] = next
                toast(if (next) R.string.heyc_volume_prompt_on else R.string.heyc_volume_prompt_off)
            }
    }

    private fun promptOnlyDialog(address: String) {
        if (activeDialog?.isOpen == true) return
        var handle: ExpressiveDialogs.Handle? = null
        handle = ExpressiveDialogs.show(activity, onDismiss = {
            if (activeDialog === handle) activeDialog = null
        }) { close ->
            ExpressiveAlert(
                title = activity.getString(R.string.heyc_volume_title),
                message = activity.getString(R.string.heyc_volume_no_read),
                confirm = null,
                dismiss = ExpressiveDialogs.Action(activity.getString(R.string.heyc_volume_close)),
                neutral = ExpressiveDialogs.Action(
                    activity.getString(R.string.heyc_volume_prompt_toggle),
                    dismissOnClick = false,
                ) { togglePromptSound(address) },
                cancelable = true,
                close = close,
            )
        }
        if (handle != null) activeDialog = handle
    }

    private fun toast(id: Int) = Toast.makeText(activity, id, Toast.LENGTH_LONG).show()

    private companion object {
        const val WRITE_SETTLE_DELAY_MS = 250L
    }
}
