package com.fersaiyan.cyanbridge.metasim

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.fersaiyan.cyanbridge.devices.metarayban.MetaRaybanManager
import com.meta.wearable.dat.core.types.Permission
import com.meta.wearable.dat.core.types.PermissionStatus
import com.meta.wearable.dat.mockdevice.MockDeviceKit
import com.meta.wearable.dat.mockdevice.api.GlassesModel
import com.meta.wearable.dat.mockdevice.api.MockDeviceKitConfig
import com.meta.wearable.dat.mockdevice.api.MockGlasses
import kotlinx.coroutines.launch

/**
 * Debug builds only: drives Meta's MockDeviceKit (simulated Meta glasses and Meta AI registration) over adb, so the
 * real Meta setup screen can be walked through on an emulator. Everything below the SDK is Meta's simulator; the
 * Meta AI app and the phone's Bluetooth bonds are stand-ins ([MetaRaybanManager.SimulatedEnvironment]).
 *
 * adb shell am broadcast -n com.fersaiyan.cyanbridge/.metasim.MetaDatSimReceiver --es cmd <cmd> [extras]
 *  enable       --ez registered false --es devMode true|false --ez regResult true --ez metaAi true --ez permissions false
 *  reg_result   --ez value true|false      (the next Register succeeds or Meta AI refuses: FAILED_TO_REGISTER)
 *  registered_path --es devMode true|false (Meta AI's answer on which path it registered: MockDeviceKit cannot
 *               return it after Register (DAT resets devMode, the mock never answers), so the kit is restarted
 *               registered with isDevMode and the glasses re-paired ready)
 *  meta_ai      --ez value true|false      (Meta AI installed on the simulated phone)
 *  pair         --es model RAYBAN_META --ez ready true   (ready = powered on, unfolded, worn)
 *  power_on | power_off | fold | unfold | don | doff | unpair_all
 *  fw_update    --ez value true|false      (glasses report firmware below the SDK minimum; set before power_on)
 *  app_update   --ez value true|false      (glasses DAT app out of date; from the next session start)
 *  camera       --es status granted|denied --es request granted|denied
 *  stall        (the registration stall watchdog fires)
 *  start_session (what the AI image question does after its model check: open the Meta camera session)
 *  photo        (one photo through the DAT camera: session, camera stream, capture; result in the log)
 *  disable
 * Each command logs "MetaDatSim: <cmd> -> <result>" (tag MetaDatSim).
 */
class MetaDatSimReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val app = context.applicationContext
        val cmd = intent.getStringExtra("cmd").orEmpty()
        val pending = goAsync()
        Handler(Looper.getMainLooper()).post {
            val result = runCatching { run(app, cmd, intent) }.getOrElse { "ERROR ${it.javaClass.simpleName}: ${it.message}" }
            Log.i(TAG, "MetaDatSim: $cmd -> $result")
            pending.resultData = result
            pending.finish()
        }
    }

    private fun run(context: Context, cmd: String, intent: Intent): String {
        val kit = MockDeviceKit.getInstance(context)
        val manager = MetaRaybanManager.getInstance(context)
        fun first(): MockGlasses = glasses.firstOrNull() ?: error("no simulated glasses paired")
        fun bool(name: String, default: Boolean) = intent.getBooleanExtra(name, default)
        fun environment(metaAi: Boolean = metaAiInstalled) {
            metaAiInstalled = metaAi
            manager.setSimulatedEnvironment(MetaRaybanManager.SimulatedEnvironment(metaAiInstalled, glasses.size))
        }
        return when (cmd) {
            "enable" -> {
                if (kit.isEnabled) kit.disable()
                glasses.clear()
                val devMode = intent.getStringExtra("devMode")?.toBooleanStrictOrNull()
                kit.enable(MockDeviceKitConfig(bool("registered", false), bool("permissions", false), devMode))
                kit.setRegistrationResult(bool("regResult", true))
                environment(bool("metaAi", true))
                manager.initialize()
                manager.refreshRegistrationState()
                "enabled devMode=$devMode registration=${manager.registrationState.value}"
            }
            "registered_path" -> {
                val devMode = intent.getStringExtra("devMode")?.toBooleanStrictOrNull() ?: true
                val models = glasses.size.coerceAtLeast(1)
                if (kit.isEnabled) kit.disable()
                glasses.clear()
                kit.enable(MockDeviceKitConfig(true, bool("permissions", false), devMode))
                repeat(models) {
                    val paired = kit.pairGlasses(GlassesModel.RAYBAN_META).fold(onSuccess = { it }, onFailure = { error, _ -> error(error.description) })
                    paired.powerOn(); paired.unfold(); paired.don()
                    glasses += paired
                }
                environment()
                // DAT reports REGISTERED before its dev-mode value settles: refresh once it has.
                Handler(Looper.getMainLooper()).postDelayed({ manager.refreshRegistrationState() }, 1_500)
                "registered with isDevMode=$devMode"
            }
            "reg_result" -> bool("value", true).also(kit::setRegistrationResult).let { "next registration succeeds=$it" }
            "meta_ai" -> { environment(bool("value", true)); "metaAiInstalled=$metaAiInstalled" }
            "pair" -> {
                val model = GlassesModel.valueOf(intent.getStringExtra("model") ?: "RAYBAN_META")
                val paired = kit.pairGlasses(model).fold(onSuccess = { it }, onFailure = { error, _ -> error(error.description) })
                glasses += paired
                if (bool("ready", true)) { paired.powerOn(); paired.unfold(); paired.don() }
                environment()
                "paired ${model.displayName} id=${paired.deviceIdentifier}"
            }
            "power_on" -> { first().powerOn(); "powered on" }
            "power_off" -> { first().powerOff(); "powered off" }
            "fold" -> { first().fold(); "folded" }
            "unfold" -> { first().unfold(); "unfolded" }
            "don" -> { first().don(); "worn" }
            "doff" -> { first().doff(); "taken off" }
            "unpair_all" -> { glasses.forEach(kit::unpairDevice); glasses.clear(); environment(); "unpaired" }
            "fw_update" -> bool("value", true).also { first().services.setFirmwareUpdateRequirementEnabled(it) }.let { "firmware update required=$it" }
            "app_update" -> bool("value", true).also { first().services.setDATAppUpdateRequirementEnabled(it) }.let { "glasses app update required=$it" }
            "camera" -> {
                fun status(name: String) = intent.getStringExtra(name)?.let { if (it == "granted") PermissionStatus.Granted else PermissionStatus.Denied }
                status("status")?.let { kit.permissions.set(Permission.CAMERA, it) }
                status("request")?.let { kit.permissions.setRequestResult(Permission.CAMERA, it) }
                "camera status=${intent.getStringExtra("status")} request=${intent.getStringExtra("request")}"
            }
            "start_session" -> {
                manager.startSession(
                    onSuccess = { Log.i(TAG, "MetaDatSim: session STARTED"); manager.stopSession() },
                    onError = { Log.i(TAG, "MetaDatSim: session failed: $it") },
                )
                "session requested"
            }
            "photo" -> {
                val image = java.io.File(context.cacheDir, "metasim-capture.jpg")
                val bitmap = android.graphics.Bitmap.createBitmap(640, 480, android.graphics.Bitmap.Config.ARGB_8888)
                android.graphics.Canvas(bitmap).apply {
                    drawColor(android.graphics.Color.rgb(34, 184, 201))
                    drawText("Simulated Meta glasses photo", 40f, 240f, android.graphics.Paint().apply { textSize = 36f; color = android.graphics.Color.WHITE })
                }
                image.outputStream().use { bitmap.compress(android.graphics.Bitmap.CompressFormat.JPEG, 90, it) }
                bitmap.recycle()
                // The mock stream needs a feed: the phone's back camera (the emulator's virtual scene).
                first().services.camera.setCameraFeed(com.meta.wearable.dat.mockdevice.api.camera.CameraFacing.BACK)
                first().services.camera.setCapturedImage(android.net.Uri.fromFile(image))
                kotlinx.coroutines.MainScope().launch {
                    val result = runCatching { manager.capturePhotoOnce() }
                    Log.i(TAG, "MetaDatSim: photo " + result.fold({ "captured ${it.mimeType} ${it.bytes.size} bytes -> ${it.uri}" }, { "failed: ${it.message}" }))
                }
                "photo requested"
            }
            "stall" -> { manager.simulateRegistrationStallForDebug(); "registration stall reported" }
            "disable" -> { kit.disable(); glasses.clear(); manager.setSimulatedEnvironment(null); "disabled" }
            else -> error("unknown cmd '$cmd'")
        }
    }

    private companion object {
        const val TAG = "MetaDatSim"
        val glasses = mutableListOf<MockGlasses>()
        var metaAiInstalled = true
    }
}
