package com.fersaiyan.cyanbridge.shared.platform

import kotlinx.cinterop.BetaInteropApi
import kotlinx.cinterop.CValue
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.ObjCObjectVar
import kotlinx.cinterop.ObjCSignatureOverride
import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.useContents
import kotlinx.cinterop.value
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import platform.AVFAudio.AVAudioRecorder
import platform.AVFAudio.AVAudioSession
import platform.AVFAudio.AVAudioSessionCategoryOptionAllowBluetooth
import platform.AVFAudio.AVAudioSessionCategoryOptionDefaultToSpeaker
import platform.AVFAudio.AVAudioSessionCategoryOptionDuckOthers
import platform.AVFAudio.AVAudioSessionCategoryOptionInterruptSpokenAudioAndMixWithOthers
import platform.AVFAudio.AVAudioSessionCategoryPlayAndRecord
import platform.AVFAudio.AVAudioSessionInterruptionNotification
import platform.AVFAudio.AVAudioSessionInterruptionTypeBegan
import platform.AVFAudio.AVAudioSessionInterruptionTypeKey
import platform.AVFAudio.AVAudioSessionSetActiveOptionNotifyOthersOnDeactivation
import platform.AVFAudio.AVAudioSessionCategoryAmbient
import platform.AVFAudio.AVAudioSessionCategoryPlayback
import platform.AVFAudio.AVAudioSessionPortBluetoothHFP
import platform.AVFAudio.AVAudioSessionPortBuiltInMic
import platform.AVFAudio.AVAudioSessionPortBuiltInReceiver
import platform.AVFAudio.AVAudioSessionPortBuiltInSpeaker
import platform.AVFAudio.AVAudioSessionRouteChangeNotification
import platform.AVFAudio.AVAudioSessionRouteChangeReasonKey
import platform.AVFAudio.currentRoute
import platform.AVFAudio.AVAudioSessionPortDescription
import platform.AVFAudio.AVFormatIDKey
import platform.AVFAudio.AVNumberOfChannelsKey
import platform.AVFAudio.AVSampleRateKey
import platform.AVFAudio.AVSpeechBoundary
import platform.AVFAudio.AVSpeechSynthesisVoice
import platform.AVFAudio.AVSpeechSynthesizerDelegateProtocol
import platform.AVFAudio.AVSpeechSynthesizer
import platform.AVFAudio.AVSpeechUtterance
import platform.AVFAudio.availableInputs
import platform.AVFAudio.otherAudioPlaying
import platform.AVFAudio.setActive
import platform.CoreAudioTypes.kAudioFormatMPEG4AAC
import platform.CoreGraphics.CGSizeMake
import platform.Foundation.NSData
import platform.Foundation.NSError
import platform.Foundation.NSNotificationCenter
import platform.Foundation.NSNumber
import platform.Foundation.NSOperationQueue
import platform.Foundation.NSRange
import platform.Foundation.NSTemporaryDirectory
import platform.Foundation.NSURL
import platform.Foundation.dataWithContentsOfURL
import platform.PhotosUI.PHPickerConfiguration
import platform.PhotosUI.PHPickerFilter
import platform.PhotosUI.PHPickerResult
import platform.PhotosUI.PHPickerViewController
import platform.PhotosUI.PHPickerViewControllerDelegateProtocol
import platform.UIKit.UIActivityViewController
import platform.UIKit.UIImage
import platform.UIKit.UIImageJPEGRepresentation
import platform.UIKit.UIPasteboard
import platform.UIKit.popoverPresentationController
import platform.darwin.NSObject
import platform.darwin.dispatch_async
import platform.darwin.dispatch_get_main_queue
import kotlin.coroutines.resume

/** Photos picker, microphone capture, speech output and text sharing for the iOS host. */
@OptIn(ExperimentalForeignApi::class)
object IosChatPlatform {
    private const val MAX_IMAGE_SIDE = 1600.0
    private const val TAG = "IosChatPlatform"
    /** Peak level below this is treated as silence (speech near a mic peaks around -20 dB). */
    private const val SILENCE_DB = -42f
    private var pickerDelegate: ImagePickerDelegate? = null
    private var recorder: AVAudioRecorder? = null
    private var recordingUrl: NSURL? = null
    private val synthesizer = AVSpeechSynthesizer()
    private val speechDelegate = SpeechDelegate()

