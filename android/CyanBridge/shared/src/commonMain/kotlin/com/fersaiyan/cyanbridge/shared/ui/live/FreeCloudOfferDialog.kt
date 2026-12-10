package com.fersaiyan.cyanbridge.shared.ui.live

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.fersaiyan.cyanbridge.shared.generated.resources.Res
import com.fersaiyan.cyanbridge.shared.generated.resources.free_cloud_offer_body
import com.fersaiyan.cyanbridge.shared.generated.resources.free_cloud_offer_body_limit
import com.fersaiyan.cyanbridge.shared.generated.resources.free_cloud_offer_gemma
import com.fersaiyan.cyanbridge.shared.generated.resources.free_cloud_offer_later
import com.fersaiyan.cyanbridge.shared.generated.resources.free_cloud_offer_qwen
import com.fersaiyan.cyanbridge.shared.generated.resources.free_cloud_offer_title
import com.fersaiyan.cyanbridge.shared.generated.resources.free_cloud_offer_trial
import com.fersaiyan.cyanbridge.shared.localmodels.FreeCloudFallback
import org.jetbrains.compose.resources.stringResource

/** A model the free cloud offer proposes to download: its catalog id and download size, formatted ("2.6"). */
data class FreeCloudOfferModel(val id: String, val sizeGb: String)

/**
 * The free cloud offer (Android: app ai/router/FreeCloudOffer, an ExpressiveDialogs list): download the model this
 * phone runs best ([FreeCloudFallback.offeredModelIds]: Gemma 4 E2B, else Qwen 0.8B, else none) to answer on the phone
 * for free, or start the 30-day free trial; Later closes it. [limitReached]: today's free questions are used up.
 */
@Composable
fun FreeCloudOfferDialog(
    limitReached: Boolean,
    models: List<FreeCloudOfferModel>,
    onDownload: (FreeCloudOfferModel) -> Unit,
    onTrial: () -> Unit,
    onLater: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onLater,
        modifier = Modifier.testTag("free_cloud_offer"),
        title = { Text(stringResource(Res.string.free_cloud_offer_title)) },
        text = {
            Text(
                stringResource(
                    if (limitReached) Res.string.free_cloud_offer_body_limit else Res.string.free_cloud_offer_body,
                    FreeCloudFallback.DAILY_FREE_QUESTIONS,
                ),
            )
        },
        // The choices stacked, the download first, as Android's list.
        confirmButton = {
            Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.End) {
                models.forEach { model ->
                    TextButton(
                        onClick = { onDownload(model) },
                        modifier = Modifier.heightIn(min = 48.dp).testTag("free_cloud_offer_download_${model.id}"),
                        shapes = ButtonDefaults.shapes(),
                    ) {
                        Text(
                            stringResource(
                                if (model.id == FreeCloudFallback.GEMMA_E2B_ID) Res.string.free_cloud_offer_gemma else Res.string.free_cloud_offer_qwen,
                                model.sizeGb,
                            ),
                        )
                    }
                }
                TextButton(
                    onClick = onTrial,
                    modifier = Modifier.heightIn(min = 48.dp).testTag("free_cloud_offer_trial"),
                    shapes = ButtonDefaults.shapes(),
                ) {
                    Text(stringResource(Res.string.free_cloud_offer_trial))
                }
                TextButton(
                    onClick = onLater,
                    modifier = Modifier.heightIn(min = 48.dp).testTag("free_cloud_offer_later"),
                    shapes = ButtonDefaults.shapes(),
                ) {
                    Text(stringResource(Res.string.free_cloud_offer_later))
                }
            }
        },
    )
}
