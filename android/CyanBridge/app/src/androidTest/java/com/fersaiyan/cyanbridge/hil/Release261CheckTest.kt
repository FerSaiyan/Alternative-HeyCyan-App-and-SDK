package com.fersaiyan.cyanbridge.hil

import android.accessibilityservice.AccessibilityServiceInfo
import android.app.ActivityManager
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.fersaiyan.cyanbridge.BuildConfig
import com.fersaiyan.cyanbridge.MainActivity
import com.fersaiyan.cyanbridge.agent.LocalAgentPrefs
import com.fersaiyan.cyanbridge.agent.ProSubscriptionPrefs
import com.fersaiyan.cyanbridge.agent.ProSubscriptionServerPrefs
import com.fersaiyan.cyanbridge.ai.image.GlassesQuestionTestHooks
import com.fersaiyan.cyanbridge.ai.router.AiProviderPrefs
import com.fersaiyan.cyanbridge.ai.router.AiProviderType
import com.fersaiyan.cyanbridge.ai.router.FreeCloudRoute
import com.fersaiyan.cyanbridge.ai.router.QuestionRoutingPrefs
import com.fersaiyan.cyanbridge.ai.speaker.EnrollmentInfo
import com.fersaiyan.cyanbridge.ai.speaker.SpeakerModelStore
import com.fersaiyan.cyanbridge.ai.speaker.SpeakerModels
import com.fersaiyan.cyanbridge.ai.speaker.VoiceProfile
import com.fersaiyan.cyanbridge.glasses.GlassesLinkState
import com.fersaiyan.cyanbridge.localmodels.catalog.LocalModelCatalogRepository
import com.fersaiyan.cyanbridge.localmodels.device.DeviceCapabilityService
import com.fersaiyan.cyanbridge.localmodels.download.ModelDownloadForegroundService
import com.fersaiyan.cyanbridge.localmodels.readiness.LocalModelReadinessMonitor
import com.fersaiyan.cyanbridge.localmodels.readiness.PhoneSpeed
import com.fersaiyan.cyanbridge.localmodels.readiness.WeakPhoneNotice
import com.fersaiyan.cyanbridge.localmodels.residency.ModelResidency
import com.fersaiyan.cyanbridge.localmodels.session.LocalChatSessionManager
import com.fersaiyan.cyanbridge.localmodels.storage.InstalledLocalModel
import com.fersaiyan.cyanbridge.localmodels.storage.LocalModelStorageRepository
import com.fersaiyan.cyanbridge.plugins.PluginQuestionPause
import com.fersaiyan.cyanbridge.plugins.livecaptionrelay.LiveCaptionRelayNotificationHelper
import com.fersaiyan.cyanbridge.plugins.livecaptionrelay.LiveCaptionRelayPreferences
import com.fersaiyan.cyanbridge.plugins.livecaptionrelay.LiveCaptionRelayService
import com.fersaiyan.cyanbridge.shared.assistant.SpokenConversation
import com.fersaiyan.cyanbridge.shared.glasses.AiWakeWordRoute
import com.fersaiyan.cyanbridge.shared.glasses.GlassesAssistantMode
import com.fersaiyan.cyanbridge.shared.localmodels.FreeCloudFallback
import com.fersaiyan.cyanbridge.shared.localmodels.WeakPhone
import com.fersaiyan.cyanbridge.shared.prefs.AppPrefs
import com.fersaiyan.cyanbridge.shared.prefs.AssistantPrefs
import com.fersaiyan.cyanbridge.shared.prefs.PluginPrefs
import com.fersaiyan.cyanbridge.shared.prefs.get
import com.fersaiyan.cyanbridge.shared.prefs.set
import com.fersaiyan.cyanbridge.shared.prefs.store
import com.fersaiyan.cyanbridge.shared.settings.AgentProviderType
import com.fersaiyan.cyanbridge.shared.settings.QuestionRoutingMode
import com.fersaiyan.cyanbridge.shared.ui.onboarding.starterModelChoices
import com.fersaiyan.cyanbridge.ui.OnboardingFeatureDestination
import com.fersaiyan.cyanbridge.ui.nav.AppRoute
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Collections
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/**
 * CyanBridge 2.6.1 pre-release check on a real 4 GB phone (owner request 2026-12-08; moto g05 on Device Run).
 * Records evidence and does not assert: every check becomes a `check` line (name, pass, details) in rc_results.jsonl,
 * with screenshots and logcat excerpts next to it.
 *
 * [weakPhoneFlow]: the onboarding model step at this RAM tier, the first preparation ("Optimizing…") with its speed
 * probe, the weak-phone screen, "Use free cloud questions" (no model load on glasses connect, app foreground or a
 * question press), free cloud questions against an in-process stub relay (counted, follow-up token, then the 402
 * free_cloud_daily_limit: the model warms at once and the next question is local), Settings > Local models' switch,
 * and "Use the on-phone AI anyway".
 * [pluginsAndVoiceProfile]: Live Captions on Local Models (Gemma audio on 4 GB) with fixture speech fed through the
 * plugin microphone hook, paused and resumed around a glasses question, stopped during a pause; then "Answer only my
 * voice" enrolled from public LibriSpeech clips: the wearer is answered, another speaker is blocked without a model call.
 *
 * Arguments: rc_dir (fixtures/, spk/, ls/), rc_model, rc_sha, rc_out, rc_limit (stub free questions, default 2).
 * The stub relay runs on 127.0.0.1 in this process; nothing reaches the production relay (relay URL and API token are
 * replaced for the test; no account is created).
 */