    /**
     * Audio session rules this object follows (iOS SDK, CoreAudioTypes AudioSessionTypes.h):
     * - '!int' (560557684) cannotInterruptOthers: a non-mixable session cannot go active while the
     *   app is in the background (unless it is the Now Playing app, which CyanBridge is not).
     *   In the background spoken cues and answers therefore use Playback with duckOthers +
     *   interruptSpokenAudioAndMixWithOthers (mixable), which iOS lets an `audio` app start there.
     * - '!rec' (561145187) cannotStartRecording: a mixable recording cannot start from the
     *   background, and a non-mixable one hits '!int'. Apple: "In general, it is not possible to
     *   start a recording from the background." The voice question is attempted, logged and, when
     *   refused, replaced by a spoken hint ([openAppHint]).
     * - '!pla' (561015905) cannotStartPlaying: no `audio` background mode or a category that cannot
     *   play in the background (Ambient/SoloAmbient). Speech never plays in Ambient here.
     * Every setActive is logged (tag [SESSION_TAG]) with the app state and the error's code name.
     */
    private const val SESSION_TAG = "IosAudioSession"
    private const val SPEECH_WATCHDOG_POLL_MS = 1_000L
    /** No utterance event or spoken word for this long while the synthesizer is not speaking. */
    private const val SPEECH_STALL_MS = 15_000L
    /** Same, even while it claims to be speaking (one chunk is at most ~180 characters, about 15 s). */
    private const val SPEECH_HARD_STALL_MS = 60_000L
    private val BACKGROUND_SPEECH_OPTIONS =
        AVAudioSessionCategoryOptionDuckOthers or AVAudioSessionCategoryOptionInterruptSpokenAudioAndMixWithOthers

    /** True while the session activated here is active (setActive(true) succeeded; not released or interrupted since). */
    private var sessionActive = false

    /** Whether the glasses are connected over BLE (set by the app controller): gates [keepSpeechOnGlasses]. */
    var glassesConnected: () -> Boolean = { false }

    /** The current answer plays over the glasses' call route (HFP) because no media route (A2DP) reached them. */
    private var speechOverHfp = false
    private var routeObserverInstalled = false
    private var interruptionObserverInstalled = false

    /** Whether the last [configureRecordingSession] (or speech route) left the audio session active. */
    internal val isSessionActive: Boolean get() = sessionActive

    /** Code name of the last failed activation ("!int", "!rec"…), null after a successful one. */
    internal var lastActivationError: String? = null
        private set

    fun installSharedChatHooks() {
        IosBackgroundExecution.installStateLogging()
        SharedChatHooks.pickImage = ::pickImage
        SharedChatHooks.startAudioRecording = ::startRecording
        SharedChatHooks.stopAudioRecording = ::stopRecording
        SharedChatHooks.audioMimeType = "audio/mp4"
        SharedChatHooks.copyText = { text -> UIPasteboard.generalPasteboard.string = text }
        SharedChatHooks.shareText = ::shareText
        SharedChatHooks.cloudTitle = { prompt ->
            if (IosProRouting.isActive) IosProRelay.title(prompt) else Result.failure(IllegalStateException("Cloud titles need Pro"))
        }
    }

    suspend fun pickImage(): ByteArray? = suspendCancellableCoroutine { continuation ->
        val presenter = IosMediaPlatform.topViewController()
        if (presenter == null) {
            continuation.resume(null)
            return@suspendCancellableCoroutine
        }
        val configuration = PHPickerConfiguration()
        configuration.filter = PHPickerFilter.imagesFilter
        configuration.selectionLimit = 1
        val picker = PHPickerViewController(configuration = configuration)
        val delegate = ImagePickerDelegate { bytes ->
            pickerDelegate = null
            if (continuation.isActive) continuation.resume(bytes)
        }
        pickerDelegate = delegate // PHPickerViewController holds its delegate weakly.
        picker.delegate = delegate
        presenter.presentViewController(picker, animated = true, completion = null)
    }

    /** Records AAC audio, preferring the glasses' Bluetooth (HFP) microphone when connected. */
    suspend fun startRecording(): Boolean {
        if (!requestMicrophonePermission()) return false
        configureRecordingSession()
        val url = NSURL.fileURLWithPath(NSTemporaryDirectory() + "cyanbridge-voice.m4a")
        val audioRecorder = AVAudioRecorder(uRL = url, settings = aacRecordingSettings(), error = null)
        if (!audioRecorder.record()) return false
        recorder = audioRecorder
        recordingUrl = url
        return true
    }

    internal suspend fun requestMicrophonePermission(): Boolean = suspendCancellableCoroutine { continuation ->
        AVAudioSession.sharedInstance().requestRecordPermission { allowed ->
            if (continuation.isActive) continuation.resume(allowed)
        }
    }

