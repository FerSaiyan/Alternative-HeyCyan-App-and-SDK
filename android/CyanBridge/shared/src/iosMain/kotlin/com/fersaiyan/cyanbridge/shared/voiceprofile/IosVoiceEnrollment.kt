package com.fersaiyan.cyanbridge.shared.voiceprofile

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import com.fersaiyan.cyanbridge.ai.speaker.VoiceEnrollmentController
import com.fersaiyan.cyanbridge.shared.platform.IosChatPlatform
import com.fersaiyan.cyanbridge.shared.platform.PlatformLogger
import com.fersaiyan.cyanbridge.shared.platform.platformCurrentTimeMillis
import com.fersaiyan.cyanbridge.shared.platform.platformLanguageTag
import com.fersaiyan.cyanbridge.shared.ui.SystemBackHandler
import com.fersaiyan.cyanbridge.shared.ui.onboarding.VoiceEnrollmentScreen
import kotlinx.coroutines.launch
import platform.AVFAudio.AVAudioSession
import platform.AVFAudio.AVAudioSessionRecordPermissionDenied
import platform.AVFAudio.AVAudioSessionRecordPermissionGranted
import platform.Foundation.NSNotificationCenter
import platform.Foundation.NSOperationQueue
import platform.Foundation.NSURL
import platform.UIKit.UIApplication
import platform.UIKit.UIApplicationDidBecomeActiveNotification
import platform.UIKit.UIApplicationOpenSettingsURLString
import platform.UIKit.UIApplicationWillResignActiveNotification

/** The standalone enrollment screen (Settings ▸ Voice profile), shown over the app like Local models. */
object IosVoiceEnrollment {
    var isOpen by mutableStateOf(false)
        private set

    fun open() {
        isOpen = true
    }

    fun close() {
        isOpen = false
        IosVoiceProfile.changed()
    }
}

/**
 * "Teach CyanBridge your voice" on iOS: the shared VoiceEnrollmentScreen over the common [VoiceEnrollmentController]
 * (Android: VoiceEnrollmentDestination + VoiceEnrollmentViewModel). [stepIndex]/[stepCount] show the onboarding
 * header; null shows the standalone screen. Recording stops when the screen goes away or the app leaves the
 * foreground; an unfinished enrollment never replaces the stored profile.
 */
@Composable
internal fun IosVoiceEnrollmentScreen(stepIndex: Int?, stepCount: Int?, onBack: () -> Unit, onNext: () -> Unit) {
    val scope = rememberCoroutineScope()
    val controller = remember {
        VoiceEnrollmentController(
            scope = scope,
            engine = IosVoiceProfile.engine,
            recorder = IosVoiceEnrollmentRecorder(),
            languageTag = ::platformLanguageTag,
            now = ::platformCurrentTimeMillis,
            setAnswerOnlyMyVoice = IosVoiceProfile::setAnswerOnlyMyVoice,
            // The model is not personal data; fetching it now usually finishes before the last phrase.
            startModelDownload = { IosVoiceProfile.models.startDownload() },
            log = { PlatformLogger.i("VoiceEnrollment", it) },
        )
    }
    var micDenied by remember { mutableStateOf(false) }
    fun refreshMic() {
        val permission = AVAudioSession.sharedInstance().recordPermission
        controller.setMicGranted(permission == AVAudioSessionRecordPermissionGranted)
        micDenied = permission == AVAudioSessionRecordPermissionDenied
    }
    DisposableEffect(controller) {
        refreshMic()
        val center = NSNotificationCenter.defaultCenter
        val observers = listOf(
            // Never keep the microphone open behind another app or the lock screen.
            center.addObserverForName(UIApplicationWillResignActiveNotification, `object` = null, queue = NSOperationQueue.mainQueue) { _ ->
                controller.cancelRecording()
            },
            // Back from Settings (microphone switched on there, or the glasses connected).
            center.addObserverForName(UIApplicationDidBecomeActiveNotification, `object` = null, queue = NSOperationQueue.mainQueue) { _ ->
                refreshMic()
                controller.refreshMicrophone()
            },
        )
        onDispose {
            observers.forEach { center.removeObserver(it) }
            controller.dispose()
            IosVoiceProfile.changed()
        }
    }
    SystemBackHandler(onBack = onBack)
    val state by controller.state.collectAsState()
    val level by controller.level.collectAsState()
    VoiceEnrollmentScreen(
        state = state,
        level = level,
        stepIndex = stepIndex,
        stepCount = stepCount,
        onRequestMicrophone = {
            if (micDenied) {
                NSURL.URLWithString(UIApplicationOpenSettingsURLString)?.let {
                    UIApplication.sharedApplication.openURL(it, options = emptyMap<Any?, Any?>(), completionHandler = null)
                }
            } else {
                scope.launch {
                    IosChatPlatform.requestMicrophonePermission()
                    refreshMic()
                }
            }
        },
        onRecord = controller::recordCurrentPhrase,
        onCancelRecording = controller::cancelRecording,
        onSelectPhrase = controller::selectPhrase,
        onBack = onBack,
        onNext = onNext,
        onDismissGlassesNeeded = controller::dismissGlassesNeeded,
    )
}
