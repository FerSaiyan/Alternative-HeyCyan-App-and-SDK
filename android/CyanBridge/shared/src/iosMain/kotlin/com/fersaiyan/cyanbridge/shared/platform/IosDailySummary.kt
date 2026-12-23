package com.fersaiyan.cyanbridge.shared.platform

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.fersaiyan.cyanbridge.localagent.dailysummary.DailySummaryEngine
import com.fersaiyan.cyanbridge.localagent.dailysummary.DailySummaryHost
import com.fersaiyan.cyanbridge.localagent.dailysummary.DailySummaryNothingSaved
import com.fersaiyan.cyanbridge.localagent.dailysummary.DailySummaryPrefs
import com.fersaiyan.cyanbridge.localagent.dailysummary.DailySummaryProgress
import com.fersaiyan.cyanbridge.localagent.dailysummary.DailySummaryRunHistory
import com.fersaiyan.cyanbridge.shared.ai.BackgroundTextRoute
import com.fersaiyan.cyanbridge.shared.ai.BackgroundTextSkipped
import com.fersaiyan.cyanbridge.shared.ai.ChatMessage
import com.fersaiyan.cyanbridge.shared.ai.RelayClient
import com.fersaiyan.cyanbridge.shared.dailyfacts.CandidateUserFactsStorage
import com.fersaiyan.cyanbridge.shared.dailyfacts.DailyFactsStorage
import com.fersaiyan.cyanbridge.shared.dailyfacts.LocalAgentMemoryLayout
import com.fersaiyan.cyanbridge.shared.format.formatLocalDate
import com.fersaiyan.cyanbridge.shared.format.formatLocalDateTime
import com.fersaiyan.cyanbridge.shared.generated.resources.*
import com.fersaiyan.cyanbridge.shared.live.IosGeminiLive
import com.fersaiyan.cyanbridge.shared.ota.toHexText
import com.fersaiyan.cyanbridge.shared.prefs.MemoryPrefs
import com.fersaiyan.cyanbridge.shared.ui.SystemBackHandler
import com.fersaiyan.cyanbridge.shared.ui.UiMessage
import com.fersaiyan.cyanbridge.shared.ui.dialog.AppDialogs
import com.fersaiyan.cyanbridge.shared.ui.localagent.DailySummaryEstimate
import com.fersaiyan.cyanbridge.shared.ui.localagent.DailySummaryPlatform
import com.fersaiyan.cyanbridge.shared.ui.localagent.DailySummaryScreen
import com.fersaiyan.cyanbridge.shared.ui.localagent.DailySummaryViewModel
import com.fersaiyan.cyanbridge.shared.ui.localagent.DailySummaryWork
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.getString
import org.jetbrains.compose.resources.stringResource
import platform.BackgroundTasks.BGProcessingTaskRequest
import platform.BackgroundTasks.BGTask
import platform.BackgroundTasks.BGTaskScheduler
import platform.Foundation.NSBundle
import platform.Foundation.NSCalendar
import platform.Foundation.NSCalendarUnitHour
import platform.Foundation.NSDate
import platform.Foundation.dateWithTimeIntervalSinceNow
import platform.Foundation.timeIntervalSinceNow
import platform.darwin.dispatch_get_main_queue

/**
 * The daily summary on iPhone (Android: DailySummaryDestination, DailySummaryRegenerateWorker and the nightly batch) over
 * the shared [DailySummaryEngine]. iOS lets no app read the screen, so a summary is made of the day's confirmed facts, the
 * facts found in chats and glasses photos, and the day's notes. The button writes it now; overnight, iOS runs it when it
 * decides to, on the charger. Main thread only.
 */
@OptIn(ExperimentalForeignApi::class)
internal object IosDailySummary {
    private const val TAG = "IosDailySummary"
    private const val NIGHT_HOUR = 2
    private const val NOTE_CHARS = 400
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    var isOpen by mutableStateOf(false)
        private set

    fun open() { isOpen = true }

    fun close() { isOpen = false }

    val today: String get() = formatLocalDate(platformCurrentTimeMillis())
    val yesterday: String get() = formatLocalDate(platformCurrentTimeMillis() - DAY_MS)

    // ── Where it is written ──

    enum class Place { IPHONE, CLOUD, OWN_SERVER, NEEDS_MEMORY_CONSENT, NO_MODEL }

