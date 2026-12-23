package com.fersaiyan.cyanbridge.shared.platform

import com.fersaiyan.cyanbridge.shared.billing.ProLiveModelChoice

import androidx.compose.ui.unit.sp
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.autofill.ContentType
import androidx.compose.ui.semantics.contentType
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.MarkEmailRead
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.fersaiyan.cyanbridge.shared.billing.ChangeProPlan
import com.fersaiyan.cyanbridge.shared.billing.EmailCodeDialogState
import com.fersaiyan.cyanbridge.shared.billing.LaunchStorePurchase
import com.fersaiyan.cyanbridge.shared.billing.OpenCheckoutUrl
import com.fersaiyan.cyanbridge.shared.billing.OpenEmailVerificationLink
import com.fersaiyan.cyanbridge.shared.billing.OpenProSettings
import com.fersaiyan.cyanbridge.shared.billing.OpenStoreSubscriptions
import com.fersaiyan.cyanbridge.shared.billing.PromptAccountEmail
import com.fersaiyan.cyanbridge.shared.billing.ProSubscriptionLaunch
import com.fersaiyan.cyanbridge.shared.billing.ProSubscriptionSettingsViewModel
import com.fersaiyan.cyanbridge.shared.billing.ProSubscriptionViewModel
import com.fersaiyan.cyanbridge.shared.billing.ReportActivated
import com.fersaiyan.cyanbridge.shared.billing.ShowDonationIntro
import com.fersaiyan.cyanbridge.shared.billing.StartGeminiLive
import com.fersaiyan.cyanbridge.shared.billing.isActiveLocally
import com.fersaiyan.cyanbridge.shared.ui.SystemBackHandler
import com.fersaiyan.cyanbridge.shared.ui.UiMessage
import com.fersaiyan.cyanbridge.shared.ui.pro.ProSubscriptionScreen
import com.fersaiyan.cyanbridge.shared.ui.pro.ProSubscriptionSettingsScreen
import com.fersaiyan.cyanbridge.shared.ui.rememberScreenViewModel
import com.fersaiyan.cyanbridge.shared.viewmodel.CloseScreen
import com.fersaiyan.cyanbridge.shared.viewmodel.DialogButton
import com.fersaiyan.cyanbridge.shared.viewmodel.ScreenDialog
import com.fersaiyan.cyanbridge.shared.viewmodel.ScreenEffect
import com.fersaiyan.cyanbridge.shared.viewmodel.ShowMessage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import platform.Foundation.NSNotificationCenter
import platform.Foundation.NSOperationQueue
import platform.Foundation.NSURL
import platform.SafariServices.SFSafariViewController
import platform.SafariServices.SFSafariViewControllerDelegateProtocol
import platform.UIKit.UIApplication
import platform.UIKit.UIApplicationDidBecomeActiveNotification
import platform.UIKit.UIModalPresentationFullScreen
import platform.darwin.NSObject
import com.fersaiyan.cyanbridge.shared.generated.resources.*
import org.jetbrains.compose.resources.stringResource

private enum class IosProPage { CHECKOUT, SETTINGS }

/**
 * Settings ▸ Subscription on iOS: the shared ProSubscriptionViewModel (account sign-in with email,
 * "Restore Pro access", website checkout behind [IOS_WEB_CHECKOUT_ENABLED]) and, once Pro is
 * active, the shared ProSubscriptionSettingsViewModel (status, models, quota, cancel, sign out).
 * This host plays the Android Activities' part: it shows their effects as Compose dialogs and
 * snackbars and opens links in an in-app Safari sheet.
 */
