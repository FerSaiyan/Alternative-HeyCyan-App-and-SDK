package com.fersaiyan.cyanbridge.shared.platform

import com.fersaiyan.cyanbridge.plugins.visualdiary.VisualDiaryConditions
import com.fersaiyan.cyanbridge.plugins.visualdiary.VisualDiaryNotes
import com.fersaiyan.cyanbridge.plugins.visualdiary.VisualDiaryPause
import com.fersaiyan.cyanbridge.plugins.visualdiary.VisualDiarySchedule
import com.fersaiyan.cyanbridge.plugins.visualdiary.VisualDiaryStep
import com.fersaiyan.cyanbridge.shared.dailyfacts.CandidateUserFactsStorage
import com.fersaiyan.cyanbridge.shared.devices.DeviceClass
import com.fersaiyan.cyanbridge.shared.diagnostics.DiagnosticEvents
import com.fersaiyan.cyanbridge.shared.diagnostics.DiagnosticSubsystem
import com.fersaiyan.cyanbridge.shared.format.formatLocalDate
import com.fersaiyan.cyanbridge.shared.generated.resources.*
import com.fersaiyan.cyanbridge.shared.glasses.GlassesSessionCoordinator
import com.fersaiyan.cyanbridge.shared.live.video.IosGlassesLiveVideo
import com.fersaiyan.cyanbridge.shared.prefs.MemoryPrefs
import com.fersaiyan.cyanbridge.shared.prefs.PluginPrefs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.getString

/**
 * Visual Diary on iPhone (Android: Tasker's timer, VisualDiaryCaptureCoordinator and AutoLoopVisualNoteGenerator). The app
 * keeps the time itself, so a picture comes late when iOS has suspended it; the glasses' Bluetooth messages wake it now
 * and then. Everything else goes first, also in the middle of a picture. A model on this iPhone describes the picture,
 * never the cloud, and the picture is not stored: those iOS refuses to describe now wait in memory for the app to open.
 * Main thread only.
 */
