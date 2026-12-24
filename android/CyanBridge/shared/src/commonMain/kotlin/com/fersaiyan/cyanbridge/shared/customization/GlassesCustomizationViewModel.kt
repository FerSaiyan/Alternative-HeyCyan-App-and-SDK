package com.fersaiyan.cyanbridge.shared.customization

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.fersaiyan.cyanbridge.shared.billing.subscriptionGateCopy
import com.fersaiyan.cyanbridge.shared.generated.resources.*
import com.fersaiyan.cyanbridge.shared.viewmodel.DialogButton
import com.fersaiyan.cyanbridge.shared.viewmodel.ScreenDialog
import com.fersaiyan.cyanbridge.shared.viewmodel.ScreenEffect
import com.fersaiyan.cyanbridge.shared.viewmodel.ScreenEffects
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.getString

enum class CustomizationPhase { IDLE, LOCKED, LOADING, NO_GLASSES, UNSUPPORTED, DISABLED, READY }

/** [hint]: how long a sound the slot holds, when the server knows it (longer sounds are shortened). */
data class ToneChoiceUi(
    val id: String,
    val label: String,
    val fileName: String? = null,
    val error: String? = null,
    val hint: String? = null,
)

data class WakeSampleUi(val index: Int, val durationMs: Long, val peakDbfs: Int, val warning: String? = null)

/** [baseNote]: set when the build uses a newer official base than the glasses reported. */
data class CustomizationJobUi(
    val id: String,
    val title: String,
    val status: String,
    val statusLabel: String,
    val message: String,
    val active: Boolean,
    val baseNote: String? = null,
    /** Shown (selectable) while a person must act on the request: the code the user quotes in e-mails. */
    val requestCode: String? = null,
)

data class GlassesCustomizationUiState(
    val expanded: Boolean = false,
    val phase: CustomizationPhase = CustomizationPhase.IDLE,
    val statusText: String = "",
    /** Shown while READY when the server does not hold this base firmware yet (the request goes to review). */
    val reviewNotice: String? = null,
    val glassesLabel: String? = null,
    val tones: List<ToneChoiceUi> = emptyList(),
    val showDisableLed: Boolean = false,
    val disableLed: Boolean = false,
    val showMuteShutter: Boolean = false,
    val muteShutter: Boolean = false,
    val wakeSupported: Boolean = false,
    val wakeLanguages: List<String> = emptyList(),
    val wakeLanguage: String = "en",
    val wakePhrase: String = "",
    val phonemesNote: String? = null,
    val samples: List<WakeSampleUi> = emptyList(),
    val sampleMin: Int = 8,
    val sampleMax: Int = 12,
    val recording: Boolean = false,
    val level: Float = 0f,
    val recordingHint: String = "",
    val consentChecked: Boolean = false,
    val consentVersion: String = "",
    /** The capture-cue declaration (blind or low vision, lawful where used); required while [capturesCue]. */
    val accessibilityAttested: Boolean = false,
    /** The country the user typed or picked for that declaration (never read from the phone). */
    val attestedCountry: String = "",
    /** The "custom firmware is experimental" popup: a request that is ready to go waits for its answer. */
    val riskNotice: Boolean = false,
    val busy: Boolean = false,
    val progress: String? = null,
    val jobs: List<CustomizationJobUi> = emptyList(),
    val installing: Boolean = false,
    val installStatus: String? = null,
    /** False: this phone cannot install the emailed firmware, and the card says where to do it. */
    val installsHere: Boolean = true,
) {
    val canRecord: Boolean get() = phase == CustomizationPhase.READY && wakeSupported && !recording && !busy && samples.size < sampleMax
    /** Recording light or camera sound off: an accessibility-only request that a person checks. */
    val capturesCue: Boolean get() = disableLed || muteShutter
    val canSubmit: Boolean get() =
        phase == CustomizationPhase.READY && consentChecked &&
            (!capturesCue || (accessibilityAttested && CountryNames.isValid(attestedCountry))) && !busy && !recording
}

interface GlassesCustomizationActions {
    fun toggleExpanded()
    fun refresh()
    fun upgrade()
    fun pickTone(slotId: String)
    fun clearTone(slotId: String)
    fun setDisableLed(enabled: Boolean)
    fun setMuteShutter(enabled: Boolean)
    fun setWakePhrase(phrase: String)
    fun setWakeLanguage(code: String)
    fun recordSample()
    fun stopRecording()
    fun deleteSample(index: Int)
    fun setConsent(accepted: Boolean)
    fun setAccessibilityAttested(accepted: Boolean)
    fun setAttestedCountry(country: String)
    /** Checks the request and, when it can be sent, asks the user to accept the risks first ([GlassesCustomizationUiState.riskNotice]). */
    fun submit()
    /** [shownText]: the popup's title and text as the user saw them, sent as proof of what was accepted. */
    fun acceptRisk(shownText: String)
    fun dismissRisk()
    fun cancelJob(id: String)
    fun installFirmware()
}