@Composable
internal fun IosProSubscriptionDestination(onBack: () -> Unit, onStartGeminiLive: () -> Unit = {}) {
    var page by remember {
        mutableStateOf(if (IosProAccountPlatform.entitlement.isActiveLocally()) IosProPage.SETTINGS else IosProPage.CHECKOUT)
    }
    var checkoutLaunch by remember { mutableStateOf(ProSubscriptionLaunch()) }
    val snackbar = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    var messageJob by remember { mutableStateOf<Job?>(null) }
    var dialog by remember { mutableStateOf<ScreenDialog?>(null) }
    var emailPrompt by remember { mutableStateOf<PromptAccountEmail?>(null) }
    val checkoutOpenFailed = stringResource(Res.string.i18n_ios_pro_checkout_open_failed)
    val verificationLinkOpened = stringResource(Res.string.i18n_ios_pro_verification_link_opened)
    val googlePlayTitle = stringResource(Res.string.i18n_ios_pro_google_play_title)
    val googlePlayMessage = stringResource(Res.string.i18n_ios_pro_google_play_message)
    val okLabel = stringResource(Res.string.i18n_ios_app_ok)
    val storeUnavailable = stringResource(Res.string.i18n_ios_pro_store_unavailable)
    val signOutTitle = stringResource(Res.string.i18n_ios_pro_sign_out_title)
    val signOutMessage = stringResource(Res.string.i18n_ios_pro_sign_out_message)
    val signOutLabel = stringResource(Res.string.i18n_ios_pro_sign_out)
    val cancelLabel = stringResource(Res.string.action_cancel)

    fun showMessage(message: UiMessage) {
        messageJob?.cancel()
        messageJob = scope.launch {
            snackbar.currentSnackbarData?.dismiss()
            snackbar.showSnackbar(message.text, duration = if (message.long) SnackbarDuration.Long else SnackbarDuration.Short)
        }
    }

    /** [checkout] is the checkout page's model, which verifies a closed browser checkout. */
    fun handle(effect: ScreenEffect, checkout: ProSubscriptionViewModel?) {
        when (effect) {
            is ShowMessage -> showMessage(effect.message)
            is ScreenDialog -> dialog = effect
            is PromptAccountEmail -> emailPrompt = effect
            is OpenProSettings -> page = IosProPage.SETTINGS
            CloseScreen -> page = IosProPage.CHECKOUT
            is ChangeProPlan -> if (IOS_WEB_CHECKOUT_ENABLED) {
                checkoutLaunch = ProSubscriptionLaunch(initialPlan = effect.plan, changePlan = true)
                page = IosProPage.CHECKOUT
            }
            is OpenCheckoutUrl -> {
                val opened = IosProBrowser.openCheckout(effect.url) { checkout?.verifyCheckoutReturn() }
                if (!opened) showMessage(UiMessage(checkoutOpenFailed, long = true))
            }
            is OpenEmailVerificationLink -> {
                IosProBrowser.openExternally(effect.url)
                showMessage(UiMessage(verificationLinkOpened, long = true))
            }
            OpenStoreSubscriptions -> dialog = ScreenDialog(
                title = googlePlayTitle,
                message = googlePlayMessage,
                positive = DialogButton(okLabel),
            )
            // IosGeminiLive picks the mode itself: the free relay without a paid plan, Economy/Private with one.
            is StartGeminiLive -> onStartGeminiLive()
            is ShowDonationIntro -> effect.onCancel()
            is LaunchStorePurchase -> showMessage(UiMessage(storeUnavailable, long = true))
            ReportActivated -> Unit
            else -> Unit
        }
    }

    SystemBackHandler { onBack() }
    Box(modifier = Modifier.fillMaxSize()) {
        when (page) {
            IosProPage.CHECKOUT -> IosProCheckoutPage(checkoutLaunch, onBack, ::handle)
            IosProPage.SETTINGS -> IosProSettingsPage(
                onBack = onBack,
                onEffect = { handle(it, null) },
                onSignOut = {
                    dialog = ScreenDialog(
                        title = signOutTitle,
                        message = signOutMessage,
                        positive = DialogButton(signOutLabel) {
                            IosProAccountPlatform.signOut()
                            checkoutLaunch = ProSubscriptionLaunch()
                            page = IosProPage.CHECKOUT
                        },
                        negative = DialogButton(cancelLabel),
                    )
                },
            )
        }
        SnackbarHost(snackbar, modifier = Modifier.align(Alignment.BottomCenter).padding(16.dp))
        dialog?.let { current -> ScreenDialogAlert(current) { dialog = null } }
        emailPrompt?.let { request -> AccountEmailDialog(request) { emailPrompt = null } }
    }
}