    /**
     * Play-and-record session that prefers the glasses' HFP mic; returns a source label. In the
     * background iOS refuses it ('!int', see above): [isSessionActive] is then false and the
     * failure is logged with the app state.
     */
    internal fun configureRecordingSession(): String {
        val session = AVAudioSession.sharedInstance()
        setCategoryLogged(
            session,
            AVAudioSessionCategoryPlayAndRecord,
            AVAudioSessionCategoryOptionAllowBluetooth or AVAudioSessionCategoryOptionDefaultToSpeaker,
            "record",
        )
        speechOverHfp = false
        activateLogged(session, "record")
        logPorts("after activation")
        chosenGlassesInput = null
        val choice = GlassesHfpInput.choose(availableInputPorts(), routePorts(inputs = true), routePorts(inputs = false))
        return if (choice != null) {
            preferInput(choice, "question")
            GLASSES_MICROPHONE_LABEL
        } else {
            "iPhone microphone"
        }
    }

    private const val GLASSES_MICROPHONE_LABEL = "Glasses microphone (Bluetooth)"

    /** True for the [configureRecordingSession] label of the glasses' Bluetooth microphone. */
    internal fun isGlassesMicrophoneLabel(label: String?): Boolean = label == GLASSES_MICROPHONE_LABEL

    /** UID of the HFP input chosen for the current question ([configureRecordingSession], [switchGlassesInput]). */
    private var chosenGlassesInput: String? = null

    /** Another HFP input than the chosen one is listed (the glasses appear twice). */
    internal fun hasOtherGlassesInput(): Boolean =
        GlassesHfpInput.choose(availableInputPorts(), emptyList(), emptyList(), excluding = setOfNotNull(chosenGlassesInput)) != null

    /**
     * The chosen HFP input delivered digital silence: prefer another one (once per question; the caller retries).
     * False when there is no other HFP input.
     */
    internal fun switchGlassesInput(reason: String): Boolean {
        val from = chosenGlassesInput
        val choice = GlassesHfpInput.choose(availableInputPorts(), emptyList(), routePorts(inputs = false), excluding = setOfNotNull(from))
        if (choice == null) {
            PlatformLogger.w(SESSION_TAG, "Glasses microphone: $reason, and no other HFP input to switch to")
            return false
        }
        PlatformLogger.w(SESSION_TAG, "Glasses microphone: $reason; switching from uid=$from to ${choice.port} (${choice.reason})")
        preferInput(choice, "switch")
        return true
    }

    private fun preferInput(choice: GlassesHfpInput.Choice, purpose: String) {
        val session = AVAudioSession.sharedInstance()
        val port = session.availableInputs?.filterIsInstance<AVAudioSessionPortDescription>()?.firstOrNull { it.UID == choice.port.uid }
        val ok = port != null && session.setPreferredInput(port, error = null)
        chosenGlassesInput = choice.port.uid
        PlatformLogger.i(SESSION_TAG, "Glasses microphone ($purpose): ${choice.port} — ${choice.reason}; setPreferredInput ok=$ok")
        logPorts("after setPreferredInput ($purpose)")
    }

    private fun AVAudioSessionPortDescription.toPort() =
        AudioPort(uid = UID, name = portName, type = portType.orEmpty(), dataSource = selectedDataSource?.dataSourceName)

    private fun availableInputPorts(): List<AudioPort> =
        AVAudioSession.sharedInstance().availableInputs?.filterIsInstance<AVAudioSessionPortDescription>()?.map { it.toPort() }.orEmpty()

    private fun routePorts(inputs: Boolean): List<AudioPort> {
        val route = AVAudioSession.sharedInstance().currentRoute
        return (if (inputs) route.inputs else route.outputs).filterIsInstance<AVAudioSessionPortDescription>().map { it.toPort() }
    }

    /** Every available input and the route's inputs and outputs (once per question, twice with a switch). */
    private fun logPorts(moment: String) {
        PlatformLogger.i(
            SESSION_TAG,
            "Audio ports $moment: available=${availableInputPorts()} route in=${routePorts(inputs = true)} out=${routePorts(inputs = false)}",
        )
    }

    /** 16 kHz mono AAC keeps speech small enough for relay transcription. */
    internal fun aacRecordingSettings(): Map<Any?, Any?> = mapOf(
        AVFormatIDKey to kAudioFormatMPEG4AAC.toInt(),
        AVSampleRateKey to 16_000.0,
        AVNumberOfChannelsKey to 1,
    )

    suspend fun stopRecording(): ByteArray? {
        val audioRecorder = recorder ?: return null
        audioRecorder.stop()
        recorder = null
        delay(150L) // let AVAudioRecorder finalize the file
        val url = recordingUrl ?: return null
        return NSData.dataWithContentsOfURL(url)?.toKotlinBytes()
    }

    /** Records for a fixed window; used by the glasses voice-question flow. */
    suspend fun recordFor(millis: Long): ByteArray? = recordVoiceQuestion(millis, onRetryWithPhoneMic = {})?.audio