    /**
     * The provider that answers chats, never another one. The day's notes leave the iPhone (cloud, own server) only with
     * Settings ▸ Pro ▸ "Use my memory with cloud models", as with every question.
     */
    fun place(): Place = when {
        IosProRouting.isActive -> if (IosProSettingsStore.memoryForCloud) Place.CLOUD else Place.NEEDS_MEMORY_CONSENT
        IosRemoteModelSettings.isActive -> if (IosProSettingsStore.memoryForCloud) Place.OWN_SERVER else Place.NEEDS_MEMORY_CONSENT
        IosLocalModels.isActive -> Place.IPHONE
        else -> Place.NO_MODEL
    }

    private val relay by lazy { RelayClient(IosRelaySettings, IosHttpTransport) }
    private val memory get() = IosLocalAgentMemory.memory

    /** What the phone knows about a day, read before a run (the engine asks for it without waiting). */
    private var notes: Pair<String, List<String>>? = null

    private val host = object : DailySummaryHost {
        override val usesLocalProvider: Boolean get() = !IosProRouting.isActive

        override fun providerHint(): String = if (IosProRouting.isActive) "cli_relay" else "local_models"

        override fun route(): BackgroundTextRoute = when (place()) {
            Place.IPHONE, Place.OWN_SERVER -> BackgroundTextRoute.LOCAL
            Place.CLOUD -> BackgroundTextRoute.CLOUD
            Place.NEEDS_MEMORY_CONSENT, Place.NO_MODEL -> BackgroundTextRoute.SKIP
        }

        override fun ensureSeedFiles() = memory.ensureSeedFiles()

        override fun exists(path: String) = memory.files.exists(path)

        override fun read(path: String) = memory.readText(path)

        override fun write(path: String, text: String) = memory.writeText(path, text)

        override fun readScreenCaptureLines(date: String, maxLines: Int): List<String> = emptyList()

        override fun appendDraftFacts(date: String, facts: List<String>) = DailyFactsStorage(memory).appendDraft(date, facts)

        // Screen captures only (Android).
        override fun bulletPrompt() = ""

        override fun maxTokensPerBullet() = 0

        override suspend fun localReply(prompt: String, maxTokens: Int?, onToken: (String) -> Unit): String =
            if (IosRemoteModelSettings.isActive) {
                IosRemoteOpenAiClient.chat(listOf(ChatMessage("user", prompt)))
            } else {
                IosLocalModels.answerQuietly(prompt, onToken = onToken)
            }

        override suspend fun cloudReply(prompt: String) =
            relay.voiceQueryDetailed(prompt, modelOverride = IosProSettingsStore.requestsModel)

        override fun dayNotes(date: String): List<String> = notes?.takeIf { it.first == date }?.second.orEmpty()
    }

    private val engine = DailySummaryEngine(host) { text -> IosFamilyOtaDigests.sha256(text.encodeToByteArray()).toHexText() }

    private suspend fun readNotes(date: String) {
        val facts = DailyFactsStorage(memory).load(date).draft + CandidateUserFactsStorage(memory).load(date)
        // A locked vault hides the memory, so nothing of the day is used at all.
        val written = if (MemoryPrefs.VaultLock.locked.get()) {
            emptyList()
        } else {
            CyanBridgeServices.notesRepository.getAllNotes()
                .filter { formatLocalDate(it.createdAt) == date }
                .map { "${it.title}: ${it.content}".replace(Regex("\\s+"), " ").trim().take(NOTE_CHARS) }
        }
        notes = date to (facts + written).filter { it.isNotBlank() }
    }

    // ── Runs ──

    private val runs = mutableMapOf<String, MutableStateFlow<DailySummaryWork?>>()
    private var job: Job? = null

    /** The last run for [date] since the app started; null when there was none. */
    fun work(date: String): StateFlow<DailySummaryWork?> = runs.getOrPut(date) { MutableStateFlow(null) }

    fun start(date: String): Job {
        job?.cancel()
        val state = runs.getOrPut(date) { MutableStateFlow(null) }
        return scope.launch {
            state.value = DailySummaryWork(DailySummaryWork.State.RUNNING, percent = 1)
            state.value = try {
                run(date, state)
                DailySummaryWork(DailySummaryWork.State.SUCCEEDED)
            } catch (cancelled: CancellationException) {
                if (job === coroutineContext[Job]) state.value = null
                throw cancelled
            } catch (error: Throwable) {
                PlatformLogger.w(TAG, "Daily summary of $date not written: ${error.message} (${IosBackgroundExecution.describe()})")
                DailySummaryWork(DailySummaryWork.State.FAILED, error = getString(reason(error)))
            }
        }.also { job = it }
    }