@Composable
private fun IosProCheckoutPage(
    screenLaunch: ProSubscriptionLaunch,
    onBack: () -> Unit,
    onEffect: (ScreenEffect, ProSubscriptionViewModel) -> Unit,
) {
    val viewModel = rememberScreenViewModel(screenLaunch) {
        ProSubscriptionViewModel(IosProAccountPlatform, billing = null, io = Dispatchers.IO)
    }
    val latestOnEffect by rememberUpdatedState(onEffect)
    LaunchedEffect(viewModel) {
        launch { viewModel.effectFlow.collect { latestOnEffect(it, viewModel) } }
        if (viewModel.onCreate(screenLaunch)) viewModel.onResume()
    }
    // Back from Safari (an email link or a checkout opened outside the app).
    IosAppDidBecomeActive {
        viewModel.onResume()
        if (IosProBrowser.consumeExternalCheckoutReturn()) viewModel.verifyCheckoutReturn()
    }
    val screen by viewModel.state.collectAsState()
    // Shown once this iPhone has an account (any checkout creates one), so it never checks nothing.
    val hasAccount = remember(screen) { IosProAccountPlatform.apiToken().isNotBlank() }
    val canCheckPayment = IOS_WEB_CHECKOUT_ENABLED && hasAccount
    ProSubscriptionScreen(
        state = screen.ui,
        restoreNotFoundEmail = screen.restoreNotFoundEmail,
        restoreLogsSending = screen.restoreLogsSending,
        onPlanSelected = viewModel::selectPlan,
        onSubscribeWithGooglePlay = viewModel::showCheckoutUnavailable,
        onSubscribeOnWebsite = viewModel::subscribeOnWebsite,
        onCheckoutUnavailable = viewModel::showCheckoutUnavailable,
        onRestoreExistingSubscription = viewModel::restoreExistingSubscription,
        onDismissRestoreNotFound = viewModel::dismissRestoreNotFound,
        onSendRestoreFailureLogs = viewModel::sendRestoreFailureLogs,
        onDonate = {},
        onCancelSubscription = viewModel::cancelSubscription,
        onBack = onBack,
        showPurchaseOptions = IOS_WEB_CHECKOUT_ENABLED,
        showStoreCheckout = false,
        showDonation = false,
        restoreLabel = stringResource(Res.string.i18n_ios_pro_restore_label),
        onCheckPaymentAgain = if (canCheckPayment) viewModel::verifyCheckoutReturn else null,
    )
    screen.emailCode?.let { request ->
        IosEmailVerificationCodeDialog(
            request = request,
            onCodeChanged = viewModel::onEmailCodeChanged,
            onVerify = viewModel::verifyEmailCode,
            onResend = viewModel::resendEmailCode,
            onOpenLink = request.verificationUrl?.let { { viewModel.openEmailVerificationLink() } },
            onDismissRequest = viewModel::dismissEmailCode,
        )
    }
}

@Composable
private fun IosProSettingsPage(
    onBack: () -> Unit,
    onEffect: (ScreenEffect) -> Unit,
    onSignOut: () -> Unit,
) {
    val viewModel = rememberScreenViewModel(Unit) {
        ProSubscriptionSettingsViewModel(IosProAccountPlatform, IosProSettingsStore, Dispatchers.IO)
    }
    val latestOnEffect by rememberUpdatedState(onEffect)
    DisposableEffect(viewModel) {
        viewModel.visible = true
        onDispose { viewModel.visible = false }
    }
    LaunchedEffect(viewModel) {
        launch { viewModel.effectFlow.collect { latestOnEffect(it) } }
        viewModel.start()
    }
    val customization = rememberIosCustomization(onEffect)
    val customizationState by customization.state.collectAsState()
    val screen by viewModel.state.collectAsState()
    // The Live card describes the current Live mode (Android: ProSubscriptionSettingsDestination).
    val liveMode = ProLiveModelChoice.selected(screen.liveModes, screen.liveEconomy)
    ProSubscriptionSettingsScreen(
        liveModeDescription = liveMode?.description,
        state = screen.ui,
        onRefreshPlan = viewModel::refreshPlan,
        onChangePlan = viewModel::changePlan,
        onCancelSubscription = viewModel::cancelSubscription,
        onRefreshAccount = viewModel::refreshAccountNow,
        onRefreshQuota = viewModel::refreshQuotaNow,
        onRefreshModels = viewModel::refreshModelsNow,
        onJoinBeta = viewModel::joinBetaCloud,
        onStartGeminiLive = viewModel::startGeminiLive,
        onCloudSyncChange = viewModel::setCloudSync,
        onPrioritySupportChange = viewModel::setPrioritySupport,
        onPluginRewardsChange = viewModel::setPluginRewards,
        onEarlyAccessDevicesChange = viewModel::setEarlyAccessDevices,
        onBackupFrequencyChange = viewModel::setBackupFrequency,
        onSupportChannelChange = viewModel::setSupportChannel,
        onRequestsModelChange = viewModel::selectRequestsModel,
        onLiveModeChange = viewModel::selectLiveMode,
        onMemoryForCloudChange = viewModel::setMemoryForCloud,
        onSystemPromptChange = viewModel::setSystemPrompt,
        onResetSystemPrompt = viewModel::resetSystemPrompt,
        showPreferences = false,
        onBack = onBack,
        showChangePlan = IOS_WEB_CHECKOUT_ENABLED,
        showGeminiLive = true,
        onSignOut = onSignOut,
        customization = customizationState,
        customizationActions = customization,
    )
}