    class VoiceRecording(val audio: ByteArray, val source: String, val peakDb: Float)

    /**
     * Records a voice question from the glasses' Bluetooth (HFP) mic, waiting for the route to
     * come up first. If that mic only captured silence, [onRetryWithPhoneMic] runs and the
     * question is recorded again with the iPhone microphone.
     */
    suspend fun recordVoiceQuestion(millis: Long, onRetryWithPhoneMic: () -> Unit): VoiceRecording? {
        if (!requestMicrophonePermission()) return null
        val wantsGlassesMic = configureRecordingSession() != "iPhone microphone"
        if (wantsGlassesMic) awaitBluetoothInput()
        // Spoken cue through the glasses (Android: ImageQuestionDefaults.questionCueForLanguage).
        speak(questionCue())
        val first = recordMetered(millis) ?: return null
        PlatformLogger.i(TAG, "Voice question: ${first.source}, peak ${first.peakDb.toInt()} dB, ${first.audio.size} bytes")
        if (first.peakDb > SILENCE_DB || !wantsGlassesMic) return first
        onRetryWithPhoneMic()
        val session = AVAudioSession.sharedInstance()
        session.availableInputs?.filterIsInstance<AVAudioSessionPortDescription>()
            ?.firstOrNull { it.portType == AVAudioSessionPortBuiltInMic }
            ?.let { session.setPreferredInput(it, error = null) }
        speak(questionCue())
        val second = recordMetered(millis) ?: return first
        PlatformLogger.i(TAG, "Voice question retry: ${second.source}, peak ${second.peakDb.toInt()} dB")
        return second
    }

    /** Same short prompts as Android's questionCueForLanguage, in the app language. */
    fun questionCue(): String = when (preferredLanguageCode()) {
        "pt" -> "Pergunte."
        "es" -> "Pregunta."
        "de" -> "Frag."
        "fr" -> "Demandez."
        "it" -> "Chiedi."
        "zh" -> "请提问。"
        "ko" -> "질문하세요."
        "ru" -> "Спросите."
        else -> "Ask."
    }

    /** Spoken while an answer is being prepared. */
    fun waitCue(): String = when (preferredLanguageCode()) {
        "pt" -> "Um momento."
        "es" -> "Un momento."
        "de" -> "Einen Moment."
        "fr" -> "Un instant."
        "it" -> "Un momento."
        "zh" -> "请稍等。"
        "ko" -> "잠시만요."
        "ru" -> "Минутку."
        else -> "One moment."
    }

    /** Spoken instead of listening when iOS does not let the app start the microphone (app in the background). */
    fun openAppHint(): String = when (preferredLanguageCode()) {
        "pt" -> "Abra o CyanBridge no iPhone para perguntar."
        "es" -> "Abre CyanBridge en el iPhone para preguntar."
        "de" -> "Öffne CyanBridge auf dem iPhone, um zu fragen."
        "fr" -> "Ouvrez CyanBridge sur l'iPhone pour poser une question."
        "it" -> "Apri CyanBridge sull'iPhone per fare una domanda."
        "zh" -> "请在 iPhone 上打开 CyanBridge 再提问。"
        "ko" -> "질문하려면 iPhone에서 CyanBridge를 여세요."
        "ru" -> "Откройте CyanBridge на iPhone, чтобы задать вопрос."
        else -> "Open CyanBridge on the iPhone to ask."
    }

    /** Says [openAppHint] over the (mixable) speech route, which iOS allows in the background. */
    suspend fun speakOpenAppHint() {
        useSpeechPlaybackRoute()
        speak(openAppHint())
    }

    /** The app language's code ("pt"), as Android's cues use ImageQuestionPreferences.appLanguageTag. */
    private fun preferredLanguageCode(): String =
        com.fersaiyan.cyanbridge.shared.speech.speechLanguage(platformLanguageTag()).ifEmpty { "en" }

    /**
     * HFP takes a moment to switch the route after setPreferredInput: waits up to 2.5 s for the chosen input (any HFP
     * input when none was chosen). False when it did not become the route's input.
     */
    internal suspend fun awaitBluetoothInput(): Boolean {
        val wanted = chosenGlassesInput
        repeat(25) {
            val inputs = routePorts(inputs = true)
            if (inputs.any { it.type == GlassesHfpInput.HFP && (wanted == null || it.uid == wanted) }) return true
            delay(100L)
        }
        PlatformLogger.w(TAG, "Glasses microphone route did not become active (wanted uid=$wanted, route in=${routePorts(inputs = true)})")
        return false
    }

