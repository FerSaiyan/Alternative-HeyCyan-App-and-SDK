package com.fersaiyan.cyanbridge.shared.glasses

import com.fersaiyan.cyanbridge.shared.generated.resources.*
import org.jetbrains.compose.resources.StringResource

/**
 * Which status lines of a host without toasts of its own (iOS writes them to [GlassesDashboardUiState.agentLastError])
 * become a notice. Each text is shown once per user action, so a retry in the background or a state update that
 * repeats a line stays quiet, and a second tap on the same button is still answered.
 */
class DashboardNoticeFilter {
    private val shown = mutableSetOf<String>()

    /** The user tapped something: earlier notices may show again. */
    fun onUserAction() = shown.clear()

    fun shouldShow(line: String): Boolean {
        val text = line.trim()
        // "(none)" is the empty state; "Connecting to …" and the like are progress the dashboard already shows.
        if (text.isEmpty() || text == "(none)" || text.endsWith("…")) return false
        return shown.add(text)
    }
}

/**
 * The translated notice for a host status line, which the hosts write in English. Null for lines without one: values
 * the user asked for (volume, version) and texts from the system or a vendor SDK are shown as they are.
 */
fun dashboardNoticeText(line: String): StringResource? {
    val text = line.trim()
    fun has(vararg parts: String) = parts.any { text.contains(it, ignoreCase = true) }
    return when {
        has("type of these glasses is not known", "Unknown device type") -> Res.string.ios_shell_choose_type
        has("Firmware updates still require") -> Res.string.ios_shell_update_needs_android
        has("not implemented in the iOS host", "needs the Android app", "SDK unavailable") -> Res.string.ios_shell_not_on_iphone
        has("is using the glasses connection", "rejected by the glasses", "glasses were busy") -> Res.string.ios_shell_glasses_busy
        has("connected through the vendor SDK", "No iOS BLE peripheral is connected") -> Res.string.ios_shell_connect_first
        has("glasses photo failed", "did not send the photo", "photo did not arrive", "photo arrived") -> Res.string.a11y_notice_no_photo
        has("Bluetooth is not powered on", "Bluetooth was disabled") -> Res.string.ios_shell_bluetooth_off
        has("peripheral was not discovered") -> Res.string.ios_shell_pair_again
        has("glasses not found", "not found. Turn", "did not connect within") -> Res.string.ios_shell_not_found
        text == "Firmware version unavailable" -> Res.string.ios_shell_version_unknown
        text == "Glasses clock synced" -> Res.string.ios_shell_clock_set
        text == "Recording limits unavailable" || text == "Volume unavailable" || text == "Media count unavailable" ->
            Res.string.ios_shell_settings_unread
        text.startsWith("Gemini Live is off") -> Res.string.ios_shell_live_walking_aid
        text == "Clock sync failed" || text.endsWith("change failed") || has("did not answer", "command channel", "BLE channel", "command failed", "BLE command error") ->
            Res.string.ios_shell_no_answer
        else -> null
    }
}