/** Runs [onActive] each time the app becomes active again (back from Safari or the Mail app). */
@Composable
private fun IosAppDidBecomeActive(onActive: () -> Unit) {
    val latest by rememberUpdatedState(onActive)
    DisposableEffect(Unit) {
        val center = NSNotificationCenter.defaultCenter
        val observer = center.addObserverForName(
            UIApplicationDidBecomeActiveNotification,
            `object` = null,
            queue = NSOperationQueue.mainQueue,
        ) { _ -> latest() }
        onDispose { center.removeObserver(observer) }
    }
}

/**
 * Website checkout in an in-app Safari sheet (SFSafariViewController). No Universal Links are
 * needed: when the user taps Done the app verifies the payment with the server. Without a view
 * controller to present from, the link opens in Safari and the check runs when the app is active again.
 */
internal object IosProBrowser {
    private var delegate: SafariSheetDelegate? = null
    private var awaitingExternalCheckout = false

    fun openCheckout(url: String, onClosed: () -> Unit): Boolean {
        val target = NSURL.URLWithString(url) ?: return false
        val presenter = IosMediaPlatform.topViewController()
        if (presenter == null) {
            awaitingExternalCheckout = true
            openExternally(url)
            return true
        }
        val safari = SFSafariViewController(uRL = target)
        val closeHandler = SafariSheetDelegate {
            delegate = null
            onClosed()
        }
        delegate = closeHandler // The sheet holds its delegate weakly.
        safari.delegate = closeHandler
        safari.modalPresentationStyle = UIModalPresentationFullScreen
        presenter.presentViewController(safari, animated = true, completion = null)
        return true
    }

    fun openExternally(url: String) {
        val target = NSURL.URLWithString(url) ?: return
        UIApplication.sharedApplication.openURL(target, options = emptyMap<Any?, Any?>(), completionHandler = null)
    }

    /** True once after a checkout that was opened in Safari. */
    fun consumeExternalCheckoutReturn(): Boolean {
        val awaiting = awaitingExternalCheckout
        awaitingExternalCheckout = false
        return awaiting
    }
}

private class SafariSheetDelegate(private val onFinish: () -> Unit) : NSObject(), SFSafariViewControllerDelegateProtocol {
    override fun safariViewControllerDidFinish(controller: SFSafariViewController) = onFinish()
}

/** A [ScreenDialog] as a Material 3 dialog; every button also closes it. */
@Composable
private fun ScreenDialogAlert(dialog: ScreenDialog, onClose: () -> Unit) {
    fun press(button: DialogButton?) {
        onClose()
        button?.onClick?.invoke()
    }
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text(dialog.title) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                dialog.message?.let { Text(it) }
                dialog.items.forEachIndexed { index, item ->
                    TextButton(
                        onClick = {
                            onClose()
                            dialog.onItem(index)
                        },
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                        shapes = ButtonDefaults.shapes(),
                    ) { Text(item) }
                }
            }
        },
        confirmButton = {
            dialog.positive?.let { button ->
                TextButton(onClick = { press(button) }, shapes = ButtonDefaults.shapes()) { Text(button.label) }
            }
        },
        dismissButton = {
            Column {
                dialog.neutral?.let { button ->
                    TextButton(onClick = { press(button) }, shapes = ButtonDefaults.shapes()) { Text(button.label) }
                }
                dialog.negative?.let { button ->
                    TextButton(onClick = { press(button) }, shapes = ButtonDefaults.shapes()) { Text(button.label) }
                }
            }
        },
    )
}

/** The account email prompt (Android: ProSubscriptionDestination.promptForEmail). */
@Composable
private fun AccountEmailDialog(request: PromptAccountEmail, onClose: () -> Unit) {
    var input by remember(request) { mutableStateOf(request.initialEmail) }
    var error by remember(request) { mutableStateOf<String?>(null) }
    val invalidEmail = stringResource(Res.string.i18n_ios_pro_invalid_email)
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text(request.title) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(request.message)
                OutlinedTextField(
                    value = input,
                    onValueChange = {
                        input = it
                        error = null
                    },
                    placeholder = { Text("you@example.com") },
                    singleLine = true,
                    isError = error != null,
                    supportingText = error?.let { message -> { Text(message) } },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email, imeAction = ImeAction.Done),
                    // iOS suggests the user's own email above the keyboard.
                    modifier = Modifier.fillMaxWidth()
                        .semantics { contentType = ContentType.EmailAddress }
                        .testTag("pro_account_email"),
                )
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    val email = request.accept(input)
                    if (email == null) {
                        error = invalidEmail
                    } else {
                        onClose()
                        request.onAccepted(email)
                    }
                },
                shapes = ButtonDefaults.shapes(),
            ) { Text(stringResource(Res.string.i18n_ios_pro_continue)) }
        },
        dismissButton = {
            TextButton(onClick = onClose, shapes = ButtonDefaults.shapes()) { Text(stringResource(Res.string.action_cancel)) }
        },
    )
}