    /** The first output of the current route (the glasses' A2DP, HFP or the iPhone speaker), for logs. */
    internal fun currentOutputName(): String? =
        AVAudioSession.sharedInstance().currentRoute.outputs
            .filterIsInstance<AVAudioSessionPortDescription>()
            .firstOrNull()
            ?.let { "${it.portName} (${it.portType})" }

    internal fun currentInputName(onlyBluetooth: Boolean = false): String? =
        AVAudioSession.sharedInstance().currentRoute.inputs
            .filterIsInstance<AVAudioSessionPortDescription>()
            .firstOrNull { !onlyBluetooth || it.portType == AVAudioSessionPortBluetoothHFP }
            ?.portName

    private suspend fun recordMetered(millis: Long): VoiceRecording? {
        val url = NSURL.fileURLWithPath(NSTemporaryDirectory() + "cyanbridge-voice.m4a")
        val audioRecorder = AVAudioRecorder(uRL = url, settings = aacRecordingSettings(), error = null)
        audioRecorder.meteringEnabled = true
        if (!audioRecorder.record()) return null
        val source = currentInputName() ?: "unknown input"
        var peak = -160f
        var elapsed = 0L
        while (elapsed < millis) {
            delay(100L)
            elapsed += 100L
            audioRecorder.updateMeters()
            peak = maxOf(peak, audioRecorder.peakPowerForChannel(0u))
        }
        audioRecorder.stop()
        delay(150L) // let AVAudioRecorder finalize the file
        val audio = NSData.dataWithContentsOfURL(url)?.toKotlinBytes() ?: return null
        return VoiceRecording(audio, source, peak)
    }

    /** Speaks through the current route (the glasses when connected) and waits until done. */
    suspend fun speak(text: String) {
        enqueueSpeech(text)
        awaitSpeechDone()
    }

    /** Queues one utterance; AVSpeechSynthesizer plays queued utterances back to back. */
    fun enqueueSpeech(text: String) {
        if (text.isBlank()) return
        // Reconfiguring the session between streamed chunks renegotiated the Bluetooth link
        // (a click on the glasses that ate the next words): keep whichever speech route is set
        // (the HFP call route for "Pergunte.", plain playback for answers) and only set one up
        // when the session is idle (or was not activated, e.g. a recording session refused in
        // the background).
        val session = AVAudioSession.sharedInstance()
        if (!sessionActive ||
            (session.category != AVAudioSessionCategoryPlayAndRecord && session.category != AVAudioSessionCategoryPlayback)
        ) {
            useSpeechPlaybackRoute()
        }
        val utterance = AVSpeechUtterance.speechUtteranceWithString(text)
        // Android AssistantSpeaker speaks in the app language (ImageQuestionPreferences.appLanguageTag), not the
        // phone's: the in-app choice, else the iPhone's preferred language (platformLanguageTag).
        platformLanguageTag().let { language ->
            utterance.voice = AVSpeechSynthesisVoice.voiceWithLanguage(language)
                ?: AVSpeechSynthesisVoice.voiceWithLanguage(language.substringBefore('-'))
        }
        synthesizer.delegate = speechDelegate
        speechDelegate.pending++
        speechDelegate.progress++
        PlatformLogger.i(
            "IosSpeech",
            "queued (${speechDelegate.pending} pending, route ${session.category}, ${IosBackgroundExecution.stateName}): ${text.take(40)}",
        )
        synthesizer.speakUtterance(utterance)
    }

    /**
     * Answers play over normal Bluetooth audio (A2DP), as on Android. Keeping the HFP call route
     * open after listening left the glasses in "call" mode: the camera button and the "Hey Cyan"
     * wake word stopped working until the app restarted.
     *
     * In the foreground the route stays as tested (Playback, non-mixable). In the background a
     * non-mixable session cannot go active ('!int'), so it is Playback + duckOthers +
     * interruptSpokenAudioAndMixWithOthers: music ducks under the answer, podcasts pause, and
     * [releaseAudioSession] restores them. Same A2DP route, no HFP.
     */
    fun useSpeechPlaybackRoute() {
        val session = AVAudioSession.sharedInstance()
        if (session.category == AVAudioSessionCategoryPlayback && sessionActive) return
        if (speechOverHfp && session.category == AVAudioSessionCategoryPlayAndRecord && sessionActive) return
        installRouteChangeLogging()
        val background = IosBackgroundExecution.isInBackground
        if (background) {
            PlatformLogger.i(
                IosBackgroundExecution.TAG,
                "Speech route: Playback + duckOthers/interruptSpokenAudioAndMixWithOthers (mixable; a non-mixable " +
                    "session cannot go active in the background) (${IosBackgroundExecution.describe()})",
            )
        }
        val options = if (background) BACKGROUND_SPEECH_OPTIONS else 0uL
        setCategoryLogged(session, AVAudioSessionCategoryPlayback, options, "speech")
        if (!activateLogged(session, "speech") && options == 0uL && lastActivationError == "!int") {
            // The app went to the background between the state check and setActive.
            PlatformLogger.i(IosBackgroundExecution.TAG, "Speech route: retrying as mixable after '!int'")
            setCategoryLogged(session, AVAudioSessionCategoryPlayback, BACKGROUND_SPEECH_OPTIONS, "speech (mixable retry)")
            activateLogged(session, "speech (mixable retry)")
        }
        logPorts("for speech")
        if (sessionActive) keepSpeechOnGlasses(session, if (session.categoryOptions == 0uL) 0uL else BACKGROUND_SPEECH_OPTIONS)
    }

