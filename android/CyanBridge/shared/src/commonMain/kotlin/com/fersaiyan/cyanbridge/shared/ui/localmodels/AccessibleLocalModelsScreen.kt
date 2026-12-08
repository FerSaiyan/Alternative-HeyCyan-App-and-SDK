package com.fersaiyan.cyanbridge.shared.ui.localmodels

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.intl.Locale
import androidx.compose.ui.unit.dp
import com.fersaiyan.cyanbridge.localmodels.catalog.LocalModelCatalogRepository
import com.fersaiyan.cyanbridge.shared.format.formatFixed
import com.fersaiyan.cyanbridge.shared.generated.resources.*
import com.fersaiyan.cyanbridge.shared.localmodels.LocalModelCatalogUiItem
import com.fersaiyan.cyanbridge.shared.localmodels.LocalModelOptionField
import com.fersaiyan.cyanbridge.shared.localmodels.LocalModelsAction
import com.fersaiyan.cyanbridge.shared.localmodels.LocalModelsConfigureUiState
import com.fersaiyan.cyanbridge.shared.ui.SystemBackHandler
import com.fersaiyan.cyanbridge.shared.ui.accessible.AccessibleHelpScreen
import com.fersaiyan.cyanbridge.shared.ui.accessible.AccessibleScreen
import com.fersaiyan.cyanbridge.shared.ui.accessible.BigButton
import com.fersaiyan.cyanbridge.shared.ui.accessible.InfoCard
import com.fersaiyan.cyanbridge.shared.ui.accessible.OptionCard
import com.fersaiyan.cyanbridge.shared.ui.accessible.SectionHeading
import com.fersaiyan.cyanbridge.shared.ui.accessible.announceChanges
import org.jetbrains.compose.resources.stringResource

/** The hosts' English labels this screen reads (IosLocalModels and AndroidLocalModelsPlatform use the same ones). */
private const val INSTALLED_LABEL = "Installed"
private const val DOWNLOADING_LABEL = "Downloading…"

private val RAM_IN_SUMMARY = Regex("""(\d+(?:[.,]\d+)?)\s*GB RAM""")

/** The phone's memory from the host's device summary ("iPhone · 4 GB RAM", "arm64-v8a • 7.6 GB RAM • …"). */
fun deviceRamGb(deviceSummary: String): Double? =
    RAM_IN_SUMMARY.find(deviceSummary)?.groupValues?.get(1)?.replace(',', '.')?.toDoubleOrNull()

/** How many models accessible mode lists: a short list is quicker to go through with a screen reader. */
const val ACCESSIBLE_CATALOG_SIZE = 3

/** The first [ACCESSIBLE_CATALOG_SIZE] catalog models whose memory need is known (shown on each button). */
fun accessibleCatalog(catalog: List<LocalModelCatalogUiItem>): List<LocalModelCatalogUiItem> =
    catalog.filter { (LocalModelCatalogRepository.findById(it.id)?.minRamGb ?: 0.0) > 0.0 }.take(ACCESSIBLE_CATALOG_SIZE)

/** Which processor a host option is, from its label ("GPU (Metal)", "GPU", "CPU", "NPU"). */
enum class ProcessorKind { GPU, CPU, NPU, OTHER }

fun processorKind(label: String): ProcessorKind = when {
    label.startsWith("GPU", ignoreCase = true) -> ProcessorKind.GPU
    label.startsWith("CPU", ignoreCase = true) -> ProcessorKind.CPU
    label.startsWith("NPU", ignoreCase = true) -> ProcessorKind.NPU
    else -> ProcessorKind.OTHER
}

/**
 * Local models in accessible mode: one page in the app language with short labels. The models to
 * download are three buttons that say the memory each needs; the processor (GPU, CPU, NPU) is a
 * choice saved at once. How to choose either is in Help. "All options" opens the standard screen.
 */
