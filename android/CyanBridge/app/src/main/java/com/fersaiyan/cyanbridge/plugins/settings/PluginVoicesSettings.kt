package com.fersaiyan.cyanbridge.plugins.settings

import android.content.Context
import android.os.Build
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.fersaiyan.cyanbridge.R
import com.fersaiyan.cyanbridge.ai.speaker.SpeakerLabelPolicy
import com.fersaiyan.cyanbridge.ai.speaker.TranslatorPhrasePolicy.TwoWayBlocker
import com.fersaiyan.cyanbridge.ai.speaker.VoiceProfile
import com.fersaiyan.cyanbridge.ai.transcription.OfflineQuestionTranscriber
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.Locale

/** What a voice plugin's settings show about telling the wearer's voice from others (SpeakerLabelPolicy). */
internal data class PluginVoicesUi(
    val enrolled: Boolean,
    /** The wearer's phrases are recognized as theirs here (profile, Android 13+, on-device language). */
    val labels: Boolean,
    /** Translator only: why "Two-way conversation" cannot be turned on; null when it can. */
    val twoWayBlocker: TwoWayBlocker? = null,
)

internal object PluginVoices {
    /** For a plugin that recognizes [languageTag] (null: the phone's language). Takes up to ~3 s. */
    suspend fun load(context: Context, languageTag: String?, twoWayBlocker: TwoWayBlocker? = null): PluginVoicesUi {
        val app = context.applicationContext
        val enrolled = withContext(Dispatchers.IO) { VoiceProfile.isEnrolled(app) }
        val recognizer = enrolled && Build.VERSION.SDK_INT >= 33 &&
            OfflineQuestionTranscriber(app).installedLocale(languageTag?.takeIf { it.isNotBlank() } ?: Locale.getDefault().toLanguageTag()) != null
        return PluginVoicesUi(enrolled, SpeakerLabelPolicy.labelsEnabled(enrolled, Build.VERSION.SDK_INT, recognizer), twoWayBlocker)
    }
}

/**
 * The "Voices" card: without a profile, a hint and a link to set one up; with labels, [ownVoiceNote] ("Your own voice
 * is not translated/captioned"); below Android 13 or without the on-device language, nothing changes and nothing is
 * said. [twoWay] adds the translator's two-way switch.
 */
@Composable
internal fun PluginVoicesCard(
    voices: PluginVoicesUi?,
    ownVoiceNote: String?,
    onSetUpVoiceProfile: () -> Unit,
    twoWay: (@Composable () -> Unit)? = null,
) {
    if (voices == null) return
    if (voices.enrolled && !voices.labels && twoWay == null) return
    PluginSettingsSectionTitle(stringResource(R.string.plugin_voices_section))
    PluginSettingsCard {
        if (!voices.enrolled) {
            Text(
                stringResource(R.string.plugin_voice_profile_hint),
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.testTag("plugin_voice_profile_hint"),
            )
            TextButton(onClick = onSetUpVoiceProfile, modifier = Modifier.testTag("plugin_voice_profile_setup")) {
                Text(stringResource(R.string.plugin_voice_profile_setup))
            }
        } else if (voices.labels && ownVoiceNote != null) {
            Text(ownVoiceNote, style = MaterialTheme.typography.bodyMedium)
        }
        twoWay?.let {
            Spacer(Modifier.height(8.dp))
            it()
        }
    }
}

/** The translator's "Two-way conversation" switch; off and disabled with a one-line reason when it cannot run. */
@Composable
internal fun TwoWayConversationRow(checked: Boolean, blocker: TwoWayBlocker?, onCheckedChange: (Boolean) -> Unit) {
    Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
            Text(stringResource(R.string.translator_two_way), style = MaterialTheme.typography.bodyLarge)
            Text(
                stringResource(R.string.translator_two_way_desc),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            blocker?.let {
                Text(
                    stringResource(
                        when (it) {
                            TwoWayBlocker.NO_VOICE_PROFILE -> R.string.translator_two_way_needs_profile
                            TwoWayBlocker.ANDROID_TOO_OLD -> R.string.translator_two_way_needs_android13
                            TwoWayBlocker.NO_ON_DEVICE_RECOGNIZER -> R.string.translator_two_way_needs_recognizer
                            TwoWayBlocker.NEEDS_THEIR_LANGUAGE -> R.string.translator_two_way_needs_language
                        },
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.testTag("translator_two_way_reason"),
                )
            }
        }
        Switch(
            checked = checked && blocker == null,
            onCheckedChange = onCheckedChange,
            enabled = blocker == null,
            modifier = Modifier.testTag("translator_two_way"),
        )
    }
}