/** The 6-digit email code dialog (Android: EmailVerificationCodeDialog). */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun IosEmailVerificationCodeDialog(
    request: EmailCodeDialogState,
    onCodeChanged: () -> Unit,
    onVerify: (String) -> Unit,
    onResend: () -> Unit,
    onOpenLink: (() -> Unit)?,
    onDismissRequest: () -> Unit,
) {
    var code by remember(request.email) { mutableStateOf("") }
    var localError by remember(request.email) { mutableStateOf<String?>(null) }
    val displayedError = request.error ?: localError
    val verifying = request.verifying
    val focusRequester = remember { FocusRequester() }
    val enterAllDigits = stringResource(Res.string.i18n_ios_pro_enter_all_digits)
    // Six digits (typed, pasted or from the "From Mail" suggestion) verify at once.
    fun submit() {
        if (code.length == CODE_LENGTH) onVerify(code) else localError = enterAllDigits
    }
    LaunchedEffect(request.email) { focusRequester.requestFocus() }
    // A failed attempt clears the field so the next code can be typed straight away.
    LaunchedEffect(request.error) { if (request.error != null) code = "" }

    // Compact enough to stay above the number pad on a 6.1" iPhone; the content scrolls if it must.
    AlertDialog(
        onDismissRequest = { if (!verifying) onDismissRequest() },
        title = { Text(stringResource(Res.string.i18n_ios_pro_code_title), style = MaterialTheme.typography.titleLarge) },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(
                    stringResource(Res.string.i18n_ios_pro_code_sent, request.email),
                    style = MaterialTheme.typography.bodyMedium,
                )
                OutlinedTextField(
                    value = code,
                    onValueChange = { value ->
                        code = value.filter(Char::isDigit).take(CODE_LENGTH)
                        localError = null
                        onCodeChanged()
                        if (code.length == CODE_LENGTH && !verifying) onVerify(code)
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .focusRequester(focusRequester)
                        // iOS offers the code from Mail/Messages above the keyboard (UITextContentType.oneTimeCode).
                        .semantics { contentType = ContentType.SmsOtpCode }
                        .testTag("email_verification_code"),
                    enabled = !verifying,
                    singleLine = true,
                    textStyle = MaterialTheme.typography.headlineMedium.copy(
                        fontFamily = FontFamily.Monospace,
                        letterSpacing = 8.sp,
                        textAlign = TextAlign.Center,
                    ),
                    placeholder = {
                        Text(
                            "000000",
                            modifier = Modifier.fillMaxWidth(),
                            style = MaterialTheme.typography.headlineMedium.copy(
                                fontFamily = FontFamily.Monospace,
                                letterSpacing = 8.sp,
                                textAlign = TextAlign.Center,
                            ),
                            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f),
                        )
                    },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(onDone = { submit() }),
                    isError = displayedError != null,
                    supportingText = displayedError?.let { message -> { Text(message) } },
                )
                FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    TextButton(enabled = !verifying, onClick = onResend) { Text(stringResource(Res.string.i18n_ios_pro_resend_code)) }
                    if (onOpenLink != null) {
                        TextButton(enabled = !verifying, onClick = onOpenLink) { Text(stringResource(Res.string.i18n_ios_pro_use_email_link)) }
                    }
                }
            }
        },
        confirmButton = {
            Button(enabled = !verifying && code.length == CODE_LENGTH, onClick = ::submit, shapes = ButtonDefaults.shapes()) {
                if (verifying) {
                    CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                } else {
                    Text(stringResource(Res.string.i18n_ios_pro_verify))
                }
            }
        },
        dismissButton = {
            TextButton(enabled = !verifying, onClick = onDismissRequest, shapes = ButtonDefaults.shapes()) { Text(stringResource(Res.string.action_cancel)) }
        },
        shape = MaterialTheme.shapes.extraLarge,
    )
}

private const val CODE_LENGTH = 6