    /**
     * Plain playback reaches the glasses only over their media route (A2DP). On 2026-11-30, after the iPhone's
     * Bluetooth restarted, the glasses came back with the call route (HFP) usable for the question but the answers
     * played on the iPhone speaker. When playback lands on the iPhone while the glasses are connected, the answer goes
     * over the call route instead (a phone-call sound, but on the glasses); [releaseAudioSession] ends that route
     * after the answer, as it does after a question. If the call route is not there either, playback stays as it was.
     */
    private fun keepSpeechOnGlasses(session: AVAudioSession, playbackOptions: ULong) {
        val outputs = routePorts(inputs = false)
        val onIphone = outputs.any { it.type == AVAudioSessionPortBuiltInSpeaker || it.type == AVAudioSessionPortBuiltInReceiver }
        if (!onIphone || !glassesConnected()) return
        PlatformLogger.w(
            SESSION_TAG,
            "Speech would play on the iPhone ($outputs) while the glasses are connected: no Bluetooth media route (A2DP); " +
                "trying the glasses' call route (HFP) (${IosBackgroundExecution.describe()})",
        )
        val background = playbackOptions != 0uL
        val options = AVAudioSessionCategoryOptionAllowBluetooth or (if (background) BACKGROUND_SPEECH_OPTIONS else 0uL)
        setCategoryLogged(session, AVAudioSessionCategoryPlayAndRecord, options, "speech (call route)")
        if (activateLogged(session, "speech (call route)") && routePorts(inputs = false).any { it.type == GlassesHfpInput.HFP }) {
            speechOverHfp = true
            logPorts("for speech (call route)")
            return
        }
        PlatformLogger.w(SESSION_TAG, "Glasses call route not available either: the answer plays on the iPhone")
        setCategoryLogged(session, AVAudioSessionCategoryPlayback, playbackOptions, "speech")
        activateLogged(session, "speech")
        logPorts("for speech (iPhone)")
    }

    /** Logs when a device comes or goes (A2DP/HFP of the glasses, AirPlay, a manual output choice). */
    private fun installRouteChangeLogging() {
        if (routeObserverInstalled) return
        routeObserverInstalled = true
        NSNotificationCenter.defaultCenter.addObserverForName(
            AVAudioSessionRouteChangeNotification,
            `object` = null,
            queue = NSOperationQueue.mainQueue,
        ) { note ->
            val reason = (note?.userInfo?.get(AVAudioSessionRouteChangeReasonKey) as? NSNumber)?.unsignedLongValue?.toInt()
            val name = when (reason) {
                1 -> "new device"
                2 -> "old device unavailable"
                4 -> "override (output chosen by hand?)"
                7 -> "no suitable route"
                else -> return@addObserverForName // category changes are ours and logged where they happen
            }
            PlatformLogger.i(
                SESSION_TAG,
                "Route change ($name): out=${routePorts(inputs = false)} (${IosBackgroundExecution.describe()})",
            )
        }
    }

    /**
     * Ends the audio session so the glasses leave the call/media route (Android: stopSco +
     * MODE_NORMAL). Also in the background: an idle active session would not keep the app running
     * (only audible audio does), would keep other apps ducked or interrupted, and the next turn can
     * activate a mixable speech session again from the background.
     */
    fun releaseAudioSession() {
        if (speechDelegate.pending > 0) {
            PlatformLogger.i(SESSION_TAG, "release skipped: ${speechDelegate.pending} utterances still queued")
            return
        }
        val session = AVAudioSession.sharedInstance()
        setActiveLogged(session, false, AVAudioSessionSetActiveOptionNotifyOthersOnDeactivation, "release")
        sessionActive = false
        speechOverHfp = false
        setCategoryLogged(session, AVAudioSessionCategoryAmbient, 0uL, "release")
    }

