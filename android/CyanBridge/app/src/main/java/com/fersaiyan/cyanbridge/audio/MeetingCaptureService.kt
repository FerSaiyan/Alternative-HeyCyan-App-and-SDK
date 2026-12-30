package com.fersaiyan.cyanbridge.audio
import com.fersaiyan.cyanbridge.plugins.PluginSessions
import com.fersaiyan.cyanbridge.shared.analytics.UsageAnalytics
import com.fersaiyan.cyanbridge.shared.analytics.UsageFeature
import com.fersaiyan.cyanbridge.shared.analytics.UsageOutcome
import com.fersaiyan.cyanbridge.ui.findFragmentActivity
import com.fersaiyan.cyanbridge.shared.settings.CaptureSource

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.media.AudioDeviceInfo
import android.media.MediaRecorder
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.fragment.app.FragmentActivity
import androidx.localbroadcastmanager.content.LocalBroadcastManager
import com.fersaiyan.cyanbridge.MainActivity
import com.fersaiyan.cyanbridge.R
import com.fersaiyan.cyanbridge.data.local.entity.CaptureSession
import com.fersaiyan.cyanbridge.media.autocapture.AutoAudioCapturePrefs
import com.fersaiyan.cyanbridge.ai.questions.QuestionMicrophone
import com.fersaiyan.cyanbridge.plugins.PluginVoicePermissions
import com.fersaiyan.cyanbridge.shared.audio.AudioRoutePreference
import com.fersaiyan.cyanbridge.shared.audio.AudioSessionRequest
import com.fersaiyan.cyanbridge.shared.audio.GlassesMicrophone
import com.fersaiyan.cyanbridge.ui.MyApplication
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Foreground service that records meeting audio and persists capture metadata.
 *
 * High-level flow:
 * 1. Start from explicit user action (`ACTION_START`).
 * 2. Record from the glasses' Bluetooth headset (HFP/SCO) microphone when the connected glasses offer one, picked as a
 *    question picks it (QuestionMicrophone.glassesMicrophone: by the glasses' name, never another headset when several
 *    are paired); otherwise the phone mic. MediaRecorder cannot record a glasses SDK stream (Mentra Live, Even): those
 *    meetings use the phone mic.
 * 3. Record to app-private storage while showing persistent notification.
 * 4. Persist a [CaptureSession] row when recording stops.
 *
 * Privacy/runtime behavior:
 * - Recording is always foreground with visible notification.
 * - Auto-capture loop is paused while manual meeting capture runs.
 */
