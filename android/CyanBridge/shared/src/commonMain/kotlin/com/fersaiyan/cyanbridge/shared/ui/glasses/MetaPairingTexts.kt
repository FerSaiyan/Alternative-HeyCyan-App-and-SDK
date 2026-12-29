package com.fersaiyan.cyanbridge.shared.ui.glasses

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.fersaiyan.cyanbridge.shared.generated.resources.*
import org.jetbrains.compose.resources.getString
import org.jetbrains.compose.resources.stringResource

/** Translated texts of the Meta pairing flow for the Android app module, which cannot read Compose resources itself. */
object MetaPairingTexts {
    data class NonePaired(val title: String, val message: String, val identify: String, val proceed: String, val cancel: String)

    /** "Pair Meta glasses" without any Meta glasses paired with the phone. */
    suspend fun nonePaired() = NonePaired(
        title = getString(Res.string.i18n_meta_none_paired_title),
        message = getString(Res.string.i18n_meta_none_paired_text),
        identify = getString(Res.string.i18n_meta_none_paired_identify),
        proceed = getString(Res.string.i18n_meta_none_paired_continue),
        cancel = getString(Res.string.action_cancel),
    )

    suspend fun pickGlasses(): String = getString(Res.string.i18n_meta_none_paired_pick)

    data class Identified(val title: String, val message: String, val connect: String, val cancel: String)

    /** The glasses [name] were identified as [family]. */
    suspend fun identified(name: String?, family: String) = Identified(
        title = getString(Res.string.i18n_pairing_protocol_title, family),
        message = getString(
            Res.string.i18n_pairing_looks_like_message, name ?: getString(Res.string.i18n_pairing_these_glasses), family,
        ),
        connect = getString(Res.string.i18n_pairing_connect_as, family),
        cancel = getString(Res.string.action_cancel),
    )

    suspend fun checkingGlassesApp(): String = getString(Res.string.i18n_meta_glasses_app_checking)

    suspend fun glassesAppWorks(): String = getString(Res.string.i18n_meta_glasses_app_works)

    @Composable
    fun waitingForMetaAi(): String = stringResource(Res.string.i18n_meta_waiting_for_meta_ai)
}

/** Meta AI's page for the app on the glasses, always reachable: some glasses never ask for the update themselves. */
@Composable
fun MetaGlassesAppSection(onUpdate: () -> Unit, modifier: Modifier = Modifier, showTitle: Boolean = false) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (showTitle) Text(stringResource(Res.string.i18n_meta_glasses_app_title), style = MaterialTheme.typography.titleMedium)
        Text(
            stringResource(Res.string.i18n_meta_glasses_app_text),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        OutlinedButton(
            onClick = onUpdate,
            modifier = Modifier.fillMaxWidth().testTag("meta_update_glasses_app"),
            shapes = ButtonDefaults.shapes(),
        ) {
            Text(stringResource(Res.string.i18n_meta_glasses_app_button))
        }
    }
}