    /**
     * Suspends until every queued utterance finished (or was cancelled). If the synthesizer makes
     * no progress (no utterance start/finish and no spoken word) for [SPEECH_STALL_MS] while it is
     * not speaking, or for [SPEECH_HARD_STALL_MS] at all (for example when iOS refused the audio
     * session in the background), the speech is stopped instead of blocking the turn for good.
     */
    suspend fun awaitSpeechDone() {
        if (speechDelegate.pending == 0) return
        coroutineScope {
            val watchdog = launch {
                var seen = speechDelegate.progress
                var idleMs = 0L
                while (speechDelegate.pending > 0) {
                    delay(SPEECH_WATCHDOG_POLL_MS)
                    idleMs = if (speechDelegate.progress == seen) idleMs + SPEECH_WATCHDOG_POLL_MS else 0L
                    seen = speechDelegate.progress
                    val speaking = synthesizer.speaking
                    if ((!speaking && idleMs >= SPEECH_STALL_MS) || idleMs >= SPEECH_HARD_STALL_MS) {
                        PlatformLogger.w(
                            "IosSpeech",
                            "stalled: no progress for $idleMs ms (speaking=$speaking) with ${speechDelegate.pending} queued " +
                                "(session active=$sessionActive, ${IosBackgroundExecution.describe()}); stopping speech",
                        )
                        stopSpeaking()
                        speechDelegate.forceIdle()
                        break
                    }
                }
            }
            try {
                suspendCancellableCoroutine { continuation ->
                    speechDelegate.idleWaiters += { if (continuation.isActive) continuation.resume(Unit) }
                    continuation.invokeOnCancellation { stopSpeaking() }
                }
            } finally {
                watchdog.cancel()
            }
        }
    }

    /** setCategory with a failure logged; [options] 0 means none. */
    @OptIn(BetaInteropApi::class)
    private fun setCategoryLogged(session: AVAudioSession, category: String?, options: ULong, purpose: String): Boolean =
        memScoped {
            val error = alloc<ObjCObjectVar<NSError?>>()
            val ok = session.setCategory(category, withOptions = options, error = error.ptr)
            if (!ok) {
                PlatformLogger.w(
                    SESSION_TAG,
                    "setCategory($category, options=$options) for $purpose failed: ${describeAudioError(error.value)} " +
                        "(${IosBackgroundExecution.describe()})",
                )
            }
            ok
        }

    /** setActive(true) with the outcome logged; updates [isSessionActive] and [lastActivationError]. */
    private fun activateLogged(session: AVAudioSession, purpose: String): Boolean {
        val error = setActiveLogged(session, true, 0uL, purpose)
        sessionActive = error == null
        lastActivationError = error
        return error == null
    }

    /** Returns null on success, otherwise the error's code name ("!int"…). */
    @OptIn(BetaInteropApi::class)
    private fun setActiveLogged(session: AVAudioSession, active: Boolean, options: ULong, purpose: String): String? {
        installInterruptionLogging()
        return memScoped {
            val error = alloc<ObjCObjectVar<NSError?>>()
            val ok = session.setActive(active, withOptions = options, error = error.ptr)
            val failure = if (ok) null else error.value?.let { audioSessionErrorName(it.code) } ?: "unknown"
            val line = "setActive($active) for $purpose: ${if (ok) "ok" else "FAILED ${describeAudioError(error.value)}"}, " +
                "category=${session.category}, options=${session.categoryOptions}, otherAudio=${session.otherAudioPlaying} " +
                "(${IosBackgroundExecution.describe()})"
            if (ok) PlatformLogger.i(SESSION_TAG, line) else PlatformLogger.w(SESSION_TAG, line)
            failure
        }
    }

    private fun describeAudioError(error: NSError?): String =
        error?.let { "'${audioSessionErrorName(it.code)}' (${it.code}) ${it.localizedDescription}" } ?: "no error object"

    /** A call, Siri or an alarm deactivates the session; the next speech sets it up again. */
    private fun installInterruptionLogging() {
        if (interruptionObserverInstalled) return
        interruptionObserverInstalled = true
        NSNotificationCenter.defaultCenter.addObserverForName(
            AVAudioSessionInterruptionNotification,
            `object` = null,
            queue = NSOperationQueue.mainQueue,
        ) { note ->
            val type = (note?.userInfo?.get(AVAudioSessionInterruptionTypeKey) as? NSNumber)?.unsignedLongValue
            val began = type == AVAudioSessionInterruptionTypeBegan
            if (began) sessionActive = false
            PlatformLogger.i(SESSION_TAG, "interruption ${if (began) "began" else "ended"} (${IosBackgroundExecution.describe()})")
        }
    }

    fun stopSpeaking() {
        synthesizer.stopSpeakingAtBoundary(AVSpeechBoundary.AVSpeechBoundaryImmediate)
    }