class MeetingCaptureService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** The running recording: MediaRecorder (phone or headset microphone) or the glasses' stream encoder. */
    private var recorder: ActiveRecording? = null
    private var startedAtMs: Long? = null
    private var outputPath: String? = null
    /** What the meeting records from; becomes [CaptureSource.PHONE_MIC] when the phone's microphone takes over. */
    @Volatile private var captureSource: CaptureSource? = null
    private var deviceClass: String = "UNKNOWN"
    private var timerDurationSec: Long? = null
    private var autoStopJobActive: Boolean = false

    private var audioSession: AudioSessionHandle? = null

    private val notificationManager by lazy {
        getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                val durationSec = intent.getLongExtra(EXTRA_TIMER_DURATION_SEC, -1L).takeIf { it > 0 }
                val dc = intent.getStringExtra(EXTRA_DEVICE_CLASS) ?: "UNKNOWN"
                startCapture(timerSec = durationSec, deviceClass = dc)
            }
            ACTION_STOP -> {
                stopCapture(stopReason = "user", makeNotes = intent.getBooleanExtra(EXTRA_MAKE_NOTES, false))
            }
            else -> {
                // no-op
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        stopCapture(stopReason = "service_destroy")
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun startCapture(timerSec: Long?, deviceClass: String) {
        if (recorder != null) {
            Log.w(TAG, "startCapture called while already recording")
            return
        }
        if (!PluginVoicePermissions.hasRequiredPermissions(this)) {
            Log.w(TAG, "Cannot start meeting capture: microphone or notification permission is missing")
            UsageAnalytics.recorder?.record(UsageFeature.MEETING_NOTES, UsageOutcome.FAILURE, reason = "permission")
            broadcastState(isRecording = false, error = "Microphone and notification permissions are required")
            stopSelf()
            return
        }

        this.deviceClass = deviceClass
        this.timerDurationSec = timerSec
        this.startedAtMs = System.currentTimeMillis()

        // Pause the automatic glasses audio loop while meeting capture is running.
        AutoAudioCapturePrefs.setPausedForMeeting(applicationContext, true)

        // Foreground first: starting the glasses' stream or joining their Bluetooth route can take seconds (up to 6 s
        // for a legacy SCO link), and Android stops a service that has not called startForeground in time.
        startForeground(NOTIFICATION_ID, buildNotification(isRecording = true, source = null))

        // The glasses microphone a question would use: their SDK stream (Mentra Live, Even, MemoMind, EyeVue: the
        // stream is encoded here, MediaRecorder cannot take it), else their headset (HFP) microphone; else the phone's,
        // without touching the audio route (no communication mode, no wait for an SCO link that cannot come up, never
        // another paired headset).
        val stream = runCatching { VendorPcmMicrophone.forSelectedGlasses(this) }.getOrNull()?.takeIf { it.sampleRateHz == SAMPLE_RATE }
        val planned = QuestionMicrophone.glassesMicrophone(this, sdkStreamAvailable = stream != null)
        // A recording coexists with interactive sessions and ends an ambient speech probe.
        val firstSession = openSession(planned)
        audioSession = firstSession

        serviceScope.launch {
            var session = firstSession
            var microphone = planned
            if (microphone == GlassesMicrophone.SDK_STREAM && stream != null && session != null) {
                val outputFile = createOutputFile()
                val started = startStreamRecording(stream, session, outputFile)
                if (started != null) {
                    recorder = started
                    outputPath = outputFile.absolutePath
                    onRecordingStarted(CaptureSource.GLASSES_MIC, timerSec)
                    return@launch
                }
                outputFile.delete()
                // The stream did not start: the question's fallback route (MemoMind, EyeVue: HFP), else the phone.
                microphone = QuestionMicrophone.glassesMicrophone(applicationContext, sdkStreamAvailable = false)
                session.close()
                session = openSession(microphone)
                audioSession = session
            }
            val glassesHeadset = microphone == GlassesMicrophone.HEADSET
            val route = if (session != null && glassesHeadset) {
                session.connectRoute(
                    preferredDeviceName = QuestionMicrophone.selectedGlassesHeadsetName(applicationContext),
                    requireUnambiguous = true,
                )
            } else {
                AudioRouteResult.PHONE
            }
            if (glassesHeadset && !route.bluetoothActive) {
                Log.w(TAG, "Glasses microphone did not connect (ambiguous=${route.ambiguous}); using phone mic")
                // A phone recording keeps normal audio mode.
                session?.leaveRoute()
            } else if (!glassesHeadset) {
                Log.i(TAG, "No glasses headset microphone; using phone mic")
            }

            val source = if (route.bluetoothActive) CaptureSource.BLUETOOTH_MIC else CaptureSource.PHONE_MIC
            captureSource = source

            val outputFile = createOutputFile()
            outputPath = outputFile.absolutePath
            Log.i(TAG, "Preparing audio capture source=$source path=${outputFile.absolutePath}")

            val startOk = runCatching {
                val r = MediaRecorder()

                // VOICE_COMMUNICATION tends to honor BT comm routes better than MIC on many devices.
                val audioSource = if (route.bluetoothActive) MediaRecorder.AudioSource.VOICE_COMMUNICATION else MediaRecorder.AudioSource.MIC

                r.setAudioSource(audioSource)

                // If we can identify the BT input device, explicitly prefer it.
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    route.inputDevice?.let { r.setPreferredDevice(it) }
                }

                // Keep a widely supported output profile for MVP export/transcription pipeline.
                r.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
                r.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
                // Speech: 16 kHz mono AAC at 48 kbit/s. What the transcribers take (Parakeet, the speaker model and the
                // relay's speech-to-text all want 16 kHz), and ~9 min fit one relay transcription request (3.2 MB).
                // AacM4aWriter writes the same for the glasses' stream.
                r.setAudioChannels(1)
                r.setAudioEncodingBitRate(BIT_RATE)
                r.setAudioSamplingRate(SAMPLE_RATE)
                r.setOutputFile(outputFile.absolutePath)
                r.prepare()
                r.start()

                recorder = MediaRecorderRecording(r)
                if (route.bluetoothActive && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) followHeadsetDrop(r)
                Log.i(TAG, "MediaRecorder started source=$source path=${outputFile.absolutePath}")
                true
            }.getOrElse { e ->
                Log.e(TAG, "Failed to start MediaRecorder", e)
                false
            }

            if (!startOk) {
                // If we failed to start recording, release any BT routing changes.
                audioSession?.close()
                audioSession = null
                // If meeting capture never started, undo the pause.
                AutoAudioCapturePrefs.setPausedForMeeting(applicationContext, false)
                broadcastState(isRecording = false, error = "Failed to start recording")
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return@launch
            }
            onRecordingStarted(source, timerSec)
        }
    }

    private fun openSession(microphone: GlassesMicrophone): AudioSessionHandle? {
        val route = when (microphone) {
            GlassesMicrophone.SDK_STREAM -> AudioRoutePreference.DEVICE_SDK
            GlassesMicrophone.HEADSET -> AudioRoutePreference.BLUETOOTH_IF_CONNECTED
            GlassesMicrophone.NONE -> AudioRoutePreference.SYSTEM_DEFAULT
        }
        return AudioSessionCoordinator.tryOpen(this, AudioSessionRequest.Recording(TAG, route = route))
    }

    /**
     * Records the glasses' SDK stream into [file] (AAC/M4A like MediaRecorder's) with a [MeetingPcmPump]: a dropped
     * stream is reopened, else the meeting goes on from the phone's microphone in the same file; when that fails too
     * the meeting is finished. Null when the stream did not start.
     */
    private suspend fun startStreamRecording(stream: VendorPcmMicrophone, session: AudioSessionHandle, file: File): ActiveRecording? {
        val glasses = GlassesStreamPcmSource(stream, QuestionMicrophone.SDK_STREAM_START_TIMEOUT_MS)
        try {
            glasses.open()
        } catch (error: Exception) {
            if (error is kotlinx.coroutines.CancellationException) kotlinx.coroutines.currentCoroutineContext().ensureActive()
            Log.w(TAG, "Glasses microphone stream did not start (${error.javaClass.simpleName})")
            glasses.close()
            return null
        }
        val writer = try {
            AacM4aWriter(file, SAMPLE_RATE, BIT_RATE)
        } catch (error: Exception) {
            Log.e(TAG, "AAC encoder unavailable for the glasses stream", error)
            glasses.close()
            return null
        }
        val pump = MeetingPcmPump(
            sink = writer,
            glasses = glasses,
            phone = { PhonePcmSource(session, SAMPLE_RATE) },
            clock = android.os.SystemClock::elapsedRealtime,
            onPhone = ::onSwitchedToPhoneMicrophone,
            log = { Log.i(TAG, it) },
            sampleRate = SAMPLE_RATE,
        )
        val job = serviceScope.launch {
            pump.run()
            // Neither the glasses' stream nor the phone's microphone records any more: end the meeting cleanly.
            stopCapture(stopReason = "microphone_lost")
        }
        Log.i(TAG, "Recording the glasses microphone stream path=${file.absolutePath}")
        return StreamRecording(writer, job)
    }

    /**
     * The glasses' headset (HFP/SCO) microphone dropped and Android moved the recording to the phone's built-in
     * microphone: the meeting's source says so. Only after the recording was seen on the Bluetooth microphone, so an
     * early routing report before the SCO link settles is not taken for a drop.
     */
    @androidx.annotation.RequiresApi(Build.VERSION_CODES.P)
    private fun followHeadsetDrop(recorder: MediaRecorder) {
        fun isHeadset(type: Int?) = type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
            (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && type == AudioDeviceInfo.TYPE_BLE_HEADSET)
        var sawHeadset = isHeadset(recorder.routedDevice?.type)
        recorder.addOnRoutingChangedListener({ routing ->
            val type = routing.routedDevice?.type ?: return@addOnRoutingChangedListener
            if (isHeadset(type)) {
                sawHeadset = true
            } else if (sawHeadset && type == AudioDeviceInfo.TYPE_BUILTIN_MIC) {
                Log.i(TAG, "Glasses headset microphone dropped; the meeting continues from the phone microphone")
                onSwitchedToPhoneMicrophone()
            }
        }, android.os.Handler(android.os.Looper.getMainLooper()))
    }

    /**
     * The phone's microphone records the rest of the meeting (the glasses' stream or headset dropped): the recording's
     * source, its notification and the screens that show it say "Phone microphone" from now on, and so does the saved
     * recording.
     */
    private fun onSwitchedToPhoneMicrophone() {
        if (recorder == null || captureSource == CaptureSource.PHONE_MIC) return
        captureSource = CaptureSource.PHONE_MIC
        MeetingCapturePrefs.setRecording(
            context = applicationContext,
            isRecording = true,
            startAtMs = startedAtMs,
            source = CaptureSource.PHONE_MIC,
            audioPath = outputPath,
            deviceClass = deviceClass,
        )
        notificationManager.notify(NOTIFICATION_ID, buildNotification(isRecording = true, source = CaptureSource.PHONE_MIC))
        broadcastState(isRecording = true, source = CaptureSource.PHONE_MIC)
    }

    private fun onRecordingStarted(source: CaptureSource, timerSec: Long?) {
        captureSource = source
        UsageAnalytics.recorder?.record(UsageFeature.MEETING_NOTES, UsageOutcome.SUCCESS)
        // Spark Meetings labels speakers after the recording: have its speaker model ready by then.
        runCatching { com.fersaiyan.cyanbridge.plugins.meetingsparknotes.MeetingTranscriber.prefetchSpeakerModel(applicationContext) }

        MeetingCapturePrefs.setRecording(
            context = applicationContext,
            isRecording = true,
            startAtMs = startedAtMs,
            source = source,
            audioPath = outputPath,
            deviceClass = deviceClass
        )

        startForeground(NOTIFICATION_ID, buildNotification(isRecording = true, source = source))
        broadcastState(isRecording = true, source = source)

        if (timerSec != null && !autoStopJobActive) {
            autoStopJobActive = true
            serviceScope.launch {
                delay(timerSec * 1000L)
                stopCapture(stopReason = "timer")
            }
        }
    }

    private fun stopCapture(stopReason: String?, makeNotes: Boolean = false) {
        val session = audioSession
        val r = recorder ?: run {
            if (session != null && audioSession === session) {
                audioSession = null
                session.close()
            }
            stopSelf()
            return
        }
        recorder = null
        audioSession = null

        serviceScope.launch {
            val error: String? = r.stop()

            session?.close()

            val endedAtMs = System.currentTimeMillis()
            val started = startedAtMs ?: endedAtMs
            val durationSec = ((endedAtMs - started).coerceAtLeast(0L)) / 1000L
            val path = outputPath

            MeetingCapturePrefs.setRecording(
                context = applicationContext,
                isRecording = false
            )

            // Resume the automatic glasses audio loop (if enabled) once meeting capture ends.
            AutoAudioCapturePrefs.setPausedForMeeting(applicationContext, false)

            if (path != null) {
                val outputFile = File(path)
                Log.i(
                    TAG,
                    "Finalizing audio capture path=$path exists=${outputFile.exists()} bytes=${outputFile.length()} " +
                        "durationSec=$durationSec stopReason=$stopReason error=${error ?: "none"}",
                )
                runCatching {
                    val sessionId = MyApplication.repository.insertCaptureSession(
                        CaptureSession(
                            startedAt = started,
                            endedAt = endedAtMs,
                            durationSec = durationSec,
                            deviceClass = deviceClass,
                            captureSource = (captureSource ?: CaptureSource.PHONE_MIC).name,
                            audioPath = path,
                            timerDurationSec = timerDurationSec,
                            stopReason = stopReason,
                            error = error,
                        )
                    )
                    Log.i(TAG, "Persisted capture session id=$sessionId path=$path")
                    MyApplication.repository.getCaptureSessionById(sessionId)?.let { saved ->
                        val notes = com.fersaiyan.cyanbridge.plugins.meetingsparknotes.MeetingNotesWorker
                        if (makeNotes) notes.enqueue(applicationContext, saved.id) else notes.onRecordingSaved(applicationContext, saved)
                    }
                }.onFailure { dbErr ->
                    Log.e(TAG, "Failed to persist capture session", dbErr)
                }
            }

            broadcastState(isRecording = false, source = captureSource, stopReason = stopReason, error = error)
            notificationManager.notify(NOTIFICATION_ID, buildNotification(isRecording = false, source = captureSource))
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    private fun createOutputFile(): File {
        val dir = File(getExternalFilesDir(null), "recordings")
        if (!dir.exists()) dir.mkdirs()
        val ts = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        return File(dir, "meeting_${ts}.m4a")
    }

    private fun ensureNotificationChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val channel = NotificationChannel(
            NOTIFICATION_CHANNEL_ID,
            "Meeting capture",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Shows recording indicator while meeting capture is active"
        }
        notificationManager.createNotificationChannel(channel)
    }

    private fun buildNotification(isRecording: Boolean, source: CaptureSource?): Notification {
        val openIntent = Intent(this, MainActivity::class.java)
        val openPi = PendingIntent.getActivity(
            this,
            0,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopIntent = Intent(this, MeetingCaptureService::class.java).apply { action = ACTION_STOP }
        val stopPi = PendingIntent.getService(
            this,
            1,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val title = if (isRecording) "Recording meeting" else "Meeting recording stopped"
        val src = when (source) {
            CaptureSource.BLUETOOTH_MIC -> "Bluetooth mic"
            CaptureSource.GLASSES_MIC -> "Glasses mic"
            CaptureSource.PHONE_MIC -> "Phone mic"
            null -> ""
        }
        val text = if (isRecording) {
            if (src.isNotBlank()) "Source: $src" else "Recording…"
        } else {
            "Tap to open"
        }

        return NotificationCompat.Builder(this, NOTIFICATION_CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle(title)
            .setContentText(text)
            .setContentIntent(openPi)
            .setOngoing(isRecording)
            .addAction(
                NotificationCompat.Action.Builder(
                    0,
                    "Stop",
                    stopPi
                ).build()
            )
            .apply {
                // How long it has been recording, and when the meeting timer stops it.
                val started = startedAtMs
                if (isRecording && started != null && started > 0L) {
                    setShowWhen(true).setWhen(started).setUsesChronometer(true)
                    setSubText(PluginSessions.stopText(this@MeetingCaptureService, timerDurationSec?.let { started + it * 1000L }))
                }
            }
            .build()
    }

    private fun broadcastState(
        isRecording: Boolean,
        source: CaptureSource? = null,
        stopReason: String? = null,
        error: String? = null,
    ) {
        val i = Intent(ACTION_STATE).apply {
            putExtra(EXTRA_IS_RECORDING, isRecording)
            putExtra(EXTRA_SOURCE, source?.name)
            putExtra(EXTRA_STOP_REASON, stopReason)
            putExtra(EXTRA_ERROR, error)
        }
        LocalBroadcastManager.getInstance(applicationContext).sendBroadcast(i)
    }

    /** A meeting recording in progress; [stop] finishes the file and returns an error text, or null. */
    private interface ActiveRecording {
        suspend fun stop(): String?
    }

    private class MediaRecorderRecording(private val recorder: MediaRecorder) : ActiveRecording {
        override suspend fun stop(): String? {
            val error = runCatching { recorder.stop() }.exceptionOrNull()?.let { e ->
                Log.w(TAG, "MediaRecorder.stop() failed", e)
                e.message ?: "stop_failed"
            }
            runCatching { recorder.reset() }
            runCatching { recorder.release() }
            return error
        }
    }

    /** The glasses' stream: stops the pump (which releases the stream or the phone microphone), then ends the file. */
    private class StreamRecording(private val writer: AacM4aWriter, private val pump: kotlinx.coroutines.Job) : ActiveRecording {
        override suspend fun stop(): String? {
            // stopCapture can run from the pump's own job (both microphones gone): it must not wait for itself.
            if (pump !== kotlinx.coroutines.currentCoroutineContext()[kotlinx.coroutines.Job]) pump.cancelAndJoin()
            return runCatching { writer.close() }.exceptionOrNull()?.let { e ->
                Log.w(TAG, "Glasses stream recording did not finish cleanly", e)
                e.message ?: "stop_failed"
            }
        }
    }

    companion object {
        private const val TAG = "MeetingCaptureService"
        private const val SAMPLE_RATE = 16_000
        private const val BIT_RATE = 48_000

        const val ACTION_START = "com.fersaiyan.cyanbridge.action.MEETING_CAPTURE_START"
        const val ACTION_STOP = "com.fersaiyan.cyanbridge.action.MEETING_CAPTURE_STOP"

        const val ACTION_STATE = "com.fersaiyan.cyanbridge.action.MEETING_CAPTURE_STATE"
        const val EXTRA_IS_RECORDING = "extra_is_recording"
        const val EXTRA_SOURCE = "extra_source"
        const val EXTRA_STOP_REASON = "extra_stop_reason"
        const val EXTRA_ERROR = "extra_error"

        const val EXTRA_TIMER_DURATION_SEC = "extra_timer_duration_sec"
        private const val EXTRA_MAKE_NOTES = "extra_make_notes"
        const val EXTRA_DEVICE_CLASS = "extra_device_class"

        private const val NOTIFICATION_CHANNEL_ID = "meeting_capture"
        private const val NOTIFICATION_ID = 936

        fun start(context: Context, timerDurationSec: Long?, deviceClass: String) {
            if (!PluginVoicePermissions.hasRequiredPermissions(context)) {
                val activity = context.findFragmentActivity()
                if (activity != null) {
                    PluginVoicePermissions.ensure(activity) {
                        start(context, timerDurationSec, deviceClass)
                    }
                } else {
                    Log.w(TAG, "Cannot request meeting capture permissions without an Activity context")
                }
                return
            }
            val intent = Intent(context, MeetingCaptureService::class.java).apply {
                action = ACTION_START
                if (timerDurationSec != null && timerDurationSec > 0) {
                    putExtra(EXTRA_TIMER_DURATION_SEC, timerDurationSec)
                }
                putExtra(EXTRA_DEVICE_CLASS, deviceClass)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        /** [makeNotes]: the user asked for this meeting's notes, whatever Spark Meetings' automatic setting is. */
        fun stop(context: Context, makeNotes: Boolean = false) {
            val intent = Intent(context, MeetingCaptureService::class.java).apply {
                action = ACTION_STOP
                putExtra(EXTRA_MAKE_NOTES, makeNotes)
            }
            context.startService(intent)
        }
    }
}