    private suspend fun run(date: String, state: MutableStateFlow<DailySummaryWork?>) {
        PlatformLogger.i(TAG, "Daily summary of $date: ${place()}")
        when (place()) {
            Place.NO_MODEL, Place.NEEDS_MEMORY_CONSENT -> throw BackgroundTextSkipped(place().name)
            else -> Unit
        }
        readNotes(date)
        val progress = DailySummaryProgress.start(engine, host.providerHint(), date)
        val ticker = scope.launch {
            while (isActive) {
                state.value = progress.now(null)
                delay(500L)
            }
        }
        try {
            engine.generateAndStore(date).getOrThrow()
        } finally {
            ticker.cancel()
        }
    }

    private fun reason(error: Throwable) = when {
        error is DailySummaryNothingSaved -> Res.string.ios_more_summary_nothing
        place() == Place.NEEDS_MEMORY_CONSENT -> Res.string.ios_more_summary_needs_consent
        place() == Place.NO_MODEL -> Res.string.ios_more_summary_no_model
        error is IosLocalModels.OnDeviceModelWaits -> Res.string.ios_more_summary_needs_app
        error is IosLocalModels.QuietRunStopped -> Res.string.ios_more_summary_question_first
        else -> Res.string.i18n_agent_summary_regenerate_failed
    }

    fun platform(date: String) = object : DailySummaryPlatform {
        override fun readSummary(): String = memory.readText(LocalAgentMemoryLayout.dailySummary(date))
            // The seed text names Android's menus.
            .takeUnless { it.contains("(Generate from Settings") }.orEmpty()

        override fun lastGeneratedTime(): String? =
            DailySummaryPrefs.getLastGeneratedAtMs(date).takeIf { it > 0L }?.let { formatLocalDateTime(it).takeLast(5) }

        override fun remainingCooldownMs() = DailySummaryPrefs.remainingCooldownMs(date)

        override fun estimate(): DailySummaryEstimate {
            val estimate = DailySummaryRunHistory.estimate(host.providerHint(), engine.estimateInputTokensForDate(date))
            return DailySummaryEstimate(estimate.provider, estimate.expectedTotalMs, estimate.sampleCount)
        }

        override fun providerHint() = host.providerHint()

        override fun startRegeneration() { start(date) }

        override fun showMessage(message: UiMessage) = AppDialogs.toast(message.text, message.long)
    }

    // ── Overnight ──

    private val taskId: String get() = "${NSBundle.mainBundle.bundleIdentifier}.daily-summary"

    val overnight: Boolean get() = MemoryPrefs.DailySummary.overnight.get()

    fun setOvernight(on: Boolean) {
        MemoryPrefs.DailySummary.overnight.set(on)
        if (on) schedule() else BGTaskScheduler.sharedScheduler.cancelTaskRequestWithIdentifier(taskId)
    }

    fun registerOvernightTask() {
        val registered = BGTaskScheduler.sharedScheduler.registerForTaskWithIdentifier(taskId, usingQueue = dispatch_get_main_queue()) { task ->
            if (task != null) runOvernight(task)
        }
        if (!registered) PlatformLogger.w(TAG, "iOS refused the overnight task; is $taskId in Info.plist?")
        if (overnight) schedule()
    }

    private fun schedule() {
        val request = BGProcessingTaskRequest(taskId)
        request.requiresExternalPower = true
        request.requiresNetworkConnectivity = place() != Place.IPHONE
        request.earliestBeginDate = nextNight()
        val sent = BGTaskScheduler.sharedScheduler.submitTaskRequest(request, null)
        PlatformLogger.i(TAG, "Overnight summary ${if (sent) "planned" else "refused by iOS"}")
    }

    private fun nextNight(): NSDate {
        val calendar = NSCalendar.currentCalendar
        val now = NSDate()
        val midnight = calendar.startOfDayForDate(now)
        val tonight = midnight.dateByAdding(NIGHT_HOUR * 3600.0)
        return if (tonight.timeIntervalSinceNow > 0) tonight else tonight.dateByAdding(24 * 3600.0)
    }