internal class IosVisualDiary(
    private val scope: CoroutineScope,
    private val selectedClass: () -> DeviceClass,
    private val glasses: () -> IosGlassesDevice,
    private val batteryPercent: () -> Int?,
    /** A question, Gemini Live, a recording or a listening plugin. */
    private val otherWork: () -> Boolean,
) : VisualDiaryHost {
    private class Picture(val jpeg: ByteArray, val takenAtMs: Long)

    private val memory get() = IosLocalAgentMemory.memory
    private val pictures = ArrayDeque<Picture>()
    private var schedule: VisualDiarySchedule? = null
    private var loop: Job? = null
    private var now: Job? = null
    private var lastFact = ""

    private val _status = MutableStateFlow("")
    override val status: StateFlow<String> = _status

    private fun conditions() = VisualDiaryConditions(
        connected = glasses().isLinked && glasses().canTakeAiPhoto,
        batteryPercent = batteryPercent(),
        // A locked memory vault would lose the sentence.
        busy = glassesBusy() || MemoryPrefs.VaultLock.locked.get(),
    )

    private fun glassesBusy() =
        otherWork() || !GlassesSessionCoordinator.canRunBackgroundCommand() || IosGlassesLiveVideo.state.value.holdsGlasses

    /** The switch in Plugins or the interval changed, or the app started. */
    override fun settingsChanged() {
        loop?.cancel()
        loop = null
        if (!PluginPrefs.VisualDiary.enabled.get()) {
            pictures.clear()
            scope.launch { show(Res.string.ios_more_diary_off) }
            return
        }
        schedule = VisualDiarySchedule(PluginPrefs.VisualDiary.intervalMinutes.get(), platformElapsedRealtimeMillis())
        loop = scope.launch {
            while (isActive) {
                step()
                delay(TICK_MS)
            }
        }
    }

    private suspend fun step() {
        if (!IosLocalModels.isActive || !IosLocalModels.selectedSeesPhotos) return show(Res.string.ios_more_diary_needs_model)
        describePictures()
        if (now?.isActive == true) return
        when (val step = schedule?.next(platformElapsedRealtimeMillis(), conditions()) ?: return) {
            VisualDiaryStep.Take -> take()
            is VisualDiaryStep.Wait -> showIdle((step.leftMs + 59_999L) / 60_000L)
            is VisualDiaryStep.Paused -> show(
                when (step.reason) {
                    VisualDiaryPause.NOT_CONNECTED -> Res.string.ios_more_diary_not_connected
                    VisualDiaryPause.LOW_BATTERY -> Res.string.ios_more_diary_low_battery
                    VisualDiaryPause.BUSY -> Res.string.ios_more_diary_busy
                },
            )
        }
    }

    override fun takeNow() {
        if (now?.isActive == true) return
        now = scope.launch {
            val state = conditions()
            when {
                !IosLocalModels.isActive || !IosLocalModels.selectedSeesPhotos -> show(Res.string.ios_more_diary_needs_model)
                !state.connected -> show(Res.string.ios_more_diary_not_connected)
                (state.batteryPercent ?: 100) <= VisualDiarySchedule.LOW_BATTERY_PERCENT -> show(Res.string.ios_more_diary_low_battery)
                state.busy -> show(Res.string.ios_more_diary_busy)
                else -> take()
            }
        }
    }

    private suspend fun take() {
        show(Res.string.ios_more_diary_taking)
        val background = IosBackgroundExecution.begin("visual diary")
        try {
            val device = glasses()
            val jpeg = try {
                photoUnlessNeeded(device)
            } finally {
                device.endLiveStills()
            }
            if (jpeg == null || jpeg.size < VisualDiaryNotes.MIN_PHOTO_BYTES) {
                val busy = glassesBusy()
                DiagnosticEvents.warn(DiagnosticSubsystem.QUESTION, "visual diary picture missing", mapOf("glasses" to selectedClass().name, "busy" to busy.toString()))
                return show(if (busy) Res.string.ios_more_diary_busy else Res.string.ios_more_diary_photo_failed)
            }
            if (pictures.size == MAX_WAITING) pictures.removeFirst()
            pictures.addLast(Picture(jpeg, platformCurrentTimeMillis()))
            describePictures()
        } finally {
            IosBackgroundExecution.end(background, "visual diary")
        }
    }

    /** The picture, given up as soon as anything else needs the glasses. */
    private suspend fun photoUnlessNeeded(device: IosGlassesDevice): ByteArray? = coroutineScope {
        val photo = async {
            try {
                device.captureLiveStill()
                    ?: (device.assistantHooks as? IosQuestionPhotoHooks)?.takeUnless { selectedClass() in ONE_TRY }?.newQuestionPhoto()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                PlatformLogger.w(TAG, "Diary picture failed: ${error.message}")
                null
            }
        }
        val guard = launch {
            while (!glassesBusy()) delay(GUARD_MS)
            PlatformLogger.i(TAG, "Diary picture given up: the glasses are needed")
            photo.cancel()
        }
        try {
            withTimeoutOrNull(PHOTO_TIMEOUT_MS) { photo.join() } ?: photo.cancel()
            if (photo.isCancelled) null else photo.await()
        } finally {
            guard.cancel()
        }
    }

    private suspend fun describePictures() {
        while (true) {
            val picture = pictures.firstOrNull() ?: return
            if (otherWork()) return
            val prompt = VisualDiaryNotes.prompt(PluginPrefs.VisualDiary.customPrompt.get())
            val reply = try {
                IosLocalModels.answerQuietly(prompt, picture.jpeg)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: IosLocalModels.OnDeviceModelWaits) {
                return
            } catch (_: IosLocalModels.QuietRunStopped) {
                return
            } catch (error: Throwable) {
                PlatformLogger.w(TAG, "Diary picture not described: ${error.message}")
                ""
            }
            // Cleared meanwhile when the diary was switched off.
            if (!pictures.remove(picture)) return
            val sentence = VisualDiaryNotes.sentence(reply) ?: continue
            val fact = VisualDiaryNotes.fact(sentence, picture.takenAtMs)
            CandidateUserFactsStorage(memory).append(formatLocalDate(picture.takenAtMs), listOf(fact))
            lastFact = fact
            PlatformLogger.i(TAG, "Diary sentence saved (${pictures.size} waiting)")
        }
    }

    private suspend fun showIdle(minutes: Long) {
        val lines = listOfNotNull(
            getString(Res.string.ios_more_diary_waiting, minutes.toString()),
            pictures.size.takeIf { it > 0 }?.let { getString(Res.string.ios_more_diary_open_app, it.toString()) },
            lastFact.takeIf { it.isNotEmpty() }?.let { getString(Res.string.ios_more_diary_last, it) },
        )
        _status.value = lines.joinToString("\n")
    }

    private suspend fun show(text: StringResource) {
        _status.value = getString(text)
    }

    private companion object {
        const val TAG = "IosVisualDiary"
        const val TICK_MS = 20_000L
        const val GUARD_MS = 100L
        const val PHOTO_TIMEOUT_MS = 40_000L
        const val MAX_WAITING = 8

        /** Their Live still is the same photo: a second request would only repeat the failure. */
        val ONE_TRY = setOf(DeviceClass.HEY_CYAN, DeviceClass.EYEVUE, DeviceClass.TUNEBUDS)
    }
}
