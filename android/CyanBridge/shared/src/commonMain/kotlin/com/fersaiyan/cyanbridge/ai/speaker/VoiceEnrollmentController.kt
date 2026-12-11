package com.fersaiyan.cyanbridge.ai.speaker

import com.fersaiyan.cyanbridge.shared.ui.onboarding.VoiceEnrollmentMessage
import com.fersaiyan.cyanbridge.shared.ui.onboarding.VoiceEnrollmentPhase
import com.fersaiyan.cyanbridge.shared.ui.onboarding.VoiceEnrollmentUiState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * Records one enrollment phrase with the glasses' microphone; null when no speech started in time. [onLevel] gets the
 * loudness of each recorded frame (the first one means the microphone records). Throws
 * [GlassesMicrophoneRequiredException] when no glasses microphone could record, and other exceptions when it fails.
 */
fun interface VoiceEnrollmentRecorderPort {
    suspend fun record(onLevel: (Float) -> Unit): RecordedPhrase?

    /** The microphone the next take would record with (shown on the screen); null when unknown. */
    fun microphone(): EnrollmentMicrophone? = null
}

/**
 * The enrollment steps behind the shared VoiceEnrollmentScreen, for platforms on the common engine (iOS). Same
 * behaviour as Android's VoiceEnrollmentViewModel: the first take is the consent, each phrase passes
 * [EnrollmentQuality], phrases stay pending until the last one, a leave-one-out check (when the model is installed)
 * sends a phrase that disagrees with the others back, and only then the profile is committed and "Answer only my
 * voice" is switched on. Takes record only with the glasses' microphone: without one the screen asks to connect them.
 */