    private fun NSDate.dateByAdding(seconds: Double): NSDate = NSDate.dateWithTimeIntervalSinceNow(timeIntervalSinceNow + seconds)

    /** Yesterday's summary, once, unless the user is talking to the glasses; iOS says when the time is up. */
    private fun runOvernight(task: BGTask) {
        schedule()
        val date = yesterday
        val written = DailySummaryPrefs.getLastGeneratedAtMs(date).let { it > 0L && formatLocalDate(it) > date }
        if (!overnight || written || IosGeminiLive.isRunning || IosLocalModels.isBusy) {
            task.setTaskCompletedWithSuccess(true)
            return
        }
        // iOS may have started the app only for this: the notes and models come with its controller.
        IosAppHost.controller()
        PlatformLogger.i(TAG, "Overnight summary started at hour ${NSCalendar.currentCalendar.component(NSCalendarUnitHour, fromDate = NSDate())}")
        val run = start(date)
        var ended = false
        fun end(success: Boolean) {
            if (ended) return
            ended = true
            task.setTaskCompletedWithSuccess(success)
        }
        task.expirationHandler = {
            PlatformLogger.w(TAG, "Overnight summary stopped: iOS needs the time")
            run.cancel()
            end(false)
        }
        run.invokeOnCompletion { scope.launch { end(work(date).value?.state == DailySummaryWork.State.SUCCEEDED) } }
    }

    private const val DAY_MS = 86_400_000L
}

@Composable
internal fun IosDailySummaryScreen() {
    SystemBackHandler { IosDailySummary.close() }
    var date by remember { mutableStateOf(IosDailySummary.today) }
    key(date) {
        val viewModel = remember { DailySummaryViewModel(IosDailySummary.platform(date)) }
        LaunchedEffect(viewModel) {
            var first = true
            IosDailySummary.work(date).collect { work ->
                // A run that ended before the screen opened is already in the text.
                if (!first || work?.state == DailySummaryWork.State.RUNNING) viewModel.onWork(work)
                first = false
            }
        }
        DailySummaryScreen(
            title = stringResource(Res.string.ios_more_daily_summary),
            path = stringResource(placeText()),
            status = if (viewModel.isRegenerating || viewModel.status.isNotBlank()) viewModel.status else date,
            summary = viewModel.summary,
            isBusy = viewModel.isRegenerating,
            progress = viewModel.progress,
            progressTitle = viewModel.progressTitle,
            progressDetail = viewModel.progressDetail,
            onRefresh = viewModel::refresh,
            onRegenerate = viewModel::regenerate,
            onShare = { if (viewModel.summary.isNotBlank()) IosChatPlatform.shareText(viewModel.summary) },
            onBack = IosDailySummary::close,
            options = { Options(date, onDate = { date = it }) },
        )
    }
}

private fun placeText() = when (IosDailySummary.place()) {
    IosDailySummary.Place.IPHONE -> Res.string.ios_more_summary_on_iphone
    IosDailySummary.Place.CLOUD -> Res.string.ios_more_summary_in_cloud
    IosDailySummary.Place.OWN_SERVER -> Res.string.ios_more_summary_on_server
    IosDailySummary.Place.NEEDS_MEMORY_CONSENT -> Res.string.ios_more_summary_needs_consent
    IosDailySummary.Place.NO_MODEL -> Res.string.ios_more_summary_no_model
}

@Composable
private fun Options(date: String, onDate: (String) -> Unit) {
    var overnight by remember { mutableStateOf(IosDailySummary.overnight) }
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(date == IosDailySummary.today, { onDate(IosDailySummary.today) }, { Text(stringResource(Res.string.ios_more_summary_today)) })
            FilterChip(date == IosDailySummary.yesterday, { onDate(IosDailySummary.yesterday) }, { Text(stringResource(Res.string.ios_more_summary_yesterday)) })
        }
        Row(
            modifier = Modifier.fillMaxWidth().toggleable(overnight, role = Role.Switch) {
                overnight = it
                IosDailySummary.setOvernight(it)
            },
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text(stringResource(Res.string.ios_more_summary_overnight), style = MaterialTheme.typography.bodyLarge)
                Text(
                    stringResource(Res.string.ios_more_summary_overnight_note),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Switch(checked = overnight, onCheckedChange = null)
        }
    }
}
