package com.fersaiyan.cyanbridge.shared.ui.plugins.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.fersaiyan.cyanbridge.shared.billing.ProTranscriptionModel
import com.fersaiyan.cyanbridge.shared.billing.ProTranscriptionModels
import com.fersaiyan.cyanbridge.shared.generated.resources.*
import com.fersaiyan.cyanbridge.shared.platform.PlatformPreferences
import org.jetbrains.compose.resources.stringResource

/**
 * Pro's speech-to-text choice for the plugins that hear speech ([ProTranscriptionModels]; one choice for the
 * translator, captions and meeting notes). [store] is ProPrefs.Ai's file.
 */
@Stable
class ProSpeechChoice(private val store: PlatformPreferences) {
    val models: List<ProTranscriptionModel> = ProTranscriptionModels.offered(store)

    var selected: String by mutableStateOf(ProTranscriptionModels.selected(store))
        private set

    fun select(id: String) {
        if (id == selected) return
        selected = id
        ProTranscriptionModels.select(store, id)
    }

    /**
     * Meetings in [language]: the model's name and whether it runs on this device (Parakeet chosen and
     * [parakeetOnDevice]: its files are here). Chinese, Japanese and Korean use the default model.
     */
    fun meetingEngine(language: String, parakeetOnDevice: Boolean): Pair<String, Boolean> {
        val model = ProTranscriptionModels.forLanguage(selected, language, models)
        return ProTranscriptionModels.label(model, models) to (ProTranscriptionModels.isParakeet(model) && parakeetOnDevice)
    }
}

/** The "Speech-to-text" section of the translator, captions and meeting screens on Pro: one chip per model. */
@Composable
fun ProSpeechToTextSection(choice: ProSpeechChoice, meetings: Boolean = false) {
    PluginSettingsSectionTitle(stringResource(Res.string.pro_stt_title))
    PluginSettingsCard {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            choice.models.forEach { model ->
                PluginFilterChip(
                    selected = choice.selected == model.id,
                    onClick = { choice.select(model.id) },
                    label = stringResource(Res.string.pro_stt_chip, model.label, model.quotaMultiplier.toString()),
                )
            }
        }
        Spacer(modifier = Modifier.height(8.dp))
        ProSpeechNote(stringResource(Res.string.pro_stt_note))
        if (meetings) ProSpeechNote(stringResource(Res.string.pro_stt_meetings_note))
    }
}

/** "Gemini (cloud)", "Parakeet (on this phone)": where meetings are transcribed. */
@Composable
fun proSpeechEngineName(label: String, onDevice: Boolean): String =
    stringResource(if (onDevice) Res.string.pro_stt_engine_device else Res.string.pro_stt_engine_cloud, label)

@Composable
private fun ProSpeechNote(text: String) {
    Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
}