    fun shareText(text: String) {
        val presenter = IosMediaPlatform.topViewController() ?: return
        val share = UIActivityViewController(activityItems = listOf(text), applicationActivities = null)
        share.popoverPresentationController?.sourceView = presenter.view
        presenter.presentViewController(share, animated = true, completion = null)
    }

    /** Downscales to [MAX_IMAGE_SIDE] and re-encodes as JPEG for the relay. */
    fun jpegForUpload(data: NSData): ByteArray? {
        val image = UIImage.imageWithData(data) ?: return null
        val (width, height) = image.size.useContents { width to height }
        val scale = minOf(1.0, MAX_IMAGE_SIDE / maxOf(width, height, 1.0))
        val resized = if (scale < 1.0) {
            image.imageByPreparingThumbnailOfSize(CGSizeMake(width * scale, height * scale)) ?: image
        } else {
            image
        }
        return UIImageJPEGRepresentation(resized, 0.85)?.toKotlinBytes()
    }
}

private class SpeechDelegate : NSObject(), AVSpeechSynthesizerDelegateProtocol {
    var pending = 0
    /** Bumped on every queued utterance, start, spoken word, finish and cancel (stall watchdog). */
    var progress = 0L
    val idleWaiters = mutableListOf<() -> Unit>()

    private fun utteranceEnded() {
        progress++
        pending = maxOf(0, pending - 1)
        if (pending == 0) notifyIdle()
    }

    /** The synthesizer stopped reporting: treat the queue as done so the turn can go on. */
    fun forceIdle() {
        pending = 0
        notifyIdle()
    }

    private fun notifyIdle() {
        val waiters = idleWaiters.toList()
        idleWaiters.clear()
        waiters.forEach { it() }
    }

    // Start/finish timestamps line up glasses tones (IosGlassesAssistant) with the speech in the console log.
    @ObjCSignatureOverride
    override fun speechSynthesizer(synthesizer: AVSpeechSynthesizer, didStartSpeechUtterance: AVSpeechUtterance) {
        progress++
        PlatformLogger.i("IosSpeech", "start (${IosBackgroundExecution.stateName}): ${didStartSpeechUtterance.speechString.take(40)}")
        IosQuestionLatency.utteranceStarted(didStartSpeechUtterance.speechString)
    }

    @OptIn(ExperimentalForeignApi::class)
    @ObjCSignatureOverride
    override fun speechSynthesizer(
        synthesizer: AVSpeechSynthesizer,
        willSpeakRangeOfSpeechString: CValue<NSRange>,
        utterance: AVSpeechUtterance,
    ) {
        progress++
    }

    @ObjCSignatureOverride
    override fun speechSynthesizer(synthesizer: AVSpeechSynthesizer, didFinishSpeechUtterance: AVSpeechUtterance) {
        utteranceEnded()
        PlatformLogger.i("IosSpeech", "finish ($pending pending): ${didFinishSpeechUtterance.speechString.take(40)}")
        if (pending == 0) IosQuestionLatency.step("answer finished speaking")
    }

    @ObjCSignatureOverride
    override fun speechSynthesizer(synthesizer: AVSpeechSynthesizer, didCancelSpeechUtterance: AVSpeechUtterance) {
        utteranceEnded()
    }
}

private class ImagePickerDelegate(
    private val onPicked: (ByteArray?) -> Unit,
) : NSObject(), PHPickerViewControllerDelegateProtocol {
    @OptIn(ExperimentalForeignApi::class)
    override fun picker(picker: PHPickerViewController, didFinishPicking: List<*>) {
        picker.dismissViewControllerAnimated(true, completion = null)
        val result = didFinishPicking.firstOrNull() as? PHPickerResult
        if (result == null) {
            onPicked(null)
            return
        }
        result.itemProvider.loadDataRepresentationForTypeIdentifier("public.image") { data, _ ->
            val bytes = data?.let(IosChatPlatform::jpegForUpload)
            dispatch_async(dispatch_get_main_queue()) { onPicked(bytes) }
        }
    }
}

/**
 * AVAudioSession error codes are four-character codes: 560557684 -> "!int" (cannotInterruptOthers),
 * 561145187 -> "!rec" (cannotStartRecording), 561015905 -> "!pla" (cannotStartPlaying). Other codes
 * (for example -50, bad parameter) are returned as numbers.
 */
internal fun audioSessionErrorName(code: Long): String {
    if (code !in 0x20202020L..0x7E7E7E7EL) return code.toString()
    val chars = (3 downTo 0).map { shift -> ((code shr (shift * 8)) and 0xFF).toInt() }
    if (chars.any { it !in 0x20..0x7E }) return code.toString()
    return chars.joinToString("") { it.toChar().toString() }
}
