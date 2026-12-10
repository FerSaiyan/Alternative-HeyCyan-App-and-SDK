package com.fersaiyan.cyanbridge.shared.ui.localagent

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.fersaiyan.cyanbridge.data.local.entity.PendingAction
import com.fersaiyan.cyanbridge.localagent.LocalAgentAction
import com.fersaiyan.cyanbridge.localagent.LocalAgentActionParser
import com.fersaiyan.cyanbridge.shared.ui.UiMessage
import kotlinx.coroutines.launch
import com.fersaiyan.cyanbridge.shared.generated.resources.*
import org.jetbrains.compose.resources.getString

/** What the platform did with an approval reply: the oldest pending action, and whether it ran. */
data class PendingActionReply(val actionId: Long?, val executed: Boolean)

interface PendingActionsPlatform {
    suspend fun pendingActions(): List<PendingAction>

    /** Approves or rejects the oldest pending action. */
    suspend fun reply(approve: Boolean): PendingActionReply
    fun formatTimestamp(ms: Long): String

    /** Indents a JSON object; other text comes back unchanged. */
    fun prettyJson(json: String): String
    fun showMessage(message: UiMessage)
}

/** The Local Agent's approval queue: the oldest pending action, approved or rejected one at a time. */
class PendingActionsViewModel(private val platform: PendingActionsPlatform) : ViewModel() {
    var pendingCount by mutableStateOf(0)
        private set
    var renderedAction by mutableStateOf("")
        private set
    var hasPendingAction by mutableStateOf(false)
        private set

    init {
        refresh()
    }

    fun refresh() {
        viewModelScope.launch {
            val pending = platform.pendingActions()
            val current = pending.firstOrNull()
            val rendered = if (current != null) render(current) else getString(Res.string.i18n_agent_no_pending_actions)
            pendingCount = pending.size
            hasPendingAction = current != null
            renderedAction = rendered
        }
    }

    fun approve() {
        viewModelScope.launch {
            val reply = platform.reply(approve = true)
            val actionId = reply.actionId
            val message = when {
                actionId == null -> getString(Res.string.i18n_agent_no_pending_action)
                reply.executed -> getString(Res.string.i18n_agent_executed, actionId)
                else -> getString(Res.string.i18n_agent_tasker_failed, actionId)
            }
            platform.showMessage(UiMessage(message))
            refresh()
        }
    }

    fun reject() {
        viewModelScope.launch {
            val reply = platform.reply(approve = false)
            val actionId = reply.actionId
            val message = if (actionId != null) {
                getString(Res.string.i18n_agent_rejected, actionId)
            } else {
                getString(Res.string.i18n_agent_no_pending_action)
            }
            platform.showMessage(UiMessage(message))
            refresh()
        }
    }

    private suspend fun render(action: PendingAction): String {
        val tsText = if (action.ts > 0L) platform.formatTimestamp(action.ts) else "(no-ts)"
        val humanSummary = LocalAgentActionParser.parseList(action.actionJson).map { describe(it) }.joinToString("\n")
        val prettyJson = runCatching {
            val trimmed = action.actionJson.trim()
            if (trimmed.startsWith("{")) platform.prettyJson(trimmed) else trimmed
        }.getOrDefault(action.actionJson)

        return buildString {
            appendLine("id=${action.id}")
            appendLine("ts=$tsText")
            appendLine("source=${action.source}")
            appendLine("status=${action.status}")
            if (!action.result.isNullOrBlank()) appendLine("result=${action.result}")
            appendLine("---")
            if (humanSummary.isNotBlank()) {
                appendLine(humanSummary)
                appendLine("---")
            }
            appendLine(prettyJson)
        }.trimEnd()
    }

    private suspend fun describe(action: LocalAgentAction): String = when (action) {
        is LocalAgentAction.OpenApp -> getString(Res.string.i18n_agent_describe_open_app, action.appName)
        is LocalAgentAction.ClickText -> getString(Res.string.i18n_agent_describe_click, action.text)
        is LocalAgentAction.ClickCoord -> getString(Res.string.i18n_agent_describe_tap_control)
        is LocalAgentAction.TypeText -> getString(Res.string.i18n_agent_describe_type, action.text)
        is LocalAgentAction.PressEnter -> getString(Res.string.i18n_agent_describe_press_enter)
        is LocalAgentAction.Scroll -> getString(Res.string.i18n_agent_describe_scroll)
        is LocalAgentAction.Swipe -> getString(Res.string.i18n_agent_describe_swipe)
        is LocalAgentAction.LongPress -> getString(Res.string.i18n_agent_describe_long_press)
        is LocalAgentAction.GlobalBack -> getString(Res.string.i18n_agent_describe_press_back)
        is LocalAgentAction.GlobalHome -> getString(Res.string.i18n_agent_describe_go_home)
        is LocalAgentAction.OpenNotifications -> getString(Res.string.i18n_agent_describe_open_notifications)
        is LocalAgentAction.OpenRecents -> getString(Res.string.i18n_agent_describe_open_recents)
        is LocalAgentAction.OpenContacts -> getString(Res.string.i18n_agent_describe_open_contacts)
        is LocalAgentAction.MakeCall -> getString(Res.string.i18n_agent_describe_call, action.number)
        is LocalAgentAction.SendSms -> getString(Res.string.i18n_agent_describe_send_sms, action.number)
        is LocalAgentAction.SendEmail -> getString(Res.string.i18n_agent_describe_send_email, action.to)
        is LocalAgentAction.SetAlarm -> getString(Res.string.i18n_agent_describe_set_alarm)
        is LocalAgentAction.ReadScreenAloud -> getString(Res.string.i18n_agent_describe_read_screen)
        is LocalAgentAction.ToggleWifi -> getString(Res.string.i18n_agent_describe_wifi)
        is LocalAgentAction.ToggleBluetooth -> getString(Res.string.i18n_agent_describe_bluetooth)
        is LocalAgentAction.ToggleFlashlight -> getString(Res.string.i18n_agent_describe_flashlight)
        is LocalAgentAction.Wait -> getString(Res.string.i18n_agent_describe_wait)
        is LocalAgentAction.Finish -> getString(Res.string.i18n_agent_describe_finish)
    }
}
