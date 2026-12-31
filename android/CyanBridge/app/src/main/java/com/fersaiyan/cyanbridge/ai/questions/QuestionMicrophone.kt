package com.fersaiyan.cyanbridge.ai.questions

import android.content.Context
import android.media.AudioManager
import android.util.Log
import com.fersaiyan.cyanbridge.ai.AiQuestionForegroundService
import com.fersaiyan.cyanbridge.ai.MicrophoneAccess
import com.fersaiyan.cyanbridge.ai.image.AudioQuestionRecorder
import com.fersaiyan.cyanbridge.ai.image.MicrophoneSilencedException
import com.fersaiyan.cyanbridge.ai.image.GlassesQuestionTestHooks
import com.fersaiyan.cyanbridge.ai.speaker.StreamingSpeakerCheck
import com.fersaiyan.cyanbridge.ai.speaker.VoiceProfile
import com.fersaiyan.cyanbridge.ai.transcription.OfflineQuestionTranscriber
import com.fersaiyan.cyanbridge.ai.vision.ImageQuestionDefaults
import com.fersaiyan.cyanbridge.ai.vision.ImageQuestionPreferences
import com.fersaiyan.cyanbridge.audio.AudioRouteResult
import com.fersaiyan.cyanbridge.audio.AudioSessionCoordinator
import com.fersaiyan.cyanbridge.audio.AudioSessionGrant
import com.fersaiyan.cyanbridge.audio.AudioSessionHandle
import com.fersaiyan.cyanbridge.audio.VendorPcmMicrophone
import com.fersaiyan.cyanbridge.devices.DeviceProfileStore
import com.fersaiyan.cyanbridge.devices.eyevue.EyevueManager
import com.fersaiyan.cyanbridge.devices.tunebuds.TuneBudsManager
import com.fersaiyan.cyanbridge.shared.assistant.CapturedQuestion
import com.fersaiyan.cyanbridge.shared.assistant.EarlyStartListener
import com.fersaiyan.cyanbridge.shared.assistant.SpokenQuestionMicrophone
import com.fersaiyan.cyanbridge.shared.audio.AudioRouteCandidate
import com.fersaiyan.cyanbridge.shared.audio.AudioRouteEnvironment
import com.fersaiyan.cyanbridge.shared.audio.AudioRoutePolicy
import com.fersaiyan.cyanbridge.shared.audio.AudioRoutePreference
import com.fersaiyan.cyanbridge.shared.audio.AudioRouteWait
import com.fersaiyan.cyanbridge.shared.audio.AudioSessionRequest
import com.fersaiyan.cyanbridge.shared.devices.DeviceClass
import com.fersaiyan.cyanbridge.shared.devices.GlassesAudioProfile
import com.fersaiyan.cyanbridge.shared.devices.GlassesFamilyProfiles
import com.fersaiyan.cyanbridge.shared.audio.GlassesMicrophone
import com.oudmon.ble.base.bluetooth.DeviceManager
import kotlinx.coroutines.CancellationException
import android.os.SystemClock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume

/**
 * The glasses microphone for questions: takes a [AudioSessionRequest.VoiceCapture] session from
 * [AudioSessionCoordinator], joins the shared Bluetooth headset route through it, plays the beep and
 * the spoken cue, records until the question ends, then (unless a model hears the recording)
 * transcribes it on the phone. One question records at a time.
 *
 * The session decides who else may use the microphone: Gemini Live and voice plugins pause while
 * the question records, a meeting recording keeps going (and keeps its route), and another spoken
 * prompt (voice enrollment, a spoken approval) refuses the question before any beep. Glasses whose
 * profile records questions from an SDK stream ([AudioRoutePolicy.forQuestion]: Mentra Live PCM,
 * MemoMind's Opus recording link) are recorded from that stream on the DEVICE_SDK route, so no
 * Bluetooth call route is opened next to it and Android's background microphone rules do not
 * apply. The stream starts before the beep so its start-up overlaps the beep and cue; when it
 * cannot start and the profile has another route (MemoMind, EyeVue: HFP), the question is asked
 * there. EyeVue records from its BLE Opus stream, and holds beep, cue and stream until an AI photo
 * streaming next to it is in ([VendorPcmMicrophone.awaitQuietLink]).
 */