@Composable
fun AccessibleLocalModelsScreen(
    state: LocalModelsConfigureUiState,
    onAction: (LocalModelsAction) -> Unit,
    onShowAllOptions: () -> Unit,
) {
    var showHelp by rememberSaveable { mutableStateOf(false) }
    if (showHelp) {
        SystemBackHandler { showHelp = false }
        AccessibleHelpScreen(onBack = { showHelp = false })
        return
    }
    SystemBackHandler { onAction(LocalModelsAction.Back) }
    val ram = deviceRamGb(state.deviceSummary)
    var confirmRemove by rememberSaveable { mutableStateOf(false) }
    AccessibleScreen(title = stringResource(Res.string.a11y_models_title), onBack = { onAction(LocalModelsAction.Back) }) {
        if (ram != null) {
            InfoCard(stringResource(Res.string.a11y_models_device_ram, formatGb(ram)), testTag = "a11y_models_ram")
        }

        val download = state.download
        if (download.isInFlight) {
            // Announced in steps of ten percent, so the screen reader is not talking all the time.
            val step = download.progressPercent?.let { it / 10 * 10 }
            val text = if (step != null) stringResource(Res.string.a11y_models_downloading_percent, step)
            else stringResource(Res.string.a11y_models_downloading)
            InfoCard(text, modifier = Modifier.announceChanges(text), testTag = "a11y_models_download")
            BigButton(stringResource(Res.string.a11y_models_cancel_download), onClick = { onAction(LocalModelsAction.CancelDownload) },
                primary = false, testTag = "a11y_models_cancel_download")
        }

        // Downloaded models: choose the one in use, test it, remove it.
        SectionHeading(stringResource(Res.string.a11y_models_installed))
        if (state.installedModels.isEmpty()) {
            InfoCard(stringResource(Res.string.a11y_models_none_installed), testTag = "a11y_models_none")
        } else {
            Column(Modifier.fillMaxWidth().selectableGroup(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                state.installedModels.forEach { model ->
                    OptionCard(
                        title = model.label,
                        body = null,
                        selected = model.id == state.selectedInstalledModelId,
                        onClick = {
                            confirmRemove = false
                            onAction(LocalModelsAction.SelectInstalledModel(model.id))
                        },
                        testTag = "a11y_installed_${model.id}",
                    )
                }
            }
            if (state.selectedInstalledModelId != null) {
                BigButton(
                    stringResource(Res.string.a11y_models_test),
                    onClick = { onAction(LocalModelsAction.RunWarmup) },
                    primary = false,
                    testTag = "a11y_models_test",
                )
                if (state.warmupResult.isNotBlank()) {
                    InfoCard(state.warmupResult, modifier = Modifier.announceChanges(state.warmupResult), testTag = "a11y_models_test_result")
                }
                // Removing a download cannot be undone: the first tap asks, the second removes.
                BigButton(
                    stringResource(if (confirmRemove) Res.string.a11y_models_remove_confirm else Res.string.a11y_models_remove),
                    onClick = {
                        if (confirmRemove) {
                            confirmRemove = false
                            onAction(LocalModelsAction.RemoveSelectedModel)
                        } else {
                            confirmRemove = true
                        }
                    },
                    primary = false,
                    testTag = "a11y_models_remove",
                )
            }
        }

        // Processor.
        val generation = state.generation
        if (generation.computeBackendOptions.isNotEmpty()) {
            SectionHeading(stringResource(Res.string.a11y_models_processor))
            Column(Modifier.fillMaxWidth().selectableGroup(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                generation.computeBackendOptions.forEachIndexed { index, label ->
                    val kind = processorKind(label)
                    OptionCard(
                        title = processorName(kind, label),
                        body = null,
                        selected = index == generation.computeBackendIndex,
                        onClick = {
                            // Saved at once: accessible mode has no "unsaved changes" state.
                            onAction(LocalModelsAction.SelectOption(LocalModelOptionField.COMPUTE_BACKEND, index))
                            onAction(LocalModelsAction.SaveGenerationSettings)
                        },
                        testTag = "a11y_processor_${kind.name.lowercase()}",
                    )
                }
            }
        }

        // Models to download.
        SectionHeading(stringResource(Res.string.a11y_models_download))
        val recommendedId = ram?.let { LocalModelCatalogRepository.recommendedStarterForRam(it)?.id }
        accessibleCatalog(state.catalog).forEach { item ->
            CatalogButton(item, ram, recommended = item.id == recommendedId, onAction = onAction)
        }

        SectionHeading(stringResource(Res.string.a11y_settings_more))
        BigButton(stringResource(Res.string.a11y_action_help), onClick = { showHelp = true }, primary = false, testTag = "a11y_models_help")
        BigButton(
            stringResource(Res.string.a11y_models_all_options),
            onClick = onShowAllOptions,
            primary = false,
            testTag = "a11y_models_all_options",
        )
    }
}

@Composable
private fun CatalogButton(item: LocalModelCatalogUiItem, ramGb: Double?, recommended: Boolean, onAction: (LocalModelsAction) -> Unit) {
    val entry = LocalModelCatalogRepository.findById(item.id)
    val installed = item.downloadLabel == INSTALLED_LABEL
    val downloading = item.downloadLabel == DOWNLOADING_LABEL
    // The memory it needs, then one status word: the rest (download size, NPU) is in Help.
    val hint = buildList {
        if (entry != null) add(stringResource(Res.string.a11y_models_needs_ram, formatGb(entry.minRamGb)))
        when {
            installed -> add(stringResource(Res.string.a11y_models_already_installed))
            downloading -> add(stringResource(Res.string.a11y_models_downloading))
            recommended -> add(stringResource(Res.string.a11y_models_recommended))
            entry != null && ramGb != null && entry.minRamGb > ramGb -> add(stringResource(Res.string.a11y_models_too_big))
        }
    }.joinToString(". ")
    BigButton(
        label = item.title,
        hint = hint,
        onClick = { onAction(LocalModelsAction.DownloadCatalogModel(item.id)) },
        primary = recommended && !installed,
        enabled = item.canDownload,
        testTag = "a11y_catalog_${item.id}",
    )
}

@Composable
private fun processorName(kind: ProcessorKind, label: String): String = when (kind) {
    ProcessorKind.GPU -> stringResource(Res.string.a11y_processor_gpu)
    ProcessorKind.CPU -> stringResource(Res.string.a11y_processor_cpu)
    ProcessorKind.NPU -> stringResource(Res.string.a11y_processor_npu)
    ProcessorKind.OTHER -> label
}

private val DECIMAL_COMMA_LANGUAGES = setOf("pt", "es", "de", "fr", "it", "ru")

/** "4" or "2.6" ("2,6" in languages with a decimal comma): whole numbers without decimals, so they read naturally. */
private fun formatGb(value: Double): String {
    val text = if (value == kotlin.math.floor(value)) value.toLong().toString() else formatFixed(value, 1)
    return if (Locale.current.language in DECIMAL_COMMA_LANGUAGES) text.replace('.', ',') else text
}