/** Asks the host for an audio file for tone [slotId]; answer with [GlassesCustomizationViewModel.onTonePicked]. */
data class PickCustomizationTone(val slotId: String) : ScreenEffect

/** Asks the host for the emailed firmware file; answer with [GlassesCustomizationViewModel.onFirmwarePicked]. */
data object PickCustomFirmware : ScreenEffect

/** Asks the host for the separately sent Wi-Fi `.swu`; answer with [GlassesCustomizationViewModel.onWifiFirmwarePicked]. */
data object PickCustomWifiFirmware : ScreenEffect

/** Opens the plan picker on Standard. */
data object OpenCustomizationUpgrade : ScreenEffect

/**
 * The "Glasses customization" card of the Pro settings: custom tones, LED/shutter options and a
 * wake word recorded through the glasses microphone, sent as a build job to the relay, plus the
 * build list and the install of the emailed firmware.
 */
class GlassesCustomizationViewModel(
    private val platform: CustomizationPlatform,
    private val io: CoroutineDispatcher,
) : ViewModel(), GlassesCustomizationActions {
    private val _state = MutableStateFlow(GlassesCustomizationUiState(installsHere = platform.canInstallFirmware))
    val state: StateFlow<GlassesCustomizationUiState> = _state.asStateFlow()
    private val effects = ScreenEffects()
    val effectFlow get() = effects.flow

    /** Polling runs only while the screen is visible. */
    var visible = false
        set(value) {
            field = value
            if (value) startPolling() else pollJob?.cancel()
        }

    private var config: CustomizationConfig? = null
    private var glasses: GlassesFirmwareInfo? = null
    private val toneRefs = mutableMapOf<String, Pair<String, String?>>() // slot -> (ref, mime)
    private val takes = mutableListOf<ByteArray>()
    private var stopSignal: CompletableDeferred<Unit>? = null
    private var draftJobId: String? = null
    /** The unit the draft [draftJobId] was created for; a draft is never reused for other glasses. */
    private var draftJobUnitMac: String? = null
    private var loadJob: Job? = null
    private var pollJob: Job? = null

    override fun toggleExpanded() {
        val expanded = !_state.value.expanded
        _state.update { it.copy(expanded = expanded) }
        if (expanded && _state.value.phase == CustomizationPhase.IDLE) refresh()
    }

    override fun refresh() {
        if (loadJob?.isActive == true || _state.value.recording || _state.value.busy) return
        if (!platform.plan().trim().lowercase().let { it == "standard" || it == "max" }) {
            _state.update {
                it.copy(phase = CustomizationPhase.LOCKED, statusText = "Custom tones, LED and shutter options and your own wake word are included with Standard and Max.")
            }
            return
        }
        _state.update { it.copy(phase = CustomizationPhase.LOADING, statusText = "Checking your glasses…") }
        loadJob = viewModelScope.launch {
            try {
                refreshJobs()
                when (val detection = withContext(io) { platform.detectGlasses() }) {
                    is GlassesDetection.Missing -> {
                        glasses = null
                        _state.update { it.copy(phase = CustomizationPhase.NO_GLASSES, statusText = detection.message, glassesLabel = null) }
                    }
                    is GlassesDetection.Found -> loadConfig(detection.glasses)
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: CustomizationApiError) {
                handleApiError(error)
            } catch (error: Throwable) {
                val text = getString(Res.string.i18n_custom_could_not_load, error.message ?: getString(Res.string.i18n_pro_unknown_error))
                _state.update { it.copy(phase = CustomizationPhase.IDLE, statusText = text) }
            }
        }
    }

    private suspend fun loadConfig(found: GlassesFirmwareInfo) {
        glasses = found
        val query = buildString {
            append("/api/customization/config?device_family=").append(found.family.wire)
            append("&ble_firmware_version=").append(encodeQuery(found.bleFirmwareVersion))
            found.wifiFirmwareVersion?.takeIf { it.isNotBlank() }?.let { append("&wifi_firmware_version=").append(encodeQuery(it)) }
            found.identity.deviceModelCode?.let { append("&device_model_code=").append(encodeQuery(it)) }
        }
        val cfg = CustomizationJson.parseConfig(call("GET", query))
        config = cfg
        val phase = when {
            !cfg.eligible && cfg.ineligibleReason == "subscription_required" -> CustomizationPhase.LOCKED
            !cfg.enabled -> CustomizationPhase.DISABLED
            !cfg.supported && !cfg.reviewRequired -> CustomizationPhase.UNSUPPORTED
            else -> CustomizationPhase.READY
        }
        val reviewNotice = if (phase == CustomizationPhase.READY && !cfg.supported) {
            "We don't have your firmware version (${found.label}) yet. You can still send your request: we will review the version " +
                "and email you, usually within a few days. Your recordings are kept for at most ${cfg.reviewMaxDays} days while we review."
        } else {
            null
        }
        val status = when {
            phase == CustomizationPhase.LOCKED -> getString(Res.string.i18n_custom_plan_excludes_customization)
            !cfg.eligible && cfg.ineligibleReason == "verified_email_required" -> getString(Res.string.i18n_custom_verify_email_before_sending)
            phase == CustomizationPhase.DISABLED -> CustomizationJson.SERVICE_NOT_OPEN
            phase == CustomizationPhase.UNSUPPORTED -> "We do not have the base firmware of these glasses yet (${found.label}). Update them to the latest official firmware and try again."
            else -> "Choose what to change, then send it. We build and test the firmware and email it to you."
        }
        val languages = cfg.wakeLanguages.map { it.code }
        _state.update { current ->
            current.copy(
                phase = phase,
                statusText = status,
                reviewNotice = reviewNotice,
                glassesLabel = found.label,
                tones = cfg.toneSlots.map { slot ->
                    val picked = current.tones.firstOrNull { it.id == slot.id }
                    ToneChoiceUi(slot.id, slot.label, picked?.fileName?.takeIf { toneRefs.containsKey(slot.id) }, hint = toneHint(slot))
                },
                showDisableLed = cfg.disableLedSupported,
                disableLed = current.disableLed && cfg.disableLedSupported,
                showMuteShutter = cfg.muteShutterSupported,
                muteShutter = current.muteShutter && cfg.muteShutterSupported,
                wakeSupported = cfg.wakeWordSupported,
                wakeLanguages = languages,
                wakeLanguage = current.wakeLanguage.takeIf { it in languages } ?: languages.firstOrNull() ?: "en",
                phonemesNote = cfg.phonemesNote,
                sampleMin = cfg.sampleMin,
                sampleMax = cfg.sampleMax,
                consentVersion = cfg.consentVersion,
            )
        }
        toneRefs.keys.retainAll(cfg.toneSlots.map { it.id }.toSet())
    }

    override fun upgrade() = effects.send(OpenCustomizationUpgrade)

    // ── Tones and options ──

    override fun pickTone(slotId: String) = effects.send(PickCustomizationTone(slotId))

    fun onTonePicked(slotId: String, ref: String?) {
        if (ref == null) return
        val cfg = config ?: return
        if (cfg.toneSlots.none { it.id == slotId }) return
        viewModelScope.launch {
            val result = runCatching { withContext(io) { platform.readDocument(ref) } }
            val doc = result.getOrElse { error ->
                setToneError(slotId, getString(Res.string.i18n_custom_could_not_read_file, error.message.toString()))
                return@launch
            }
            val contentType = toneContentType(doc)
            // The upload limit is the server's per-kind cap. The slot's max_bytes is the firmware
            // capacity of the encoded tone: the worker encodes and shortens the sound to fit it.
            val limit = cfg.toneMaxBytes
            val error = when {
                contentType == null -> getString(Res.string.i18n_custom_tone_format)
                doc.bytes.size > limit -> getString(Res.string.i18n_custom_file_too_large_max, sizeLabel(limit))
                doc.bytes.isEmpty() -> getString(Res.string.i18n_custom_file_empty)
                else -> null
            }
            if (error != null) {
                toneRefs.remove(slotId)
                setToneError(slotId, error)
            } else {
                toneRefs[slotId] = ref to contentType
                _state.update { s -> s.copy(tones = s.tones.map { if (it.id == slotId) it.copy(fileName = doc.name, error = null) else it }) }
            }
        }
    }

    override fun clearTone(slotId: String) {
        toneRefs.remove(slotId)
        _state.update { s -> s.copy(tones = s.tones.map { if (it.id == slotId) it.copy(fileName = null, error = null) else it }) }
    }

    private fun toneHint(slot: ToneSlot): String? = slot.maxDurationMs?.takeIf { it > 0 }?.let { ms ->
        val tenths = (ms + 50) / 100
        "Plays up to about ${tenths / 10}.${tenths % 10} s; longer sounds are shortened to fit."
    }

    private fun sizeLabel(bytes: Long): String {
        if (bytes < 1_048_576) return "${(bytes / 1024).coerceAtLeast(1)} KB"
        val tenths = bytes * 10 / 1_048_576
        return if (tenths % 10 == 0L) "${tenths / 10} MB" else "${tenths / 10}.${tenths % 10} MB"
    }

    private fun setToneError(slotId: String, message: String) =
        _state.update { s -> s.copy(tones = s.tones.map { if (it.id == slotId) it.copy(fileName = null, error = message) else it }) }

    private fun toneContentType(doc: PickedDocument): String? {
        val allowed = config?.toneContentTypes.orEmpty()
        val byExtension = when (doc.name.substringAfterLast('.', "").lowercase()) {
            "wav" -> "audio/wav"
            "mp3" -> "audio/mpeg"
            "ogg", "oga", "opus" -> "audio/ogg"
            "aac" -> "audio/aac"
            "m4a", "mp4" -> "audio/mp4"
            "flac" -> "audio/flac"
            else -> null
        }
        val candidate = doc.mimeType?.lowercase()?.takeIf { allowed.isEmpty() || it in allowed } ?: byExtension
        return candidate?.takeIf { allowed.isEmpty() || it in allowed }
    }

    override fun setDisableLed(enabled: Boolean) = _state.update { it.copy(disableLed = enabled && it.showDisableLed) }

    override fun setMuteShutter(enabled: Boolean) = _state.update { it.copy(muteShutter = enabled && it.showMuteShutter) }

    override fun setWakePhrase(phrase: String) = _state.update { it.copy(wakePhrase = phrase.take(64)) }

    override fun setWakeLanguage(code: String) = _state.update { it.copy(wakeLanguage = code) }

    override fun setConsent(accepted: Boolean) = _state.update { it.copy(consentChecked = accepted) }

    override fun setAccessibilityAttested(accepted: Boolean) = _state.update { it.copy(accessibilityAttested = accepted) }

    override fun setAttestedCountry(country: String) = _state.update { it.copy(attestedCountry = country) }

    // ── Wake-word samples ──

    override fun recordSample() {
        val current = _state.value
        val found = glasses
        if (!current.canRecord || found == null) return
        val phrase = current.wakePhrase.trim()
        if (phrase.isEmpty()) {
            viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
                effects.toast(getString(Res.string.i18n_custom_type_wake_phrase_first))
            }
            return
        }
        val stop = CompletableDeferred<Unit>()
        stopSignal = stop
        _state.update {
            it.copy(recording = true, level = 0f, recordingHint = "Say “$phrase” now, at your normal volume.")
        }
        viewModelScope.launch {
            try {
                val pcm = withContext(io) {
                    platform.micCapture(found.family).record(TAKE_MAX_MS, stop) { chunk ->
                        _state.update { it.copy(level = WakeSampleAudio.meterLevel(chunk)) }
                    }
                }
                acceptTake(pcm)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Throwable) {
                val hint = getString(
                    Res.string.i18n_custom_recording_failed,
                    error.message ?: getString(Res.string.i18n_custom_no_audio_from_glasses),
                )
                _state.update { it.copy(recordingHint = hint) }
            } finally {
                stopSignal = null
                _state.update { it.copy(recording = false, level = 0f) }
            }
        }
    }

    private suspend fun acceptTake(raw: ByteArray) {
        val cfg = config
        val maxBytes = ((cfg?.sampleMaxMs ?: 10_000L) * WakeSampleAudio.BYTES_PER_MS).toInt()
        val pcm = WakeSampleAudio.trimHead(raw).let { if (it.size > maxBytes) it.copyOf(maxBytes) else it }
        val duration = WakeSampleAudio.durationMs(pcm)
        val peak = WakeSampleAudio.peakDbfs(pcm)
        val hint = when {
            duration < (cfg?.sampleMinMs ?: 300L) + 200L -> getString(Res.string.i18n_custom_take_too_short)
            peak < QUIET_DBFS -> getString(Res.string.i18n_custom_take_too_quiet)
            else -> null
        }
        if (hint != null) {
            _state.update { it.copy(recordingHint = hint) }
            return
        }
        takes += pcm
        val clipped = WakeSampleAudio.clippedSamples(pcm) > pcm.size / 2 / 200
        publishSamples()
        val count = takes.size
        val min = _state.value.sampleMin
        _state.update {
            it.copy(
                recordingHint = when {
                    clipped -> "Sample $count saved, but it was very loud. Speak a little softer next time."
                    count < min -> "Sample $count saved. Record ${min - count} more (vary your distance and speed a little)."
                    else -> "Sample $count saved. You have enough samples."
                },
            )
        }
    }

    override fun stopRecording() {
        stopSignal?.complete(Unit)
    }

    override fun deleteSample(index: Int) {
        if (_state.value.recording || index !in takes.indices) return
        takes.removeAt(index)
        publishSamples()
    }

    private fun publishSamples() {
        _state.update {
            it.copy(samples = takes.mapIndexed { i, pcm ->
                val peak = WakeSampleAudio.peakDbfs(pcm)
                WakeSampleUi(i, WakeSampleAudio.durationMs(pcm), peak.toInt(), if (peak > -1.0) "loud" else null)
            })
        }
    }

    // ── Submit ──

    override fun submit() = submit(acceptedRiskText = null)

    override fun acceptRisk(shownText: String) {
        if (!_state.value.riskNotice) return
        _state.update { it.copy(riskNotice = false) }
        submit(shownText)
    }

    override fun dismissRisk() = _state.update { it.copy(riskNotice = false) }

    /** Nothing leaves the phone before the risks are accepted ([acceptedRiskText]); every request asks again. */
    private fun submit(acceptedRiskText: String?) {
        val s = _state.value
        val found = glasses
        val cfg = config
        if (!s.canSubmit || found == null || cfg == null) {
            if (s.capturesCue && !CountryNames.isValid(s.attestedCountry)) effects.toast(COUNTRY_MISSING)
            else if (s.capturesCue && !s.accessibilityAttested) effects.toast(ATTESTATION_MISSING)
            else if (!s.consentChecked) {
                viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
                    effects.toast(getString(Res.string.i18n_custom_accept_consent_first))
                }
            }
            return
        }
        val country = s.attestedCountry.trim()
        val phrase = s.wakePhrase.trim().replace(Regex("\\s+"), " ")
        val wantsWake = phrase.isNotEmpty()
        val problem = when {
            wantsWake && !s.wakeSupported -> UiText(Res.string.i18n_custom_wake_word_unsupported)
            wantsWake && takes.size < s.sampleMin -> UiText(Res.string.i18n_custom_record_at_least_samples, s.sampleMin, takes.size)
            wantsWake && takes.size > s.sampleMax -> UiText(Res.string.i18n_custom_keep_at_most_samples, s.sampleMax)
            wantsWake -> validatePhrase(phrase, cfg.wakeLanguages.firstOrNull { it.code == s.wakeLanguage })
            takes.isNotEmpty() -> UiText(Res.string.i18n_custom_type_recorded_phrase)
            else -> null
        } ?: if (!wantsWake && toneRefs.isEmpty() && !s.disableLed && !s.muteShutter) UiText(Res.string.i18n_custom_choose_one_change) else null
        if (problem != null) {
            progress(problem.res, *problem.args)
            return
        }
        // The build is tied to this unit's classic Bluetooth address; without it nothing is sent.
        if (found.unitMac == null) {
            _state.update { it.copy(progress = UNIT_MAC_MISSING) }
            return
        }
        if (acceptedRiskText == null) {
            _state.update { it.copy(riskNotice = true, progress = null) }
            return
        }
        val request = CustomizationJobRequest(
            glasses = found,
            wakePhrase = phrase.takeIf { wantsWake },
            wakeLanguage = s.wakeLanguage.takeIf { wantsWake },
            wakeSampleCount = takes.size.takeIf { wantsWake },
            toneSlots = cfg.toneSlots.map { it.id }.filter { it in toneRefs },
            disableLedFlash = s.disableLed,
            muteShutter = s.muteShutter,
            consentVersion = cfg.consentVersion,
            attestedCountry = country.takeIf { s.capturesCue },
            acceptedRiskText = acceptedRiskText,
        )
        _state.update { it.copy(busy = true, progress = "Creating the build request…") }
        viewModelScope.launch {
            try {
                // Size checks first, so an oversized file never leaves a draft on the server.
                val uploads = withContext(io) { buildUploads(request, cfg) }
                val job = createOrReuseJob(request)
                draftJobId = job.id
                draftJobUnitMac = request.glasses.unitMac
                uploadAll(job.id, uploads)
                progress("Submitting…")
                val queued = submitWithRetry(job.id, uploads)
                draftJobId = null
                takes.clear()
                toneRefs.clear()
                val sent = "Sent. Request code: ${queued.requestCode}."
                _state.update { st ->
                    st.copy(
                        samples = emptyList(),
                        tones = st.tones.map { it.copy(fileName = null, error = null) },
                        consentChecked = false,
                        accessibilityAttested = false,
                        disableLed = false,
                        muteShutter = false,
                        progress = if (queued.status == "awaiting_accessibility_verification") {
                            "$sent ${accessibilityWaitMessage(queued)}"
                        } else if (queued.status == "awaiting_base_firmware") {
                            "$sent We don't have your firmware version yet, so we will review it and email you, usually within a few days. " +
                                "Your recordings are kept for at most ${cfg.reviewMaxDays} days while we review."
                        } else {
                            "$sent We will email the firmware to your account address when it is ready."
                        },
                    )
                }
                refreshJobs()
            } catch (error: CancellationException) {
                throw error
            } catch (error: CustomizationApiError) {
                handleApiError(error)
            } catch (error: UploadTooLarge) {
                progress(error.message)
            } catch (error: Throwable) {
                progress(getString(Res.string.i18n_custom_sending_failed, error.message ?: getString(Res.string.i18n_pro_unknown_error)))
            } finally {
                _state.update { it.copy(busy = false) }
            }
        }
    }

    private fun validatePhrase(phrase: String, language: WakeLanguage?): UiText? {
        val rule = language ?: return UiText(Res.string.i18n_custom_choose_wake_language)
        val letters = phrase.count { it.isLetter() }
        return when {
            phrase.any { it.isDigit() } -> UiText(Res.string.i18n_custom_spell_numbers_out)
            phrase.length > rule.maxChars -> UiText(Res.string.i18n_custom_at_most_characters, rule.maxChars)
            phrase.split(' ').size > rule.maxWords -> UiText(Res.string.i18n_custom_at_most_words, rule.maxWords)
            letters < rule.minLetters -> UiText(Res.string.i18n_custom_at_least_letters, rule.minLetters)
            else -> null
        }
    }

    private suspend fun createOrReuseJob(request: CustomizationJobRequest): CustomizationJob {
        val expected = expectedSlots(request)
        draftJobId?.let { id ->
            val existing = runCatching { CustomizationJson.parseJobEnvelope(call("GET", "/api/customization/jobs/$id")) }.getOrNull()
            if (existing != null && existing.status in setOf("draft", "uploading") &&
                existing.expectedAssets.map { it.kind to it.slot }.toSet() == expected &&
                draftJobUnitMac == request.glasses.unitMac
            ) {
                return existing
            }
            if (existing != null && existing.isActive) runCatching { call("DELETE", "/api/customization/jobs/$id") }
            draftJobId = null
        }
        return CustomizationJson.parseJobEnvelope(call("POST", "/api/customization/jobs", CustomizationJson.jobRequestBody(request)))
    }

    private fun expectedSlots(request: CustomizationJobRequest): Set<Pair<String, String>> =
        (1..(request.wakeSampleCount ?: 0)).map { "wake_sample" to wakeSlot(it) }.toSet() +
            request.toneSlots.map { "tone" to it }

    /** Reads every asset and checks the server's size limits (per kind and per job) before anything is sent. */
    private suspend fun buildUploads(request: CustomizationJobRequest, cfg: CustomizationConfig): List<CustomizationUpload> {
        val uploads = mutableListOf<CustomizationUpload>()
        if (request.wakePhrase != null) {
            takes.forEachIndexed { i, pcm ->
                val wav = WakeSampleAudio.toWav(pcm)
                if (wav.size > cfg.sampleMaxBytes) {
                    throw UploadTooLarge(getString(Res.string.i18n_custom_sample_too_large, i + 1, sizeLabel(cfg.sampleMaxBytes)))
                }
                uploads += CustomizationUpload("wake_sample", wakeSlot(i + 1), "audio/wav", wav, platform.sha256Hex(wav), WakeSampleAudio.durationMs(pcm))
            }
        }
        request.toneSlots.forEach { slot ->
            val (ref, contentType) = toneRefs.getValue(slot)
            val bytes = platform.readDocument(ref).bytes
            if (bytes.size > cfg.toneMaxBytes) {
                val label = cfg.toneSlots.firstOrNull { it.id == slot }?.label ?: CustomizationJson.slotLabel(slot)
                throw UploadTooLarge(getString(Res.string.i18n_custom_tone_file_too_large, label, sizeLabel(cfg.toneMaxBytes)))
            }
            uploads += CustomizationUpload("tone", slot, contentType ?: "audio/wav", bytes, platform.sha256Hex(bytes))
        }
        val total = uploads.sumOf { it.bytes.size.toLong() }
        if (total > cfg.jobMaxBytes) {
            throw UploadTooLarge(getString(Res.string.i18n_custom_job_too_large, sizeLabel(total), sizeLabel(cfg.jobMaxBytes)))
        }
        return uploads
    }

    /** Sends each asset straight to the relay; re-sending a slot replaces it. */
    private suspend fun uploadAll(jobId: String, uploads: List<CustomizationUpload>) {
        uploads.forEachIndexed { index, upload ->
            progress("Uploading ${index + 1} of ${uploads.size}…")
            val headers = buildMap {
                put(SHA256_HEADER, upload.sha256)
                upload.durationMs?.let { put(DURATION_HEADER, it.toString()) }
            }
            val result = withContext(io) {
                platform.apiBytes("PUT", "/api/customization/jobs/$jobId/assets/${upload.slot}", upload.contentType, headers, upload.bytes)
            }
            if (!result.ok) throw CustomizationJson.parseError(result.status, result.body)
        }
    }

    private suspend fun submitWithRetry(jobId: String, uploads: List<CustomizationUpload>): CustomizationJob {
        try {
            return CustomizationJson.parseJobEnvelope(call("POST", "/api/customization/jobs/$jobId/submit"))
        } catch (error: CustomizationApiError) {
            if (error.code != "assets_incomplete" || error.problemSlots.isEmpty()) throw error
            uploadAll(jobId, uploads.filter { it.slot in error.problemSlots })
            return CustomizationJson.parseJobEnvelope(call("POST", "/api/customization/jobs/$jobId/submit"))
        }
    }

    // ── Builds ──

    private suspend fun refreshJobs() {
        val jobs = CustomizationJson.parseJobList(call("GET", "/api/customization/jobs"))
        _state.update { it.copy(jobs = jobs.take(MAX_LISTED_JOBS).map(::jobUi)) }
    }

    override fun cancelJob(id: String) {
        viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
            effects.send(
                ScreenDialog(
                    title = getString(Res.string.i18n_custom_cancel_build_title),
                    message = getString(Res.string.i18n_custom_cancel_build_message),
                    positive = DialogButton(getString(Res.string.i18n_custom_cancel_build_confirm)) {
                        viewModelScope.launch {
                            runCatching {
                                call("DELETE", "/api/customization/jobs/$id")
                                if (draftJobId == id) draftJobId = null
                                refreshJobs()
                            }.onFailure { effects.toast(getString(Res.string.i18n_custom_could_not_cancel, it.message.toString())) }
                        }
                    },
                    negative = DialogButton(getString(Res.string.i18n_custom_keep)),
                ),
            )
        }
    }

    private fun startPolling() {
        if (pollJob?.isActive == true) return
        pollJob = viewModelScope.launch {
            while (isActive) {
                delay(POLL_MS)
                if (visible && _state.value.expanded && _state.value.jobs.any { it.active }) {
                    runCatching { refreshJobs() }
                }
            }
        }
    }

    // ── Install ──

    override fun installFirmware() {
        if (_state.value.installing) return
        viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
            effects.send(
                ScreenDialog(
                    title = getString(Res.string.i18n_custom_install_title),
                    message = getString(Res.string.i18n_custom_install_message),
                    positive = DialogButton(getString(Res.string.i18n_custom_choose_file)) { effects.send(PickCustomFirmware) },
                    negative = DialogButton(getString(Res.string.i18n_custom_not_now)),
                ),
            )
        }
    }

    /** The bundle picked first, waiting for its Wi-Fi `.swu` (HeyCyan LED-off and other Wi-Fi changes). */
    private var bundleAwaitingWifi: String? = null

    fun onFirmwarePicked(ref: String?) {
        if (ref == null) return
        bundleAwaitingWifi = null
        install(ref, null)
    }

    fun onWifiFirmwarePicked(ref: String?) {
        val bundle = bundleAwaitingWifi ?: return
        if (ref == null) {
            viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
                val status = getString(Res.string.i18n_custom_install_needs_wifi_file)
                _state.update { it.copy(installStatus = status) }
            }
            return
        }
        bundleAwaitingWifi = null
        install(bundle, ref)
    }

    private fun install(ref: String, wifiRef: String?) {
        viewModelScope.launch {
            val found = glasses ?: (withContext(io) { platform.detectGlasses() } as? GlassesDetection.Found)?.glasses?.also { glasses = it }
            if (found == null) {
                val status = getString(Res.string.i18n_custom_connect_glasses_first)
                _state.update { it.copy(installStatus = status) }
                return@launch
            }
            _state.update { it.copy(installing = true, installStatus = "Checking the firmware file…") }
            try {
                val message = withContext(io) {
                    platform.installFirmware(ref, found, { line -> _state.update { it.copy(installStatus = line) } }, wifiRef)
                }
                _state.update { it.copy(installStatus = message) }
            } catch (error: CancellationException) {
                throw error
            } catch (error: WifiFirmwareFileNeeded) {
                bundleAwaitingWifi = ref
                _state.update { it.copy(installStatus = WIFI_FILE_NEEDED) }
                effects.send(
                    ScreenDialog(
                        title = "Choose the Wi-Fi file",
                        message = WIFI_FILE_NEEDED,
                        positive = DialogButton("Choose file") { effects.send(PickCustomWifiFirmware) },
                        negative = DialogButton("Not now"),
                    ),
                )
            } catch (error: Throwable) {
                val status = getString(Res.string.i18n_custom_install_failed, error.message ?: getString(Res.string.i18n_pro_unknown_error))
                _state.update { it.copy(installStatus = status) }
            } finally {
                _state.update { it.copy(installing = false) }
            }
        }
    }

    // ── Helpers ──

    private suspend fun call(method: String, path: String, body: String? = null): String {
        val result = withContext(io) { platform.api(method, path, body) }
        if (!result.ok) throw CustomizationJson.parseError(result.status, result.body)
        return result.body
    }

    private fun progress(text: String) = _state.update { it.copy(progress = text) }

    /** Shows a string resource as the progress line (read right away unless reading it suspends). */
    private fun progress(text: StringResource, vararg args: Any) {
        viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) { progress(getString(text, *args)) }
    }

    /** A message as a string resource and its format arguments. */
    private class UiText(val res: StringResource, vararg val args: Any)

    private fun handleApiError(error: CustomizationApiError) {
        when (error.code) {
            "subscription_required", "subscription_expired" -> {
                _state.update {
                    it.copy(phase = CustomizationPhase.LOCKED, statusText = "Glasses customization needs an active Standard or Max plan.", progress = null)
                }
                val copy = subscriptionGateCopy(error.currentPlan.orEmpty(), "Glasses customization", "Glasses customization", "glasses customization")
                effects.send(
                    ScreenDialog(
                        title = copy.title,
                        message = copy.message,
                        positive = DialogButton(copy.actionLabel) { effects.send(OpenCustomizationUpgrade) },
                        negative = DialogButton("Not now"),
                    ),
                )
            }
            "verified_email_required" -> progress(Res.string.i18n_custom_verify_email_first)
            "active_job_exists" -> progress(Res.string.i18n_custom_build_in_progress)
            "customization_consent_required" -> {
                _state.update { it.copy(consentChecked = false) }
                progress(Res.string.i18n_custom_consent_changed)
                glasses?.let { found -> viewModelScope.launch { runCatching { loadConfig(found) } } }
            }
            "customization_disabled" -> progress(CustomizationJson.SERVICE_NOT_OPEN)
            "asset_too_large" -> {
                val max = error.maxBytes
                if (max != null) progress(Res.string.i18n_custom_server_file_too_large_max, sizeLabel(max))
                else progress(Res.string.i18n_custom_server_file_too_large)
            }
            "job_upload_limit" -> {
                val max = error.maxBytes
                if (max != null) progress(Res.string.i18n_custom_server_job_limit_size, sizeLabel(max))
                else progress(Res.string.i18n_custom_server_job_limit)
            }
            "sha256_mismatch" -> progress(Res.string.i18n_custom_file_damaged)
            "job_not_found", "invalid_job_status", "no_uploads_expected" -> {
                draftJobId = null
                progress(Res.string.i18n_custom_build_request_closed)
            }
            "unit_mac_required", "unit_mac_invalid" -> {
                draftJobId = null
                progress(UNIT_MAC_MISSING)
            }
            "accessibility_attestation_required" -> {
                _state.update { it.copy(accessibilityAttested = false, progress = ATTESTATION_MISSING) }
            }
            "rate_limited" -> progress(Res.string.i18n_custom_rate_limited)
            "missing_token", "invalid_token" -> progress(Res.string.i18n_custom_sign_in_first)
            else -> progress("${error.message} (${error.code})")
        }
        if (_state.value.phase == CustomizationPhase.LOADING) {
            _state.update { it.copy(phase = CustomizationPhase.IDLE, statusText = error.message) }
        }
    }

    companion object {
        const val UNIT_MAC_MISSING =
            "Could not read your glasses' Bluetooth address, so the build cannot be made for them. " +
                "Keep the glasses connected, tap Check glasses again, then send."
        const val ATTESTATION_MISSING =
            "The light and sound options are only for blind and low-vision users. Tick the declaration under them, then send again."
        const val COUNTRY_MISSING = "Type or choose the country where you'll use the glasses, under the light and sound options."
        const val WIFI_FILE_NEEDED =
            "This firmware also changes the Wi-Fi chip. Choose the Wi-Fi file (.swu) we sent you, by download link or as a " +
                "separate attachment. It is checked against this build before anything is installed."
        const val TAKE_MAX_MS = 3_300L
        const val QUIET_DBFS = -45.0
        const val POLL_MS = 30_000L
        const val MAX_LISTED_JOBS = 5
        const val SHA256_HEADER = "X-Content-SHA256"
        const val DURATION_HEADER = "X-Duration-Ms"

        fun wakeSlot(index: Int) = "wake_" + index.toString().padStart(2, '0')

        fun jobUi(job: CustomizationJob) = CustomizationJobUi(
            id = job.id,
            title = buildString {
                append("Build ").append(job.id.takeLast(8))
                job.wakePhrase?.let { append(" · “").append(it).append("”") }
                if (job.toneSlots.isNotEmpty()) append(" · ").append(job.toneSlots.size).append(" tones")
            },
            status = job.status,
            statusLabel = when (job.status) {
                "draft" -> "Draft"
                "uploading" -> "Uploading"
                "awaiting_accessibility_verification" -> "Waiting for accessibility check"
                "awaiting_base_firmware" -> "Waiting for firmware version review"
                "declined" -> "Declined"
                "queued" -> "Queued"
                "building" -> "Building and testing"
                "built" -> "Built, sending the email"
                "emailed" -> "Emailed: check your inbox"
                "gates_failed" -> "Did not pass our safety tests"
                "failed" -> "Failed"
                "cancelled" -> "Cancelled"
                else -> job.status
            },
            message = when (job.status) {
                // Own wording for the two states where a person must act: the user needs the code and the next step.
                "awaiting_accessibility_verification" -> accessibilityWaitMessage(job)
                "awaiting_base_firmware" ->
                    "We don't have your exact firmware version yet. A person reviews it and approves your build, then we email you."
                else -> job.statusMessage.ifBlank {
                    when (job.status) {
                        "declined" -> listOfNotNull(job.declineReason?.let { "Reason: ${it.trimEnd('.')}." }, "Your recordings were deleted.").joinToString(" ")
                        else -> ""
                    }
                }
            },
            active = job.isActive,
            requestCode = job.requestCode.takeIf { job.status == "awaiting_accessibility_verification" || job.status == "awaiting_base_firmware" },
            baseNote = job.baseBleFirmwareVersion?.takeIf { job.baseFirmwareStatus == "mapped" }?.let { base ->
                val from = job.bleFirmwareVersion?.let { " (an update from your $it)" }.orEmpty()
                "Built on firmware $base$from. Installing it updates your glasses to that version."
            },
        )

        fun accessibilityWaitMessage(job: CustomizationJob) =
            "Email proof of your visual impairment to ${job.supportEmail ?: CustomizationJson.SUPPORT_EMAIL} with your request code " +
                "${job.requestCode}. A person checks it before anything is built."

        /** Percent-encodes a query value (versions are `[A-Za-z0-9._-]`, so this is mostly a guard). */
        fun encodeQuery(value: String): String = buildString {
            value.encodeToByteArray().forEach { b ->
                val c = (b.toInt() and 0xFF).toChar()
                if (c.isLetterOrDigit() && c.code < 128 || c in "-._~") append(c)
                else append('%').append((b.toInt() and 0xFF).toString(16).uppercase().padStart(2, '0'))
            }
        }
    }
}

/** A client-side size check failed; the message is shown as is. */
private class UploadTooLarge(override val message: String) : Exception(message)
