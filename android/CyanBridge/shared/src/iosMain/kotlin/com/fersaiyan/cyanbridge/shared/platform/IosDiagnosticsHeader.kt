package com.fersaiyan.cyanbridge.shared.platform

import com.fersaiyan.cyanbridge.shared.prefs.AppPrefs
import com.fersaiyan.cyanbridge.shared.prefs.AssistantPrefs
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.sizeOf
import kotlinx.cinterop.toKString
import kotlinx.cinterop.value
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import platform.AVFAudio.AVAudioSession
import platform.AVFAudio.AVAudioSessionPortDescription
import platform.AVFAudio.AVAudioSessionRecordPermissionDenied
import platform.AVFAudio.AVAudioSessionRecordPermissionGranted
import platform.AVFAudio.currentRoute
import platform.CoreLocation.CLLocationManager
import platform.CoreLocation.kCLAuthorizationStatusAuthorizedAlways
import platform.CoreLocation.kCLAuthorizationStatusAuthorizedWhenInUse
import platform.CoreLocation.kCLAuthorizationStatusNotDetermined
import platform.Foundation.NSBundle
import platform.Foundation.NSFileManager
import platform.Foundation.NSFileSystemFreeSize
import platform.Foundation.NSLocale
import platform.Foundation.NSProcessInfo
import platform.Foundation.currentLocale
import platform.Foundation.isLowPowerModeEnabled
import platform.Foundation.localeIdentifier
import platform.Foundation.thermalState
import platform.Photos.PHAccessLevelAddOnly
import platform.Photos.PHAuthorizationStatusAuthorized
import platform.Photos.PHAuthorizationStatusLimited
import platform.Photos.PHAuthorizationStatusNotDetermined
import platform.Photos.PHPhotoLibrary
import platform.Speech.SFSpeechRecognizer
import platform.Speech.SFSpeechRecognizerAuthorizationStatus
import platform.UIKit.UIApplication
import platform.UIKit.UIBackgroundRefreshStatus
import platform.UIKit.UIDevice
import platform.UserNotifications.UNAuthorizationStatusDenied
import platform.UserNotifications.UNAuthorizationStatusNotDetermined
import platform.UserNotifications.UNUserNotificationCenter
import platform.darwin.TASK_VM_INFO
import platform.darwin.mach_msg_type_number_tVar
import platform.darwin.mach_task_self_
import platform.darwin.task_info
import platform.darwin.task_vm_info_data_t
import platform.posix.uname
import platform.posix.utsname
import kotlin.coroutines.resume

/**
 * The context of an iPhone support report, in Android's sections (DiagnosticsCollector.header). As there, it leaves
 * out the vision-assistance answer and VoiceOver (they reveal a disability), account emails, tokens, and anything the
 * user said, wrote or photographed. Main thread.
 */
@OptIn(ExperimentalForeignApi::class, kotlin.experimental.ExperimentalNativeApi::class)
internal object IosDiagnosticsHeader {
    private const val MB = 1024L * 1024L

    /** [glasses]: the controller's view of the selected glasses ([IosAppController.glassesReport]). */
    suspend fun build(glasses: Map<String, String>): LinkedHashMap<String, Map<String, String>> = linkedMapOf(
        "app" to section { app() },
        "device" to section { device() },
        "glasses" to glasses,
        "ai" to section { ai() },
        "settings" to section { settings() },
        "pro" to section { pro() },
        "resources" to section { resources() },
        "permissions" to section { permissions() },
    )

    /** Runs [fill], recording a failure instead of losing the whole section. */
    private inline fun section(fill: LinkedHashMap<String, String>.() -> Unit): Map<String, String> {
        val values = LinkedHashMap<String, String>()
        try {
            values.fill()
        } catch (failure: Throwable) {
            values["error"] = failure.message ?: failure::class.simpleName.orEmpty()
        }
        return values
    }

    fun bundleValue(key: String): String = NSBundle.mainBundle.objectForInfoDictionaryKey(key) as? String ?: "unknown"

    private fun LinkedHashMap<String, String>.app() {
        put("platform", "iOS")
        put("version", bundleValue("CFBundleShortVersionString"))
        put("build", bundleValue("CFBundleVersion"))
        put("distribution", IosProductAnalytics.distribution())
        put("state", IosBackgroundExecution.stateName)
        put("language", IosAppLanguage.selectedId)
        put("locale", NSLocale.currentLocale.localeIdentifier)
    }

    private fun LinkedHashMap<String, String>.device() {
        val device = UIDevice.currentDevice
        put("model", machine())
        put("system", "${device.systemName} ${device.systemVersion}")
    }

    /** "iPhone14,5"; UIDevice.model only says "iPhone". */
    private fun machine(): String = memScoped {
        val names = alloc<utsname>()
        if (uname(names.ptr) != 0) UIDevice.currentDevice.model else names.machine.toKString()
    }

