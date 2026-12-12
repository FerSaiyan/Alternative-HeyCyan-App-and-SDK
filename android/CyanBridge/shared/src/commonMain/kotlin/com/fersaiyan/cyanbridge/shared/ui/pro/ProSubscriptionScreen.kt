package com.fersaiyan.cyanbridge.shared.ui.pro

import androidx.compose.foundation.clickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.AutoAwesome
import androidx.compose.material.icons.outlined.Redeem
import androidx.compose.material.icons.outlined.WarningAmber
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.fersaiyan.cyanbridge.shared.billing.BillingProvider
import com.fersaiyan.cyanbridge.shared.billing.BillingCatalog
import com.fersaiyan.cyanbridge.shared.billing.ProviderOffer
import com.fersaiyan.cyanbridge.shared.billing.ProSubscriptionUiState
import com.fersaiyan.cyanbridge.shared.generated.resources.*
import kotlin.math.roundToInt
import org.jetbrains.compose.resources.ExperimentalResourceApi
import org.jetbrains.compose.resources.stringResource

@OptIn(ExperimentalResourceApi::class)
@Composable
private fun planLabels(state: ProSubscriptionUiState) = buildList {
    addAll(
        BillingCatalog.plans.map { plan ->
            val price = state.playPriceLabels[plan.id]
            val trial = state.playTrialFor(plan.id)
            val webTrial = state.anyWebTrialFor(plan.id)
            val label = trial?.let { trialHeadline(it) }
                ?: webTrial?.let { trialFreeLabel(it.freeMonths) }
                ?: price?.let { stringResource(Res.string.pro_google_play_price, it) }
                ?: if (plan.id in state.playCheckoutAvailablePlans) {
                    stringResource(Res.string.pro_google_play_checkout_price)
                } else {
                    stringResource(Res.string.pro_choose_checkout_compare)
                }
            plan.id to "${plan.name} · $label"
        },
    )
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalResourceApi::class)
@Composable
fun ProSubscriptionScreen(
    state: ProSubscriptionUiState,
    restoreNotFoundEmail: String?,
    restoreLogsSending: Boolean,
    onPlanSelected: (String) -> Unit,
    onSubscribeWithGooglePlay: () -> Unit,
    onSubscribeOnWebsite: (BillingProvider) -> Unit,
    onCheckoutUnavailable: () -> Unit,
    onRestoreExistingSubscription: () -> Unit,
    onDismissRestoreNotFound: () -> Unit,
    onSendRestoreFailureLogs: () -> Unit,
    onDonate: () -> Unit,
    onCancelSubscription: () -> Unit,
    onBack: () -> Unit,
    /** False hides plan choice and checkout (a host that may not sell, e.g. iOS with web checkout off). */
    showPurchaseOptions: Boolean = true,
    /** False drops Google Play from the checkout choices (hosts without store billing). */
    showStoreCheckout: Boolean = true,
    showDonation: Boolean = true,
    /** Overrides the "I'm already Pro!" label of the restore (account sign-in) button. */
    restoreLabel: String? = null,
    /** Shows "I already paid — check again" (a host whose browser checkout has no verified return link). */
    onCheckPaymentAgain: (() -> Unit)? = null,
) {
    var showCheckoutChoices by remember { mutableStateOf(false) }

    Scaffold(
        contentWindowInsets = WindowInsets.safeDrawing,
         topBar = { TopAppBar(title = { Text(stringResource(Res.string.pro_subscription_title)) }) },
    ) { innerPadding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .consumeWindowInsets(innerPadding)
                .testTag("pro_subscription_list"),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item { ProHero() }
            if (showPurchaseOptions) item {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    shape = MaterialTheme.shapes.extraLarge,
                ) {
                    Column(modifier = Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                         Text(stringResource(Res.string.pro_choose_plan), style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                        planLabels(state).forEach { (id, label) ->
                            FilterChip(
                                selected = state.selectedPlan == id,
                                onClick = { onPlanSelected(id) },
                                label = { Text(label) },
                                modifier = Modifier.fillMaxWidth(),
                            )
                            state.giftMonthsFor(id)?.let { months ->
                                TrialGiftLine(trialGiftLine(months, BillingCatalog.plan(id).name), onClick = { onPlanSelected(id) })
                            }
                        }
                        trialReminder(state, state.selectedPlan, showStoreCheckout)?.let { reminder ->
                            Text(
                                reminder,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.testTag("pro_trial_reminder"),
                            )
                        }
                    }
                }
            }
             item { BenefitCard(stringResource(Res.string.pro_benefit_cloud_ai), stringResource(Res.string.pro_benefit_cloud_ai_description)) }
             item { BenefitCard(stringResource(Res.string.pro_benefit_customization), stringResource(Res.string.pro_benefit_customization_description)) }
             item { BenefitCard(stringResource(Res.string.pro_benefit_accessibility), stringResource(Res.string.pro_benefit_accessibility_description)) }
             item { BenefitCard(stringResource(Res.string.pro_benefit_priority), stringResource(Res.string.pro_benefit_priority_description)) }
             item { BenefitCard(stringResource(Res.string.pro_benefit_support), stringResource(Res.string.pro_benefit_support_description)) }
            if (showPurchaseOptions && showStoreCheckout && state.webCheckoutAvailable) {
                item {
                    Card(modifier = Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.extraLarge) {
                        Column(modifier = Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                             Text(stringResource(Res.string.pro_checkout_choices), style = MaterialTheme.typography.titleSmall)
                            Text(
                                 stringResource(Res.string.pro_checkout_choices_description),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
            item {
                Button(
                    onClick = onRestoreExistingSubscription,
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp)
                        .testTag("restore_existing_pro"),
                    shapes = ButtonDefaults.shapes(),
                ) {
                    Text(restoreLabel ?: stringResource(Res.string.pro_already_pro))
                }
            }
            if (onCheckPaymentAgain != null) item {
                OutlinedButton(
                    onClick = onCheckPaymentAgain,
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp)
                        .testTag("check_payment_again"),
                    shapes = ButtonDefaults.shapes(),
                ) {
                    Text(stringResource(Res.string.i18n_pro_check_payment_again))
                }
            }
            if (showDonation) item {
                OutlinedButton(
                    onClick = onDonate,
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp),
                    shapes = ButtonDefaults.shapes(),
                ) {
                     Text(stringResource(Res.string.pro_donate_asaas))
                }
            }
            if (state.isSubscribed) {
                item {
                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        colors = CardDefaults.cardColors(
                            containerColor = MaterialTheme.colorScheme.errorContainer,
                            contentColor = MaterialTheme.colorScheme.onErrorContainer,
                        ),
                        shape = MaterialTheme.shapes.extraLarge,
                    ) {
                        Column(modifier = Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                             Text(stringResource(Res.string.pro_cancel_subscription), style = MaterialTheme.typography.titleSmall)
                            Text(
                                 stringResource(Res.string.pro_cancel_description),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onErrorContainer,
                            )
                            TextButton(
                                onClick = onCancelSubscription,
                                colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
                                shapes = ButtonDefaults.shapes(),
                            ) {
                                 Text(stringResource(Res.string.pro_cancel_subscription))
                            }
                        }
                    }
                }
            }
            item {
                Text(
                    state.status,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            item {
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                     OutlinedButton(onClick = onBack, shapes = ButtonDefaults.shapes()) { Text(stringResource(Res.string.pro_back)) }
                    if (showPurchaseOptions) Spacer(Modifier.width(8.dp))
                    if (showPurchaseOptions) Button(
                        onClick = {
                            if (
                                state.webCheckoutAvailable ||
                                    (
                                        state.selectedPlan in state.playCheckoutAvailablePlans &&
                                            state.googlePlayCheckoutAllowed
                                    )
                            ) {
                                showCheckoutChoices = true
                            } else {
                                onCheckoutUnavailable()
                            }
                        },
                        shapes = ButtonDefaults.shapes(),
                    ) {
                         // A trial label only when every checkout offered for the plan starts with the same trial.
                         val sharedMonths = state.sharedTrialMonths(state.selectedPlan, showStoreCheckout)
                         Text(
                             when {
                                 sharedMonths != null -> trialStartMonthsLabel(sharedMonths)
                                 else -> stringResource(Res.string.pro_choose_checkout)
                             },
                         )
                    }
                }
            }
        }
    }

    if (showCheckoutChoices) {
        CheckoutChoiceDialog(
            state = state,
            showStoreCheckout = showStoreCheckout,
            onDismiss = { showCheckoutChoices = false },
            onGooglePlaySelected = {
                showCheckoutChoices = false
                onSubscribeWithGooglePlay()
            },
            onWebProviderSelected = { provider ->
                showCheckoutChoices = false
                onSubscribeOnWebsite(provider)
            },
        )
    }

    if (restoreNotFoundEmail != null) {
        AlertDialog(
            onDismissRequest = onDismissRestoreNotFound,
            icon = {
                DialogIconBadge {
                    Icon(Icons.Outlined.WarningAmber, contentDescription = null)
                }
            },
            title = { Text(stringResource(Res.string.pro_restore_not_found_title)) },
            text = {
                Text(
                    stringResource(
                        Res.string.pro_restore_not_found_message,
                        restoreNotFoundEmail,
                    ),
                )
            },
            confirmButton = {
                TextButton(
                    onClick = onSendRestoreFailureLogs,
                    enabled = !restoreLogsSending,
                    modifier = Modifier.heightIn(min = 48.dp),
                    shapes = ButtonDefaults.shapes(),
                ) {
                    Text(
                        stringResource(
                            if (restoreLogsSending) {
                                Res.string.pro_sending_logs
                            } else {
                                Res.string.pro_send_logs_to_developer
                            },
                        ),
                    )
                }
            },
            dismissButton = {
                TextButton(
                    onClick = onDismissRestoreNotFound,
                    enabled = !restoreLogsSending,
                    modifier = Modifier.heightIn(min = 48.dp),
                    shapes = ButtonDefaults.shapes(),
                ) {
                    Text(stringResource(Res.string.pro_check_email))
                }
            },
        )
    }
}

@OptIn(ExperimentalResourceApi::class)
@Composable
private fun CheckoutChoiceDialog(
    state: ProSubscriptionUiState,
    showStoreCheckout: Boolean,
    onDismiss: () -> Unit,
    onGooglePlaySelected: () -> Unit,
    onWebProviderSelected: (BillingProvider) -> Unit,
) {
    val plan = BillingCatalog.plan(state.selectedPlan)
    val playPrice = state.playPriceLabels[plan.id]
    val playTrial = state.playTrialFor(plan.id)
    val playAvailable = plan.id in state.playCheckoutAvailablePlans && state.googlePlayCheckoutAllowed
    var selectedWebProvider by remember(plan.id) {
        mutableStateOf(BillingProvider.ASAAS.wireName)
    }
    val webProvider = if (selectedWebProvider == BillingProvider.PADDLE.wireName) {
        BillingProvider.PADDLE
    } else {
        BillingProvider.ASAAS
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        icon = {
            DialogIconBadge {
                Icon(Icons.Outlined.AutoAwesome, contentDescription = null)
            }
        },
         title = { Text(stringResource(Res.string.pro_choose_checkout_title)) },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                     stringResource(Res.string.pro_monthly_renewal, plan.name),
                    style = MaterialTheme.typography.bodyMedium,
                )
                state.giftMonthsFor(plan.id)?.let { months -> TrialGiftLine(trialGiftLine(months, plan.name)) }
                if (state.webCheckoutAvailable) {
                     Text(stringResource(Res.string.pro_web_checkout), style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                    ProviderChoice(
                        provider = BillingProvider.ASAAS,
                        offer = plan.asaasOffer,
                        selected = webProvider == BillingProvider.ASAAS,
                        onClick = { selectedWebProvider = BillingProvider.ASAAS.wireName },
                    )
                    ProviderChoice(
                        provider = BillingProvider.PADDLE,
                        offer = plan.paddleOffer,
                        selected = webProvider == BillingProvider.PADDLE,
                        onClick = { selectedWebProvider = BillingProvider.PADDLE.wireName },
                    )
                    Text(
                        webCheckoutDescription(webProvider),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Button(
                        onClick = { onWebProviderSelected(webProvider) },
                        modifier = Modifier.fillMaxWidth(),
                        shapes = ButtonDefaults.shapes(),
                    ) {
                         Text(
                             state.webTrialFor(plan.id, webProvider)?.let { trialStartWithLabel(it.freeMonths, providerName(webProvider)) }
                                 ?: stringResource(Res.string.pro_continue_provider, providerName(webProvider)),
                         )
                    }
                }
                if (showStoreCheckout && (playAvailable || state.webCheckoutAvailable)) {
                     Text(stringResource(Res.string.pro_google_play), style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                }
                if (showStoreCheckout && playTrial != null && playAvailable) {
                    Text(trialHeadline(playTrial), style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
                } else if (showStoreCheckout) Text(
                    if (playPrice != null) {
                         stringResource(Res.string.pro_google_play_price_detail, playPrice)
                    } else if (!state.googlePlayCheckoutAllowed) {
                         stringResource(Res.string.pro_change_web_subscription)
                    } else {
                         stringResource(Res.string.pro_google_play_availability)
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (showStoreCheckout) OutlinedButton(
                    onClick = onGooglePlaySelected,
                    enabled = playAvailable,
                    modifier = Modifier.fillMaxWidth(),
                    shapes = ButtonDefaults.shapes(),
                ) {
                    Text(
                        when {
                             playAvailable && playTrial != null -> trialStartLabel(playTrial)
                             playAvailable -> stringResource(Res.string.pro_use_google_play)
                             !state.googlePlayCheckoutAllowed -> stringResource(Res.string.pro_use_web_checkout)
                             else -> stringResource(Res.string.pro_google_play_unavailable)
                        },
                    )
                }
                trialReminder(state, plan.id, showStoreCheckout)?.let { reminder ->
                    Text(reminder, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        },
        confirmButton = {
             TextButton(onClick = onDismiss, shapes = ButtonDefaults.shapes()) { Text(stringResource(Res.string.pro_not_now)) }
        },
    )
}

@OptIn(ExperimentalResourceApi::class)
@Composable
private fun ProviderChoice(
    provider: BillingProvider,
    offer: ProviderOffer,
    selected: Boolean,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected = selected, onClick = onClick)
        Column(modifier = Modifier.padding(start = 8.dp)) {
            Text(providerName(provider), style = MaterialTheme.typography.bodyLarge)
            Text(
                providerPriceLabel(provider, offer),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

private fun providerName(provider: BillingProvider): String = when (provider) {
    BillingProvider.ASAAS -> "Asaas"
    BillingProvider.PADDLE -> "Paddle"
    BillingProvider.GOOGLE_PLAY -> "Google Play"
}

@OptIn(ExperimentalResourceApi::class)
@Composable
private fun providerPriceLabel(provider: BillingProvider, offer: ProviderOffer): String = when (provider) {
    BillingProvider.ASAAS ->
        stringResource(
            Res.string.pro_asaas_price,
            formatUsd(offer.referencePriceUsd),
            formatUsd(offer.adjustmentUsd),
        )
    BillingProvider.PADDLE ->
        stringResource(
            Res.string.pro_paddle_price,
            formatUsd(offer.referencePriceUsd),
            formatUsd(offer.adjustmentUsd),
        )
    BillingProvider.GOOGLE_PLAY -> stringResource(Res.string.pro_google_price)
}

@OptIn(ExperimentalResourceApi::class)
@Composable
private fun webCheckoutDescription(provider: BillingProvider): String = when (provider) {
    BillingProvider.ASAAS ->
        stringResource(Res.string.pro_asaas_description)
    BillingProvider.PADDLE ->
        stringResource(Res.string.pro_paddle_description)
    BillingProvider.GOOGLE_PLAY -> ""
}

private fun formatUsd(amount: Double): String {
    val cents = (amount * 100.0).roundToInt()
    val whole = cents / 100
    val fraction = (cents % 100).toString().padStart(2, '0')
    return "\$$whole.$fraction"
}

/** The trial reminder for [plan]: provider-neutral when a web trial applies, the Google Play one when only Play's does. */
@OptIn(ExperimentalResourceApi::class)
@Composable
private fun trialReminder(state: ProSubscriptionUiState, plan: String, showStoreCheckout: Boolean = true): String? = when {
    state.anyWebTrialFor(plan) != null -> stringResource(Res.string.pro_trial_reminder_any)
    showStoreCheckout && state.playTrialFor(plan) != null -> stringResource(Res.string.pro_trial_reminder)
    else -> null
}

/** The highlighted line for a server-granted gift offer, e.g. "Christmas gift: 2 months of Pro Standard free". */
@Composable
private fun TrialGiftLine(text: String, onClick: (() -> Unit)? = null) {
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("pro_trial_gift")
            .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier),
        color = MaterialTheme.colorScheme.tertiaryContainer,
        contentColor = MaterialTheme.colorScheme.onTertiaryContainer,
        shape = MaterialTheme.shapes.medium,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Icon(Icons.Outlined.Redeem, contentDescription = null, modifier = Modifier.size(18.dp))
            Text(text, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold)
        }
    }
}

@Composable
private fun BenefitCard(title: String, description: String) {
    Card(modifier = Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.extraLarge) {
        Column(modifier = Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            Text(
                description,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@OptIn(ExperimentalResourceApi::class)
@Composable
private fun ProHero() {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.tertiaryContainer,
            contentColor = MaterialTheme.colorScheme.onTertiaryContainer,
        ),
        shape = MaterialTheme.shapes.extraLarge,
    ) {
        Column(
            modifier = Modifier.padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Surface(
                modifier = Modifier.size(56.dp),
                color = MaterialTheme.colorScheme.tertiary,
                contentColor = MaterialTheme.colorScheme.onTertiary,
                shape = MaterialTheme.shapes.large,
            ) {
                Icon(
                    Icons.Outlined.AutoAwesome,
                    contentDescription = null,
                    modifier = Modifier.padding(14.dp),
                )
            }
            Text(
                stringResource(Res.string.pro_subscription_title),
                style = MaterialTheme.typography.headlineMedium,
                fontWeight = FontWeight.Bold,
            )
            Text(stringResource(Res.string.pro_intro), style = MaterialTheme.typography.bodyLarge)
        }
    }
}

@Composable
private fun DialogIconBadge(content: @Composable () -> Unit) {
    Surface(
        modifier = Modifier.size(48.dp),
        color = MaterialTheme.colorScheme.secondaryContainer,
        contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
        shape = MaterialTheme.shapes.large,
    ) {
        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { content() }
    }
}