internal class QuestionMicrophone(
    context: Context,
    private val speaker: AssistantSpeaker,
    private val scope: () -> CoroutineScope,
    private val languageTag: () -> String,
    private val deviceAudio: () -> GlassesAudioProfile?,
    /** The question was recorded: announce a cold local-model load if one follows. */
    private val onQuestionRecorded: () -> Unit,
    /** A model hears the recording, so no on-device transcript is needed. */
    private val audioGoesToModel: () -> Boolean,
    /** Recording is starting (the Pro relay connection opens meanwhile). */
    private val onCaptureStarted: () -> Unit = {},
    /** The selected glasses' SDK microphone when it can stream now (see [VendorPcmMicrophone.forSelectedGlasses]). */
    private val sdkMicrophone: () -> VendorPcmMicrophone? = { VendorPcmMicrophone.forSelectedGlasses(context) },
    /** Glasses that started the question themselves play a sound first; beep and cue would be lost in it ([GlassesAudioStop]). */
    private val awaitGlassesQuiet: suspend () -> Unit = {},
) : SpokenQuestionMicrophone {
    private val appContext = context.applicationContext
    private val mutex = Mutex()

    /** A question (or Walking Aid's goal answer) is being recorded or checked right now. */
    val isCapturing: Boolean get() = mutex.isLocked

    /** Starts SDK streams; outlives a question so an abandoned start can finish on its own. */
    private val streamScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /**
     * The last question's closing beep, played after its recording returned; its session (and the
     * Bluetooth route) closes when the beep ends. The next recording waits for it.
     */
    @Volatile private var closingBeep: Job? = null

    /** The SDK stream could not start, and the profile has another route for questions. */
    private class SdkStreamUnavailableException(cause: Throwable) : Exception(cause.message, cause)

    private class MicrophoneBusyException : Exception(MICROPHONE_BUSY)

    override suspend fun recordQuestion(onsetTimeoutMs: Long, followUp: Boolean): CapturedQuestion =
        capture(onsetTimeoutMs, voiceOnly = true, transcribe = false, cue = if (followUp) followUpCue() else null, followUp = followUp)

    override suspend fun recordQuestion(onsetTimeoutMs: Long, followUp: Boolean, earlyStart: EarlyStartListener?): CapturedQuestion =
        capture(onsetTimeoutMs, voiceOnly = true, transcribe = false, cue = if (followUp) followUpCue() else null, earlyStart = earlyStart, followUp = followUp)

    /** The closing beep has played and the recording's session (with the headset/SCO route) is closed. */
    override suspend fun awaitRouteReleased() {
        closingBeep?.join()
    }

    /** Short and natural after an answer: "Anything else?" instead of the opening "Ask." */
    private fun followUpCue(): String =
        ImageQuestionDefaults.followUpCueForLanguage(ImageQuestionPreferences.get(appContext).appLanguageTag)

    override fun deleteRecording(audioPath: String) {
        File(audioPath).delete()
    }

    suspend fun capture(
        timeoutMs: Long,
        voiceOnly: Boolean = false,
        /** null: on-device STT only when no model can hear the recording (see processRecordedQuestion). */
        transcribe: Boolean? = null,
        /** Spoken instead of the usual "ask" cue (e.g. Walking Aid's "What do you need help with?"); [NO_CUE]: beep only. */
        cue: String? = null,
        /** False for short answers no model answers (Walking Aid's goal): no "loading the model" cue. */
        announceModelLoad: Boolean = true,
        /** The speaker check's flow name in the log (default "voice" or "image"; "approval" for spoken approvals). */
        flow: String? = null,
        /** Tentative ends of the question (early start; only with the LatencyExperiments test flag). */
        earlyStart: EarlyStartListener? = null,
        /** The window after an answer ([com.fersaiyan.cyanbridge.shared.assistant.SpokenFollowUps]). */
        followUp: Boolean = false,
    ): CapturedQuestion = mutex.withLock {
        // Each recording of a question (a follow-up too) restarts its pause hold's safety timer (PluginQuestionPause).
        com.fersaiyan.cyanbridge.plugins.PluginQuestionPause.refreshQuestion()
        onCaptureStarted()
        prewarmSpeakerCheck()
        if (GlassesQuestionTestHooks.questionAudioActive) {
            Log.i("ImageQuestionAudio", "Using test question audio instead of the microphone")
            val fixture = GlassesQuestionTestHooks.takeQuestionAudio(appContext.cacheDir)
                ?: return@withLock CapturedQuestion(null, false)
            return@withLock processRecordedQuestion(fixture, voiceOnly, transcribe, announceModelLoad, flow)
        }
        // LatencyExperiments (test flag): the voice check scores while recording; early start hears tentative ends.
        val experiment = LatencyExperiments.enabled(appContext)
        val streaming = if (experiment && withContext(Dispatchers.IO) { VoiceProfile.filterActive(appContext) }) {
            runCatching { StreamingSpeakerCheck(appContext) }.getOrNull()
        } else {
            null
        }
        val observer = recordingObserver(streaming, earlyStart.takeIf { experiment })
        GlassesQuestionTestHooks.pacedQuestionAudio?.takeIf { GlassesQuestionTestHooks.pacedQuestionAudioActive }?.let { paced ->
            // Tests: the real capture loop (endpoint, early start, scoring) over fixture audio at real time.
            val pcm = paced() ?: return@withLock CapturedQuestion(null, false).also { streaming?.cancel() }
            GlassesQuestionTestHooks.emit("capture_started", "t=${SystemClock.elapsedRealtime()}")
            val recorded = AudioQuestionRecorder(appContext).recordPaced(pcm, timeoutMs, observer)
                ?: return@withLock CapturedQuestion(null, false).also { streaming?.cancel() }
            GlassesQuestionTestHooks.emit("capture_complete", "t=${SystemClock.elapsedRealtime()}")
            return@withLock processRecordedQuestion(recorded, voiceOnly, transcribe, announceModelLoad, flow, streaming)
        }
        awaitGlassesQuiet()
        // The end of the answer is still on its way to the glasses.
        if (followUp) delay(FOLLOW_UP_GAP_MS)
        val sdk = sdkMicrophone()?.takeIf { it.sampleRateHz == AudioQuestionRecorder.SAMPLE_RATE }
        val recorded = try {
            try {
                record(timeoutMs, voiceOnly, sdk, cue, observer, followUp)
            } catch (unavailable: SdkStreamUnavailableException) {
                // Link down, firmware without the stream, or no start: the headset route asks again.
                Log.w("ImageQuestionAudio", "Glasses SDK stream unavailable (${unavailable.message}); using the headset route")
                record(timeoutMs, voiceOnly, sdk = null, cue = cue, observer = observer, followUp = followUp)
            }
        } catch (busy: MicrophoneBusyException) {
            streaming?.cancel()
            return@withLock CapturedQuestion(null, false, error = MICROPHONE_BUSY)
        } catch (cancelled: CancellationException) {
            streaming?.cancel()
            throw cancelled
        } catch (error: Exception) {
            streaming?.cancel()
            Log.w("ImageQuestionAudio", "Question capture failed", error)
            return@withLock CapturedQuestion(null, false, error = error.message ?: "Microphone capture failed")
        } ?: return@withLock CapturedQuestion(null, false).also { streaming?.cancel() }
        processRecordedQuestion(recorded, voiceOnly, transcribe, announceModelLoad, flow, streaming)
    }

    /** Feeds the recording to the scoring-while-recording check and reports tentative ends to [earlyStart]. */
    private fun recordingObserver(streaming: StreamingSpeakerCheck?, earlyStart: EarlyStartListener?): AudioQuestionRecorder.RecordingObserver? {
        if (streaming == null && earlyStart == null) return null
        return object : AudioQuestionRecorder.RecordingObserver {
            override val tentativeSilenceMs: Long? = if (earlyStart != null) LatencyExperiments.tentativeSilenceMs else null

            override fun onPcm(samples: ShortArray, count: Int) {
                streaming?.onPcm(samples, count)
            }

            override fun onTentativeEnd(snapshot: File) {
                GlassesQuestionTestHooks.emit("tentative_end", "t=${SystemClock.elapsedRealtime()}")
                if (earlyStart != null) earlyStart.onTentativeEnd(snapshot.absolutePath) else snapshot.delete()
            }

            override fun onSpeechResumed() {
                GlassesQuestionTestHooks.emit("speech_resumed", "t=${SystemClock.elapsedRealtime()}")
                earlyStart?.onSpeechResumed()
            }
        }
    }

    /**
     * One attempt on the route [AudioRoutePolicy.forQuestion] picks for [sdk]: session, route,
     * beep, cue, recording, closing beep. Returns null when nobody spoke.
     *
     * After a recording the closing beep is not waited for: the recorder is already closed (the
     * beep cannot be recorded) and the question goes on (upload) while it plays; the session stays
     * open until the beep ends.
     */
    private suspend fun record(
        timeoutMs: Long,
        voiceOnly: Boolean,
        sdk: VendorPcmMicrophone?,
        cue: String? = null,
        observer: AudioQuestionRecorder.RecordingObserver? = null,
        followUp: Boolean = false,
    ): File? {
        closingBeep?.join()
        val route = AudioRoutePolicy.forQuestion(deviceAudio(), sdkStreamAvailable = sdk != null)
        val session = openSession(route) ?: throw MicrophoneBusyException()
        val callRoute = route != AudioRoutePreference.DEVICE_SDK
        val sdkRoute = sdk?.takeIf { route == AudioRoutePreference.DEVICE_SDK }
        // EyeVue: beep, cue and stream start wait for an AI photo still streaming over BLE. A headset
        // (SCO) route waits for every glasses photo transfer, also when it is a glasses-mic fallback.
        try {
            if (sdkRoute != null) sdkRoute.awaitQuietLink() else QuestionPhotoTransfers.awaitIdleBeforeHeadsetRoute()
        } catch (cancelled: CancellationException) {
            session.close()
            throw cancelled
        }
        val stream = sdkRoute?.let(AudioQuestionRecorder::SdkMicrophoneStream)
        var begin = SystemClock.elapsedRealtime()
        // Glasses whose microphone hears their own speaker (EyeVue, HeyCyan: no echo cancellation)
        // open it after the beep and cue, so the cue is never recorded. Others start before the beep:
        // MemoMind's link start (01/2F, RFCOMM, 52 01 00) overlaps beep and cue.
        val opensAfterCue = sdkRoute?.opensAfterCue == true
        var streaming = if (opensAfterCue) null else stream?.let { streamScope.async { it.open() } }
        var audioFile: File? = null
        var sessionClosesAfterBeep = false
        try {
            // Closing the session (also on cancellation) closes the recorder and leaves the shared
            // route; the route is restored only if no other session (a meeting, Live) still uses it.
            try {
                val joined = withContext(Dispatchers.Main) {
                    val joined = connectRoute(session)
                    playTone(android.media.ToneGenerator.TONE_PROP_BEEP, callRoute)
                    if (stream != null) Log.i("ImageQuestionAudio", "Question beep done at +${SystemClock.elapsedRealtime() - begin} ms")
                    if (cue != NO_CUE) speakCue(cue, callRoute)
                    joined
                }
                if (stream != null && streaming == null) {
                    Log.i("ImageQuestionAudio", "Question cue done at +${SystemClock.elapsedRealtime() - begin} ms; opening the glasses microphone")
                    begin = SystemClock.elapsedRealtime()
                    streaming = streamScope.async { stream.open() }
                }
                streaming?.let { awaitStream(it, stream!!, begin) }
                // A phone-microphone recording needs the question's foreground service while no
                // screen of the app is visible; it is normally up by now. SDK streams do not.
                val foreground = if (stream == null) AiQuestionForegroundService.awaitMicrophoneAccess() else null
                if (foreground != null) Log.i("ImageQuestionAudio", "Question foreground microphone=$foreground")
                audioFile = try {
                    AudioQuestionRecorder(appContext).record(session, timeoutMs, joined.inputDevice, stream, observer, followUp)
                } catch (silenced: MicrophoneSilencedException) {
                    // Only an Android input (the HFP fallback for MemoMind) can be silenced.
                    Log.w("ImageQuestionAudio", "Question recording silenced by Android foreground=$foreground")
                    // Without a question service (an image follow-up after the answer) it stays "not heard".
                    if (foreground == MicrophoneAccess.NOT_STARTED) null else error(BACKGROUND_MICROPHONE_BLOCKED)
                }
                if (audioFile != null && releaseRouteInBackground()) {
                    // The closing beep and leaving the headset (SCO) route (~0.5 s, it blocks its thread) run in
                    // the background while the question goes on (recorder already closed: the beep cannot be
                    // recorded). The next recording and the "not your voice" cue wait for them (closingBeep).
                    closingBeep = releaseScope.launch {
                        try {
                            withContext(Dispatchers.Main) { playTone(android.media.ToneGenerator.TONE_PROP_BEEP2, callRoute) }
                        } finally {
                            session.close()
                        }
                    }
                    sessionClosesAfterBeep = true
                } else {
                    withContext(Dispatchers.Main) { playTone(android.media.ToneGenerator.TONE_PROP_BEEP2, callRoute) }
                }
            } finally {
                if (!sessionClosesAfterBeep) session.close()
            }
        } catch (cancelled: CancellationException) {
            streaming?.cancel()
            audioFile?.delete()
            throw cancelled
        } catch (error: Exception) {
            audioFile?.delete()
            throw error
        } finally {
            stream?.close()
        }
        return audioFile
    }

    /**
     * Waits for the SDK stream started before the beep, up to [SDK_STREAM_START_TIMEOUT_MS] from
     * [begin]. A failed or late start becomes [SdkStreamUnavailableException] when the profile has
     * another question route; a late start is left to finish (and stop) on its own.
     */
    private suspend fun awaitStream(streaming: Deferred<Unit>, stream: AudioQuestionRecorder.SdkMicrophoneStream, begin: Long) {
        val remaining = (SDK_STREAM_START_TIMEOUT_MS - (SystemClock.elapsedRealtime() - begin)).coerceAtLeast(1)
        val failure: Exception? = try {
            val started = withTimeoutOrNull(remaining) { streaming.await() } != null
            if (started) null else IllegalStateException("The glasses stream did not start within ${SDK_STREAM_START_TIMEOUT_MS / 1000} s")
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            error
        }
        val elapsed = SystemClock.elapsedRealtime() - begin
        if (failure == null) {
            Log.i("ImageQuestionAudio", "Question SDK stream ready, recording from +$elapsed ms")
            return
        }
        stream.close()
        Log.w("ImageQuestionAudio", "Question SDK stream failed at +$elapsed ms: ${failure.message}")
        val fallback = AudioRoutePolicy.forQuestion(deviceAudio(), sdkStreamAvailable = false)
        if (fallback == AudioRoutePreference.DEVICE_SDK) throw failure
        throw SdkStreamUnavailableException(failure)
    }

    /** The question's microphone session, or null when another spoken prompt holds the microphone. */
    private fun openSession(route: AudioRoutePreference): AudioSessionHandle? {
        val request = AudioSessionRequest.VoiceCapture(SESSION_OWNER, route = route)
        return when (val grant = AudioSessionCoordinator.open(appContext, request)) {
            is AudioSessionGrant.Granted -> grant.handle.takeIf { it.isActive } ?: run {
                grant.handle.close()
                null
            }
            is AudioSessionGrant.Denied -> {
                Log.i("ImageQuestionAudio", "Question refused: ${grant.reason}")
                null
            }
        }
    }

    /**
     * Joins the shared route: the glasses' Bluetooth microphone (by the glasses' name when several
     * headsets are offered), or nothing for glasses with an SDK microphone. Throws when a headset is
     * offered but the glasses' microphone could not be selected.
     */
    private val releaseScope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + Dispatchers.Default)

    /** Debug builds: `debug.cyanbridge.sco_release_after` = 0 waits for the route to be left before answering. */
    private fun releaseRouteInBackground(): Boolean {
        if (!com.fersaiyan.cyanbridge.BuildConfig.DEBUG) return true
        return runCatching {
            Runtime.getRuntime().exec(arrayOf("getprop", "debug.cyanbridge.sco_release_after"))
                .inputStream.bufferedReader().use { it.readText() }.trim()
        }.getOrDefault("") != "0"
    }

    /** Debug builds: `debug.cyanbridge.sco_settle_ms` replaces the wait after the headset route is up. */
    private fun routeWait(): AudioRouteWait {
        if (!com.fersaiyan.cyanbridge.BuildConfig.DEBUG) return ROUTE_WAIT
        val settle = runCatching {
            Runtime.getRuntime().exec(arrayOf("getprop", "debug.cyanbridge.sco_settle_ms"))
                .inputStream.bufferedReader().use { it.readText() }.trim().toLongOrNull()
        }.getOrNull() ?: return ROUTE_WAIT
        return ROUTE_WAIT.copy(settleMs = settle.coerceIn(0L, 2_000L))
    }

    private suspend fun connectRoute(session: AudioSessionHandle): AudioRouteResult {
        if (session.request.route == AudioRoutePreference.DEVICE_SDK) {
            Log.i("ImageQuestionAudio", "Question route: glasses SDK microphone, no Bluetooth call route")
            return AudioRouteResult.PHONE
        }
        val glassesName = selectedGlassesHeadsetName()
        val route = session.connectRoute(routeWait(), preferredDeviceName = glassesName, requireUnambiguous = true)
        Log.i(
            "ImageQuestionAudio",
            "Question route ready=${route.bluetoothActive} ambiguous=${route.ambiguous} " +
                "candidates=${route.bluetoothCandidatesPresent} input=${route.inputDevice?.productName}",
        )
        check(!route.ambiguous && !(route.bluetoothCandidatesPresent && !route.bluetoothActive)) {
            "Could not connect the glasses microphone"
        }
        return route
    }

    private fun selectedGlassesHeadsetName(): String? = selectedGlassesHeadsetName(appContext)

    /**
     * Everything after capture: load cue, the "Answer only my voice" check, then the on-device
     * transcript or the raw audio. The check runs next to the transcription; a confident other
     * voice is not answered: the recording is deleted and the flow speaks [notWearerCue] as an error.
     */
    private suspend fun processRecordedQuestion(
        recorded: File,
        voiceOnly: Boolean,
        transcribe: Boolean? = null,
        announceModelLoad: Boolean = true,
        flowName: String? = null,
        /** The check already scoring while the question was recorded (LatencyExperiments), else the check runs now. */
        streaming: StreamingSpeakerCheck? = null,
    ): CapturedQuestion = coroutineScope {
        val flow = flowName ?: if (voiceOnly) "voice" else "image"
        val recordedAt = SystemClock.elapsedRealtime()
        // Read before transcription, which deletes the file once it has a transcript.
        val pcm = withContext(Dispatchers.IO) {
            if (VoiceProfile.filterActive(appContext)) runCatching { readWavPcm16(recorded) }.getOrNull() else null
        }
        // The model-load cue follows the check, so another voice hears only "Not your voice".
        if (pcm == null && announceModelLoad) onQuestionRecorded()
        if (pcm == null) streaming?.cancel()
        var checkedAt = 0L
        val speakerCheck = pcm?.let {
            async(Dispatchers.Default) {
                (streaming?.finish(it, flow) ?: VoiceProfile.check(appContext, it, flow)).also {
                    checkedAt = SystemClock.elapsedRealtime()
                    GlassesQuestionTestHooks.emit("speaker_verdict", "t=$checkedAt answer=${it.answer} reason=${it.reason}")
                }
            }
        }
        var transcribedAt = 0L
        val transcription = async { transcribeOrKeep(recorded, transcribe).also { transcribedAt = SystemClock.elapsedRealtime() } }
        val check = speakerCheck?.await()
        if (check != null && !check.answer) {
            // Another voice: no transcript, model or provider call. The recording is dropped.
            transcription.cancel()
            recorded.delete()
            // The "not your voice" cue follows at once: let the closing beep end first.
            closingBeep?.join()
            Log.i("ImageQuestionAudio", "Speaker check blocked the question +${checkedAt - recordedAt} ms after recording")
            GlassesQuestionTestHooks.emit("speaker_blocked", "flow=$flow reason=${check.reason}")
            return@coroutineScope CapturedQuestion(null, heardSpeech = true, error = notWearerCue())
        }
        if (check != null && announceModelLoad) onQuestionRecorded()
        val captured = transcription.await()
        if (check != null) {
            // What the check added to the question: the time it ran past the transcription (if any).
            Log.i(
                "ImageQuestionAudio",
                "Speaker check answer=true checkMs=${checkedAt - recordedAt} addedMs=${(checkedAt - transcribedAt).coerceAtLeast(0)}",
            )
        }
        captured
    }

    private suspend fun transcribeOrKeep(recorded: File, transcribe: Boolean?): CapturedQuestion {
        // Audio is the default: the model hears the recording directly (faster, works in every
        // language). On-device STT is the fallback for text-only models and non-local routes.
        val useStt = transcribe ?: withContext(Dispatchers.IO) { !audioGoesToModel() }
        if (!useStt) return CapturedQuestion(null, true, recorded.absolutePath)
        return try {
            val text = OfflineQuestionTranscriber(appContext).transcribe(recorded, languageTag())
            if (text != null) {
                recorded.delete()
                Log.i("ImageQuestionAudio", "On-device transcript ready chars=${text.length}")
                CapturedQuestion(text, true)
            } else {
                Log.i("ImageQuestionAudio", "On-device STT failed/unavailable; handing original audio to model")
                CapturedQuestion(null, true, recorded.absolutePath)
            }
        } catch (cancelled: CancellationException) {
            recorded.delete()
            throw cancelled
        }
    }

    private fun notWearerCue(): String = ImageQuestionDefaults.notWearerCueForLanguage(ImageQuestionPreferences.get(appContext).appLanguageTag)

    /** Loads the speaker model and template while the question records, when the filter is on. */
    private fun prewarmSpeakerCheck() {
        streamScope.launch {
            if (VoiceProfile.filterActive(appContext)) VoiceProfile.prewarm(appContext)
        }
    }

    /** Reads AudioQuestionRecorder's canonical 44-byte-header PCM16 WAV. */
    private fun readWavPcm16(wav: File): ShortArray {
        val bytes = wav.readBytes()
        require(bytes.size >= 44) { "Truncated WAV" }
        val buffer = java.nio.ByteBuffer.wrap(bytes, 44, bytes.size - 44).order(java.nio.ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        return ShortArray(buffer.remaining()).also { buffer.get(it) }
    }

    private suspend fun playTone(toneType: Int, callRoute: Boolean) {
        val tone = android.media.ToneGenerator(if (callRoute) AudioManager.STREAM_VOICE_CALL else AudioManager.STREAM_MUSIC, 90)
        try {
            val played = tone.startTone(toneType, 240)
            Log.i("ImageQuestionAudio", "Image-question tone type=$toneType played=$played")
            delay(300L)
        } finally {
            tone.release()
        }
    }

    private suspend fun speakCue(customCue: String?, callRoute: Boolean) {
        suspendCancellableCoroutine { cont ->
            val completed = AtomicBoolean(false)
            val utteranceId = "image_question_cue_${System.nanoTime()}"
            fun complete(reason: String) {
                if (completed.compareAndSet(false, true)) {
                    speaker.forgetUtterance(utteranceId)
                    Log.i("ImageQuestionAudio", "Image-question cue complete reason=$reason id=$utteranceId")
                    // Keep only enough separation to avoid clipping the route transition. The
                    // reclaimed tail time is added to the initial listening window.
                    scope().launch {
                        delay(CUE_BLUETOOTH_TAIL_MS)
                        if (cont.isActive) {
                            cont.resume(Unit)
                        }
                    }
                }
            }

            val questionSettings = ImageQuestionPreferences.get(appContext)
            // "Ask." opens every question (voice-only too); follow-ups pass "Anything else?".
            val cue = customCue ?: ImageQuestionDefaults.questionCueForLanguage(questionSettings.appLanguageTag)
            speaker.configureForQuestion(callRoute)
            Log.i(
                "ImageQuestionAudio",
                "Queueing image-question cue='$cue' language=${questionSettings.appLanguageTag} " +
                    "callRoute=$callRoute ttsReady=${speaker.ready}",
            )
            speaker.speak(
                text = cue,
                languageTag = questionSettings.appLanguageTag,
                utteranceId = utteranceId,
                onDone = { complete("tts callback") },
                streamType = if (callRoute) AudioManager.STREAM_VOICE_CALL else AudioManager.STREAM_MUSIC,
            )
            // Avoid blocking the image question if the system TTS service never returns a callback.
            scope().launch {
                delay(if (customCue != null) 6_000L else 2_000L)
                complete("2s fallback")
            }
            cont.invokeOnCancellation {
                speaker.forgetUtterance(utteranceId)
            }
        }
    }

    companion object {
        /** [capture] cue: only the beep (the caller already spoke its prompt, e.g. a spoken approval). */
        const val NO_CUE = ""

        private const val SESSION_OWNER = "AudioQuestionRecorder"
        private const val MICROPHONE_BUSY = "The microphone is busy; please ask again"
        private const val BACKGROUND_MICROPHONE_BLOCKED =
            "Android blocked the microphone while CyanBridge was in the background. Open CyanBridge and ask again."

        /**
         * The question's own timing: up to 3 s for the glasses' communication device (or a legacy SCO
         * link), then 500 ms so the beep and cue are not clipped.
         */
        internal val ROUTE_WAIT = AudioRouteWait(communicationDeviceTimeoutMs = 3_000, legacyScoTimeoutMs = 3_000, settleMs = 500)
        private const val CUE_BLUETOOTH_TAIL_MS = 50L

        /** Between an answer and the follow-up's beep, for voice and photo questions alike. */
        private const val FOLLOW_UP_GAP_MS = 500L

        /** From the stream start (before the beep) to recording; MemoMind's start gives up after ~4 s. */
        internal const val SDK_STREAM_START_TIMEOUT_MS = 5_000L

        /**
         * The selected glasses' audio profile for questions (GlassesQuestions' deviceAudio; voice enrollment records
         * on the same route). HeyCyan and TuneBuds A/B (debug): questions record from the glasses' own stream.
         */
        fun questionAudioProfile(context: Context): GlassesAudioProfile {
            val profile = GlassesFamilyProfiles.forClass(DeviceProfileStore.selectedClass(context.applicationContext))
            return if ((profile.deviceClass == DeviceClass.HEY_CYAN &&
                    com.fersaiyan.cyanbridge.devices.heycyan.HeyCyanLinkTuning.bleMicrophone()) ||
                (profile.deviceClass == DeviceClass.TUNEBUDS &&
                    com.fersaiyan.cyanbridge.devices.tunebuds.TuneBudsLinkTuning.glassesMicrophone())
            ) {
                profile.audio.copy(questionInput = com.fersaiyan.cyanbridge.shared.devices.GlassesAudioInput.VENDOR_PCM_STREAM)
            } else {
                profile.audio
            }
        }

        /**
         * The glasses microphone a recording would use now, picked as a question picks it
         * ([AudioRoutePolicy.glassesMicrophone]: the selected glasses' profile, their headset by name). Voice
         * enrollment and Spark's meeting recording use it. [sdkStreamAvailable]: the glasses' SDK stream is up and
         * the caller can record from it (MediaRecorder cannot).
         */
        fun glassesMicrophone(context: Context, sdkStreamAvailable: Boolean): GlassesMicrophone {
            val appContext = context.applicationContext
            val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val modern = android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S
            val headsets = runCatching {
                if (modern) {
                    val candidates = audioManager.availableCommunicationDevices
                        .filter { it.type == android.media.AudioDeviceInfo.TYPE_BLUETOOTH_SCO || it.type == android.media.AudioDeviceInfo.TYPE_BLE_HEADSET }
                        .map { AudioRouteCandidate(it.id, it.productName?.toString().orEmpty(), AudioRouteCandidate.Type.BLUETOOTH_SCO) }
                    AudioRouteEnvironment(true, candidates, bluetoothLikelyConnected = candidates.isNotEmpty())
                } else {
                    // Real headset devices only (not "SCO available off call", which most phones always report).
                    val connected = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).any {
                        it.type == android.media.AudioDeviceInfo.TYPE_BLUETOOTH_SCO || it.type == android.media.AudioDeviceInfo.TYPE_BLUETOOTH_A2DP
                    }
                    AudioRouteEnvironment(false, emptyList(), bluetoothLikelyConnected = connected)
                }
            }.getOrElse { AudioRouteEnvironment(modern, emptyList(), bluetoothLikelyConnected = false) }
            return AudioRoutePolicy.glassesMicrophone(questionAudioProfile(appContext), sdkStreamAvailable, headsets, selectedGlassesHeadsetName(appContext))
        }

        /** The selected glasses' Bluetooth name, to pick their headset when several are offered. */
        fun selectedGlassesHeadsetName(context: Context): String? {
            val appContext = context.applicationContext
            val selected = DeviceProfileStore.loadLastSelected(appContext)
            return when (selected?.selectedClass) {
                DeviceClass.TUNEBUDS -> TuneBudsManager.getInstance(appContext).state.value.deviceName ?: selected.advertisedName
                DeviceClass.EYEVUE -> EyevueManager.instanceOrNull()?.state?.value?.deviceName ?: selected.advertisedName
                DeviceClass.MOYOUNG_W620 -> selected.advertisedName
                else -> runCatching { DeviceManager.getInstance().deviceName }.getOrNull()
            }
        }
    }
}
