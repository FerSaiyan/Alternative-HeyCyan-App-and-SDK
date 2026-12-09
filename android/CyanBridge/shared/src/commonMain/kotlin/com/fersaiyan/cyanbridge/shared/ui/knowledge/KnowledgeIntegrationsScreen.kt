package com.fersaiyan.cyanbridge.shared.ui.knowledge

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.fersaiyan.cyanbridge.shared.generated.resources.*
import org.jetbrains.compose.resources.stringResource

/**
 * Obsidian vault connection and sync settings; the host opens the folder pickers.
 *
 * The optional texts let a host without Android's Storage Access Framework or WorkManager (iOS) describe its own
 * folder access and periodic sync; null keeps the Android text. A non-null [cloudEnrichmentUnavailableReason]
 * disables the cloud enrichment switch (the host has no overnight note enrichment) and says why.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun KnowledgeIntegrationsScreen(
    viewModel: KnowledgeIntegrationsViewModel,
    onChooseExisting: () -> Unit,
    onCreateNew: () -> Unit,
    onBack: () -> Unit,
    vaultHelpText: String? = null,
    periodicSyncDescription: String? = null,
    cloudEnrichmentUnavailableReason: String? = null,
) {
    val busy = viewModel.busy
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(Res.string.i18n_knowledge_title)) },
                navigationIcon = {
                    TextButton(onClick = onBack, shapes = ButtonDefaults.shapes()) { Text(stringResource(Res.string.action_back)) }
                },
            )
        },
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            ObsidianVaultCard(viewModel, onChooseExisting, onCreateNew, vaultHelpText)

            Card(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(stringResource(Res.string.i18n_knowledge_periodic_sync), fontWeight = FontWeight.SemiBold)
                            Text(
                                periodicSyncDescription ?: stringResource(Res.string.i18n_knowledge_periodic_sync_desc),
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                        Switch(checked = viewModel.autoSync, onCheckedChange = viewModel::updateAutoSync)
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(stringResource(Res.string.i18n_knowledge_cloud_enrichment), fontWeight = FontWeight.SemiBold)
                            Text(
                                stringResource(Res.string.i18n_knowledge_cloud_enrichment_desc),
                                style = MaterialTheme.typography.bodySmall,
                            )
                            if (cloudEnrichmentUnavailableReason != null) {
                                Text(
                                    cloudEnrichmentUnavailableReason,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.testTag("knowledge_cloud_enrichment_unavailable"),
                                )
                            }
                        }
                        Switch(
                            checked = viewModel.cloudEnrichment && cloudEnrichmentUnavailableReason == null,
                            onCheckedChange = viewModel::updateCloudEnrichment,
                            enabled = cloudEnrichmentUnavailableReason == null,
                        )
                    }
                    Button(
                        onClick = viewModel::syncNow,
                        enabled = !busy && viewModel.vault?.writable == true,
                        modifier = Modifier.fillMaxWidth(),
                        shapes = ButtonDefaults.shapes(),
                    ) { Text(if (busy) stringResource(Res.string.i18n_knowledge_working) else stringResource(Res.string.i18n_knowledge_sync_now)) }
                }
            }

            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(stringResource(Res.string.i18n_knowledge_status), fontWeight = FontWeight.SemiBold)
                    Text(viewModel.status)
                    val lastSummary = viewModel.lastSummary
                    if (lastSummary.isNotBlank() && lastSummary != viewModel.status) {
                        Text(stringResource(Res.string.i18n_knowledge_last_sync, lastSummary), style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
            Spacer(Modifier.height(20.dp))
        }
    }
}

@Composable
private fun ObsidianVaultCard(
    viewModel: KnowledgeIntegrationsViewModel,
    onChooseExisting: () -> Unit,
    onCreateNew: () -> Unit,
    vaultHelpText: String?,
) {
    val vault = viewModel.vault
    val busy = viewModel.busy
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text(stringResource(Res.string.i18n_knowledge_vault_card_title), fontWeight = FontWeight.SemiBold)
                Text(
                    when {
                        vault == null -> stringResource(Res.string.i18n_knowledge_not_connected)
                        vault.writable -> stringResource(Res.string.i18n_knowledge_read_write)
                        else -> stringResource(Res.string.i18n_knowledge_permission_needed)
                    },
                    style = MaterialTheme.typography.labelMedium,
                )
            }
            if (vault?.displayName != null) {
                Text(stringResource(Res.string.i18n_knowledge_vault_name, vault.displayName), style = MaterialTheme.typography.bodySmall)
            }
            Text(
                if (vault != null && !vault.writable) {
                    stringResource(Res.string.i18n_knowledge_access_lost)
                } else {
                    vaultHelpText ?: stringResource(Res.string.i18n_knowledge_choose_vault_help)
                },
                style = MaterialTheme.typography.bodyMedium,
            )
            OutlinedButton(
                onClick = onChooseExisting,
                enabled = !busy,
                modifier = Modifier.fillMaxWidth(),
                shapes = ButtonDefaults.shapes(),
            ) { Text(if (vault == null) stringResource(Res.string.i18n_knowledge_connect_existing) else stringResource(Res.string.i18n_knowledge_reconnect)) }

            Text(stringResource(Res.string.i18n_knowledge_create_new_title), fontWeight = FontWeight.Medium)
            OutlinedTextField(
                value = viewModel.newVaultName,
                onValueChange = { viewModel.newVaultName = it },
                label = { Text(stringResource(Res.string.i18n_knowledge_folder_name)) },
                supportingText = { Text(stringResource(Res.string.i18n_knowledge_parent_next)) },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
            )
            Button(
                onClick = onCreateNew,
                enabled = !busy && viewModel.newVaultName.isNotBlank(),
                modifier = Modifier.fillMaxWidth(),
                shapes = ButtonDefaults.shapes(),
            ) { Text(stringResource(Res.string.i18n_knowledge_create_button)) }

            Text(
                stringResource(Res.string.i18n_knowledge_storage_note),
                style = MaterialTheme.typography.bodySmall,
            )
            if (vault != null) {
                TextButton(onClick = viewModel::disconnect, enabled = !busy, shapes = ButtonDefaults.shapes()) { Text(stringResource(Res.string.i18n_knowledge_disconnect)) }
            }
        }
    }
}
