package com.fersaiyan.cyanbridge.shared.platform

import com.fersaiyan.cyanbridge.data.local.iosAppDatabase
import com.fersaiyan.cyanbridge.shared.chat.ExternalChatExportParser
import com.fersaiyan.cyanbridge.shared.diagnostics.DiagnosticEvents
import com.fersaiyan.cyanbridge.shared.diagnostics.DiagnosticReport
import com.fersaiyan.cyanbridge.shared.diagnostics.DiagnosticReportComposer
import com.fersaiyan.cyanbridge.shared.diagnostics.DiagnosticReportInput
import com.fersaiyan.cyanbridge.shared.diagnostics.DiagnosticTrigger
import com.fersaiyan.cyanbridge.shared.generated.resources.*
import com.fersaiyan.cyanbridge.shared.memoryvault.MemoryVaultMaintenance
import com.fersaiyan.cyanbridge.shared.persistence.ChatEntity
import com.fersaiyan.cyanbridge.shared.persistence.ChatMessageEntity
import com.fersaiyan.cyanbridge.shared.persistence.ChatRepository
import com.fersaiyan.cyanbridge.shared.persistence.MediaRecordRepository
import com.fersaiyan.cyanbridge.shared.persistence.NotesRepository
import com.fersaiyan.cyanbridge.shared.prefs.AppPrefs
import com.fersaiyan.cyanbridge.shared.ui.dialog.AppDialogAction
import com.fersaiyan.cyanbridge.shared.ui.dialog.AppDialogs
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.jetbrains.compose.resources.getString
import platform.Foundation.NSData
import platform.Foundation.NSDate
import platform.Foundation.NSDateFormatter
import platform.Foundation.NSFileManager
import platform.Foundation.NSLocale
import platform.Foundation.NSTemporaryDirectory
import platform.Foundation.NSURL
import platform.Foundation.dataWithContentsOfURL
import platform.UIKit.UIDevice
import platform.UIKit.UIDocumentPickerDelegateProtocol
import platform.UIKit.UIDocumentPickerViewController
import platform.UniformTypeIdentifiers.UTType
import platform.UniformTypeIdentifiers.UTTypeData
import platform.UniformTypeIdentifiers.UTTypeJSON
import platform.UniformTypeIdentifiers.UTTypeZIP
import platform.darwin.NSObject
import kotlin.coroutines.resume