@RunWith(AndroidJUnit4::class)
class Release261CheckTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context: Context get() = instrumentation.targetContext
    private val args get() = InstrumentationRegistry.getArguments()
    private val t0 = SystemClock.elapsedRealtime()
    private lateinit var outDir: File
    private lateinit var results: File
    private lateinit var stageDir: File
    private lateinit var model: InstalledLocalModel
    private var scenario: ActivityScenario<MainActivity>? = null
    private val events = LinkedBlockingQueue<Triple<Long, String, String>>()
    /** plugin_mic open/closed (PluginSpeechSource), kept apart from the question events. */
    private val micEvents = Collections.synchronizedList(mutableListOf<Pair<Long, String>>())
    private val residency = Collections.synchronizedList(mutableListOf<String>())
    private var memory: MemoryWatch? = null
    private var stub: StubRelay? = null
    private val shots = AtomicInteger()

    private val dir: String get() = args.getString("rc_dir") ?: "/data/local/tmp/es"

    @Before
    fun setUp() {
        val external = checkNotNull(context.getExternalFilesDir(null))
        outDir = File(args.getString("rc_out") ?: File(external, "rc-results").path).apply { mkdirs() }
        results = File(outDir, "rc_results.jsonl")
        stageDir = File(external, "rc-in").apply { mkdirs() }
        listOf("android.permission.RECORD_AUDIO", "android.permission.POST_NOTIFICATIONS").forEach {
            shell("pm grant ${context.packageName} $it")
        }
        shell("appops set ${context.packageName} SYSTEM_ALERT_WINDOW allow")
        shell("dumpsys deviceidle whitelist +${context.packageName}")
        runCatching { shell("logcat -G 16M") }
        instrumentation.uiAutomation.serviceInfo = instrumentation.uiAutomation.serviceInfo.apply {
            flags = flags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS or AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS
        }
        emit("device", "model" to android.os.Build.MODEL, "device" to android.os.Build.DEVICE, "sdk" to android.os.Build.VERSION.SDK_INT,
            "soc" to "${android.os.Build.SOC_MANUFACTURER}|${android.os.Build.SOC_MODEL}", "debug" to BuildConfig.DEBUG,
            "version_name" to BuildConfig.VERSION_NAME, "ram_tier_gb" to DeviceCapabilityService.ramTierGb(context),
            "mem_total_mb" to memInfo().totalMem / 1_048_576)
        memory = MemoryWatch(context).also { it.start() }
        ModelResidency.listener = { e, i, a ->
            residency += "${elapsed()} $e->$a loaded=${i.loaded} deferred=${i.loadDeferred} glasses=${i.glassesConnected} busy=${i.busy}"
        }
        GlassesQuestionTestHooks.events = { event, detail ->
            println("RC_FLOW event=$event detail=${detail.replace("\n", " ").take(200)}")
            if (event == "plugin_mic") micEvents += (SystemClock.elapsedRealtime() - t0) to detail
            else events += Triple(SystemClock.elapsedRealtime(), event, detail)
        }
    }

    @After
    fun tearDown() {
        runCatching { GlassesLinkState.report(GlassesLinkState.Source.TEST, false) }
        runCatching { LiveCaptionRelayService.stop(context) }
        GlassesQuestionTestHooks.reset()
        ModelResidency.listener = null
        SpokenConversation.reset()
        stub?.close()
        memory?.let { m ->
            m.stop()
            emit("memory", "summary" to m.json())
        }
        emit("residency_log", "lines" to JSONArray(residency.toList()))
        emit("stability", "lmk" to lmkLines(), "fatal" to logLines("FATAL EXCEPTION|AndroidRuntime: Process|ANR in|am_anr|am_crash"),
            "own_process_killed" to logLines("am_kill.*${context.packageName}|lowmemorykiller.*${context.packageName}").length())
        saveLogcat("logcat_end.txt")
        // After the evidence: ActivityScenario.close() can throw once the activity was restarted with am start.
        runCatching { scenario?.close() }
        runCatching { runBlocking { LocalChatSessionManager.unload() } }
    }

    // ------------------------------------------------------------------------------------------- weak-phone flow

    @Test
    fun weakPhoneFlow() = runBlocking<Unit> {
        // 1a. Onboarding's model step at this RAM tier (before any model is installed).
        val tier = DeviceCapabilityService.ramTierGb(context)
        val choices = starterModelChoices(tier)
        val recommended = LocalModelCatalogRepository.recommendedStarterForRam(tier)?.id
        emit("onboarding_choices", "tier" to tier, "recommended" to recommended,
            "choices" to JSONArray(choices.map { JSONObject(mapOf("id" to it.id, "title" to it.title, "description" to it.description, "enabled" to it.enabled)) }))
        val gemma = choices.firstOrNull { it.id == "gemma4-e2b-it-litert" }
        val qwen = choices.firstOrNull { it.id.startsWith("qwen3.5-0.8b") }
        check("onboarding_gemma_recommended", gemma != null && gemma.enabled && gemma.title.endsWith("- Recommended") && recommended == gemma.id,
            "gemma=${gemma?.title} enabled=${gemma?.enabled} recommended=$recommended")
        check("onboarding_gemma_first", choices.firstOrNull()?.id == "gemma4-e2b-it-litert", "order=${choices.map { it.id }}")
        check("onboarding_qwen_text", qwen?.description?.startsWith(QWEN_TEXT) == true, "qwen=${qwen?.id} text=${qwen?.description?.lineSequence()?.firstOrNull()}")
        prefs { putBoolean("onboarding_completed", true); putBoolean("battery_opt_guide_suppress", true) }
        context.startActivity(OnboardingFeatureDestination.stepIntent(context, 1).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        SystemClock.sleep(4_000)
        val onboardingTexts = uiTexts()
        screenshot("onboarding_model_step")
        emit("onboarding_screen", "texts" to JSONArray(onboardingTexts))
        if (scroll()) { SystemClock.sleep(800); screenshot("onboarding_model_step_scrolled"); emit("onboarding_screen_scrolled", "texts" to JSONArray(uiTexts())) }
        check("onboarding_screen_shows_recommended", (onboardingTexts + uiTexts()).any { it.contains("Gemma 4 E2B - Fast - Recommended") },
            "a11y texts on the model step")
        check("onboarding_screen_shows_qwen_text", (onboardingTexts + uiTexts()).any { it.contains(QWEN_TEXT) }, "a11y texts on the model step")
        shell("input keyevent KEYCODE_HOME")
        SystemClock.sleep(1_500)

        // App setup as after onboarding with Gemma chosen; the stub relay instead of production.
        baseSetup(stubLimit = args.getString("rc_limit")?.toInt() ?: 2)
        // The glasses screen is open before the model arrives (as during onboarding's download): opening the app with a
        // model that is not prepared yet races the residency warm-up (rc1: the preparation deferred itself, no probe).
        scenario = ActivityScenario.launch(MainActivity::class.java)
        SystemClock.sleep(5_000)
        dismissOverlays("app_open")
        stageModel()

        // 1b. First preparation as the download service runs it after a download, with the glasses screen in front.
        val prepStart = SystemClock.elapsedRealtime()
        val phases = Collections.synchronizedList(mutableListOf<String>())
        val phaseWatch = thread(name = "rc-phase") {
            var last = ""
            while (!Thread.currentThread().isInterrupted) {
                val s = ModelDownloadForegroundService.state.value
                val now = "${s.phase}|${s.statusMessage}"
                if (now != last) { phases += "${(SystemClock.elapsedRealtime() - prepStart)} $now"; last = now }
                try { Thread.sleep(100) } catch (_: InterruptedException) { break }
            }
        }
        ModelDownloadForegroundService.startPreparation(context, model.id)
        val started = waitUntil(15_000) { ModelDownloadForegroundService.state.value.phase != IDLE }
        emit("preparation_started", "started" to started, "loaded_at_start" to loadedPath())
        SystemClock.sleep(4_000)
        screenshot("optimizing")
        emit("optimizing_notification", "texts" to JSONArray(notificationTexts()))
        // The weak-phone screen appears after the speed probe (the model is still loaded until the step finishes).
        val dialogShown = waitForText(WEAK_TITLE, 420_000)
        val dialogAt = SystemClock.elapsedRealtime() - prepStart
        val probe = PhoneSpeed.result(context, model.id)
        val verdict = PhoneSpeed.verdict(context, model.id)
        emit("speed_probe", "probe" to probe?.encode(), "class" to verdict?.speedClass?.key, "voice_ms" to verdict?.voiceMs,
            "photo_ms" to verdict?.photoMs, "photo_measured" to verdict?.photoMeasured, "prefill_tok_s" to probe?.prefillTokPerS,
            "decode_tok_s" to probe?.decodeTokPerS, "dialog_after_ms" to dialogAt)
        check("speed_class_too_slow", verdict?.speedClass?.key == "too_slow", "class=${verdict?.speedClass?.key} voice=${verdict?.voiceMs} photo=${verdict?.photoMs}")
        check("weak_phone_screen_shown", dialogShown, "after ${dialogAt} ms from the app open")
        val dialogTexts = uiTexts()
        screenshot("weak_phone_screen")
        val expectedBody = verdict?.photoMs?.let { photo ->
            "Your phone has ${WeakPhone.ramGb(tier)} GB of memory and an older processor. Here the on-phone AI takes about " +
                "${WeakPhone.voiceSeconds(verdict.voiceMs)} seconds to answer a question, and about ${WeakPhone.photoSeconds(photo)} seconds " +
                "when it needs a photo. You can use our cloud AI instead: ${FreeCloudFallback.DAILY_FREE_QUESTIONS} free questions a day, and " +
                "Gemini Live. You can still use the on-phone AI if you prefer to keep everything on your phone. For fast, private on-phone " +
                "AI, a used Galaxy S24 or S24 Ultra answers in about 2 seconds, and in 4 seconds with a photo."
        }
        emit("weak_phone_screen", "texts" to JSONArray(dialogTexts), "expected_body" to expectedBody, "app_body" to WeakPhoneNotice.body(context, model.id))
        check("weak_phone_text", expectedBody != null && dialogTexts.any { it == expectedBody } && dialogTexts.any { it == WEAK_TITLE } &&
            dialogTexts.any { it == USE_CLOUD } && dialogTexts.any { it == USE_LOCAL }, "ram=${WeakPhone.ramGb(tier)} N=${FreeCloudFallback.DAILY_FREE_QUESTIONS}")
        check("weak_phone_n_is_10", FreeCloudFallback.DAILY_FREE_QUESTIONS == 10, "N=${FreeCloudFallback.DAILY_FREE_QUESTIONS}")

        // 2a. "Use free cloud questions".
        val clicked = click(USE_CLOUD)
        if (!clicked) WeakPhoneNotice.setChoice(context, com.fersaiyan.cyanbridge.shared.localmodels.WeakPhoneChoice.CLOUD,
            com.fersaiyan.cyanbridge.shared.localmodels.WeakPhoneChoiceSource.POPUP)
        val prepDone = waitUntil(300_000) { ModelDownloadForegroundService.state.value.phase == IDLE }
        val prepMs = SystemClock.elapsedRealtime() - prepStart
        phaseWatch.interrupt()
        emit("preparation", "done" to prepDone, "total_ms" to prepMs, "phases" to JSONArray(phases.toList()),
            "fingerprint" to AgentPrefsAccess.fingerprint(context, model.id), "readiness" to LocalModelReadinessMonitor.current(context).toString())
        check("preparation_completes", prepDone && AgentPrefsAccess.fingerprint(context, model.id).isNotBlank(), "total ${prepMs} ms, phases=${phases.size}")
        check("cloud_choice_stored", WeakPhoneNotice.choice(context)?.key == "cloud" && WeakPhoneNotice.choiceSource(context)?.key == "popup",
            "clicked=$clicked choice=${WeakPhoneNotice.choice(context)?.key} source=${WeakPhoneNotice.choiceSource(context)?.key}")
        val unloadedAfterChoice = waitUntil(20_000) { loadedPath() == null }
        check("cloud_choice_unloads", unloadedAfterChoice, "loaded=${loadedPath()} deferred=${FreeCloudRoute.loadDeferred(context)} active=${FreeCloudRoute.active(context)}")
        screenshot("after_cloud_choice")

        // 2b. No load on glasses connect, app foreground or a question press.
        val watch = LoadWatch()
        GlassesLinkState.report(GlassesLinkState.Source.TEST, true)
        SystemClock.sleep(20_000)
        check("connect_no_load", watch.loads() == 0 && loadedPath() == null, watch.describe())
        shell("input keyevent KEYCODE_HOME")
        SystemClock.sleep(4_000)
        shell("am start -n ${context.packageName}/${MainActivity::class.java.name}")
        SystemClock.sleep(15_000)
        check("foreground_no_load", watch.loads() == 0 && loadedPath() == null && residency.any { it.contains("AppForeground") }, watch.describe())
        runCatching { ModelResidency.handleNow(com.fersaiyan.cyanbridge.localmodels.residency.ResidencyEvent.Tick) }

        // 3. Free cloud questions against the stub relay.
        QuestionRoutingPrefs.setMode(context, QuestionRoutingMode.SMART)
        AssistantPrefs.WakeWord.route[context] = AiWakeWordRoute.VOICE_QUESTION
        SpokenConversation.reset()
        // The first free question after install: the relay's audio-capable model list was never fetched (the app
        // fetches it at this question's start, without waiting).
        val listBefore = audioCapableList()
        val q0 = ask(listOf(clip("q2_capital")), replies = 1, during = { offerDuringAsk() })
        SystemClock.sleep(3_000)
        emit("free_q0_first_after_install", "result" to q0.json(), "stub" to stub!!.drain(), "audio_list_before" to listBefore,
            "audio_list_after" to audioCapableList(), "load_requests" to watch.loads(), "loaded" to loadedPath())
        check("first_free_question_cloud", q0.events.any { it.second == "provider_request" && it.third.contains("PRO_SUBSCRIPTION") } && watch.loads() == 0,
            "provider=${q0.events.firstOrNull { it.second == "provider_request" }?.third} loads=${watch.loads()} list ${listBefore}->${audioCapableList()} spoken=${q0.spoken}")
        dismissOverlays("after_q0")
        if (loadedPath() != null) {
            runCatching { LocalChatSessionManager.unload() }
            waitUntil(20_000) { loadedPath() == null }
        }
        stub!!.counted = 0
        val watchQ = LoadWatch()
        SpokenConversation.reset()
        val q1 = ask(listOf(clip("q2_capital")), replies = 1, during = { offerDuringAsk() })
        emit("free_q1", "result" to q1.json(), "stub" to stub!!.drain())
        check("press_free_cloud_route", q1.replies.isNotEmpty() && stub!!.counted >= 1, "stub counted=${stub!!.counted} reply=${q1.replies.firstOrNull()}")
        check("press_no_load", watchQ.loads() == 0 && loadedPath() == null, watchQ.describe())
        // A follow-up inside the conversation window: the follow-up token goes back and the stub does not count it.
        SpokenConversation.reset()
        val countedBefore = stub!!.counted
        val chain = ask(listOf(clip("q2_capital"), clip("q2_octopus")), replies = 2)
        val chainLog = stub!!.drain()
        emit("free_followup", "result" to chain.json(), "stub" to chainLog)
        val questionRequests = (0 until chainLog.length()).map { chainLog.getJSONObject(it) }.filter { it.optBoolean("question") }
        check("followup_token_sent_not_counted",
            questionRequests.size >= 2 && questionRequests.drop(1).all { it.optBoolean("followup_valid") && !it.optBoolean("counted") } &&
                stub!!.counted == countedBefore + 1,
            "requests=${questionRequests.map { "counted=${it.optBoolean("counted")} token=${it.optBoolean("followup_header")}" }} counted ${countedBefore}->${stub!!.counted}")
        check("followup_no_load", watchQ.loads() == 0 && loadedPath() == null, watchQ.describe())

        // 3b. Today's free questions used up: the stub answers 402 free_cloud_daily_limit.
        SpokenConversation.reset()
        val limitAt = SystemClock.elapsedRealtime()
        val q402 = ask(listOf(clip("q2_boil")), replies = 0, idleMs = 8_000)
        val loadedAfterLimit = waitUntil(240_000) { loadedPath() != null }
        val loadedMs = SystemClock.elapsedRealtime() - limitAt
        SystemClock.sleep(3_000)
        emit("free_limit", "result" to q402.json(), "stub" to stub!!.drain(), "limit_day" to AppPrefs.Main.store(context)[AppPrefs.Main.freeCloudLimitDay],
            "loaded_after_ms" to loadedMs, "active" to FreeCloudRoute.active(context), "deferred" to FreeCloudRoute.loadDeferred(context))
        check("limit_spoken_local_line", q402.spoken.any { it.contains("Ask again and the AI on your phone answers") }, "spoken=${q402.spoken}")
        check("limit_warms_model", loadedAfterLimit && residency.any { it.contains("FreeCloudLimitReached->Warm") }, "loaded ${loadedMs} ms after the press of the limited question")
        // Wait for the warm-up's prime before the next question (logcat "Warm: loaded in").
        SystemClock.sleep(10_000)
        SpokenConversation.reset()
        val requestsBefore = stub!!.requests
        val local = ask(listOf(clip("q2_capital")), replies = 1)
        emit("after_limit_local", "result" to local.json(), "stub" to stub!!.drain())
        check("after_limit_answers_locally", local.replies.isNotEmpty() && stub!!.requests == requestsBefore && local.events.any { it.second == "provider_request" },
            "reply=${local.replies.firstOrNull()} stubRequests ${requestsBefore}->${stub!!.requests} pressToReplyMs=${local.firstReplyMs}")
        saveLogcat("logcat_free_cloud.txt")

        // 2c. Settings > Local models: the weak-phone card, its switch shows the choice and defers too.
        AppPrefs.Main.store(context)[AppPrefs.Main.freeCloudLimitDay] = "" // a new UTC day
        GlassesLinkState.report(GlassesLinkState.Source.TEST, false)
        dismissOverlays("before_settings")
        context.startActivity(AppRoute.LOCAL_MODELS.intent(context).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        SystemClock.sleep(4_000)
        dismissOverlays("settings")
        scrollTo(WEAK_TITLE)
        SystemClock.sleep(800)
        screenshot("settings_card_cloud")
        val switchOn = switchState()
        emit("settings_card", "texts" to JSONArray(uiTexts()), "switch_checked" to switchOn)
        check("settings_card_shows_cloud", switchOn == true && uiTexts().any { it == WEAK_TITLE }, "switch=$switchOn")
        val toggledOff = toggleSwitch()
        SystemClock.sleep(1_500)
        screenshot("settings_card_local")
        check("settings_switch_off_local", toggledOff && WeakPhoneNotice.choice(context)?.key == "local" && WeakPhoneNotice.choiceSource(context)?.key == "settings",
            "choice=${WeakPhoneNotice.choice(context)?.key} source=${WeakPhoneNotice.choiceSource(context)?.key} switch=${switchState()}")
        if (loadedPath() == null) {
            // Make sure the model is loaded, so the switch's deferral has something to unload.
            runCatching { com.fersaiyan.cyanbridge.localmodels.provider.LocalModelsProvider().prepareSelectedModel(context) }
        }
        val toggledOn = toggleSwitch()
        SystemClock.sleep(1_500)
        screenshot("settings_card_cloud_again")
        val settingsUnload = waitUntil(30_000) { loadedPath() == null }
        check("settings_switch_on_defers", toggledOn && WeakPhoneNotice.choice(context)?.key == "cloud" && WeakPhoneNotice.choiceSource(context)?.key == "settings" &&
            FreeCloudRoute.loadDeferred(context) && settingsUnload,
            "deferred=${FreeCloudRoute.loadDeferred(context)} unloaded=$settingsUnload switch=${switchState()}")
        val watch2 = LoadWatch()
        GlassesLinkState.report(GlassesLinkState.Source.TEST, true)
        SystemClock.sleep(20_000)
        check("settings_cloud_connect_no_load", watch2.loads() == 0 && loadedPath() == null, watch2.describe())
        GlassesLinkState.report(GlassesLinkState.Source.TEST, false)
        shell("input keyevent KEYCODE_BACK")
        SystemClock.sleep(2_000)

        // 2d. "Use the on-phone AI anyway": the screen again (no answer stored), then today's loading.
        AssistantPrefs.QuestionRouting.weakPhoneChoice[context] = ""
        AssistantPrefs.QuestionRouting.weakPhoneChoiceSource[context] = ""
        runCatching { LocalChatSessionManager.unload() }
        shell("am start -n ${context.packageName}/${MainActivity::class.java.name}")
        SystemClock.sleep(3_000)
        dismissOverlays("before_screen_again")
        WeakPhoneNotice.afterSpeedProbe(context, model.id) { com.fersaiyan.cyanbridge.ai.questions.GlassesQuestions.get(context).host?.activity }
        val again = waitForText(USE_LOCAL, 20_000)
        screenshot("weak_phone_screen_again")
        val clickedLocal = again && click(USE_LOCAL)
        if (!clickedLocal) WeakPhoneNotice.setChoice(context, com.fersaiyan.cyanbridge.shared.localmodels.WeakPhoneChoice.LOCAL,
            com.fersaiyan.cyanbridge.shared.localmodels.WeakPhoneChoiceSource.POPUP)
        SystemClock.sleep(1_000)
        check("local_choice_stored", WeakPhoneNotice.choice(context)?.key == "local" && !FreeCloudRoute.active(context) && !FreeCloudRoute.loadDeferred(context),
            "shown=$again clicked=$clickedLocal choice=${WeakPhoneNotice.choice(context)?.key}")
        val connectAt = SystemClock.elapsedRealtime()
        GlassesLinkState.report(GlassesLinkState.Source.TEST, true)
        val warmed = waitUntil(240_000) { loadedPath() != null }
        check("local_choice_connect_loads", warmed, "loaded ${SystemClock.elapsedRealtime() - connectAt} ms after connect")
        SystemClock.sleep(10_000)
        SpokenConversation.reset()
        val localQ = ask(listOf(clip("q2_capital")), replies = 1)
        emit("local_choice_question", "result" to localQ.json(), "stub" to stub!!.drain())
        check("local_choice_question_local", localQ.replies.isNotEmpty() && localQ.events.any { it.second == "provider_request" }, "reply=${localQ.replies.firstOrNull()}")
        GlassesLinkState.report(GlassesLinkState.Source.TEST, false)
        saveLogcat("logcat_settings_local.txt")
    }

    // ------------------------------------------------------------------------- Settings > Local models switch

    /** The weak-phone card's switch in Settings > Local models (rc2: the generic scroll left the card off screen). */
    @Test
    fun settingsSwitch() = runBlocking<Unit> {
        baseSetup(stubLimit = 5)
        scenario = ActivityScenario.launch(MainActivity::class.java)
        SystemClock.sleep(5_000)
        dismissOverlays("app_open")
        stageModel()
        ModelDownloadForegroundService.startPreparation(context, model.id)
        waitUntil(15_000) { ModelDownloadForegroundService.state.value.phase != IDLE }
        val shown = waitForText(WEAK_TITLE, 300_000)
        val clicked = shown && click(USE_CLOUD)
        waitUntil(120_000) { ModelDownloadForegroundService.state.value.phase == IDLE }
        waitUntil(20_000) { loadedPath() == null }
        check("s_popup_cloud", clicked && WeakPhoneNotice.choice(context)?.key == "cloud", "shown=$shown clicked=$clicked class=${PhoneSpeed.verdict(context, model.id)?.speedClass?.key}")
        dismissOverlays("before_settings")

        context.startActivity(AppRoute.LOCAL_MODELS.intent(context).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        SystemClock.sleep(4_000)
        dismissOverlays("settings")
        val onScreen = bringOnScreen(USE_CLOUD)
        screenshot("settings_card_cloud")
        emit("settings_card", "texts" to JSONArray(uiTexts()), "on_screen" to onScreen, "switch_checked" to switchState())
        check("s_card_shows_choice_cloud", onScreen && switchState() == true && findNode(WEAK_TITLE) != null &&
            uiTexts().any { it.startsWith("Here the on-phone AI takes about") } && uiTexts().any { it.startsWith("10 free questions a day") },
            "switch=${switchState()} texts=${uiTexts().filter { it.startsWith("Here the") || it.startsWith("10 free") || it == WEAK_TITLE }}")

        val tapOff = tapSwitch()
        SystemClock.sleep(2_000)
        screenshot("settings_card_local")
        check("s_switch_off_local", tapOff && WeakPhoneNotice.choice(context)?.key == "local" && WeakPhoneNotice.choiceSource(context)?.key == "settings" &&
            switchState() == false && !FreeCloudRoute.active(context),
            "choice=${WeakPhoneNotice.choice(context)?.key} source=${WeakPhoneNotice.choiceSource(context)?.key} switch=${switchState()} active=${FreeCloudRoute.active(context)}")
        // The model loaded (as residency would for the on-phone choice), so the switch's deferral has something to unload.
        if (loadedPath() == null) runCatching { com.fersaiyan.cyanbridge.localmodels.provider.LocalModelsProvider().prepareSelectedModel(context) }
        val loadedBefore = loadedPath()
        val tapOn = tapSwitch()
        val unloaded = waitUntil(30_000) { loadedPath() == null }
        SystemClock.sleep(1_000)
        screenshot("settings_card_cloud_again")
        check("s_switch_on_defers_and_unloads", tapOn && WeakPhoneNotice.choice(context)?.key == "cloud" && WeakPhoneNotice.choiceSource(context)?.key == "settings" &&
            switchState() == true && FreeCloudRoute.loadDeferred(context) && loadedBefore != null && unloaded,
            "loadedBefore=${loadedBefore != null} unloaded=$unloaded deferred=${FreeCloudRoute.loadDeferred(context)} residency=${residency.takeLast(3)}")

        val watch = LoadWatch()
        GlassesLinkState.report(GlassesLinkState.Source.TEST, true)
        SystemClock.sleep(20_000)
        check("s_connect_no_load", watch.loads() == 0 && loadedPath() == null, watch.describe())
        shell("input keyevent KEYCODE_HOME")
        SystemClock.sleep(4_000)
        shell("am start -n ${context.packageName}/${MainActivity::class.java.name}")
        SystemClock.sleep(15_000)
        check("s_foreground_no_load", watch.loads() == 0 && loadedPath() == null, watch.describe())
        dismissOverlays("after_foreground")
        QuestionRoutingPrefs.setMode(context, QuestionRoutingMode.SMART)
        AssistantPrefs.WakeWord.route[context] = AiWakeWordRoute.VOICE_QUESTION
        SpokenConversation.reset()
        val q = ask(listOf(clip("q2_capital")), replies = 1, during = { offerDuringAsk() })
        emit("s_question", "result" to q.json(), "stub" to stub!!.drain())
        check("s_press_cloud_no_load", q.events.any { it.second == "provider_request" && it.third.contains("PRO_SUBSCRIPTION") } && watch.loads() == 0 && loadedPath() == null,
            "provider=${q.events.firstOrNull { it.second == "provider_request" }?.third} ${watch.describe()}")
        GlassesLinkState.report(GlassesLinkState.Source.TEST, false)
        saveLogcat("logcat_settings_switch.txt")
    }

    /** Scrolls the screen's list from the top until [text] is fully on screen. */
    private fun bringOnScreen(text: String): Boolean {
        repeat(15) {
            var any: AccessibilityNodeInfo? = null
            roots().forEach { root -> walk(root) { n -> if (any == null && n.isScrollable) any = n } }
            if (any?.performAction(AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD) != true) return@repeat
            SystemClock.sleep(300)
        }
        val height = context.resources.displayMetrics.heightPixels
        repeat(20) {
            val node = findNode(text)
            if (node != null) {
                val r = android.graphics.Rect().also(node::getBoundsInScreen)
                if (r.top > height / 8 && r.bottom < height * 7 / 8) return true
            }
            // Small steps (a third of the screen) so the row does not jump past the visible area.
            shell("input swipe ${context.resources.displayMetrics.widthPixels / 2} ${height * 2 / 3} ${context.resources.displayMetrics.widthPixels / 2} ${height / 3} 400")
            SystemClock.sleep(700)
        }
        return false
    }

    /** Taps the weak-phone card's switch at its on-screen position (as a finger would). */
    private fun tapSwitch(): Boolean {
        val sw = weakSwitch() ?: return false
        val r = android.graphics.Rect().also(sw::getBoundsInScreen)
        if (r.isEmpty) return false
        shell("input tap ${r.centerX()} ${r.centerY()}")
        SystemClock.sleep(800)
        return true
    }

    // ------------------------------------------------------------------------- plugins and the voice profile

    @Test
    fun pluginsAndVoiceProfile() = runBlocking<Unit> {
        baseSetup(stubLimit = 0)
        stageModel()
        // Answered before the preparation: no weak-phone screen in this session (it would cover the glasses screen).
        WeakPhoneNotice.setChoice(context, com.fersaiyan.cyanbridge.shared.localmodels.WeakPhoneChoice.LOCAL,
            com.fersaiyan.cyanbridge.shared.localmodels.WeakPhoneChoiceSource.POPUP)
        scenario = ActivityScenario.launch(MainActivity::class.java)
        if (!waitUntil(15_000) { ModelDownloadForegroundService.state.value.phase != IDLE }) ModelDownloadForegroundService.startPreparation(context, model.id)
        val prepStart = SystemClock.elapsedRealtime()
        waitUntil(10_000) { ModelDownloadForegroundService.state.value.phase != IDLE }
        val prepared = waitUntil(420_000) { ModelDownloadForegroundService.state.value.phase == IDLE }
        emit("preparation", "done" to prepared, "ms" to SystemClock.elapsedRealtime() - prepStart, "speed_class" to PhoneSpeed.verdict(context, model.id)?.speedClass?.key)
        QuestionRoutingPrefs.setMode(context, QuestionRoutingMode.SMART)
        AssistantPrefs.WakeWord.route[context] = AiWakeWordRoute.VOICE_QUESTION
        VoiceProfile.delete(context)

        // 5. Live Captions (Local Models: Gemma audio on 4 GB), fixture speech through the plugin microphone hook.
        LiveCaptionRelayPreferences.setSourceLanguage(context, "en")
        LiveCaptionRelayPreferences.setTranslationEnabled(context, false)
        PluginPrefs.LiveCaptionRelayStore.captionsJson[context] = "[]"
        val tape = MicTape()
        GlassesQuestionTestHooks.pluginMicFrames = tape::fill
        val notes = NotificationWatch(context, LiveCaptionRelayNotificationHelper.NOTIFICATION_ID).also { it.start() }
        val pauses = Collections.synchronizedList(mutableListOf<String>())
        val pauseWatch = thread(name = "rc-pause") {
            var last: Boolean? = null
            while (!Thread.currentThread().isInterrupted) {
                val now = PluginQuestionPause.paused.value
                if (now != last) { pauses += "${elapsed()} paused=$now"; last = now }
                try { Thread.sleep(20) } catch (_: InterruptedException) { break }
            }
        }
        LiveCaptionRelayService.start(context)
        val listening = waitUntil(120_000) { LiveCaptionRelayService.isRunning() && micEvents.toList().any { it.second == "open" } }
        val mode = runCatching { com.fersaiyan.cyanbridge.plugins.speech.PluginSpeechMode.choose(context, "en").toString() }.getOrNull()
        emit("captions_started", "listening" to listening, "mode" to mode, "running" to LiveCaptionRelayService.isRunning())
        check("captions_gemma_audio", listening && mode == "GEMMA_AUDIO", "mode=$mode listening=$listening")

        // Round 1: a phrase, then a glasses question while its caption turn runs.
        val phraseAt = elapsed()
        tape.play(pcm(clip("len5")))
        waitUntil(30_000) { tape.done }
        val turnStarted = waitUntil(30_000) { LocalChatSessionManager.isGenerating() }
        SystemClock.sleep(300)
        val audioBefore = audioRecordings()
        val audioDuring = mutableListOf<String>()
        var pauseSeenAt = 0L
        val r1 = ask(listOf(clip("q2_capital")), replies = 1, during = {
            // 700 ms into the pause: well before the question's own recording would start (beep 540 ms + "Ask." cue).
            if (PluginQuestionPause.paused.value && pauseSeenAt == 0L) pauseSeenAt = SystemClock.elapsedRealtime()
            if (pauseSeenAt != 0L && SystemClock.elapsedRealtime() - pauseSeenAt > 700 && audioDuring.isEmpty()) audioDuring += audioRecordings()
        })
        val resumed = waitUntil(30_000) { !PluginQuestionPause.paused.value }
        val captionShown = waitUntil(180_000) { captions().length() > 0 }
        SystemClock.sleep(2_000)
        val audioAfter = audioRecordings()
        val caps = captions()
        emit("captions_round1", "phrase_at_ms" to phraseAt, "turn_started_before_press" to turnStarted, "question" to r1.json(),
            "pauses" to JSONArray(pauses.toList()), "notifications" to notes.json(), "captions" to caps,
            "audio_before" to audioBefore, "audio_during" to JSONArray(audioDuring), "audio_after" to audioAfter,
            "plugin_mic" to JSONArray(micEvents.toList().map { "${it.first} ${it.second}" }))
        val pausedAt = pauses.firstOrNull { it.endsWith("paused=true") }?.substringBefore(' ')?.toLongOrNull()
        val resumedAt = pauses.lastOrNull { it.endsWith("paused=false") }?.substringBefore(' ')?.toLongOrNull()
        val capturedAt = caps.optJSONObject(0)?.optLong("timestampMs")
        check("captions_paused_notification", notes.seen(PAUSED_TEXT), "notifications=${notes.texts()}")
        check("captions_mic_released", micEvents.toList().any { it.second == "closed" && it.first >= (pausedAt ?: Long.MAX_VALUE) - 50 } &&
            audioDuring.isNotEmpty() && !audioDuring.joinToString().substringBefore("Events log").contains("pack:${context.packageName}"),
            "plugin mic closed after the pause; dumpsys during the pause: ${audioDuring.joinToString(" | ").take(400)}")
        check("captions_question_answered", r1.replies.isNotEmpty(), "reply=${r1.replies.firstOrNull()} pressToReplyMs=${r1.firstReplyMs}")
        val lastSpeech = r1.lastEventMs
        check("captions_resume_timing", resumed && resumedAt != null, "paused at $pausedAt ms, resumed at $resumedAt ms (session time); last question event at ${lastSpeech} ms; see logcat PluginQuestionPause release/Resuming lines")
        check("captions_phrase_after_resume", captionShown && capturedAt != null, "captions=$caps")
        saveLogcat("logcat_captions1.txt")

        // Round 2: captions stopped during the pause stay stopped.
        pauses.clear()
        tape.play(pcm(clip("len3")))
        waitUntil(30_000) { tape.done }
        waitUntil(20_000) { LocalChatSessionManager.isGenerating() }
        val stopFlag = AtomicBoolean(false)
        val r2 = ask(listOf(clip("q2_boil")), replies = 1, during = {
            if (PluginQuestionPause.paused.value && stopFlag.compareAndSet(false, true)) LiveCaptionRelayService.stop(context)
        })
        SystemClock.sleep(12_000)
        val pause2At = pauses.firstOrNull { p -> p.endsWith("paused=true") }?.substringBefore(' ')?.toLongOrNull() ?: Long.MAX_VALUE
        val reopened = micEvents.toList().any { it.second == "open" && it.first > pause2At }
        emit("captions_round2", "question" to r2.json(), "stopped_during_pause" to stopFlag.get(), "running" to LiveCaptionRelayService.isRunning(),
            "pauses" to JSONArray(pauses.toList()), "notifications" to notes.json(), "captions" to captions(), "audio_after" to audioRecordings())
        check("captions_stop_during_pause", stopFlag.get() && !LiveCaptionRelayService.isRunning() && !reopened && !PluginQuestionPause.paused.value,
            "stopped=${stopFlag.get()} running=${LiveCaptionRelayService.isRunning()} micReopened=$reopened")
        notes.stop()
        pauseWatch.interrupt()
        GlassesQuestionTestHooks.pluginMicFrames = null
        saveLogcat("logcat_captions2.txt")

        // 4b. "Answer only my voice" from public LibriSpeech clips (speaker A enrolls; B is someone else).
        for (spec in listOf(SpeakerModels.WESPEAKER_INT8, SpeakerModels.GPU_FRONT_END, SpeakerModels.GPU)) {
            if (SpeakerModelStore.isInstalled(context, spec)) continue
            val staged = checkNotNull(SpeakerModelStore.stagedFile(context, spec))
            staged.parentFile?.mkdirs()
            shell("cp $dir/spk/${spec.fileName} ${staged.absolutePath}")
        }
        val store = VoiceProfile.store(context)
        ENROLL.forEachIndexed { i, name -> store.savePendingPhrase(i, pcm(lsClip(name))) }
        store.complete(EnrollmentInfo("en-US", "test", ENROLL.size, consentAtMs = 1L, completedAtMs = 1L))
        VoiceProfile.setAnswerOnlyMyVoice(context, true)
        val spec = VoiceProfile.activeSpec(context)
        VoiceProfile.prewarm(context, spec)
        emit("voice_profile", "filter_active" to VoiceProfile.filterActive(context), "spec" to spec.id)
        for ((name, wearer) in listOf("A_q1" to true, "B_q1" to false, "A_q2" to true, "B_q2" to false)) {
            SpokenConversation.reset()
            val r = ask(listOf(lsClip(name)), replies = if (wearer) 1 else 0, idleMs = if (wearer) 15_000 else 8_000)
            val blocked = r.events.any { it.second == "speaker_blocked" }
            val provider = r.events.any { it.second == "provider_request" }
            emit("voice_profile_question", "clip" to name, "wearer" to wearer, "blocked" to blocked, "provider_request" to provider, "result" to r.json())
            if (wearer) check("vf_wearer_answered_$name", !blocked && provider, "reply=${r.replies.firstOrNull()} verdict=${r.verdict}")
            else check("vf_other_blocked_$name", blocked && !provider && r.replies.isEmpty(), "verdict=${r.verdict} spoken=${r.spoken}")
        }
        VoiceProfile.delete(context)
        saveLogcat("logcat_voice_profile.txt")
    }

    // ------------------------------------------------------------------------------------------- set-up

    private fun baseSetup(stubLimit: Int) {
        prefs { putBoolean("onboarding_completed", true); putBoolean("battery_opt_guide_suppress", true) }
        LocalAgentPrefs.setGlassesAssistantMode(context, GlassesAssistantMode.CUSTOM_AI_PROVIDER)
        LocalAgentPrefs.setProviderType(context, AgentProviderType.LOCAL_AGENT)
        AiProviderPrefs.setProvider(context, AiProviderType.LOCAL_MODELS)
        check("no_plan", !ProSubscriptionPrefs.isActiveLocally(context), "Pro active=${ProSubscriptionPrefs.isActiveLocally(context)}")
        stub = StubRelay(stubLimit).also { it.start() }
        AssistantPrefs.Provider.relayBaseUrl[context] = "http://127.0.0.1:${stub!!.port}"
        // A placeholder bearer token: the app's free cloud account check finds one and registers nothing.
        ProSubscriptionServerPrefs.setApiToken(context, "rc-stub-token")
        AppPrefs.Main.store(context)[AppPrefs.Main.freeCloudLimitDay] = ""
        AssistantPrefs.QuestionRouting.weakPhoneChoice[context] = ""
        AssistantPrefs.QuestionRouting.weakPhoneChoiceSource[context] = ""
        AssistantPrefs.QuestionRouting.weakPhonePending[context] = ""
        emit("setup", "relay" to AiProviderPrefs.getRelayBaseUrl(context), "stub_limit" to stubLimit,
            "keep_ai_ready" to AssistantPrefs.QuestionRouting.keepAiReady[context])
    }

    private fun stageModel() {
        val src = args.getString("rc_model")
        assumeTrue("rc_model", src != null)
        val t = SystemClock.elapsedRealtime()
        val file = File(staged(src!!))
        val entry = LocalModelCatalogRepository.findById("gemma4-e2b-it-litert")!!
        model = LocalModelStorageRepository.registerCatalogModel(context, entry, file, args.getString("rc_sha"))
        LocalModelStorageRepository.setSelectedModelId(context, model.id)
        emit("model", "id" to model.id, "path" to model.absolutePath, "bytes" to file.length(), "stage_ms" to SystemClock.elapsedRealtime() - t,
            "needs_preparation" to LocalModelReadinessMonitor.needsPreparation(context, model))
    }

    // ------------------------------------------------------------------------------------------- questions

    private data class Asked(
        val events: List<Triple<Long, String, String>>,
        val replies: List<String>,
        val spoken: List<String>,
        val firstReplyMs: Long?,
        val lastEventMs: Long?,
        val verdict: String?,
    ) {
        fun json() = JSONObject(mapOf(
            "first_reply_ms" to firstReplyMs, "replies" to JSONArray(replies.map { it.take(200) }), "spoken" to JSONArray(spoken.map { it.take(160) }),
            "verdict" to verdict,
            "events" to JSONArray(events.map { "${it.first}ms ${it.second} ${it.third.replace("\n", " ").take(160)}" }),
        ))
    }

    /**
     * One debug wake press; clips[0] is the question, later clips are spoken in the follow-up windows. Waits for
     * [replies] replies (then 7 s for speech and the follow-up window), or [idleMs] without events after the last one.
     */
    private fun ask(clips: List<File>, replies: Int, idleMs: Long = 12_000, timeoutMs: Long = 360_000, during: () -> Unit = {}): Asked {
        events.clear()
        var next = 0
        GlassesQuestionTestHooks.questionAudio = { clips.getOrNull(next)?.also { next++ } }
        val press = SystemClock.elapsedRealtime()
        scenario!!.onActivity { it.debugGlassesEvent(MainActivity.DEBUG_EVENT_WAKE) }
        val seen = mutableListOf<Triple<Long, String, String>>()
        var lastAt = press
        var settleUntil = Long.MAX_VALUE
        while (SystemClock.elapsedRealtime() - press < timeoutMs && SystemClock.elapsedRealtime() < settleUntil) {
            during()
            val e = events.poll(200, TimeUnit.MILLISECONDS)
            if (e == null) {
                if (replies == 0 && SystemClock.elapsedRealtime() - lastAt > idleMs && SystemClock.elapsedRealtime() - press > 15_000) break
                if (replies > 0 && seen.count { it.second == "reply" } < replies && SystemClock.elapsedRealtime() - lastAt > 120_000) break
                continue
            }
            lastAt = e.first
            seen += Triple(e.first - press, e.second, e.third)
            if (replies > 0 && seen.count { it.second == "reply" } >= replies && settleUntil == Long.MAX_VALUE) settleUntil = SystemClock.elapsedRealtime() + 7_000
        }
        GlassesQuestionTestHooks.questionAudio = null
        val r = Asked(
            events = seen,
            replies = seen.filter { it.second == "reply" }.map { it.third.substringAfter("text=") },
            spoken = seen.filter { it.second == "speak" }.map { it.third },
            firstReplyMs = seen.firstOrNull { it.second == "reply" }?.first,
            lastEventMs = seen.lastOrNull()?.let { it.first + press - t0 },
            verdict = seen.lastOrNull { it.second == "speaker_verdict" }?.third,
        )
        println("RC_ASK ${r.json().toString().take(1500)}")
        return r
    }

    private fun clip(name: String): File = File(staged("$dir/fixtures/$name.wav"))
    private fun lsClip(name: String): File = File(staged("$dir/ls/$name.wav"))

    // ------------------------------------------------------------------------------------------- UI helpers

    private fun roots(): List<AccessibilityNodeInfo> {
        val ua = instrumentation.uiAutomation
        val windows = runCatching { ua.windows.mapNotNull { it.root } }.getOrDefault(emptyList())
        return windows.ifEmpty { listOfNotNull(ua.rootInActiveWindow) }
    }

    private fun walk(node: AccessibilityNodeInfo?, visit: (AccessibilityNodeInfo) -> Unit) {
        if (node == null) return
        visit(node)
        for (i in 0 until node.childCount) walk(node.getChild(i), visit)
    }

    private fun uiTexts(): List<String> {
        val out = mutableListOf<String>()
        roots().forEach { root -> walk(root) { n -> (n.text ?: n.contentDescription)?.toString()?.takeIf { it.isNotBlank() }?.let(out::add) } }
        return out
    }

    private fun findNode(text: String): AccessibilityNodeInfo? {
        var found: AccessibilityNodeInfo? = null
        roots().forEach { root -> walk(root) { n -> if (found == null && n.text?.toString() == text) found = n } }
        return found
    }

    private fun waitForText(text: String, timeoutMs: Long): Boolean = waitUntil(timeoutMs, 500) { findNode(text) != null }

    private fun click(text: String): Boolean {
        var node = findNode(text) ?: return false
        while (!node.isClickable) node = node.parent ?: return false
        return node.performAction(AccessibilityNodeInfo.ACTION_CLICK).also { SystemClock.sleep(800) }
    }

    private fun scroll(): Boolean {
        var target: AccessibilityNodeInfo? = null
        roots().forEach { root -> walk(root) { n -> if (target == null && n.isScrollable) target = n } }
        return target?.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD) == true
    }

    private fun scrollTo(text: String) {
        repeat(12) {
            if (findNode(text) != null) {
                // One more step so the card's switch row is on screen too.
                scroll(); return
            }
            if (!scroll()) return
            SystemClock.sleep(500)
        }
    }

    /** The weak-phone card's switch: the checkable node in the row that holds "Use free cloud questions". */
    private fun weakSwitch(): AccessibilityNodeInfo? {
        val label = findNode(USE_CLOUD) ?: return null
        var row: AccessibilityNodeInfo? = label.parent
        repeat(3) {
            val r = row ?: return null
            var sw: AccessibilityNodeInfo? = null
            walk(r) { n -> if (sw == null && n.isCheckable) sw = n }
            if (sw != null) return sw
            row = r.parent
        }
        return null
    }

    private fun switchState(): Boolean? = weakSwitch()?.isChecked

    /** The relay's audio-capable model ids as the app stored them (null: never fetched). */
    private fun audioCapableList(): String? =
        context.getSharedPreferences("pro_subscription_ai_prefs", Context.MODE_PRIVATE).all
            .filterKeys { it.contains("audio", ignoreCase = true) }.toString()

    private val offerSeen = AtomicBoolean(false)

    /** While a question runs: the free cloud offer dialog, if it shows, is recorded once (screenshot). */
    private fun offerDuringAsk() {
        if (offerSeen.get()) return
        if (findNode(OFFER_TITLE) != null && offerSeen.compareAndSet(false, true)) {
            screenshot("free_cloud_offer")
            emit("free_cloud_offer", "texts" to JSONArray(uiTexts()), "installed_model" to model.id, "choice" to WeakPhoneNotice.choice(context)?.key)
        }
    }

    /**
     * Dialogs that cover the screens under test: the free cloud offer (recorded, then "Later"), the quick-setup survey
     * ("Skip"), the Gemini Live tip ("Got it"). Never the weak-phone screen.
     */
    private fun dismissOverlays(where: String) {
        repeat(4) {
            val texts = uiTexts()
            when {
                texts.any { it == OFFER_TITLE } -> {
                    if (offerSeen.compareAndSet(false, true)) {
                        screenshot("free_cloud_offer")
                        emit("free_cloud_offer", "where" to where, "texts" to JSONArray(texts), "installed_model" to model.id,
                            "choice" to WeakPhoneNotice.choice(context)?.key)
                    }
                    click("Later")
                }
                texts.any { it == "What brought you to CyanBridge?" } -> { emit("overlay", "where" to where, "what" to "survey"); click("Skip") }
                texts.any { it == "Gemini Live when you want it" } -> { emit("overlay", "where" to where, "what" to "live_tip"); click("Got it") }
                else -> return
            }
            SystemClock.sleep(800)
        }
    }

    private fun toggleSwitch(): Boolean {
        val sw = weakSwitch() ?: return false
        var node = sw
        while (!node.isClickable) node = node.parent ?: return false
        return node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
    }

    private fun screenshot(name: String) {
        val bitmap = instrumentation.uiAutomation.takeScreenshot() ?: return
        val file = File(outDir, "%02d_%s.png".format(shots.incrementAndGet(), name))
        file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        emit("screenshot", "file" to file.name)
    }

    private fun notificationTexts(): List<String> =
        context.getSystemService(NotificationManager::class.java).activeNotifications.map {
            "${it.id} ${it.notification.extras.getCharSequence("android.title")} | ${it.notification.extras.getCharSequence("android.text")}"
        }

    private fun audioRecordings(): String = shell("dumpsys audio").lineSequence()
        .dropWhile { !it.contains("RecordActivityMonitor") }.take(25).joinToString("\n")

    private fun captions(): JSONArray = JSONArray(PluginPrefs.LiveCaptionRelayStore.captionsJson[context])

    // ------------------------------------------------------------------------------------------- state helpers

    private fun loadedPath(): String? = runBlocking { withTimeoutOrNull(3_000) { LocalChatSessionManager.snapshot().loadedModelPath } }

    /** Model load requests and loaded samples since it was made. */
    private inner class LoadWatch {
        private val start = LocalChatSessionManager.loadRequestCount()
        fun loads() = LocalChatSessionManager.loadRequestCount() - start
        fun describe() = "load requests=${loads()} loaded=${loadedPath()} residency=${residency.takeLast(4)}"
    }

    private fun waitUntil(timeoutMs: Long, stepMs: Long = 200, condition: () -> Boolean): Boolean {
        val end = SystemClock.elapsedRealtime() + timeoutMs
        while (SystemClock.elapsedRealtime() < end) {
            if (runCatching(condition).getOrDefault(false)) return true
            SystemClock.sleep(stepMs)
        }
        return runCatching(condition).getOrDefault(false)
    }

    private fun prefs(block: android.content.SharedPreferences.Editor.() -> Unit) {
        context.getSharedPreferences("cyanbridge_prefs", Context.MODE_PRIVATE).edit().apply(block).commit()
    }

    private fun elapsed() = SystemClock.elapsedRealtime() - t0

    private fun memInfo() = ActivityManager.MemoryInfo().also { context.getSystemService(ActivityManager::class.java).getMemoryInfo(it) }

    private fun check(name: String, pass: Boolean, details: String) {
        emit("check", "name" to name, "pass" to pass, "details" to details)
    }

    private fun emit(event: String, vararg fields: Pair<String, Any?>) {
        val json = JSONObject(mapOf("event" to event) + fields.toMap())
        json.put("t_s", elapsed() / 1000.0)
        synchronized(this) { results.appendText(json.toString() + "\n") }
        println("RC_EVENT ${json.toString().take(1500)}")
    }

    private fun saveLogcat(name: String) {
        val pid = android.os.Process.myPid().toString()
        File(outDir, name).writeText(
            shell("logcat -d -v threadtime").lineSequence()
                .filter { line -> line.split(Regex("\\s+")).getOrNull(2) == pid && LOG_KEEP.containsMatchIn(line) }
                .joinToString("\n"),
        )
    }

    private fun logLines(pattern: String): JSONArray {
        val re = Regex(pattern)
        val lines = (shell("logcat -d -b main,system,crash,events -v threadtime")).lineSequence().filter { re.containsMatchIn(it) }.map { it.take(240) }.toList()
        return JSONArray(lines.takeLast(40))
    }

    private fun lmkLines(): JSONObject {
        val ev = shell("logcat -d -b events").lineSequence().toList()
        val kills = ev.filter { it.contains("am_kill") || it.contains("lowmemorykiller", true) }
        return JSONObject(mapOf("count" to kills.size, "ours" to kills.count { it.contains(context.packageName) }, "last" to JSONArray(kills.takeLast(10).map { it.take(200) })))
    }

    private fun staged(path: String): String {
        if (!path.startsWith("/data/local/tmp/")) return path
        val dst = File(stageDir, File(path).name)
        if (!dst.isFile) shell("cp $path ${dst.absolutePath}")
        return dst.absolutePath
    }

    private fun shell(cmd: String): String =
        instrumentation.uiAutomation.executeShellCommand(cmd).use { pfd ->
            android.os.ParcelFileDescriptor.AutoCloseInputStream(pfd).use { String(it.readBytes()) }
        }

    private fun pcm(file: File): ShortArray {
        val bytes = file.readBytes()
        var offset = 12
        while (offset + 8 <= bytes.size) {
            val id = String(bytes, offset, 4, Charsets.US_ASCII)
            val size = ByteBuffer.wrap(bytes, offset + 4, 4).order(ByteOrder.LITTLE_ENDIAN).int
            if (id == "data") {
                val start = offset + 8
                val buffer = ByteBuffer.wrap(bytes, start, minOf(size, bytes.size - start)).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
                return ShortArray(buffer.remaining()).also { buffer.get(it) }
            }
            offset += 8 + size + (size and 1)
        }
        error("no data chunk in $file")
    }

    // ------------------------------------------------------------------------------------------- watchers

    /** Fixture samples replacing the plugin microphone's chunks (0.5 s silence, the clip, then silence). */
    private class MicTape {
        @Volatile private var samples = ShortArray(0)
        @Volatile private var pos = 0
        val done: Boolean get() = pos >= samples.size

        fun play(clip: ShortArray) {
            samples = ShortArray(8_000) + clip + ShortArray(16_000)
            pos = 0
        }

        fun fill(frame: ShortArray, count: Int) {
            for (i in 0 until count) frame[i] = if (pos < samples.size) samples[pos++] else 0
        }
    }

    private inner class NotificationWatch(private val ctx: Context, private val id: Int) {
        private val seen = Collections.synchronizedList(mutableListOf<String>())
        @Volatile private var running = true
        private var worker: Thread? = null

        fun start() {
            worker = thread(name = "rc-notes") {
                var last: String? = null
                val nm = ctx.getSystemService(NotificationManager::class.java)
                while (running) {
                    val text = nm.activeNotifications.firstOrNull { it.id == id }?.notification?.extras?.getCharSequence("android.text")?.toString()
                    if (text != last) { seen += "${elapsed()} ${text ?: "<none>"}"; last = text }
                    SystemClock.sleep(100)
                }
            }
        }

        fun stop() { running = false; worker?.join(1_000) }
        fun texts() = seen.toList()
        fun seen(text: String) = seen.any { it.endsWith(" $text") }
        fun json() = JSONArray(seen.toList())
    }

    /** Lowest available memory, low-memory flags and own PSS over the whole test. */
    private inner class MemoryWatch(private val ctx: Context) {
        @Volatile private var running = true
        private var worker: Thread? = null
        @Volatile var availMinMb = Long.MAX_VALUE
        @Volatile var availMinAt = 0L
        @Volatile var lowMemorySamples = 0
        @Volatile var pssMaxMb = 0L
        @Volatile var thresholdMb = 0L
        private val pss = Collections.synchronizedList(mutableListOf<String>())

        fun start() {
            worker = thread(name = "rc-mem") {
                var n = 0
                while (running) {
                    val mem = memInfo()
                    val avail = mem.availMem / 1_048_576
                    if (avail < availMinMb) { availMinMb = avail; availMinAt = elapsed() }
                    thresholdMb = mem.threshold / 1_048_576
                    if (mem.lowMemory) lowMemorySamples++
                    if (n++ % 20 == 0) {
                        val info = android.os.Debug.MemoryInfo().also { android.os.Debug.getMemoryInfo(it) }
                        val p = info.totalPss / 1024L
                        pssMaxMb = maxOf(pssMaxMb, p)
                        pss += "${elapsed() / 1000}s pss=${p} graphics=${info.getMemoryStat("summary.graphics")?.toLongOrNull()?.div(1024)} avail=$avail"
                    }
                    SystemClock.sleep(500)
                }
            }
        }

        fun stop() { running = false; worker?.join(2_000) }

        fun json() = JSONObject(mapOf(
            "avail_min_mb" to availMinMb, "avail_min_at_s" to availMinAt / 1000.0, "threshold_mb" to thresholdMb,
            "low_memory_samples" to lowMemorySamples, "pss_max_mb" to pssMaxMb, "pss" to JSONArray(pss.toList()),
        ))
    }

    /**
     * A stand-in for the relay's free cloud questions (website docs/FREE_CLOUD_QUESTIONS.md): prepare gives no ticket
     * and the remaining count; each question endpoint counts one question unless it carries a valid follow-up token,
     * answers with an event stream whose `done` carries `free_cloud` and a new `free_cloud_followup`; over the limit it
     * answers 402 free_cloud_daily_limit.
     */
    private class StubRelay(private val limit: Int) : AutoCloseable {
        private val server = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        val port: Int get() = server.localPort
        private val log = Collections.synchronizedList(mutableListOf<JSONObject>())
        private val tokens = Collections.synchronizedSet(mutableSetOf<String>())
        @Volatile var counted = 0
        @Volatile var requests = 0
        private val serial = AtomicInteger()

        fun start() {
            thread(name = "rc-stub", isDaemon = true) {
                while (!server.isClosed) {
                    val socket = runCatching { server.accept() }.getOrNull() ?: break
                    thread(isDaemon = true) { runCatching { handle(socket) }.onFailure { println("RC_STUB error $it") } }
                }
            }
        }

        override fun close() { runCatching { server.close() } }

        /** The requests since the last call. */
        fun drain(): JSONArray = synchronized(log) { JSONArray(log.toList()).also { log.clear() } }

        private fun freeCloud(remaining: Int) = JSONObject(mapOf("limit" to limit, "remaining" to remaining,
            "resets_at_ms" to (System.currentTimeMillis() / 86_400_000L + 1) * 86_400_000L))

        private fun handle(socket: Socket) = socket.use { s ->
            val input = BufferedInputStream(s.getInputStream())
            val requestLine = readLine(input) ?: return
            val headers = mutableMapOf<String, String>()
            while (true) {
                val line = readLine(input) ?: break
                if (line.isEmpty()) break
                headers[line.substringBefore(':').trim().lowercase()] = line.substringAfter(':').trim()
            }
            val length = headers["content-length"]?.toIntOrNull() ?: 0
            val body = ByteArray(length).also { var read = 0; while (read < length) { val n = input.read(it, read, length - read); if (n < 0) break; read += n } }
            val path = requestLine.split(' ').getOrNull(1)?.substringBefore('?').orEmpty()
            val bodyJson = runCatching { JSONObject(String(body)) }.getOrNull()
            val entry = JSONObject(mapOf("at_ms" to SystemClock.elapsedRealtime(), "method" to requestLine.substringBefore(' '), "path" to path,
                "bytes" to length, "keys" to JSONArray(bodyJson?.keys()?.asSequence()?.toList() ?: emptyList<String>()),
                "auth" to (headers["authorization"]?.substringBefore(' ') ?: ""), "accept" to (headers["accept"] ?: "")))
            requests++
            val out = s.getOutputStream()
            fun json(code: Int, obj: JSONObject) {
                val bytes = obj.toString().toByteArray()
                out.write(("HTTP/1.1 $code ${if (code == 200) "OK" else "Error"}\r\nContent-Type: application/json\r\n" +
                    "Content-Length: ${bytes.size}\r\nConnection: close\r\n\r\n").toByteArray())
                out.write(bytes); out.flush()
                entry.put("status", code)
            }
            when {
                path.endsWith("/api/relay/prepare") -> json(200, JSONObject(mapOf("ticket" to JSONObject.NULL, "free_cloud" to freeCloud(maxOf(0, limit - counted)))))
                path in QUESTION_PATHS -> {
                    val token = headers["x-free-cloud-followup"]
                    val valid = token != null && tokens.remove(token)
                    entry.put("question", true).put("followup_header", token != null).put("followup_valid", valid)
                    if (!valid && counted >= limit) {
                        entry.put("counted", false)
                        json(402, JSONObject(mapOf("error" to "free_cloud_daily_limit",
                            "message" to "You've used today's 10 free cloud answers. Download a local model in CyanBridge to keep asking for free on your phone, or start the free trial.",
                            "free_cloud" to freeCloud(0))))
                    } else {
                        if (!valid) counted++
                        entry.put("counted", !valid).put("remaining", maxOf(0, limit - counted))
                        val reply = if (path == "/image-query") "[answer] The socks are yellow." else "[answer] Canberra is the capital city of Australia."
                        val next = "rc-followup-${serial.incrementAndGet()}"
                        tokens += next
                        val done = JSONObject(mapOf("reply" to reply, "model" to "stub/cheap", "free_cloud" to freeCloud(maxOf(0, limit - counted)),
                            "free_cloud_followup" to next, "free_cloud_followup_expires_at_ms" to System.currentTimeMillis() + 210_000))
                        if (headers["accept"]?.contains("text/event-stream") == true) {
                            out.write("HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\nCache-Control: no-cache\r\nConnection: close\r\n\r\n".toByteArray())
                            for (part in reply.split(Regex("(?<= )"))) {
                                out.write("event: delta\ndata: ${JSONObject(mapOf("text" to part))}\n\n".toByteArray()); out.flush()
                                Thread.sleep(40)
                            }
                            out.write("event: done\ndata: $done\n\n".toByteArray()); out.flush()
                            entry.put("status", 200).put("stream", true)
                        } else json(200, done)
                    }
                }
                path == "/models" || path == "/v1/models" -> {
                    // As production's /models for the cheap router (website app/api/models/route.ts): it hears audio.
                    val cheap = JSONObject(mapOf("id" to "cyanbridge/cheap", "name" to "CyanBridge cheap", "supports_audio" to true,
                        "supports_vision" to true, "input_modalities" to JSONArray(listOf("text", "image", "audio")), "quota_multiplier" to 1))
                    json(200, JSONObject(mapOf("data" to JSONArray(listOf(cheap)), "models" to JSONArray(listOf(cheap)),
                        "default_model" to "cyanbridge/cheap", "non_live_default_model" to "auto", "cheap_router_supports_audio" to true)))
                }
                path.endsWith("/api/pro/transcribe") -> json(200, JSONObject(mapOf("text" to "What is the capital city of Australia?")))
                path.endsWith("/health") -> json(200, JSONObject(mapOf("ok" to true)))
                else -> json(404, JSONObject(mapOf("error" to "not_found")))
            }
            log += entry
            println("RC_STUB $entry")
        }

        private fun readLine(input: BufferedInputStream): String? {
            val buf = ByteArrayOutputStream()
            while (true) {
                val b = input.read()
                if (b < 0) return if (buf.size() == 0) null else buf.toString()
                if (b == '\n'.code) return buf.toString().removeSuffix("\r")
                buf.write(b)
            }
        }

        companion object {
            val QUESTION_PATHS = setOf("/voice-query", "/audio-query", "/image-query", "/chat")
        }
    }

    private object AgentPrefsAccess {
        fun fingerprint(context: Context, id: String): String =
            com.fersaiyan.cyanbridge.shared.prefs.AgentPrefs.LocalModelRegistry.preparedFingerprint[id][context] ?: ""
    }

    private companion object {
        val IDLE = ModelDownloadForegroundService.Companion.Phase.IDLE
        const val QWEN_TEXT = "Smaller download. Slower and less accurate than Gemma 4 E2B on most phones."
        const val WEAK_TITLE = "This phone is slow for on-phone AI"
        const val USE_CLOUD = "Use free cloud questions"
        const val USE_LOCAL = "Use the on-phone AI anyway"
        const val PAUSED_TEXT = "Paused during a glasses question"
        const val OFFER_TITLE = "Answer more questions for free"
        val ENROLL = listOf("A_enroll1", "A_enroll2", "A_enroll3")
        val LOG_KEEP = Regex(
            "ModelResidency|LocalChatSession|LocalModelsProvider|AIHijack|SpokenQuestionFlow|PhoneSpeed|ModelDownloadSvc|WeakPhoneNotice|" +
                "FreeCloud|Relay|PluginQuestionPause|PluginTurns|PluginSpeechSource|LiveCaptionRelay|AudioSession|SPEAKER_GATE|VoiceProfile|" +
                "LiteRtLocalEngine|FATAL|AndroidRuntime|lowmemory|LocalModelReadiness",
        )
    }
}