class VoiceEnrollmentController(
    private val scope: CoroutineScope,
    private val engine: VoiceProfileEngine,
    private val recorder: VoiceEnrollmentRecorderPort,
    private val languageTag: () -> String,
    private val now: () -> Long,
    private val setAnswerOnlyMyVoice: (Boolean) -> Unit,
    /** Starts fetching the speaker model (not personal data); usually finishes before the last phrase. */
    startModelDownload: () -> Unit = {},
    private val log: (String) -> Unit = {},
) {
    private val store get() = engine.store
    private var recordingJob: Job? = null
    private var inputRoute = "unknown"
    private var consentAtMs = 0L

    private val _state = MutableStateFlow(VoiceEnrollmentUiState())
    val state: StateFlow<VoiceEnrollmentUiState> = _state.asStateFlow()

    /** Mic loudness 0..1, kept apart from [state] so frequent updates do not rebuild the whole screen. */
    private val _level = MutableStateFlow(0f)
    val level: StateFlow<Float> = _level.asStateFlow()

    init {
        // A previous, abandoned enrollment never leaks into this one.
        store.discardPending()
        startModelDownload()
        refreshMicrophone()
    }

    /** The microphone the next take records with, shown on the screen (glasses connected or not). */
    fun refreshMicrophone() {
        val microphone = runCatching { recorder.microphone() }.getOrNull() ?: return
        _state.update { it.copy(microphone = microphone) }
    }

    fun setMicGranted(granted: Boolean) = _state.update { it.copy(micGranted = granted) }

    /** The first tap ("Agree and record", under the biometric notice) is the consent. */
    fun recordCurrentPhrase() {
        val current = _state.value
        if (!current.micGranted || current.phase != VoiceEnrollmentPhase.READY) return
        if (!current.consentGiven) {
            consentAtMs = now()
            _state.update { it.copy(consentGiven = true) }
        }
        val index = current.currentIndex
        recordingJob = scope.launch {
            refreshMicrophone()
            // "Listening" only once the glasses' microphone records (their Bluetooth link takes a moment to come up).
            _state.update { it.copy(phase = VoiceEnrollmentPhase.CONNECTING, message = null, errorDetail = null, glassesNeeded = false) }
            try {
                val phrase = recorder.record { level ->
                    _level.value = level
                    if (_state.value.phase == VoiceEnrollmentPhase.CONNECTING) {
                        _state.update { if (it.phase == VoiceEnrollmentPhase.CONNECTING) it.copy(phase = VoiceEnrollmentPhase.LISTENING) else it }
                    }
                }
                _level.value = 0f
                // The take says which glasses microphone recorded (their stream or their Bluetooth headset).
                phrase?.microphone?.let { microphone -> _state.update { it.copy(microphone = microphone) } }
                if (phrase == null) {
                    fail(VoiceEnrollmentMessage.NO_SPEECH)
                    return@launch
                }
                when (EnrollmentQuality.check(phrase.pcm)) {
                    PhraseIssue.NO_SPEECH -> fail(VoiceEnrollmentMessage.NO_SPEECH)
                    PhraseIssue.TOO_SHORT -> fail(VoiceEnrollmentMessage.TOO_SHORT)
                    PhraseIssue.CLIPPED -> fail(VoiceEnrollmentMessage.CLIPPED)
                    null -> {
                        store.savePendingPhrase(index, phrase.pcm)
                        inputRoute = phrase.inputRoute
                        accept(index)
                    }
                }
            } catch (cancelled: CancellationException) {
                _level.value = 0f
                _state.update { it.copy(phase = VoiceEnrollmentPhase.READY) }
                throw cancelled
            } catch (noGlasses: GlassesMicrophoneRequiredException) {
                _level.value = 0f
                log("Enrollment take refused: no glasses microphone")
                _state.update {
                    it.copy(phase = VoiceEnrollmentPhase.READY, glassesNeeded = true, microphone = EnrollmentMicrophone.PHONE)
                }
            } catch (error: Exception) {
                _level.value = 0f
                log("Enrollment recording failed: ${error::class.simpleName}")
                _state.update {
                    it.copy(
                        phase = VoiceEnrollmentPhase.READY,
                        message = VoiceEnrollmentMessage.ERROR,
                        errorDetail = error.message ?: error::class.simpleName,
                    )
                }
            }
        }
    }

    fun cancelRecording() {
        recordingJob?.cancel()
    }

    /** Closes the "connect your glasses" dialog without recording. */
    fun dismissGlassesNeeded() = _state.update { it.copy(glassesNeeded = false) }

    /** Lets the user redo any finished phrase by tapping its indicator. */
    fun selectPhrase(index: Int) {
        if (_state.value.phase != VoiceEnrollmentPhase.READY || index !in 0 until _state.value.phraseCount) return
        _state.update { it.copy(currentIndex = index, message = null, errorDetail = null) }
    }

    /** The screen is gone: stop recording, and drop the phrases of an unfinished enrollment. */
    fun dispose() {
        recordingJob?.cancel()
        if (_state.value.phase != VoiceEnrollmentPhase.DONE) store.discardPending()
    }

    private fun fail(message: VoiceEnrollmentMessage) = _state.update {
        it.copy(phase = VoiceEnrollmentPhase.READY, message = message, errorDetail = null)
    }

    private suspend fun accept(index: Int) {
        val completed = _state.value.completed + index
        val next = (0 until _state.value.phraseCount).firstOrNull { it !in completed }
        if (next != null) {
            _state.update { it.copy(phase = VoiceEnrollmentPhase.READY, completed = completed, currentIndex = next, message = null) }
            return
        }
        _state.update { it.copy(phase = VoiceEnrollmentPhase.CHECKING, completed = completed) }
        finish()
    }

    /**
     * With the model installed, embed the phrases first: one phrase that disagrees with the others
     * (another voice, heavy noise) is sent back for re-recording before anything is committed.
     */
    private suspend fun finish() {
        val count = _state.value.phraseCount
        val spec = engine.activeSpec()
        val phrases = (0 until count).map { store.loadPendingPhrase(it) }
        if (phrases.any { it == null }) {
            _state.update { it.copy(phase = VoiceEnrollmentPhase.READY, completed = emptySet(), currentIndex = 0) }
            fail(VoiceEnrollmentMessage.NO_SPEECH)
            return
        }
        val perPhrase = if (engine.isInstalled(spec)) {
            try {
                engine.embedPhrases(phrases.filterNotNull(), spec)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                log("Enrollment embedding failed: ${error::class.simpleName}")
                null
            }
        } else {
            null
        }
        if (perPhrase != null && perPhrase.all { it.isNotEmpty() }) {
            val scores = SpeakerMath.leaveOneOutScores(perPhrase)
            val worst = scores.indices.minBy { scores[it] }
            log("Enrollment leave-one-out min=${VoiceProfileEngine.fmt(scores[worst])}")
            if (scores[worst] < EnrollmentQuality.MIN_LEAVE_ONE_OUT) {
                _state.update {
                    it.copy(
                        phase = VoiceEnrollmentPhase.READY,
                        completed = it.completed - worst,
                        currentIndex = worst,
                        message = VoiceEnrollmentMessage.INCONSISTENT,
                        errorDetail = null,
                    )
                }
                return
            }
        }
        val completedAt = now()
        store.complete(
            EnrollmentInfo(
                languageTag = languageTag(),
                inputRoute = inputRoute,
                phraseCount = count,
                consentAtMs = consentAtMs.takeIf { it > 0 } ?: completedAt,
                completedAtMs = completedAt,
            ),
        )
        if (perPhrase != null) engine.saveTemplate(spec, perPhrase)
        // A new profile turns "Answer only my voice" on; Settings can turn it off.
        setAnswerOnlyMyVoice(true)
        _state.update {
            it.copy(
                phase = VoiceEnrollmentPhase.DONE,
                message = if (perPhrase == null) VoiceEnrollmentMessage.DONE_MODEL_PENDING else VoiceEnrollmentMessage.DONE_READY,
                errorDetail = null,
            )
        }
    }
}