/** Settings actions for the iOS host (Android: SettingsDestination and its helpers). */
@OptIn(ExperimentalForeignApi::class, kotlin.experimental.ExperimentalNativeApi::class)
class IosSettingsPlatform(
    private val chatRepository: ChatRepository,
    private val notesRepository: NotesRepository,
    private val mediaRecordRepository: MediaRecordRepository,
    private val meetingRecorder: IosMeetingRecorder,
    private val relayBaseUrl: String,
) : SharedSettingsPlatform {
    override val geminiLiveAvailable: Boolean get() = true

    override val geminiLivePeriodicPhotos: Boolean get() = true

    override val voiceShortcuts: com.fersaiyan.cyanbridge.shared.assistant.VoiceShortcutBook get() = IosLocalAnswers.shortcuts

    /** Android 2.6.1 Settings ▸ "Keep AI ready while glasses are connected" (IosModelResidency), on by default. */
    override val keepAiReadyAvailable: Boolean get() = true

    override fun keepAiReady(): Boolean = IosModelResidency.settingOn()

    override fun setKeepAiReady(enabled: Boolean) = IosModelResidency.setEnabled(enabled)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var pickerDelegate: DocumentPickerDelegate? = null
    private val backup by lazy { IosLocalDataBackup(chatRepository, notesRepository, meetingRecorder) }
    private val clearer by lazy { IosLocalDataClearer(chatRepository, notesRepository, meetingRecorder) }

    // ── Language (Android: ExpressiveDialogs.singleChoice over AppLanguage) ──

    override val appLanguages: List<SharedAppLanguage>
        get() = IosAppLanguage.options.map { SharedAppLanguage(it.id, it.label) }

    override val selectedAppLanguageId: String get() = IosAppLanguage.selectedId

    override fun selectAppLanguage(id: String) = IosAppLanguage.select(id)

    override fun appLanguageLabel(): String = IosAppLanguage.selectedLabel

    override fun openLocalModels() = IosLocalModels.open()

    /** Android SettingsDestination offers Settings ▸ Glasses controls on every build. */
    override val glassesControlsAvailable: Boolean get() = true

    override fun openGlassesControls() = IosGlassesGuide.open(tour = false)

    // ── Data (Android: LocalDataBackupManager, LocalDataClearer) ──

    override suspend fun exportLocalData(onStarted: suspend () -> Unit): SharedBackupCounts? {
        onStarted()
        val stamp = NSDateFormatter().apply {
            dateFormat = "yyyyMMdd_HHmm"
            locale = NSLocale(localeIdentifier = "en_US_POSIX")
        }.stringFromDate(NSDate())
        val path = NSTemporaryDirectory() + "cyanbridge_backup_$stamp.zip"
        val counts = try {
            backup.exportTo(path)
        } catch (error: Throwable) {
            IosMediaPlatform.deleteFile(path)
            throw error
        }
        // Android: the user chooses where the ZIP goes (CreateDocument); iOS: the Files "Save" sheet.
        val saved = saveToFiles(NSURL.fileURLWithPath(path))
        IosMediaPlatform.deleteFile(path)
        if (!saved) return null
        return SharedBackupCounts(
            threadCount = counts.threadCount,
            messageCount = counts.messageCount,
            memoryFileCount = counts.memoryFileCount,
            recordingFileCount = counts.recordingFileCount,
            vaultItemCount = counts.vaultItemCount,
        )
    }

    override suspend fun pickBackupFile(): ByteArray? = pickFile(listOf(UTTypeZIP, UTTypeJSON, UTTypeData))

    override suspend fun importLocalData(backup: ByteArray): SharedBackupCounts {
        val counts = this.backup.importFrom(backup)
        return SharedBackupCounts(
            threadCount = counts.threadCount,
            messageCount = counts.messageCount,
            memoryFileCount = counts.memoryFileCount,
            recordingFileCount = counts.recordingFileCount,
            vaultItemCount = counts.vaultItemCount,
        )
    }

    override suspend fun clearLocalData(): SharedClearResult {
        val result = clearer.clearAll()
        return SharedClearResult(result.deletedFiles, result.errors)
    }

    override fun importChatGptData() = importExternal(ExternalChatExportParser.Provider.CHATGPT)

    override fun importClaudeData() = importExternal(ExternalChatExportParser.Provider.CLAUDE)

    private fun importExternal(provider: ExternalChatExportParser.Provider) {
        scope.launch {
            val text = pickFile(listOf(UTTypeJSON))?.decodeToString() ?: return@launch
            val conversations = runCatching { ExternalChatExportParser.parse(text, provider) }.getOrElse {
                showMessage(
                    getString(Res.string.i18n_ios_settings_import_failed_title),
                    getString(Res.string.i18n_ios_settings_import_choose_export, provider.label),
                )
                return@launch
            }
            val existing = chatRepository.getAllChats().map { it.id }.toSet()
            val prefix = provider.name.lowercase()
            var imported = 0
            conversations.forEach { conversation ->
                val chatId = "$prefix-${conversation.id}"
                if (chatId in existing) return@forEach
                val createdAt = conversation.turns.firstOrNull { it.timestampMs > 0 }?.timestampMs ?: platformCurrentTimeMillis()
                val updatedAt = conversation.turns.maxOf { it.timestampMs }.takeIf { it > 0 } ?: createdAt
                chatRepository.insertChat(ChatEntity(chatId, conversation.title, createdAt, updatedAt))
                conversation.turns.forEachIndexed { index, turn ->
                    chatRepository.insertMessage(
                        ChatMessageEntity(
                            id = "$chatId-$index",
                            chatId = chatId,
                            role = turn.role,
                            content = turn.text,
                            timestamp = turn.timestampMs.takeIf { it > 0 } ?: (createdAt + index),
                        ),
                    )
                }
                imported++
            }
            showMessage(
                getString(Res.string.i18n_ios_settings_import_complete_title),
                getString(Res.string.i18n_ios_settings_import_external_done, imported, provider.label),
            )
        }
    }

    // ── Support (Android: DebugLogSupport) ──

    override fun debugReportContactEmail(): String = IosProAccountPlatform.accountEmail()

    override suspend fun buildDebugReport(issueType: String, note: String, contactEmail: String): DiagnosticReport {
        val now = platformCurrentTimeMillis()
        val device = UIDevice.currentDevice
        val window = VOLUNTARY_EVENT_WINDOW_MS
        return DiagnosticReportComposer.compose(
            DiagnosticReportInput(
                trigger = DiagnosticTrigger.VOLUNTARY,
                issueType = issueType,
                description = note.ifBlank { "Report sent from Settings without a description" },
                userNote = note.takeIf { it.isNotBlank() },
                contactEmail = contactEmail.takeIf { it.isNotBlank() },
                requestMetadata = null,
                appVersion = bundleValue("CFBundleShortVersionString"),
                versionCode = bundleValue("CFBundleVersion").toLongOrNull() ?: 0L,
                buildType = if (Platform.isDebugBinary) "debug" else "release",
                header = linkedMapOf(
                    "app" to linkedMapOf(
                        "platform" to "iOS",
                        "version" to bundleValue("CFBundleShortVersionString"),
                        "build" to bundleValue("CFBundleVersion"),
                        "language" to IosAppLanguage.selectedId,
                    ),
                    "device" to linkedMapOf(
                        "model" to device.model,
                        "system" to "${device.systemName} ${device.systemVersion}",
                        "free_storage_mb" to freeStorageMb(),
                    ),
                    "ai" to linkedMapOf("provider" to AppPrefs.SharedSettings.providerType.get()),
                ),
                extraDiagnostics = "",
                events = DiagnosticEvents.log.recent(now - window),
                eventWindowMs = window,
                lastExit = null,
                logcat = PlatformLogger.recentLogs(),
                createdAtMs = now,
                destination = relayBaseUrl.substringAfter("://").substringBefore('/'),
            ),
        )
    }

    override suspend fun sendDebugReport(report: DiagnosticReport): Result<String> = runCatching {
        val token = IosProAccountCredentials.apiToken
        val headers = buildMap {
            put("Content-Type", "application/json; charset=utf-8")
            if (token.isNotBlank()) put("Authorization", "Bearer $token")
        }
        val response = PlatformHttpClient().post("$relayBaseUrl/logs/submit", report.serialized, headers)
        check(response.isSuccessful) { "HTTP ${response.statusCode}: ${response.body.take(200)}" }
        runCatching { Json.parseToJsonElement(response.body).jsonObject["log_id"]?.jsonPrimitive?.content }
            .getOrNull()?.takeIf { it.isNotBlank() } ?: "submitted"
    }

    override suspend fun emailDebugReport(issueType: String, note: String, contactEmail: String, report: DiagnosticReport): Boolean {
        val safeIssue = issueType.replace(Regex("[^A-Za-z0-9]+"), "_").trim('_').ifBlank { "logs" }
        val path = NSTemporaryDirectory() + "cyanbridge_logs_${safeIssue}_${platformCurrentTimeMillis()}.txt"
        check(IosMediaPlatform.writeFile(path, report.preview.encodeToByteArray())) { "Could not write the log file" }
        // Android hands the file to an email app with the support address; iOS offers it in the share sheet.
        IosMediaPlatform.shareMedia(listOf(path))
        return true
    }

    override fun stopMeetingCapture() = meetingRecorder.stopMeetingCapture()

    // ── Memory vault ──

    override val vault: SharedVaultControl = object : SharedVaultControl by IosVaultLock {
        override suspend fun reset() {
            IosVaultLock.reset()
            IosLocalAgentMemory.ensureSeedFiles()
        }
    }

    override suspend fun deletePassiveCapture() {
        runCatching { MemoryVaultMaintenance(iosAppDatabase).deleteAllScreenOcrArtifacts(platformCurrentTimeMillis()) }
        IosLocalAgentMemory.deletePassiveCaptureFiles()
    }

    // ── UIKit helpers ──

    private suspend fun pickFile(types: List<UTType>): ByteArray? = suspendCancellableCoroutine { continuation ->
        val presenter = IosMediaPlatform.topViewController()
        if (presenter == null) {
            continuation.resume(null)
            return@suspendCancellableCoroutine
        }
        val picker = UIDocumentPickerViewController(forOpeningContentTypes = types, asCopy = true)
        val delegate = DocumentPickerDelegate { url ->
            pickerDelegate = null
            val bytes = url?.let { NSData.dataWithContentsOfURL(it)?.toKotlinBytes() }
            if (continuation.isActive) continuation.resume(bytes)
        }
        pickerDelegate = delegate // UIDocumentPickerViewController holds its delegate weakly.
        picker.delegate = delegate
        presenter.presentViewController(picker, animated = true, completion = null)
    }

    /** The Files "Save" sheet for [url]; true when the user saved it somewhere. */
    private suspend fun saveToFiles(url: NSURL): Boolean = suspendCancellableCoroutine { continuation ->
        val presenter = IosMediaPlatform.topViewController()
        if (presenter == null) {
            continuation.resume(false)
            return@suspendCancellableCoroutine
        }
        val picker = UIDocumentPickerViewController(forExportingURLs = listOf(url), asCopy = true)
        val delegate = DocumentPickerDelegate { saved ->
            pickerDelegate = null
            if (continuation.isActive) continuation.resume(saved != null)
        }
        pickerDelegate = delegate
        picker.delegate = delegate
        presenter.presentViewController(picker, animated = true, completion = null)
    }

    private suspend fun showMessage(title: String, message: String) {
        AppDialogs.alert(title = title, message = message, confirm = AppDialogAction(getString(Res.string.i18n_ios_app_ok)))
    }

    private fun bundleValue(key: String): String =
        platform.Foundation.NSBundle.mainBundle.objectForInfoDictionaryKey(key) as? String ?: "unknown"

    private fun freeStorageMb(): String {
        val attributes = NSFileManager.defaultManager.attributesOfFileSystemForPath(PlatformFilePaths.dataDirectory(), error = null)
        val free = (attributes?.get(platform.Foundation.NSFileSystemFreeSize) as? Number)?.toLong() ?: return "unknown"
        return (free / (1024 * 1024)).toString()
    }

    private companion object {
        /** Android DebugLogSupport.VOLUNTARY_EVENT_WINDOW_MS. */
        const val VOLUNTARY_EVENT_WINDOW_MS = 30 * 60_000L
    }
}

private class DocumentPickerDelegate(
    private val onPicked: (NSURL?) -> Unit,
) : NSObject(), UIDocumentPickerDelegateProtocol {
    override fun documentPicker(controller: UIDocumentPickerViewController, didPickDocumentsAtURLs: List<*>) {
        onPicked(didPickDocumentsAtURLs.firstOrNull() as? NSURL)
    }

    override fun documentPickerWasCancelled(controller: UIDocumentPickerViewController) = onPicked(null)
}
