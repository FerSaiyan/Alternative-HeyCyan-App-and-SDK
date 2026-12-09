package com.fersaiyan.cyanbridge.shared.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.fersaiyan.cyanbridge.shared.diagnostics.DiagnosticReport
import com.fersaiyan.cyanbridge.shared.generated.resources.*
import com.fersaiyan.cyanbridge.shared.platform.SharedSettingsPlatform
import com.fersaiyan.cyanbridge.shared.ui.dialog.AppAlert
import com.fersaiyan.cyanbridge.shared.ui.dialog.AppDialogAction
import com.fersaiyan.cyanbridge.shared.ui.dialog.AppDialogs
import com.fersaiyan.cyanbridge.shared.ui.dialog.AppSingleChoiceList
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.getString
import org.jetbrains.compose.resources.stringResource

/**
 * Settings ▸ Support ▸ Send debug logs on the shared hosts, as Android's DebugLogSupport.showVoluntaryReportDialog:
 * an issue type, an optional note and contact email, then Send, or Preview (with Send and Email instead).
 */
object DebugReportDialogs {
    const val MAX_NOTE_LENGTH = 1_000
    const val MAX_CONTACT_EMAIL_LENGTH = 320

    /** Android's issue types; the server receives these English names, the dialog shows them translated. */
    val ISSUE_TYPES = listOf(
        "P2P/WiFi sync issue",
        "Image query failed",
        "Voice command not working",
        "BLE connection issue",
        "App crash/ANR",
        "Other/General",
    )

    private val ISSUE_LABELS: List<StringResource> = listOf(
        Res.string.i18n_logs_issue_sync,
        Res.string.i18n_logs_issue_image,
        Res.string.i18n_logs_issue_voice,
        Res.string.i18n_logs_issue_ble,
        Res.string.i18n_logs_issue_crash,
        Res.string.i18n_logs_issue_other,
    )

    /** Android DebugLogSupport.isValidOptionalContactEmail. */
    fun isValidOptionalContactEmail(value: String): Boolean {
        val email = value.trim()
        return email.isBlank() ||
            (email.length <= MAX_CONTACT_EMAIL_LENGTH && email.matches(Regex("[^\\s@]+@[^\\s@]+\\.[^\\s@]+")))
    }

    fun showVoluntaryReport(platform: SharedSettingsPlatform, scope: CoroutineScope) {
        val initialEmail = platform.debugReportContactEmail()
        AppDialogs.show { close ->
            ReportForm(
                initialEmail = initialEmail,
                close = close,
                onSend = { issue, note, email ->
                    scope.launch { buildThen(platform, issue, note, email) { report -> upload(platform, report) } }
                },
                onPreview = { issue, note, email ->
                    scope.launch {
                        buildThen(platform, issue, note, email) { report -> showPreview(platform, scope, issue, note, email, report) }
                    }
                },
            )
        }
    }

    private suspend fun buildThen(
        platform: SharedSettingsPlatform,
        issueType: String,
        note: String,
        contactEmail: String,
        then: suspend (DiagnosticReport) -> Unit,
    ) {
        AppDialogs.toast(getString(Res.string.i18n_logs_collecting))
        runCatching { platform.buildDebugReport(issueType, note, contactEmail) }
            .onSuccess { then(it) }
            .onFailure { AppDialogs.toast(getString(Res.string.i18n_logs_collect_failed, it.message.toString()), long = true) }
    }

    private suspend fun upload(platform: SharedSettingsPlatform, report: DiagnosticReport) {
        platform.sendDebugReport(report)
            .onSuccess { logId -> AppDialogs.toast(getString(Res.string.i18n_logs_sent, logId), long = true) }
            .onFailure { AppDialogs.toast(getString(Res.string.i18n_logs_send_failed, it.message.toString()), long = true) }
    }

    /** The full report text, exactly as it will be sent. */
    private suspend fun showPreview(
        platform: SharedSettingsPlatform,
        scope: CoroutineScope,
        issueType: String,
        note: String,
        contactEmail: String,
        report: DiagnosticReport,
    ) {
        AppDialogs.alert(
            title = getString(Res.string.i18n_logs_preview_title, report.serialized.length / 1024, report.redactionCount),
            confirm = AppDialogAction(getString(Res.string.action_send)) { scope.launch { upload(platform, report) } },
            dismiss = AppDialogAction(getString(Res.string.action_back)),
            neutral = AppDialogAction(getString(Res.string.i18n_logs_email_instead)) {
                scope.launch {
                    runCatching { platform.emailDebugReport(issueType, note, contactEmail, report) }
                        .onFailure { AppDialogs.toast(getString(Res.string.i18n_logs_prepare_failed, it.message.toString()), long = true) }
                }
            },
        ) {
            SelectionContainer {
                Text(
                    text = report.preview,
                    style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace, fontSize = 11.sp),
                )
            }
        }
    }

    @Composable
    private fun ReportForm(
        initialEmail: String,
        close: () -> Unit,
        onSend: (issueType: String, note: String, email: String) -> Unit,
        onPreview: (issueType: String, note: String, email: String) -> Unit,
    ) {
        var issueIndex by remember { mutableIntStateOf(0) }
        var note by remember { mutableStateOf("") }
        var email by remember { mutableStateOf(initialEmail) }
        var emailError by remember { mutableStateOf<String?>(null) }
        val invalidEmail = stringResource(Res.string.i18n_logs_email_invalid)
        val emailDescription = stringResource(Res.string.i18n_logs_email_description)
        fun validEmail(): String? {
            if (!isValidOptionalContactEmail(email)) {
                emailError = invalidEmail
                return null
            }
            return email.trim()
        }
        fun issueType() = ISSUE_TYPES.getOrElse(issueIndex) { ISSUE_TYPES.first() }
        fun trimmedNote() = note.trim().take(MAX_NOTE_LENGTH)
        AppAlert(
            title = stringResource(Res.string.i18n_logs_title),
            message = null,
            confirm = AppDialogAction(stringResource(Res.string.action_send), dismissOnClick = false) {
                val contact = validEmail() ?: return@AppDialogAction
                close()
                onSend(issueType(), trimmedNote(), contact)
            },
            dismiss = AppDialogAction(stringResource(Res.string.action_cancel)),
            neutral = AppDialogAction(stringResource(Res.string.i18n_logs_preview), dismissOnClick = false) {
                val contact = validEmail() ?: return@AppDialogAction
                close()
                onPreview(issueType(), trimmedNote(), contact)
            },
            close = close,
            body = {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    AppSingleChoiceList(ISSUE_LABELS.map { stringResource(it) }, issueIndex) { issueIndex = it }
                    OutlinedTextField(
                        value = note,
                        onValueChange = { note = it.take(MAX_NOTE_LENGTH) },
                        label = { Text(stringResource(Res.string.i18n_logs_note_label)) },
                        minLines = 2,
                        keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences),
                        modifier = Modifier.fillMaxWidth().testTag("debug_report_note"),
                    )
                    OutlinedTextField(
                        value = email,
                        onValueChange = {
                            email = it.take(MAX_CONTACT_EMAIL_LENGTH)
                            emailError = null
                        },
                        label = { Text(stringResource(Res.string.i18n_logs_email_label)) },
                        singleLine = true,
                        isError = emailError != null,
                        supportingText = emailError?.let { { Text(it) } },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("debug_report_email")
                            .semantics { contentDescription = emailDescription },
                    )
                    Text(
                        text = stringResource(Res.string.i18n_logs_what_is_sent),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            },
        )
    }
}