    private fun LinkedHashMap<String, String>.ai() {
        put("provider", AppPrefs.SharedSettings.providerType.get())
        put("local_model_loaded", IosLocalModels.hasLoadedModel.toString())
        put("local_model_ready", IosLocalModels.isActive.toString())
        put("wake_word_action", AssistantPrefs.WakeWord.route.get().name)
    }

    private fun LinkedHashMap<String, String>.settings() {
        put("analytics_sharing", IosProductAnalytics.sharingEnabled.toString())
        put("keep_ai_ready", IosModelResidency.settingOn().toString())
        put("plugins", if (IOS_PLUGINS_COMING_SOON) "off" else "on")
    }

    private fun LinkedHashMap<String, String>.pro() {
        val status = IosProAccountPlatform.localStatus()
        put("plan", status.plan)
        put("active", IosProAccountPlatform.isSignedInAndActive.toString())
        put("account_linked", IosProAccountCredentials.apiToken.isNotBlank().toString())
    }

    private fun LinkedHashMap<String, String>.resources() {
        val attributes = NSFileManager.defaultManager.attributesOfFileSystemForPath(PlatformFilePaths.dataDirectory(), error = null)
        (attributes?.get(NSFileSystemFreeSize) as? Number)?.let { put("storage_free_mb", (it.toLong() / MB).toString()) }
        val process = NSProcessInfo.processInfo
        put("ram_total_mb", (process.physicalMemory.toLong() / MB).toString())
        memory()?.let { (used, left) ->
            put("app_memory_used_mb", (used / MB).toString())
            put("app_memory_left_mb", (left / MB).toString())
        }
        put("low_power_mode", process.isLowPowerModeEnabled().toString())
        put("thermal_status", process.thermalState.toString())
        val device = UIDevice.currentDevice
        device.batteryMonitoringEnabled = true
        if (device.batteryLevel >= 0f) put("battery_pct", (device.batteryLevel * 100).toInt().toString())
        val route = AVAudioSession.sharedInstance().currentRoute
        fun ports(list: List<*>) = list.filterIsInstance<AVAudioSessionPortDescription>().joinToString { it.portType.toString() }
        put("audio_route", "in: ${ports(route.inputs)}; out: ${ports(route.outputs)}")
    }

    /** What the app uses, and what it may still take before iOS ends it. */
    private fun memory(): Pair<Long, Long>? = memScoped {
        val info = alloc<task_vm_info_data_t>()
        val count = alloc<mach_msg_type_number_tVar>()
        count.value = (sizeOf<task_vm_info_data_t>() / 4).toUInt()
        val result = task_info(mach_task_self_, TASK_VM_INFO.toUInt(), info.ptr.reinterpret(), count.ptr)
        if (result != 0) null else info.phys_footprint.toLong() to info.limit_bytes_remaining.toLong()
    }

    private suspend fun LinkedHashMap<String, String>.permissions() {
        put("bluetooth", IosOnboardingPermissions.bluetooth().name.lowercase())
        put(
            "mic",
            when (AVAudioSession.sharedInstance().recordPermission) {
                AVAudioSessionRecordPermissionGranted -> "allowed"
                AVAudioSessionRecordPermissionDenied -> "denied"
                else -> "not_asked"
            },
        )
        put(
            "speech",
            when (SFSpeechRecognizer.authorizationStatus()) {
                SFSpeechRecognizerAuthorizationStatus.SFSpeechRecognizerAuthorizationStatusAuthorized -> "allowed"
                SFSpeechRecognizerAuthorizationStatus.SFSpeechRecognizerAuthorizationStatusNotDetermined -> "not_asked"
                else -> "denied"
            },
        )
        put(
            "location",
            when (CLLocationManager.authorizationStatus()) {
                kCLAuthorizationStatusAuthorizedAlways, kCLAuthorizationStatusAuthorizedWhenInUse -> "allowed"
                kCLAuthorizationStatusNotDetermined -> "not_asked"
                else -> "denied"
            },
        )
        put(
            "photos_add",
            when (PHPhotoLibrary.authorizationStatusForAccessLevel(PHAccessLevelAddOnly)) {
                PHAuthorizationStatusAuthorized, PHAuthorizationStatusLimited -> "allowed"
                PHAuthorizationStatusNotDetermined -> "not_asked"
                else -> "denied"
            },
        )
        put("notifications", notifications())
        put(
            "background_refresh",
            when (UIApplication.sharedApplication.backgroundRefreshStatus) {
                UIBackgroundRefreshStatus.UIBackgroundRefreshStatusAvailable -> "allowed"
                else -> "off"
            },
        )
        // iOS has no way to read the local network permission.
    }

    private suspend fun notifications(): String = withTimeoutOrNull(2_000L) {
        suspendCancellableCoroutine { continuation ->
            UNUserNotificationCenter.currentNotificationCenter().getNotificationSettingsWithCompletionHandler { settings ->
                val state = when (settings?.authorizationStatus) {
                    UNAuthorizationStatusDenied -> "denied"
                    UNAuthorizationStatusNotDetermined, null -> "not_asked"
                    else -> "allowed"
                }
                if (continuation.isActive) continuation.resume(state)
            }
        }
    } ?: "unknown"
}
